package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

@Component
final class Crm {
    private static final Set<String> SYNCABLE=Set.of("CONNECTED","READY","DEGRADED","SYNCING");
    static final class RateLimit extends Problem {
        final int seconds;
        final boolean deferred;
        RateLimit(int seconds,boolean deferred) {
            super(429,"CRM_RATE_LIMITED",Map.of("retry_after",seconds));
            this.seconds=seconds; this.deferred=deferred;
        }
    }

    private final Db db;
    private final Jobs jobs;
    private final Imports imports;
    private final CrmProfile profile;
    private final int pollMinutes;
    Crm(Db db,Jobs jobs,Imports imports,CrmProfile profile,@Value("${routebridge.poll-minutes}") int pollMinutes) {
        this.db=db;this.jobs=jobs;this.imports=imports;this.profile=profile;this.pollMinutes=Math.clamp(pollMinutes,1,1440);
    }

    CrmProfile.Connection load(UUID tenant,UUID id,Integer version) {
        var row=db.one("""
            select c.provider,c.domain,c.credential,m.rules,m.version from connections c left join lateral
                (select rules,version from mapping_versions where tenant_id=c.tenant_id and connection_id=c.id
                   and (cast(? as int) is null or version=?) order by version desc limit 1) m on true
             where c.tenant_id=? and c.id=? and c.status<>'DISABLED' and c.provider in ('BITRIX24','AMOCRM')
            """,version,version,tenant,id);
        return new CrmProfile.Connection(tenant,id,row.get("provider").toString(),row.get("domain").toString(),
            row.get("credential").toString(),db.read(row.get("rules")),(Integer)row.get("version"));
    }

    UUID enqueue(UUID tenant,UUID connection,String key) {
        Jobs.requireKey(key);
        return db.locked(tenant,()->{
            var profile=load(tenant,connection,null);
            if (profile.mappingVersion()==null) throw Problem.bad("CRM_MAPPING_REQUIRED");
            var payload=db.json.createObjectNode().put("connection",connection.toString()).put("version",profile.mappingVersion());
            var replay=db.optional("select id,request_hash from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key=?",
                tenant,connection+":"+key);
            if (replay.isPresent()) return (UUID)replay.get().get("id");
            var existing=activeSync(tenant,connection);
            if (existing.isPresent()) {
                if (db.read(existing.get().get("payload")).path("inbox").asBoolean())
                    db.run("update connections set crm_full_sync_requested=true where tenant_id=? and id=?",tenant,connection);
                return (UUID)existing.get().get("id");
            }
            return jobs.create(tenant,"CRM_SYNC",connection+":"+key,db.hash(payload),payload).id();
        });
    }

    private Optional<Map<String,Object>> activeSync(UUID tenant,UUID connection) {
        return db.optional("""
            select id,payload from jobs where tenant_id=? and kind='CRM_SYNC' and state in ('QUEUED','RUNNING')
              and payload->>'connection'=? order by created_at limit 1
            """,tenant,connection.toString());
    }

    void receiveCallback(String provider,String secret,byte[] body,CrmCallbacks.Signal signal) {
        String secretHash=Db.sha(secret);
        var key=db.one("select tenant_id,id from connections where provider=? and callback_hash=? and status<>'DISABLED'",provider,secretHash);
        UUID tenant=(UUID)key.get("tenant_id"),connection=(UUID)key.get("id");
        db.locked(tenant,()->{
            var current=db.one("""
                select domain,external_account_id,config->>'callback_application_hash' as application_hash from connections
                where tenant_id=? and id=? and provider=? and callback_hash=? and status<>'DISABLED'
                """,tenant,connection,provider,secretHash);
            boolean bitrix="BITRIX24".equals(provider);
            Object account=current.get(bitrix?"domain":"external_account_id");
            if (account==null || !account.toString().equalsIgnoreCase(signal.account())) throw Problem.denied();
            if (bitrix && !matchesApplication(current.get("application_hash"),signal.applicationToken())) throw Problem.denied();
            db.run("""
                insert into inbox(tenant_id,connection_id,dedupe_key,received_at,target_ids)
                values(?,?,?,clock_timestamp(),cast(? as jsonb))
                on conflict (tenant_id,connection_id,dedupe_key) do update set
                  received_at=excluded.received_at,target_ids=excluded.target_ids,processed_at=null
                where inbox.processed_at is not null and inbox.received_at<=excluded.received_at-interval '30 seconds'
                   or inbox.processed_at is null and exists (
                     select 1 from sync_runs r join jobs j on j.tenant_id=r.tenant_id and j.id=r.job_id
                     where r.tenant_id=inbox.tenant_id and r.connection_id=inbox.connection_id and j.state='RUNNING'
                        and inbox.received_at<=r.started_at and r.started_at<excluded.received_at)
                """,tenant,connection,"event:"+Db.sha(body),db.write(signal.ids()));
            scheduleInbox(tenant,connection);
            return null;
        });
    }

