package md.routebridge;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
final class OpsMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(OpsMetrics.class);
    private static final List<String> SOURCE_STATES = List.of(
        "CURRENT", "AWAITING_SYNC", "STALE", "DEGRADED", "REAUTH_REQUIRED", "PERMISSION_LOST", "SUBSCRIPTION_EXPIRED");
    private record Queue(double ready, double expired, double oldestReadySeconds) {}
    private record SourceProjections(double ready, double deferred, double oldestPendingSeconds) {}
    private record Snapshot(Map<String, Queue> queues, Map<String, Number> sources,
                            double pendingWrites, double oldestWriteSeconds, double driverConflicts,
                            SourceProjections projections, long refreshedAt) {}
    private record ProofInventory(long unavailable,long errors) {}
    private static final Queue EMPTY_QUEUE = new Queue(0, 0, 0);

    private final Db db;
    private final SourceHealth sources;
    private final Roads roads;
    private final MeterRegistry meters;
    private final boolean enabled;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of(), 0, 0, 0, new SourceProjections(0, 0, 0), 0);
    private volatile ProofInventory proofInventory = new ProofInventory(0,0);
    private volatile long optimizerLastReachable;

    OpsMetrics(Db db, SourceHealth sources, Roads roads, MeterRegistry meters,
               @Value("${routebridge.monitoring-token}") String monitoringToken) {
        this.db = db;
        this.sources = sources;
        this.roads = roads;
        this.meters = meters;
        this.enabled = !monitoringToken.isBlank();
        if (!enabled) return;

        for (String kind : Jobs.KINDS) {
            Gauge.builder("routebridge.jobs.ready", this, ops -> ops.queue(kind).ready())
                .tag("kind", kind).register(meters);
            Gauge.builder("routebridge.jobs.expired.leases", this, ops -> ops.queue(kind).expired())
                .tag("kind", kind).register(meters);
            Gauge.builder("routebridge.jobs.oldest.ready", this, ops -> ops.queue(kind).oldestReadySeconds())
                .tag("kind", kind).baseUnit("seconds").register(meters);
        }
        for (String state : SOURCE_STATES) {
            Gauge.builder("routebridge.crm.sources", this, ops -> ops.snapshot.sources().getOrDefault(state, 0).doubleValue())
                .tag("state", state).register(meters);
        }
        Gauge.builder("routebridge.crm.pending.writes", this, ops -> ops.snapshot.pendingWrites()).register(meters);
        Gauge.builder("routebridge.crm.oldest.pending.write", this, ops -> ops.snapshot.oldestWriteSeconds())
            .baseUnit("seconds").register(meters);
        Gauge.builder("routebridge.source.projections.ready", this, ops -> ops.snapshot.projections().ready()).register(meters);
        Gauge.builder("routebridge.source.projections.deferred", this, ops -> ops.snapshot.projections().deferred()).register(meters);
        Gauge.builder("routebridge.source.projections.oldest.pending", this, ops -> ops.snapshot.projections().oldestPendingSeconds())
            .baseUnit("seconds").register(meters);
        Gauge.builder("routebridge.driver.conflicts", this, ops -> ops.snapshot.driverConflicts()).register(meters);
        Gauge.builder("routebridge.ops.snapshot.age", this, OpsMetrics::snapshotAge)
            .baseUnit("seconds").register(meters);
        Gauge.builder("routebridge.proofs.unavailable", this, ops -> ops.proofInventory.unavailable()).register(meters);
        Gauge.builder("routebridge.proofs.reconciliation.errors", this, ops -> ops.proofInventory.errors()).register(meters);
        Gauge.builder("routebridge.optimizer.reachable", this, OpsMetrics::optimizerReachable).register(meters);
    }

    private Queue queue(String kind) {
        return snapshot.queues().getOrDefault(kind, EMPTY_QUEUE);
    }

    private double snapshotAge() {
        long lastRefresh = snapshot.refreshedAt();
        return lastRefresh == 0 ? Double.POSITIVE_INFINITY : (System.nanoTime() - lastRefresh) / 1_000_000_000d;
    }

    private double optimizerReachable() {
        long lastSuccess = optimizerLastReachable;
        return lastSuccess != 0 && System.nanoTime() - lastSuccess < TimeUnit.SECONDS.toNanos(45) ? 1 : 0;
    }

    @Scheduled(fixedDelay = 15_000)
    void refreshOptimizer() {
        if (enabled) roads.optimizerReachable().thenAccept(reachable -> optimizerLastReachable = reachable ? System.nanoTime() : 0);
    }

    @Scheduled(fixedDelay = 30_000)
    void refresh() {
        if (!enabled) return;
        try {
            var queues = new HashMap<String, Queue>();
            for (var job : db.rows("""
                select kind,
                  count(*) filter (where state='QUEUED' and available_at<=now()) ready,
                  count(*) filter (where state='RUNNING' and lease_until<now()) expired,
                  coalesce(extract(epoch from now() - min(available_at)
                    filter (where state='QUEUED' and available_at<=now())),0) oldest
                from jobs where state in ('QUEUED','RUNNING') group by kind
                """)) {
                queues.put(job.get("kind").toString(),
                    new Queue(number(job, "ready"), number(job, "expired"), number(job, "oldest")));
            }
            var bySourceState = new HashMap<String, Number>();
            sources.countsByState().forEach(row -> bySourceState.put(row.get("state").toString(), (Number) row.get("total")));
            var writes = db.one("""
                select count(*) total,coalesce(extract(epoch from now() - min(created_at)),0) oldest
                from outbox where state='PENDING'
                """);
            var conflicts = db.one("""
                select count(*) total from execution_events e where e.result='RECONCILE'
                and not exists(select 1 from reconciliation_reviews r where r.tenant_id=e.tenant_id and r.event_id=e.event_id)
                """);
            // Match the feed's first unacknowledged revision per order, including deferred heads.
            var projections = db.one("""
                select count(*) filter (where retry_at is null or retry_at<=statement_timestamp()) ready,
                       count(*) filter (where retry_at>statement_timestamp()) deferred,
                       greatest(extract(epoch from statement_timestamp()-min(created_at)),0) oldest
                from (
                    select distinct on (p.tenant_id,p.connection_id,p.order_id) p.retry_at,p.created_at
                    from source_projection_feed p join connections c
                      on (c.tenant_id,c.id)=(p.tenant_id,p.connection_id)
                    where p.acknowledged_at is null and c.status<>'DISABLED'
                    order by p.tenant_id,p.connection_id,p.order_id,p.revision
                ) pending
                """);
            snapshot = new Snapshot(Map.copyOf(queues), Map.copyOf(bySourceState),
                number(writes, "total"), number(writes, "oldest"), number(conflicts, "total"),
                new SourceProjections(number(projections, "ready"), number(projections, "deferred"), number(projections, "oldest")),
                System.nanoTime());
        } catch (RuntimeException error) {
            LOG.warn("Monitoring snapshot unavailable type={}", error.getClass().getSimpleName());
        }
    }

    void rateLimited(String kind) {
        if (enabled) meters.counter("routebridge.crm.rate.limited", "kind", kind).increment();
    }

    void proofReconciliation(long unavailable,long errors) {
        if (enabled) proofInventory = new ProofInventory(errors==0?unavailable:Math.max(unavailable,proofInventory.unavailable()),errors);
    }

    void proofReconciliationFailed() { proofReconciliation(0,1); }

    void planningTime(String stage, long milliseconds) {
        if (enabled) meters.timer("routebridge.planning.duration", "stage", stage).record(milliseconds, TimeUnit.MILLISECONDS);
    }

    void planningResult(String status) {
        if (!enabled) return;
        String result = switch (status) {
            case "FEASIBLE", "FEASIBLE_TIME_LIMIT", "INFEASIBLE_PROVEN", "NO_ROUTES",
                "NO_SOLUTION_FOUND", "TIME_LIMIT_NO_SOLUTION", "INVALID_INPUT" -> status;
            default -> "OTHER";
        };
        meters.counter("routebridge.planning.results", "result", result).increment();
    }

    private static double number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).doubleValue();
    }
}
