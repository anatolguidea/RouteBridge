package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

@Component
final class Jobs {
    static final List<String> KINDS = List.of("IMPORT", "PLAN", "CRM_SYNC", "CRM_WRITE");
    enum PlanPhase { MATRIX, SOLVER, VALIDATION }
    record Work(UUID tenant, UUID id, String kind, int attempt, long generation, JsonNode payload) {}
    record Created(UUID id, boolean fresh) {}
    private final Db db;
    private final ObjectProvider<Imports> imports;
    private final ObjectProvider<Planning> planning;
    private final ObjectProvider<Crm> crm;
    private final OpsMetrics metrics;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Jobs.class);

    Jobs(Db db, ObjectProvider<Imports> imports, ObjectProvider<Planning> planning, ObjectProvider<Crm> crm, OpsMetrics metrics) {
        this.db=db; this.imports=imports; this.planning=planning; this.crm=crm; this.metrics=metrics;
    }

    Created create(UUID tenant,String kind,String key,String hash,JsonNode payload) {
        if (key==null || !key.matches("[A-Za-z0-9._:-]{1,350}")) throw Problem.bad("INVALID_IDEMPOTENCY_KEY");
        UUID id=UUID.randomUUID();
        int saved=db.run("""
            insert into jobs(tenant_id,id,kind,dedupe_key,request_hash,payload) values(?,?,?,?,?,cast(? as jsonb))
            on conflict(tenant_id,kind,dedupe_key) do nothing
            """,tenant,id,kind,key,hash,db.write(payload));
        if (saved == 1) return new Created(id,true);
        var prior=db.one("select id,request_hash from jobs where tenant_id=? and kind=? and dedupe_key=?",tenant,kind,key);
        if (!hash.equals(prior.get("request_hash"))) throw Problem.conflict("IDEMPOTENCY_CONFLICT");
        return new Created((UUID)prior.get("id"),false);
    }

    static void requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,160}")) throw Problem.bad("INVALID_IDEMPOTENCY_KEY");
    }

    Map<String,Object> status(UUID tenant,UUID id,String kind) {
        var row=db.one("""
            select j.id,j.kind,j.state,j.attempts,j.created_at,j.updated_at,j.result,j.error_code,j.payload_purged_at,
                   j.plan_phase phase,j.plan_phase_started_at phase_started_at,
                   j.plan_queue_ms queue_ms,j.plan_proposal_ms proposal_ms,o.state outbox_state
            from jobs j left join outbox o on j.tenant_id=o.tenant_id and j.kind='CRM_WRITE' and j.dedupe_key=o.id::text
            where j.tenant_id=? and j.id=? and j.kind=?
            """,tenant,id,kind);
        row.put("result",db.read(row.get("result")));
        if (!"PLAN".equals(kind)) {
            row.remove("phase");
            row.remove("phase_started_at");
            row.remove("queue_ms");
            row.remove("proposal_ms");
        }
        if (row.get("outbox_state")==null) row.remove("outbox_state");
        return row;
    }

    @Scheduled(fixedDelay=450)
    void schedule() {
        for (String kind : KINDS) {
            if (!busy.add(kind)) continue;
            try {
                Optional<Map<String,Object>> row=db.optional("""
                    with candidate as (
                      select tenant_id,id from jobs as pending where kind=? and
                        ((state='QUEUED' and available_at<=now()) or (state='RUNNING' and lease_until<now()))
                        and (kind<>'CRM_SYNC' or not exists (
                          select 1 from jobs predecessor where predecessor.tenant_id=pending.tenant_id
                            and predecessor.id=cast(pending.payload->>'after_sync' as uuid)
                            and predecessor.state in ('QUEUED','RUNNING')
                        ))
                        order by available_at,created_at for update of pending skip locked limit 1
                    )
                    update jobs j set state='RUNNING',attempts=attempts+1,claim_generation=claim_generation+1,
                      updated_at=now(),lease_until=now()+interval '90 seconds',error_code=null,
                      plan_queue_ms=case when j.kind='PLAN' and j.state='QUEUED'
                        and (j.attempts=0 or j.plan_queue_ms is not null) then coalesce(j.plan_queue_ms,0)
                          + greatest(0,trunc(extract(epoch from (statement_timestamp()-j.updated_at))*1000)::bigint)
                        else j.plan_queue_ms end,
                      plan_phase=case when j.kind='PLAN' then 'PREPARING' end,
                      plan_phase_started_at=case when j.kind='PLAN' then now() end
                    from candidate c
                    where j.tenant_id=c.tenant_id and j.id=c.id
                    returning j.tenant_id,j.id,j.kind,j.attempts,j.claim_generation,j.payload
                    """,kind);
                if (row.isEmpty()) {
                    busy.remove(kind);
                    continue;
                }
                var r=row.get();
                var work=new Work((UUID)r.get("tenant_id"),(UUID)r.get("id"),kind,
                    ((Number)r.get("attempts")).intValue(),((Number)r.get("claim_generation")).longValue(),
                    db.read(r.get("payload")));
                pool.submit(() -> execute(work));
            } catch (RuntimeException error) {
                busy.remove(kind);
                LOG.warn("Job claim unavailable kind={} error={}",kind,error.getClass().getSimpleName());
            }
        }
    }

    private void execute(Work work) {
        try {
            if (work.attempt > 5) throw Problem.bad("RETRY_LIMIT");
            switch (work.kind) {
                case "IMPORT" -> imports.getObject().process(work);
                case "PLAN" -> planning.getObject().process(work);
                case "CRM_SYNC" -> crm.getObject().process(work);
                case "CRM_WRITE" -> crm.getObject().write(work);
                default -> throw new IllegalStateException("UNKNOWN_JOB");
            }
        } catch (RuntimeException error) {
            String code=error instanceof Problem ? error.getMessage() : "WORKER_ERROR";
            if ("CLAIM_LOST".equals(code)) return;
            if (error instanceof Crm.RateLimit) metrics.rateLimited(work.kind);
            boolean deferred=error instanceof Crm.RateLimit rate && rate.deferred;
            boolean retry=deferred || work.attempt<5 && (!(error instanceof Problem problem) || problem.status>=500 || problem.status==429);
            int updated=db.run("""
                update jobs set state=?,error_code=?,lease_until=null,available_at=now()+ (cast(? as int) * interval '1 second'),
                  updated_at=now(),attempts=attempts-? where tenant_id=? and id=? and claim_generation=? and state='RUNNING'
                    and lease_until>clock_timestamp()
                """,retry?"QUEUED":"FAILED",code,error instanceof Crm.RateLimit rate
                    ? rate.seconds : Math.min(180,(1 << Math.min(7,work.attempt))*4 + ThreadLocalRandom.current().nextInt(4)),
                deferred?1:0,work.tenant,work.id,work.generation);
            if (updated==1) LOG.warn("Job failure job_id={} kind={} code={} type={}",work.id,work.kind,code,error.getClass().getSimpleName());
        } finally {
            busy.remove(work.kind);
        }
    }

    boolean heartbeat(Work work) {
        return db.run("""
            update jobs set lease_until=now()+interval '90 seconds'
            where tenant_id=? and id=? and claim_generation=? and state='RUNNING' and lease_until>now()
            """,work.tenant,work.id,work.generation)==1;
    }

    void continueCrmScan(Work work) {
        // The next claim reads the committed checkpoint. A planned pause does not use a retry attempt.
        db.run("""
            update jobs set state='QUEUED',available_at=clock_timestamp(),updated_at=clock_timestamp(),lease_until=null,attempts=attempts-1
            where tenant_id=? and id=? and kind='CRM_SYNC' and claim_generation=? and state='RUNNING'
              and lease_until>clock_timestamp()
            """,work.tenant(),work.id(),work.generation());
    }

    boolean planPhase(Work work,PlanPhase phase) {
        return db.run("""
            update jobs set plan_phase=?,plan_phase_started_at=clock_timestamp(),updated_at=clock_timestamp(),
              lease_until=clock_timestamp()+interval '90 seconds'
            where tenant_id=? and id=? and kind='PLAN' and claim_generation=? and state='RUNNING'
              and lease_until>clock_timestamp()
            """,phase.name(),work.tenant,work.id,work.generation)==1;
    }

    boolean lockClaim(Work work) {
        return db.optional("""
            select id from jobs where tenant_id=? and id=? and claim_generation=? and state='RUNNING'
             and lease_until>now() for update
            """,work.tenant,work.id,work.generation).isPresent();
    }

    void finish(Work work,Object result,Consumer<UUID> sideEffects) {
        db.locked(work.tenant,() -> {
            if (!lockClaim(work)) return null;
            sideEffects.accept(work.id);
            complete(work,result);
            return null;
        });
    }

    void complete(Work work,Object result) {
        db.run("""
            update jobs set state='DONE',result=cast(? as jsonb),payload='{}',lease_until=null,updated_at=now(),
              plan_proposal_ms=case when kind='PLAN' then
                greatest(0,trunc(extract(epoch from (statement_timestamp()-created_at))*1000)::bigint) end
             where tenant_id=? and id=? and claim_generation=? and state='RUNNING'
            """,db.write(result),work.tenant,work.id,work.generation);
    }

    @PreDestroy void shutdown() { pool.shutdownNow(); }
}
