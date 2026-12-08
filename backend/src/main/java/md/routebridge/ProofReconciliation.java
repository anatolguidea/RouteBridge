package md.routebridge;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
final class ProofReconciliation {
    private static final Logger LOG=LoggerFactory.getLogger(ProofReconciliation.class);
    private static final int BATCH=200;
    private static final Duration FILE_GRACE=Duration.ofHours(24);
    private static final Pattern STAGING=Pattern.compile("upload-(?:[a-f0-9-]{36}-)?[0-9]{1,20}\\.tmp");

    private final Db db;
    private final ProofStorage storage;
    private final OpsMetrics metrics;
    private final AtomicBoolean running=new AtomicBoolean();
    private final ExecutorService worker=Executors.newSingleThreadExecutor(
        Thread.ofVirtual().name("proof-reconciliation").factory());

    private static final class Counts {
        long quarantined, stagingRemoved, residualErased, unavailable, errors;
    }
    record Report(long quarantined,long stagingRemoved,long residualErased,long unavailable,long errors) {}
    private record Candidate(Path path,UUID id) {}

    ProofReconciliation(Db db,ProofStorage storage,OpsMetrics metrics) {
        this.db=db;this.storage=storage;this.metrics=metrics;
    }

    @Scheduled(cron="${RB_PROOF_RECONCILIATION_CRON:0 15 2 * * *}",zone="UTC")
    void schedule() {
        if (!running.compareAndSet(false,true)) return;
        worker.execute(()->{
            try {
                var result=reconcile(Instant.now());
                metrics.proofReconciliation(result.unavailable(),result.errors());
                LOG.info("Proof volume reconciled quarantined={} staging_removed={} residual_erased={} unavailable={} errors={}",
                    result.quarantined(),result.stagingRemoved(),result.residualErased(),result.unavailable(),result.errors());
            } catch (RuntimeException|IOException error) {
                metrics.proofReconciliationFailed();
                LOG.warn("Proof volume reconciliation interrupted type={}",error.getClass().getSimpleName());
            } finally { running.set(false); }
        });
    }

    Report reconcile(Instant now) throws IOException {
        storage.requireRoot();
        var counts=new Counts();
        for (var row:db.rows("select id from tenants order by id")) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Reconciliation interrupted");
            var tenant=(UUID)row.get("id");
            try { inspectFiles(tenant,now.minus(FILE_GRACE),counts); }
            catch (RuntimeException|IOException error) { counts.errors++; }
            try { inspectRegistry(tenant,counts); }
            catch (RuntimeException|IOException error) { counts.errors++; }
        }
        return new Report(counts.quarantined,counts.stagingRemoved,counts.residualErased,counts.unavailable,counts.errors);
    }

    private void inspectFiles(UUID tenant,Instant cutoff,Counts counts) throws IOException {
        Path directory=storage.directory(tenant);
        var info=ProofStorage.attributes(directory);
        if (info==null) return;
        if (!info.isDirectory()) throw new IOException("Invalid proof directory");
        var candidates=new ArrayList<Candidate>(BATCH);
        try (var files=Files.newDirectoryStream(directory)) {
            for (Path path:files) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Reconciliation interrupted");
                String name=path.getFileName().toString();
                UUID id=canonicalId(name);
                if (id==null && !STAGING.matcher(name).matches()) continue;
                if (!stale(path,cutoff)) continue;
                candidates.add(new Candidate(path,id));
                if (candidates.size()==BATCH) {
                    settle(tenant,candidates,cutoff,counts);
                    candidates.clear();
                }
            }
            if (!candidates.isEmpty()) settle(tenant,candidates,cutoff,counts);
        }
    }

    private void settle(UUID tenant,List<Candidate> candidates,Instant cutoff,Counts counts) {
        db.locked(tenant,()->{
            if (!Files.isDirectory(storage.directory(tenant),LinkOption.NOFOLLOW_LINKS)) { counts.errors++; return null; }
            var claimed=registry(tenant,candidates.stream().map(Candidate::id).filter(Objects::nonNull).toList());
            for (var candidate:candidates) {
                try {
                    if (!stale(candidate.path(),cutoff)) continue;
                    if (candidate.id()==null) {
                        ProofStorage.eraseFile(candidate.path());
                        counts.stagingRemoved++;
                        continue;
                    }
                    var current=claimed.get(candidate.id());
                    if (current!=null && current.get("erased_at")!=null) {
                        storage.erase(tenant,candidate.id());
                        counts.residualErased++;
                    } else if (current==null || (current.get("sha256")==null && current.get("erase_requested_at")==null
                        && current.get("retention_hold_at")==null && !Boolean.TRUE.equals(current.get("valid")))) {
                        storage.quarantine(tenant,candidate.id());
                        counts.quarantined++;
                    }
                } catch (IOException|SecurityException error) { counts.errors++; }
            }
            return null;
        });
    }

    private Map<UUID,Map<String,Object>> registry(UUID tenant,List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        String input=ids.stream().map(UUID::toString).collect(Collectors.joining(",","{","}"));
        var found=new HashMap<UUID,Map<String,Object>>();
        for (var row:db.rows("""
            select id,sha256,erase_requested_at,retention_hold_at,erased_at,size_bytes,expires_at>clock_timestamp() valid
            from proof_intents where tenant_id=? and id=any(cast(? as uuid[]))
            """,tenant,input)) found.put((UUID)row.get("id"),row);
        return found;
    }

    private void inspectRegistry(UUID tenant,Counts counts) throws IOException {
        UUID after=null;
        while (!Thread.currentThread().isInterrupted()) {
            var entries=db.rows("""
                select id,size_bytes,sha256 from proof_intents where tenant_id=? and sha256 is not null and erase_requested_at is null
                  and (cast(? as uuid) is null or id>?) order by id limit ?
                """,tenant,after,after,BATCH);
            for (var entry:entries) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Reconciliation interrupted");
                after=(UUID)entry.get("id");
                try {
                    if (!available(tenant,after,entry)) recheckUnavailable(tenant,after,counts);
                } catch (IOException|SecurityException error) { counts.errors++; }
            }
            if (entries.size()<BATCH) return;
        }
        throw new IOException("Reconciliation interrupted");
    }

    private void recheckUnavailable(UUID tenant,UUID id,Counts counts) {
        db.locked(tenant,()->{
            var row=db.optional("""
                select size_bytes,sha256 from proof_intents where tenant_id=? and id=? and sha256 is not null and erase_requested_at is null
                """,tenant,id).orElse(null);
            if (row==null) return null;
            try {
                if (!available(tenant,id,row)) {
                    counts.unavailable++;
                    LOG.warn("Registered proof unavailable tenant={} proof={}",tenant,id);
                }
            } catch (IOException|SecurityException error) { counts.errors++; }
            return null;
        });
    }

    private boolean available(UUID tenant,UUID id,Map<String,Object> entry) throws IOException {
        return storage.matches(tenant,id,((Number)entry.get("size_bytes")).intValue(),entry.get("sha256").toString());
    }

    private static boolean stale(Path path,Instant cutoff) throws IOException {
        var file=ProofStorage.attributes(path);
        return file!=null && file.isRegularFile() && !file.lastModifiedTime().toInstant().isAfter(cutoff);
    }

    private static UUID canonicalId(String name) {
        if (name.length()!=36) return null;
        try {
            UUID id=UUID.fromString(name);
            return name.equals(id.toString())?id:null;
        } catch (IllegalArgumentException error) { return null; }
    }

    @PreDestroy void close() { worker.shutdownNow(); }
}
