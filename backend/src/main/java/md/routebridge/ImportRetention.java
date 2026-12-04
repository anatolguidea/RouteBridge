package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
final class ImportRetention {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ImportRetention.class);
    private static final String ELIGIBLE="""
        tenant_id=? and kind='IMPORT' and state='FAILED' and payload_purged_at is null and payload<>'{}'::jsonb
        and updated_at<=statement_timestamp()-(cast(? as int)*interval '24 hours')
        """;
    private final Db db;

    ImportRetention(Db db) { this.db=db; }

    Map<String,Object> status(UUID tenant,Integer preview) {
        var policy=db.one("""
            select import_retention_days days,import_retention_version version from tenants where id=?
            """,tenant);
        Object days=preview==null?policy.get("days"):preview;
        policy.put("eligible",days==null?0:db.one("select count(*) total from jobs where "+ELIGIBLE,tenant,days).get("total"));
        return policy;
    }

    Map<String,Object> save(Identity.Actor actor,String version,JsonNode body) {
        if (!body.has("days")) throw Problem.bad("INVALID_DAYS");
        Integer days=body.path("days").isNull()?null:(int)Problem.integer(body,"days",7,365);
        return db.locked(actor.tenant(),()->{
            var before=status(actor.tenant(),null);
            Operations.checkVersion(before.get("version"),version);
            if (Objects.equals(days,before.get("days"))) return before;
            db.run("""
                update tenants set import_retention_days=?,import_retention_version=import_retention_version+1 where id=?
                """,days,actor.tenant());
            db.audit(actor.tenant(),actor.user(),"IMPORT_RETENTION_CHANGED",actor.tenant(),bodyObject(before.get("days"),days));
            return status(actor.tenant(),null);
        });
    }

    private JsonNode bodyObject(Object previous,Integer days) {
        var details=db.json.createObjectNode();
        details.set("previous_days",db.tree(previous));
        details.set("days",db.tree(days));
        return details;
    }

    int purge(UUID tenant,UUID actor,String expectedVersion) {
        return db.locked(tenant,()->{
            var policy=db.one("select import_retention_days days,import_retention_version version from tenants where id=?",tenant);
            if (expectedVersion!=null) Operations.checkVersion(policy.get("version"),expectedVersion);
            Object days=policy.get("days");
            if (days==null) {
                if (actor!=null) throw Problem.conflict("IMPORT_RETENTION_DISABLED");
                return 0;
            }
            int updated=db.run("""
                with batch as (select id from jobs where
                """+ELIGIBLE+"""
                order by updated_at,id limit 500 for update skip locked)
                update jobs j set payload='{}',payload_purged_at=clock_timestamp()
                from batch b where j.tenant_id=? and j.id=b.id
                """,tenant,days,tenant);
            if (updated>0) db.audit(tenant,actor,"IMPORT_PAYLOADS_PURGED",tenant,Map.of("jobs",updated,"days",days));
            return updated;
        });
    }

    @Scheduled(cron="${RB_IMPORT_RETENTION_CRON:0 17 * * * *}",zone="UTC")
    void sweep() {
        for (var row:db.rows("select id from tenants where import_retention_days is not null order by id")) {
            UUID tenant=(UUID)row.get("id");
            try { purge(tenant,null,null); }
            catch (RuntimeException error) {
                LOG.warn("Import retention failed tenant={} type={}",tenant,error.getClass().getSimpleName());
            }
        }
    }
}
