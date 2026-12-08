package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Component
final class ProofRetention {
    private static final Logger LOG=LoggerFactory.getLogger(ProofRetention.class);
    private static final Set<String> ERASURE_REASONS=Set.of("DATA_REQUEST","DUPLICATE","WRONG_ATTACHMENT","OTHER");
    private static final String ELIGIBLE="""
        tenant_id=? and uploaded_at is not null and retention_hold_at is null and erase_requested_at is null
        and uploaded_at<=statement_timestamp()-(cast(? as int)*interval '24 hours')
        """;
    private static final String ERASURE_DUE="""
        erase_requested_at is not null and erased_at is null and erase_retry_at<=statement_timestamp()
        """;
    private final Db db;
    private final ProofStorage storage;
    private final Crm crm;

    ProofRetention(Db db,ProofStorage storage,Crm crm) { this.db=db;this.storage=storage;this.crm=crm; }

    Map<String,Object> status(UUID tenant,Integer preview) {
        Map<String,Object> policy=db.one("""
            select proof_retention_days days,proof_retention_version version from tenants where id=?
            """,tenant);
        Object days=preview==null?policy.get("days"):preview;
        policy.put("eligible",days==null?0:db.one("select count(*) total from proof_intents where "+ELIGIBLE,tenant,days).get("total"));
        policy.putAll(db.one("""
            select count(*) filter (where retention_hold_at is not null) held,
                   count(*) filter (where erase_requested_at is not null and erased_at is null) pending
            from proof_intents where tenant_id=? and (retention_hold_at is not null or erase_requested_at is not null)
            """,tenant));
        return policy;
    }

    Map<String,Object> save(Identity.Actor actor,String version,JsonNode body) {
        var value=body.path("days");
        if (!value.isNull() && (!value.isInt() || value.intValue()<7 || value.intValue()>3650))
            throw Problem.bad("INVALID_PROOF_RETENTION_DAYS");
        Integer days=value.isNull()?null:value.intValue();
        return db.locked(actor.tenant(),()->{
            var before=status(actor.tenant(),null);
            Operations.checkVersion(before.get("version"),version);
            if (Objects.equals(before.get("days"),days)) return before;
            db.run("""
                update tenants set proof_retention_days=?,proof_retention_version=proof_retention_version+1 where id=?
                """,days,actor.tenant());
            var details=db.json.createObjectNode();
            details.set("previous_days",db.tree(before.get("days")));
            details.set("days",db.tree(days));
            db.audit(actor.tenant(),actor.user(),"PROOF_RETENTION_CHANGED",actor.tenant(),details);
            return status(actor.tenant(),null);
        });
    }

    int queueExpired(UUID tenant,UUID actor,String expectedVersion) {
        return db.locked(tenant,()->{
            var policy=db.one("select proof_retention_days days,proof_retention_version version from tenants where id=?",tenant);
            if (expectedVersion!=null) Operations.checkVersion(policy.get("version"),expectedVersion);
            Object days=policy.get("days");
            if (days==null) {
                if (actor!=null) throw Problem.conflict("PROOF_RETENTION_DISABLED");
                return 0;
            }
            var queued=db.rows("""
                with batch as (select id from proof_intents where
                """+ELIGIBLE+"""
                order by uploaded_at,id limit 200)
                update proof_intents p set erase_requested_at=statement_timestamp(),erase_retry_at=statement_timestamp()
                from batch b where p.tenant_id=? and p.id=b.id
                returning p.id
                """,tenant,days,tenant).stream().map(row->(UUID)row.get("id")).toList();
            if (!queued.isEmpty()) {
                crm.evidenceChanged(tenant,queued);
                db.audit(tenant,actor,"PROOF_RETENTION_QUEUED",tenant,Map.of("proofs",queued.size(),"days",days));
            }
            return queued.size();
        });
    }