    private boolean matchesApplication(Object stored,String supplied) {
        return stored instanceof String hash && supplied!=null && MessageDigest.isEqual(
            hash.getBytes(StandardCharsets.US_ASCII),Db.sha(supplied).getBytes(StandardCharsets.US_ASCII));
    }

    private void scheduleInbox(UUID tenant,UUID connection) {
        var c=db.one("""
            select status,crm_full_sync_requested,
              (select max(version) from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id) version,
              exists(select 1 from inbox i where i.tenant_id=c.tenant_id and i.connection_id=c.id and i.processed_at is null) pending
            from connections c where c.tenant_id=? and c.id=?
            """,tenant,connection);
        boolean full=Boolean.TRUE.equals(c.get("crm_full_sync_requested"));
        if (c.get("version")==null || !SYNCABLE.contains(c.get("status")) || !full && !Boolean.TRUE.equals(c.get("pending"))
            || activeSync(tenant,connection).isPresent()) return;
        var payload=db.json.createObjectNode().put("connection",connection.toString())
            .put("version",((Number)c.get("version")).intValue()).put("inbox",!full);
        jobs.create(tenant,"CRM_SYNC",connection+":inbox:"+UUID.randomUUID(),db.hash(payload),payload);
        if (full) db.run("update connections set crm_full_sync_requested=false where tenant_id=? and id=?",tenant,connection);
    }

    @Scheduled(cron="0 17 3 * * *",zone="UTC")
    void expireInbox() {
        db.run("delete from inbox where processed_at<now()-interval '7 days'");
    }

    @Scheduled(initialDelay=15000,fixedDelay=30000)
    void poll() {
        long bucket=System.currentTimeMillis()/60_000/pollMinutes;
        for (var row:db.rows("""
             select c.tenant_id,c.id from connections c
             where c.provider in ('BITRIX24','AMOCRM') and c.status in ('CONNECTED','READY','DEGRADED','SYNCING')
               and (c.last_attempt_at is null or c.last_attempt_at<now()-cast(? as int)*interval '1 minute')
               and exists(select 1 from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id)
             order by c.last_attempt_at nulls first limit 50
            """,pollMinutes)) {
            enqueue((UUID)row.get("tenant_id"),(UUID)row.get("id"),"poll:"+bucket);
        }
    }

