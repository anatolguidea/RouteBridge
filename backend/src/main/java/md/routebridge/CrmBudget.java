package md.routebridge;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;

@Component
final class CrmBudget {
    private static final long MAX_PACING_WAIT_MS=2500;
    private static final int BITRIX_INTERVAL_MS=750;
    private static final int AMO_ACCOUNT_INTERVAL_MS=34;
    private static final int AMO_INTEGRATION_INTERVAL_MS=200;
    private static final int AMO_UNKNOWN_INTERVAL_MS=1000;
    private static final int KOMMO_EGRESS_INTERVAL_MS=170;

    record Gate(String key,int intervalMs) {}
    record Request(Gate portal,Gate integration,Gate method) {
        List<Gate> ordered() {
            return (method==null?List.of(portal,integration):List.of(portal,method)).stream()
                .sorted(Comparator.comparing(Gate::key)).toList();
        }

        List<Gate> requestGates() {
            return integration==null?List.of(portal):ordered();
        }
    }
    private record Wait(long paceMs,long blockedMs) {}

    private final Db db;

    CrmBudget(Db db) { this.db=db; }

    static Request request(String provider,String host,String path,String integrationId) {
        String portal="portal:"+provider+":"+host;
        if ("BITRIX24".equals(provider)) {
            // The REST path contains the webhook. Only its hash is stored.
            return new Request(new Gate(portal,BITRIX_INTERVAL_MS),null,
                new Gate("method:"+Db.sha(host+path),0));
        }
        if ("KOMMO".equals(provider)) {
            return new Request(new Gate(portal,KOMMO_EGRESS_INTERVAL_MS),
                new Gate("integration:KOMMO:egress",KOMMO_EGRESS_INTERVAL_MS),null);
        }
        var integration=integrationId==null||integrationId.isBlank()
            ? new Gate("integration:AMOCRM:unknown",AMO_UNKNOWN_INTERVAL_MS)
            : new Gate("integration:AMOCRM:"+Db.sha(integrationId),AMO_INTEGRATION_INTERVAL_MS);
        return new Request(new Gate(portal,AMO_ACCOUNT_INTERVAL_MS),integration,null);
    }

    void acquire(Request request) {
        var gates=request.ordered();
        long started=System.nanoTime();
        for (;;) {
            var wait=db.independent(()->reserve(gates));
            if (wait.blockedMs()>0) throw new Crm.RateLimit(seconds(wait.blockedMs()),true);
            if (wait.paceMs()==0) return;
            if (Duration.ofNanos(System.nanoTime()-started).toMillis()+wait.paceMs()>MAX_PACING_WAIT_MS)
                throw new Crm.RateLimit(seconds(wait.paceMs()),true);
            try {
                Thread.sleep(wait.paceMs());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw Problem.unavailable("CRM_REQUEST_INTERRUPTED");
            }
        }
    }

    private Wait reserve(List<Gate> gates) {
        long paced=0,blocked=0;
        for (var gate:gates) {
            db.run("insert into crm_request_budgets(scope_key) values(?) on conflict do nothing",gate.key());
            var row=db.one("""
                select next_request_ms,blocked_until_ms from crm_request_budgets where scope_key=? for update
                """,gate.key());
            paced=Math.max(paced,((Number)row.get("next_request_ms")).longValue());
            blocked=Math.max(blocked,((Number)row.get("blocked_until_ms")).longValue());
        }
        long now=databaseTime();
        var wait=new Wait(Math.max(0,paced-now),Math.max(0,blocked-now));
        if (wait.paceMs()==0 && wait.blockedMs()==0) {
            for (var gate:gates) db.run("update crm_request_budgets set next_request_ms=? where scope_key=?",
                now+gate.intervalMs(),gate.key());
        }
        return wait;
    }

    void pause(List<Gate> gates,int seconds) {
        db.independent(()->{
            long deadline=databaseTime()+seconds*1000L;
            for (var gate:gates) db.run("""
                insert into crm_request_budgets(scope_key,blocked_until_ms) values(?,?)
                on conflict(scope_key) do update set blocked_until_ms=
                    greatest(crm_request_budgets.blocked_until_ms,excluded.blocked_until_ms)
                """,gate.key(),deadline);
            return null;
        });
    }

    private long databaseTime() {
        return ((Number)db.one("select floor(extract(epoch from clock_timestamp())*1000)::bigint as milliseconds")
            .get("milliseconds")).longValue();
    }

    private static int seconds(long milliseconds) {
        return (int)Math.min(Integer.MAX_VALUE,Math.ceilDiv(milliseconds,1000));
    }
}