    boolean hold(Identity.Actor actor,UUID id,JsonNode body) {
        if (!body.path("hold").isBoolean()) throw Problem.bad("INVALID_PROOF_HOLD");
        boolean hold=body.path("hold").booleanValue();
        return db.locked(actor.tenant(),()->{
            var proof=uploadedProof(actor.tenant(),id);
            if (proof.get("erase_requested_at")!=null) throw Problem.conflict("PROOF_ERASURE_QUEUED");
            if ((proof.get("retention_hold_at")!=null)==hold) return hold;
            db.run("""
                update proof_intents set retention_hold_at=case when ? then statement_timestamp() end
                where tenant_id=? and id=?
                """,hold,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),hold?"PROOF_HOLD_SET":"PROOF_HOLD_RELEASED",id,Map.of());
            return hold;
        });
    }

    void requestErasure(Identity.Actor actor,UUID id,JsonNode body) {
        String reason=Problem.text(body,"reason",24);
        if (!ERASURE_REASONS.contains(reason)) throw Problem.bad("INVALID_PROOF_ERASURE_REASON");
        db.locked(actor.tenant(),()->{
            var proof=uploadedProof(actor.tenant(),id);
            if (proof.get("retention_hold_at")!=null) throw Problem.conflict("PROOF_ON_HOLD");
            if (proof.get("erase_requested_at")!=null) return null;
            db.run("""
                update proof_intents set erase_requested_at=statement_timestamp(),erase_retry_at=statement_timestamp()
                where tenant_id=? and id=?
                """,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),"PROOF_ERASURE_REQUESTED",id,Map.of("reason",reason));
            crm.evidenceChanged(actor.tenant(),List.of(id));
            return null;
        });
    }

    private Map<String,Object> uploadedProof(UUID tenant,UUID id) {
        return db.one("""
            select retention_hold_at,erase_requested_at from proof_intents where tenant_id=? and id=? and uploaded_at is not null
            """,tenant,id);
    }

    @Scheduled(cron="${RB_PROOF_RETENTION_CRON:0 23 * * * *}",zone="UTC")
    void sweep() {
        for (var row:db.rows("select id from tenants where proof_retention_days is not null order by id")) {
            UUID tenant=(UUID)row.get("id");
            try { queueExpired(tenant,null,null); }
            catch (RuntimeException error) {
                LOG.warn("Proof retention failed tenant={} type={}",tenant,error.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelayString="${RB_PROOF_ERASE_DELAY_MS:15000}")
    void erasePending() {
        var batches=db.rows("""
            select tenant_id,count(*) total from (
                select tenant_id from proof_intents where
                """+ERASURE_DUE+"""
                order by erase_retry_at,tenant_id,id limit 50
            ) due group by tenant_id order by tenant_id
            """);
        for (var batch:batches) {
            UUID tenant=(UUID)batch.get("tenant_id");
            int limit=((Number)batch.get("total")).intValue();
            try {
                db.locked(tenant,()->{
                    var proofs=db.rows("""
                        select id from proof_intents where tenant_id=? and
                        """+ERASURE_DUE+"""
                        order by erase_retry_at,id limit ? for update skip locked
                        """,tenant,limit).stream().map(row->(UUID)row.get("id")).toList();
                    if (!proofs.isEmpty()) {
                        // A recovery replay can enqueue erasures without going through the API.
                        crm.evidenceChanged(tenant,proofs);
                        for (UUID id:proofs) erase(tenant,id);
                    }
                    return null;
                });
            } catch (RuntimeException error) {
                LOG.warn("Proof erasure batch failed tenant={} type={}",tenant,error.getClass().getSimpleName());
            }
        }
    }

    private void erase(UUID tenant,UUID id) {
        try { storage.erase(tenant,id); }
        catch (IOException|SecurityException error) {
            db.run("""
                update proof_intents set erase_retry_at=statement_timestamp()+interval '5 minutes'
                where tenant_id=? and id=?
                """,tenant,id);
            LOG.warn("Proof erasure delayed tenant={} proof={} type={}",tenant,id,error.getClass().getSimpleName());
            return;
        }
        db.run("""
            update proof_intents set erased_at=clock_timestamp(),erase_retry_at=null,sha256=null,signer_first_name=null,signer_last_name=null,signer_role=null
            where tenant_id=? and id=?
            """,tenant,id);
        db.audit(tenant,null,"PROOF_ERASED",id,Map.of());
    }
}