    void process(Jobs.Work work) {
        UUID connection=Problem.id(work.payload(),"connection");
        var c=load(work.tenant(),connection,work.payload().path("version").asInt());
        if (c.mappingVersion()==null) throw Problem.bad("CRM_MAPPING_REQUIRED");
        try {
            var start=db.locked(work.tenant(),()->{
                if (!jobs.lockClaim(work)) return null;
                db.run("""
                    insert into sync_runs(tenant_id,job_id,connection_id,mapping_version,started_at) values(?,?,?,?,clock_timestamp())
                    on conflict (tenant_id,job_id) do update set state='RUNNING'
                    """,work.tenant(),work.id(),connection,c.mappingVersion());
                return db.read(db.one("select checkpoint from sync_runs where tenant_id=? and job_id=?",work.tenant(),work.id()).get("checkpoint"));
            });
            if (start==null) return;
            var batch=inboxBatch(work,connection);
            var targets=new LinkedHashSet<String>();
            batch.forEach(signal->targets.addAll(signal.ids()));
            boolean full=!work.payload().path("inbox").asBoolean() || targets.size()>50 || batch.stream().anyMatch(signal->signal.ids().isEmpty());
            db.locked(work.tenant(),()->{
                if (!jobs.lockClaim(work)) return null;
                if (full && work.payload().path("inbox").asBoolean()) db.run("""
                    update jobs set payload=jsonb_set(payload,'{inbox}','false') where tenant_id=? and id=?
                    """,work.tenant(),work.id());
                db.run("""
                    update connections set status='SYNCING',last_attempt_at=case when ? then now() else last_attempt_at end,
                      crm_full_sync_requested=not ? and crm_full_sync_requested where tenant_id=? and id=?
                    """,full,full,work.tenant(),connection);
                return null;
            });
            if (!jobs.heartbeat(work)) return;
            profile.validateSchema(c,profile.schema(c));
            var zone=ZoneId.of(db.one("select timezone from tenants where id=?",work.tenant()).get("timezone").toString());
            int pass=start.path("pass").asInt(0),cursor=start.path("cursor").asInt(0),pageCount=start.path("pages").asInt(0);
            while (full && pass<2) {
                int scanPass=pass+1;
                if (!jobs.heartbeat(work)) return;
                if (pageCount>=400) throw Problem.bad("CRM_SCAN_PAGE_LIMIT");
                var page=profile.page(c,cursor);
                var rows=new ArrayList<JsonNode>();
                for (JsonNode item:page.items()) {
                    if (!jobs.heartbeat(work)) return;
                    rows.add(profile.sample(c,item,true,zone));
                }
                if (page.next()!=null && page.next()<=Math.max(cursor,CrmProfile.bitrix(c)?-1:0))
                    throw Problem.bad("CRM_PAGINATION_LOOP");
                if (page.next()==null) { pass++;cursor=0; } else cursor=page.next();
                JsonNode checkpoint=db.tree(Map.of("pass",pass,"cursor",cursor,"pages",++pageCount));
                boolean saved=db.locked(work.tenant(),()->{
                    if (!jobs.lockClaim(work)) return false;
                    int i=0;
                    for (var item:rows) saveItem(work,c,zone,item,checkpoint.path("pages").asInt()+"-"+(++i),scanPass);
                    db.run("update sync_runs set checkpoint=cast(? as jsonb) where tenant_id=? and job_id=?",
                        db.write(checkpoint),work.tenant(),work.id());
                    return true;
                });
                if (!saved) return;
            }
            if (full) reconcile(work,c,zone);
            for (String id:targets) {
                if (!jobs.heartbeat(work)) return;
                if (db.optional("select 1 from sync_items where tenant_id=? and job_id=? and external_id=? and scan_pass>=2",
                    work.tenant(),work.id(),id).isEmpty()) readObject(work,c,zone,id);
            }
            db.locked(work.tenant(),()->{
                if (!jobs.lockClaim(work)) return null;
                ArrayNode rows=db.json.createArrayNode();
                db.rows("select result from sync_items where tenant_id=? and job_id=? order by external_id",work.tenant(),work.id())
                    .forEach(row->rows.add(db.read(row.get("result"))));
                jobs.complete(work,imports.summary(rows,full?"ACCESSIBLE_RECORDS":"SIGNALLED_RECORDS"));
                db.run("update sync_runs set state='DONE',completed_at=now() where tenant_id=? and job_id=?",work.tenant(),work.id());
                for (var signal:batch) db.run("""
                    update inbox i set processed_at=clock_timestamp() from sync_runs r
                    where r.tenant_id=i.tenant_id and r.connection_id=i.connection_id and r.job_id=?
                      and i.tenant_id=? and i.connection_id=? and i.dedupe_key=? and i.processed_at is null
                      and i.received_at<=r.started_at
                    """,work.id(),work.tenant(),connection,signal.key());
                db.run("""
                    update connections set status='READY',last_success_at=case when ? then now() else last_success_at end
                    where tenant_id=? and id=?
                    """,full,work.tenant(),connection);
                scheduleInbox(work.tenant(),connection);
                return null;
            });
        } catch (Problem error) {
            db.locked(work.tenant(),()->{
                if (!jobs.lockClaim(work)) return null;
                String state=switch (error.getMessage()) {
                    case "CRM_REAUTH_REQUIRED" -> "REAUTH_REQUIRED";
                    case "CRM_PERMISSION_LOST" -> "PERMISSION_LOST";
                    case "CRM_SUBSCRIPTION_EXPIRED" -> "SUBSCRIPTION_EXPIRED";
                    default -> error instanceof RateLimit limit && limit.deferred?"SYNCING":"DEGRADED";
                };
                db.run("update connections set status=? where tenant_id=? and id=?",state,work.tenant(),connection);
                db.run("update sync_runs set state=? where tenant_id=? and job_id=?",state,work.tenant(),work.id());
                return null;
            });
            throw error;
        }
    }

    private record InboxSignal(String key,List<String> ids) {}

    private List<InboxSignal> inboxBatch(Jobs.Work work,UUID connection) {
        return db.rows("""
            select i.dedupe_key,i.target_ids from inbox i join sync_runs r
              on r.tenant_id=i.tenant_id and r.connection_id=i.connection_id
            where i.tenant_id=? and i.connection_id=? and r.job_id=? and i.processed_at is null
              and i.received_at<=r.started_at order by i.received_at,i.dedupe_key limit 25
            """,work.tenant(),connection,work.id()).stream().map(row->{
                var ids=new ArrayList<String>();
                db.read(row.get("target_ids")).forEach(value->ids.add(value.asText()));
                return new InboxSignal(row.get("dedupe_key").toString(),ids);
            }).toList();
    }

    private void reconcile(Jobs.Work work,CrmProfile.Connection c,ZoneId zone) {
        var missing=db.rows("""
            select s.external_id from source_records s where s.tenant_id=? and s.connection_id=? and
              s.classification in ('ready','blocked') and not exists(select 1 from sync_items i
                where i.tenant_id=s.tenant_id and i.job_id=? and i.external_id=s.external_id and i.scan_pass>=2)
            order by s.external_id limit 2001
            """,work.tenant(),c.id(),work.id());
        if (missing.size()>2000) throw Problem.bad("CRM_RECONCILIATION_LIMIT");
        for (var row:missing) {
            if (!jobs.heartbeat(work)) return;
            readObject(work,c,zone,row.get("external_id").toString());
        }
    }

    private void readObject(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,String id) {
        JsonNode item;
        try {
            item=profile.sample(c,profile.get(c,id),true,zone);
        } catch (Problem error) {
            if (error.status!=404) throw error;
            item=db.json.createObjectNode().put("source_record_id",id).put("_error","CRM_OBJECT_NOT_VISIBLE");
        }
        var snapshot=item;
        db.locked(work.tenant(),()->{
            if (jobs.lockClaim(work)) saveItem(work,c,zone,snapshot,id,2);
            return null;
        });
    }

    private void saveItem(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,JsonNode item,String fallback,int scanPass) {
        String type=CrmProfile.bitrix(c)?"deal":"lead";
        var result=imports.apply(work.tenant(),c.id(),type,item,true,c.mappingVersion(),zone);
        String id=item.path("source_record_id").asText("");
        if (id.isBlank()) id="invalid:"+fallback;
        if ("rejected".equals(result.get("result"))) {
            var affected=db.rows("""
                update deliveries d set eligibility_state='blocked',issues=cast(? as jsonb),version=version+1,updated_at=now()
                from source_records s where (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
                 and s.tenant_id=? and s.connection_id=? and s.external_id=? and d.eligibility_state='ready'
                returning d.id
                """,db.write(List.of(result.get("code"))),work.tenant(),c.id(),id);
            if (!affected.isEmpty()) db.run("""
                update source_records set payload_hash='invalid:'||payload_hash,classification='blocked'
                where tenant_id=? and connection_id=? and external_id=? and classification='ready'
                """,work.tenant(),c.id(),id);
            for (var row:affected) imports.exception(work.tenant(),(UUID)row.get("id"),"SOURCE_NEEDS_REVIEW");
        }
        db.run("""
            insert into sync_items(tenant_id,job_id,external_id,result,scan_pass) values(?,?,?,cast(? as jsonb),?)
            on conflict(tenant_id,job_id,external_id) do update set scan_pass=excluded.scan_pass,result=case
              when excluded.result->>'result'='unchanged' and sync_items.result->>'result' in ('created','updated')
              then jsonb_set(excluded.result,'{result}',sync_items.result->'result') else excluded.result end
            """,work.tenant(),work.id(),id,db.write(result),scanPass);
    }

    void enqueueProjection(UUID tenant,UUID delivery,String outcome) {
        var row=db.one("""
            select d.version,s.external_id,s.connection_id,c.provider,c.status from deliveries d
            join source_records s on (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
            join connections c on (c.tenant_id,c.id)=(s.tenant_id,s.connection_id)
            where d.tenant_id=? and d.id=?
            """,tenant,delivery);
        if (!Set.of("BITRIX24","AMOCRM").contains(row.get("provider")) || "DISABLED".equals(row.get("status"))) return;
        UUID connection=(UUID)row.get("connection_id");
        db.run("""
            update outbox set state='SUPERSEDED' where tenant_id=? and connection_id=? and delivery_id=?
              and desired_version<? and state='PENDING'
            """,tenant,connection,delivery,row.get("version"));
        var c=load(tenant,connection,null);
        String field=c.mapping().path("result_field").asText("");
        if (field.isBlank()) return;
        UUID out=UUID.randomUUID();
        var payload=db.json.createObjectNode().put("connection",connection.toString())
            .put("external_id",row.get("external_id").toString()).put("delivery_id",delivery.toString()).put("value",outcome);
        db.run("""
            insert into outbox(tenant_id,id,connection_id,delivery_id,desired_version,payload,projection_field)
            values(?,?,?,?,?,cast(? as jsonb),?)
            """,tenant,out,connection,delivery,row.get("version"),db.write(payload),field);
        payload.put("outbox_id",out.toString());
        jobs.create(tenant,"CRM_WRITE",out.toString(),db.hash(payload),payload);
    }

    <T> T changeConnection(UUID tenant,UUID connection,Supplier<T> change) {
        return db.tx(()->{
            db.rows("select pg_advisory_xact_lock(hashtextextended(?,1))",tenant+":"+connection);
            return db.locked(tenant,change);
        });
    }

    void write(Jobs.Work work) {
        UUID tenant=work.tenant(),connection=Problem.id(work.payload(),"connection"),out=Problem.id(work.payload(),"outbox_id");
        db.tx(()->{
            db.rows("select pg_advisory_xact_lock_shared(hashtextextended(?,1))",tenant+":"+connection);
            var stored=db.one("select payload from outbox where tenant_id=? and connection_id=? and id=?",tenant,connection,out);
            var payload=db.read(stored.get("payload"));
            String object=Problem.text(payload,"external_id",18);
            db.rows("select pg_advisory_xact_lock(hashtextextended(?,2))",tenant+":"+connection+":"+object);
            if (!jobs.lockClaim(work)) return null;
            var current=db.one("select state,projection_field from outbox where tenant_id=? and id=?",tenant,out);
            if ("PENDING".equals(current.get("state"))) {
                var active=load(tenant,connection,null);
                var field=(String)current.get("projection_field");
                if (field==null || !field.equals(active.mapping().path("result_field").asText()))
                    throw Problem.conflict("CRM_PROJECTION_FIELD_CHANGED");
                boolean applied=profile.project(active,field,object,Problem.text(payload,"value",30),()->projectionPending(tenant,out));
                db.run("update outbox set state=? where tenant_id=? and id=? and state='PENDING'",
                    applied?"SENT":"SUPERSEDED",tenant,out);
            }
            var state=db.one("select state from outbox where tenant_id=? and id=?",tenant,out).get("state");
            jobs.complete(work,Map.of("applied","SENT".equals(state)));
            return null;
        });
    }

    private boolean projectionPending(UUID tenant,UUID out) {
        return db.optional("select id from outbox where tenant_id=? and id=? and state='PENDING'",tenant,out).isPresent();
    }
}
