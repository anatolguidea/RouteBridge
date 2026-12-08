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
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@Component
final class Crm {
    private static final Set<String> SYNCABLE=Set.of("CONNECTED","READY","DEGRADED","SYNCING");
    private static final int PAGES_PER_CLAIM=24;
    private static final int RECONCILIATIONS_PER_CLAIM=24;
    private static final long SCAN_BUDGET_NANOS=Duration.ofSeconds(12).toNanos();
    static final int PROJECTION_MAX_LENGTH=8192;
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
    private final int scanPageLimit;
    Crm(Db db,Jobs jobs,Imports imports,CrmProfile profile,@Value("${routebridge.poll-minutes}") int pollMinutes,
        @Value("${routebridge.crm-scan-page-limit}") int scanPageLimit) {
        this.db=db;this.jobs=jobs;this.imports=imports;this.profile=profile;this.pollMinutes=Math.clamp(pollMinutes,1,1440);
        this.scanPageLimit=Math.clamp(scanPageLimit,2,2400);
    }

    CrmProfile.Connection load(UUID tenant,UUID id,Integer version) {
        var row=db.one("""
            select c.provider,c.domain,c.credential,c.adapter_profile,c.crm_entity_type_id,m.rules,m.version from connections c left join lateral
                (select rules,version from mapping_versions where tenant_id=c.tenant_id and connection_id=c.id
                   and (cast(? as int) is null or version=?) order by version desc limit 1) m on true
             where c.tenant_id=? and c.id=? and c.status<>'DISABLED' and c.provider in ('BITRIX24','AMOCRM','KOMMO')
            """,version,version,tenant,id);
        String provider=row.get("provider").toString();
        var bitrix="BITRIX24".equals(provider)?new BitrixSource(Objects.toString(row.get("adapter_profile"),BitrixSource.CLASSIC),
            row.get("crm_entity_type_id") instanceof Number idType?idType.intValue():2):null;
        return new CrmProfile.Connection(tenant,id,provider,row.get("domain").toString(),
            row.get("credential").toString(),db.read(row.get("rules")),(Integer)row.get("version"),bitrix);
    }

    UUID enqueue(UUID tenant,UUID connection,String key) {
        return enqueue(tenant,connection,key,false);
    }

    UUID enqueuePoll(UUID tenant,UUID connection,String key) {
        return enqueue(tenant,connection,key,true);
    }

    private UUID enqueue(UUID tenant,UUID connection,String key,boolean scheduled) {
        Jobs.requireKey(key);
        return db.locked(tenant,()->{
            var profile=load(tenant,connection,null);
            if (profile.mappingVersion()==null) throw Problem.bad("CRM_MAPPING_REQUIRED");
            var payload=db.json.createObjectNode().put("connection",connection.toString()).put("version",profile.mappingVersion());
            String dedupeKey=(scheduled?"poll:":"manual:")+connection+":"+key;
            var replay=scheduled?db.optional("select id from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key=?",
                tenant,dedupeKey):manualReplay(tenant,connection,key,dedupeKey);
            if (replay.isPresent()) return (UUID)replay.get().get("id");
            var existing=activeSync(tenant,connection);
            if (existing.isPresent()) {
                var current=existing.get();
                var input=db.read(current.get("payload"));
                boolean inbox=input.path("inbox").asBoolean();
                if (scheduled || (!inbox && !input.hasNonNull("delta_since"))) {
                    if (inbox)
                        db.run("update connections set crm_full_sync_requested=true where tenant_id=? and id=?",tenant,connection);
                    UUID id=(UUID)current.get("id");
                    return scheduled?id:rememberRequest(tenant,connection,key,id);
                }
                var full=activeSync(tenant,connection,true);
                if (full.isPresent()) return rememberRequest(tenant,connection,key,(UUID)full.get().get("id"));
                payload.put("after_sync",current.get("id").toString());
            }
            if (scheduled && CrmProfile.supportsDelta(profile.provider()) && profile.mapping().path("use_delta").asBoolean()) {
                var recent=db.one("""
                    select crm_delta_through,clock_timestamp() until,crm_reconciled_at>now()-interval '24 hours' recent
                    from connections where tenant_id=? and id=?
                    """,tenant,connection);
                if (Boolean.TRUE.equals(recent.get("recent")) && recent.get("crm_delta_through")!=null) {
                    payload.put("delta_since",Db.instant(recent.get("crm_delta_through")).minusSeconds(120).toString());
                    payload.put("delta_through",Db.instant(recent.get("until")).toString());
                }
            }
            return jobs.create(tenant,"CRM_SYNC",dedupeKey,db.hash(payload),payload).id();
        });
    }

    private Optional<Map<String,Object>> manualReplay(UUID tenant,UUID connection,String key,String dedupeKey) {
        String previousKey=key.startsWith("poll:") || key.startsWith("inbox:")?dedupeKey:connection+":"+key;
        return db.optional("""
            select id from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key in (?,?)
            union all select job_id from crm_sync_request_keys where tenant_id=? and connection_id=? and request_key=?
            limit 1
            """,tenant,dedupeKey,previousKey,tenant,connection,key);
    }

    private UUID rememberRequest(UUID tenant,UUID connection,String key,UUID job) {
        db.run("""
            insert into crm_sync_request_keys(tenant_id,connection_id,request_key,job_id) values(?,?,?,?)
            """,tenant,connection,key,job);
        return job;
    }

    private Optional<Map<String,Object>> activeSync(UUID tenant,UUID connection) {
        return activeSync(tenant,connection,false);
    }

    private Optional<Map<String,Object>> activeSync(UUID tenant,UUID connection,boolean fullOnly) {
        return db.optional("""
            select id,payload from jobs where tenant_id=? and kind='CRM_SYNC' and state in ('QUEUED','RUNNING')
              and payload->>'connection'=? and (not ? or
                (coalesce(payload->>'inbox','false')='false' and payload->>'delta_since' is null))
            order by created_at limit 1
            """,tenant,connection.toString(),fullOnly);
    }

    void receiveCallback(String provider,String secret,byte[] body,CrmCallbacks.Signal signal) {
        String secretHash=Db.sha(secret);
        db.tx(()->{
            var current=db.one("""
                select tenant_id,id,domain,external_account_id,coalesce(crm_entity_type_id,2) entity_type_id,
                    config->>'callback_application_hash' as application_hash from connections
                where provider=? and callback_hash=? and status<>'DISABLED' for no key update
                """,provider,secretHash);
            UUID tenant=(UUID)current.get("tenant_id"),connection=(UUID)current.get("id");
            boolean bitrix="BITRIX24".equals(provider);
            boolean kommo="KOMMO".equals(provider);
            Object account=current.get(bitrix?"domain":"external_account_id");
            if (account==null || (!kommo || signal.account()!=null) && !account.toString().equalsIgnoreCase(signal.account()))
                throw Problem.denied();
            if (kommo && signal.subdomain()!=null && !(signal.subdomain()+".kommo.com").equalsIgnoreCase((String)current.get("domain")))
                throw Problem.denied();
            if (bitrix && !matchesApplication(current.get("application_hash"),signal.applicationToken())) throw Problem.denied();
            if (bitrix && signal.bitrixEntityType()!=null && !signal.bitrixEntityType().equals(current.get("entity_type_id")))
                throw Problem.denied();
            db.run("""
                insert into inbox(tenant_id,connection_id,dedupe_key,received_at,target_ids)
                values(?,?,?,clock_timestamp(),cast(? as jsonb))
                on conflict (tenant_id,connection_id,dedupe_key) do update set
                  received_at=excluded.received_at,target_ids=excluded.target_ids,processed_at=null
                where inbox.processed_at is not null and inbox.received_at<=excluded.received_at-interval '30 seconds'
                   or inbox.processed_at is null and exists (
                     select 1 from sync_runs r join jobs j on j.tenant_id=r.tenant_id and j.id=r.job_id
                     where r.tenant_id=inbox.tenant_id and r.connection_id=inbox.connection_id and j.state in ('RUNNING','QUEUED')
                        and inbox.received_at<=r.started_at and r.started_at<excluded.received_at)
                """,tenant,connection,"event:"+Db.sha(body),db.write(profile.parseVerifiedCallback(signal).ids()));
            db.run("""
                update connections set crm_inbox_requested=true
                where tenant_id=? and id=? and not crm_inbox_requested
                """,tenant,connection);
            return null;
        });
    }

    private boolean matchesApplication(Object stored,String supplied) {
        return stored instanceof String hash && supplied!=null && MessageDigest.isEqual(
            hash.getBytes(StandardCharsets.US_ASCII),Db.sha(supplied).getBytes(StandardCharsets.US_ASCII));
    }

    private void scheduleInbox(UUID tenant,UUID connection,boolean requireRequest) {
        db.one("select id from connections where tenant_id=? and id=? for no key update",tenant,connection);
        var c=db.one("""
            select status,crm_inbox_requested,crm_full_sync_requested,
              (select max(version) from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id) version,
              exists(select 1 from inbox i where i.tenant_id=c.tenant_id and i.connection_id=c.id and i.processed_at is null) pending
            from connections c where c.tenant_id=? and c.id=?
            """,tenant,connection);
        if (requireRequest && !Boolean.TRUE.equals(c.get("crm_inbox_requested"))) return;
        boolean full=Boolean.TRUE.equals(c.get("crm_full_sync_requested"));
        if (c.get("version")==null || !SYNCABLE.contains(c.get("status")) || activeSync(tenant,connection).isPresent()) return;
        if (full || Boolean.TRUE.equals(c.get("pending"))) {
            var payload=db.json.createObjectNode().put("connection",connection.toString())
                .put("version",((Number)c.get("version")).intValue()).put("inbox",!full);
            jobs.create(tenant,"CRM_SYNC",connection+":inbox:"+UUID.randomUUID(),db.hash(payload),payload);
        }
        db.run("""
            update connections set crm_inbox_requested=false,crm_full_sync_requested=false
            where tenant_id=? and id=? and (crm_inbox_requested or crm_full_sync_requested)
            """,tenant,connection);
    }

    @Scheduled(fixedDelay=1000)
    void dispatchInbox() {
        for (var row:db.rows("""
            select c.tenant_id,c.id from connections c
            where c.crm_inbox_requested and c.status in ('CONNECTED','READY','DEGRADED','SYNCING')
              and exists(select 1 from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id)
              and not exists(select 1 from jobs j where j.tenant_id=c.tenant_id and j.kind='CRM_SYNC'
                  and j.state in ('QUEUED','RUNNING') and j.payload->>'connection'=c.id::text)
            order by c.last_attempt_at nulls first,c.id limit 50
            """)) {
            UUID tenant=(UUID)row.get("tenant_id"),connection=(UUID)row.get("id");
            db.tryLocked(tenant,()->scheduleInbox(tenant,connection,true));
        }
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
             where c.provider in ('BITRIX24','AMOCRM','KOMMO') and c.status in ('CONNECTED','READY','DEGRADED','SYNCING')
               and (c.last_attempt_at is null or c.last_attempt_at<now()-cast(? as int)*interval '1 minute')
               and exists(select 1 from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id)
             order by c.last_attempt_at nulls first limit 50
            """,pollMinutes)) {
            UUID tenant=(UUID)row.get("tenant_id"),connection=(UUID)row.get("id");
            db.tryLocked(tenant,()->enqueuePoll(tenant,connection,Long.toString(bucket)));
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
            profile.validateSchema(c,profile.discoverSchema(c));
            var zone=ZoneId.of(db.one("select timezone from tenants where id=?",work.tenant()).get("timezone").toString());
            int pass=start.path("pass").asInt(0),cursor=start.path("cursor").asInt(0),pageCount=start.path("pages").asInt(0);
            int claimedPages=0;
            long deadline=System.nanoTime()+SCAN_BUDGET_NANOS;
            Instant since=full && work.payload().hasNonNull("delta_since")?Instant.parse(work.payload().path("delta_since").asText()):null;
            Instant upper=since!=null?Instant.parse(work.payload().path("delta_through").asText()):null;
            while (full && pass<(upper==null?2:1)) {
                int scanPass=pass+1;
                if (!jobs.heartbeat(work)) return;
                if (pageCount>=scanPageLimit) throw Problem.bad("CRM_SCAN_PAGE_LIMIT");
                CrmProfile.Page page;
                try {
                    page=upper==null?profile.readSnapshot(c,cursor):profile.readChanges(c,since,upper,cursor);
                } catch (Problem error) {
                    if (upper==null || !"CRM_DELTA_FILTER_REJECTED".equals(error.getMessage())) throw error;
                    if (!restartAsSnapshot(work)) return;
                    upper=null;
                    pass=0;
                    cursor=0;
                    pageCount=0;
                    continue;
                }
                var rows=new ArrayList<List<JsonNode>>();
                for (JsonNode item:page.items()) {
                    if (!jobs.heartbeat(work)) return;
                    rows.add(normalized(c,item,zone));
                }
                if (page.next()!=null && page.next()<=Math.max(cursor,CrmProfile.bitrix(c)?-1:0))
                    throw Problem.bad("CRM_PAGINATION_LOOP");
                if (page.next()==null) { pass++;cursor=0; } else cursor=page.next();
                JsonNode checkpoint=db.tree(Map.of("pass",pass,"cursor",cursor,"pages",++pageCount));
                boolean saved=db.locked(work.tenant(),()->{
                    if (!jobs.lockClaim(work)) return false;
                    int i=0;
                    for (var items:rows) saveSnapshot(work,c,zone,items,checkpoint.path("pages").asInt()+"-"+(++i),scanPass);
                    db.run("update sync_runs set checkpoint=cast(? as jsonb) where tenant_id=? and job_id=?",
                        db.write(checkpoint),work.tenant(),work.id());
                    return true;
                });
                if (!saved) return;
                if (++claimedPages>=PAGES_PER_CLAIM || System.nanoTime()-deadline>=0) {
                    jobs.continueCrmScan(work);
                    return;
                }
            }
            Instant completedThrough=upper;
            boolean delta=completedThrough!=null;
            int passes=delta?1:2;
            int scannedPages=pageCount;
            if (full && !delta && !reconcile(work,c,zone,start.path("reconcile_after").asText(""),deadline)) return;
            for (String id:targets) {
                if (!jobs.heartbeat(work)) return;
                if (db.optional("select 1 from sync_items where tenant_id=? and job_id=? and external_id=? and scan_pass>=?",
                    work.tenant(),work.id(),id,passes).isEmpty() && !readObject(work,c,zone,id,false)) return;
            }
            db.locked(work.tenant(),()->{
                if (!jobs.lockClaim(work)) return null;
                ArrayNode rows=db.json.createArrayNode();
                db.rows("select result from sync_items where tenant_id=? and job_id=? order by external_id,delivery_key",work.tenant(),work.id())
                    .forEach(row->rows.add(db.read(row.get("result"))));
                var summary=new LinkedHashMap<>(imports.summary(rows,delta?"CHANGED_RECORDS":full?"ACCESSIBLE_RECORDS":"SIGNALLED_RECORDS"));
                summary.put("pages_scanned",scannedPages);
                if (full && !delta) summary.put("objects_reconciled",db.one("""
                    select coalesce((checkpoint->>'objects_reconciled')::int,0) as objects from sync_runs where tenant_id=? and job_id=?
                    """,work.tenant(),work.id()).get("objects"));
                jobs.complete(work,summary);
                db.run("update sync_runs set state='DONE',completed_at=now() where tenant_id=? and job_id=?",work.tenant(),work.id());
                db.run("""
                    update connections set status='READY',last_success_at=case when ? then now() else last_success_at end
                    where tenant_id=? and id=?
                    """,full,work.tenant(),connection);
                for (var signal:batch) db.run("""
                    update inbox i set processed_at=clock_timestamp() from sync_runs r
                    where r.tenant_id=i.tenant_id and r.connection_id=i.connection_id and r.job_id=?
                      and i.tenant_id=? and i.connection_id=? and i.dedupe_key=? and i.processed_at is null
                      and i.received_at<=r.started_at
                    """,work.id(),work.tenant(),connection,signal.key());
                if (full) db.run("""
                    update connections set crm_delta_through=coalesce(cast(? as timestamptz),
                      (select started_at from sync_runs where tenant_id=? and job_id=?)),
                      crm_reconciled_at=case when ? then crm_reconciled_at else now() end
                    where tenant_id=? and id=?
                    """,delta?java.sql.Timestamp.from(completedThrough):null,work.tenant(),work.id(),delta,work.tenant(),connection);
                scheduleInbox(work.tenant(),connection,false);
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

    private boolean restartAsSnapshot(Jobs.Work work) {
        return db.locked(work.tenant(),()->{
            if (!jobs.lockClaim(work)) return false;
            db.run("""
                update jobs set payload=payload-'delta_since'-'delta_through' where tenant_id=? and id=?
                """,work.tenant(),work.id());
            db.run("update sync_runs set checkpoint='{}'::jsonb where tenant_id=? and job_id=?",work.tenant(),work.id());
            db.run("delete from sync_items where tenant_id=? and job_id=?",work.tenant(),work.id());
            return true;
        });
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

    private boolean reconcile(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,String after,long deadline) {
        var missing=db.rows("""
            select distinct s.external_id from source_records s where s.tenant_id=? and s.connection_id=? and
              s.entity_type=? and s.external_id>? and
              s.classification in ('ready','blocked') and not exists(select 1 from sync_items i
                where i.tenant_id=s.tenant_id and i.job_id=? and i.external_id=s.external_id and i.scan_pass>=2)
            order by s.external_id limit ?
            """,work.tenant(),c.id(),entityType(c),after,work.id(),RECONCILIATIONS_PER_CLAIM+1);
        for (int index=0;index<missing.size();index++) {
            if (index>=RECONCILIATIONS_PER_CLAIM || (index>0 && System.nanoTime()-deadline>=0)) {
                jobs.continueCrmScan(work);
                return false;
            }
            String id=missing.get(index).get("external_id").toString();
            if (!jobs.heartbeat(work) || !readObject(work,c,zone,id,true)) return false;
        }
        return true;
    }

    private boolean readObject(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,String id,boolean reconciling) {
        List<JsonNode> items;
        try {
            items=normalized(c,profile.fetchByIds(c,id),zone);
        } catch (Problem error) {
            if (error.status!=404) throw error;
            items=List.of(db.json.createObjectNode().put("source_record_id",id).put("_error","CRM_OBJECT_NOT_VISIBLE"));
        }
        var snapshot=items;
        return db.locked(work.tenant(),()->{
            if (!jobs.lockClaim(work)) return false;
            saveSnapshot(work,c,zone,snapshot,id,2);
            if (reconciling) db.run("""
                update sync_runs set checkpoint=checkpoint || jsonb_build_object('reconcile_after',cast(? as text),
                  'objects_reconciled',coalesce((checkpoint->>'objects_reconciled')::int,0)+1) where tenant_id=? and job_id=?
                """,id,work.tenant(),work.id());
            return true;
        });
    }

    private List<JsonNode> normalized(CrmProfile.Connection source,JsonNode order,ZoneId zone) {
        return profile.prepareSamples(source,order).stream().map(row->profile.sample(source,row,true,zone)).toList();
    }

    boolean hasDelivery(UUID tenant,UUID connection) {
        return db.optional("""
            select 1 from source_records s join deliveries d on (d.tenant_id,d.source_record_id)=(s.tenant_id,s.id)
            where s.tenant_id=? and s.connection_id=? limit 1
            """,tenant,connection).isPresent();
    }

    private void saveSnapshot(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,List<JsonNode> items,String fallback,int scanPass) {
        var first=items.getFirst();
        if (!CrmProfile.saleShipments(c)) {
            saveItem(work,c,zone,first,fallback,scanPass);
            return;
        }
        String external=first.path("source_record_id").asText();
        var known=db.rows("""
            select s.delivery_key,s.classification from source_records s join deliveries d
                on (d.tenant_id,d.source_record_id)=(s.tenant_id,s.id)
            where s.tenant_id=? and s.connection_id=? and s.entity_type='sale-order' and s.external_id=?
            order by s.delivery_key
            """,work.tenant(),c.id(),external);
        if (first.path("delivery_key").asText("main").equals("main") && !known.isEmpty()) {
            boolean applied=false;
            for (var previous:known) {
                if ("cancelled".equals(previous.get("classification")) && !"cancel".equals(first.path("operation").asText()))
                    continue;
                var state=((ObjectNode)first.deepCopy()).put("delivery_key",previous.get("delivery_key").toString());
                saveItem(work,c,zone,state,fallback,scanPass);
                applied=true;
            }
            if (!applied) saveItem(work,c,zone,first,fallback,scanPass);
        } else {
            var seen=new HashSet<String>();
            for (var scoped:items) {
                seen.add(scoped.path("delivery_key").asText());
                saveItem(work,c,zone,scoped,fallback,scanPass);
            }
            for (var previous:known) {
                String key=previous.get("delivery_key").toString();
                if (!seen.contains(key) && Set.of("ready","blocked").contains(previous.get("classification"))) {
                    var missing=db.json.createObjectNode().put("source_record_id",external).put("delivery_key",key)
                        .put("source_updated_at",first.path("source_updated_at").asText()).put("_error","BITRIX_SALE_SHIPMENT_NOT_VISIBLE");
                    saveItem(work,c,zone,missing,fallback,scanPass);
                }
            }
        }
        db.run("delete from sync_items where tenant_id=? and job_id=? and external_id=? and scan_pass<?",
            work.tenant(),work.id(),external,scanPass);
    }

    private static String entityType(CrmProfile.Connection c) {
        return CrmProfile.bitrix(c)?c.bitrixSource().entity():"lead";
    }

    private void saveItem(Jobs.Work work,CrmProfile.Connection c,ZoneId zone,JsonNode item,String fallback,int scanPass) {
        String type=entityType(c);
        var result=imports.apply(work.tenant(),c.id(),type,item,true,c.mappingVersion(),zone);
        boolean shipments=CrmProfile.saleShipments(c);
        String key=shipments?item.path("delivery_key").asText("main"):"main";
        if (shipments) result.put("delivery_key",key);
        String id=item.path("source_record_id").asText("");
        if (id.isBlank()) id="invalid:"+fallback;
        if ("rejected".equals(result.get("result"))) {
            String issues=db.write(List.of(result.get("code")));
            String timestamp=shipments?item.path("source_updated_at").asText(""):"";
            var affected=db.rows("""
                update deliveries d set eligibility_state='blocked',issues=cast(? as jsonb),version=version+1,updated_at=now()
                from source_records s where (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
                 and s.tenant_id=? and s.connection_id=? and s.external_id=?
                 and (d.eligibility_state='ready' or (? and d.eligibility_state='blocked' and d.issues<>cast(? as jsonb)))
                 and (not ? or (s.delivery_key=? and (nullif(?,'') is null or s.source_updated_at<=cast(nullif(?,'') as timestamptz))))
                returning d.id
                """,issues,work.tenant(),c.id(),id,shipments,issues,shipments,key,timestamp,timestamp);
            for (var row:affected) {
                UUID delivery=(UUID)row.get("id");
                db.run("""
                    update source_records s set payload_hash=case when s.payload_hash like 'invalid:%' then s.payload_hash else 'invalid:'||s.payload_hash end,
                      classification='blocked' from deliveries d where (d.tenant_id,d.source_record_id)=(s.tenant_id,s.id)
                      and d.tenant_id=? and d.id=?
                    """,work.tenant(),delivery);
                imports.exception(work.tenant(),delivery,"SOURCE_NEEDS_REVIEW");
            }
            if (!timestamp.isBlank()) db.run("""
                update source_records set source_updated_at=greatest(source_updated_at,cast(? as timestamptz))
                where tenant_id=? and connection_id=? and entity_type=? and external_id=? and delivery_key=?
                  and classification='blocked' and payload_hash like 'invalid:%'
                """,timestamp,work.tenant(),c.id(),type,id,key);
        }
        db.run("""
            insert into sync_items(tenant_id,job_id,external_id,delivery_key,result,scan_pass) values(?,?,?,?,cast(? as jsonb),?)
            on conflict(tenant_id,job_id,external_id,delivery_key) do update set scan_pass=excluded.scan_pass,result=case
              when excluded.result->>'result'='unchanged' and sync_items.result->>'result' in ('created','updated')
              then jsonb_set(excluded.result,'{result}',sync_items.result->'result') else excluded.result end
            """,work.tenant(),work.id(),id,key,db.write(result),scanPass);
    }

    void enqueueRouteStages(UUID tenant,List<UUID> routes) {
        for (var row:db.rows("""
            select distinct on (d.order_id) s.delivery_id from route_stops s
              join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
              join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
              join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              join connections c on (c.tenant_id,c.id)=(o.tenant_id,o.connection_id)
            where s.tenant_id=? and s.route_id in (select value::uuid from jsonb_array_elements_text(cast(? as jsonb)))
              and (s.active or r.state='withdrawn')
              and (c.provider in ('BITRIX24','AMOCRM','KOMMO') or c.adapter_profile in ('onec-odata3-agent','onec-http-exchange','generic-json-http-v1'))
            order by d.order_id,s.delivery_id
            """,tenant,db.write(routes))) enqueueProjection(tenant,(UUID)row.get("delivery_id"),false);
    }

    void enqueueProjection(UUID tenant,UUID delivery,boolean resultChanged) {
        var row=db.one("""
            select d.order_id,d.delivery_key,s.external_id,s.connection_id,c.provider,c.status,c.adapter_profile from deliveries d
            join source_records s on (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
            join connections c on (c.tenant_id,c.id)=(s.tenant_id,s.connection_id)
            where d.tenant_id=? and d.id=?
            """,tenant,delivery);
        if ("DISABLED".equals(row.get("status"))) return;
        UUID connection=(UUID)row.get("connection_id"),order=(UUID)row.get("order_id");
        String external=row.get("external_id").toString();
        if (Set.of("onec-odata3-agent","onec-http-exchange",JsonSources.PROFILE).contains(Objects.toString(row.get("adapter_profile"),""))) {
            var projection=logisticsState(tenant,order);
            var history=projectionDetails(tenant,order,false,false);
            if (!history.isEmpty()) projection.set("history",history);
            ExchangeApi.publish(db,tenant,connection,order,external,projection);
            return;
        }
        if (!Set.of("BITRIX24","AMOCRM","KOMMO").contains(row.get("provider"))) return;
        var c=load(tenant,connection,null);
        if (!resultChanged && !c.mapping().path("project_stages").asBoolean()) return;
        String field=c.mapping().path("result_field").asText("");
        if (field.isBlank()) {
            db.run("""
                update outbox set state='SUPERSEDED' where tenant_id=? and connection_id=? and payload->>'external_id'=? and state='PENDING'
                """,tenant,connection,external);
            return;
        }
        var aggregate=logisticsState(tenant,order);
        String value=aggregate.path("stage").asText();
        if (c.mapping().path("project_details").asBoolean()) {
            var history=projectionDetails(tenant,order,true,c.mapping().path("project_signer").asBoolean());
            value=detailedProjection(aggregate,history,row.get("delivery_key").toString());
        }
        if (db.optional("""
            select id from outbox where tenant_id=? and connection_id=? and payload->>'external_id'=? and projection_field=?
              and payload->>'value'=? and state in ('PENDING','SENT')
              and (state='SENT' or not ? or payload->>'stage_only' is distinct from 'true') and desired_version=(
                select max(desired_version) from outbox where tenant_id=? and connection_id=? and payload->>'external_id'=?)
            """,tenant,connection,external,field,value,resultChanged,tenant,connection,external).isPresent()) return;
        db.run("""
            update outbox set state='SUPERSEDED' where tenant_id=? and connection_id=? and payload->>'external_id'=? and state='PENDING'
            """,tenant,connection,external);
        long version=((Number)db.one("""
            select coalesce(max(desired_version),0)::bigint+1 version from outbox where tenant_id=? and connection_id=? and payload->>'external_id'=?
            """,tenant,connection,external).get("version")).longValue();
        UUID out=UUID.randomUUID();
        var payload=db.json.createObjectNode().put("connection",connection.toString())
            .put("external_id",external).put("delivery_id",delivery.toString()).put("value",value).put("stage_only",!resultChanged);
        if (aggregate.path("truncated").asBoolean()) payload.put("projection_truncated",true);
        db.run("""
            insert into outbox(tenant_id,id,connection_id,delivery_id,desired_version,payload,projection_field)
            values(?,?,?,?,?,cast(? as jsonb),?)
            """,tenant,out,connection,delivery,version,db.write(payload),field);
        payload.put("outbox_id",out.toString());
        jobs.create(tenant,"CRM_WRITE",out.toString(),db.hash(payload),payload);
    }

    String detailedProjection(ObjectNode aggregate,JsonNode history,String changedShipment) {
        aggregate.set("history",history);
        String complete=db.write(aggregate);
        if (complete.length()<=PROJECTION_MAX_LENGTH) return complete;

        JsonNode shipments=aggregate.path("shipments");
        ArrayNode includedShipments=aggregate.putArray("shipments");
        ArrayNode includedHistory=aggregate.putArray("history");
        aggregate.put("truncated",true).put("shipments_total",shipments.size()).put("history_total",history.size());
        int available=PROJECTION_MAX_LENGTH-db.write(aggregate).length();

        JsonNode changedStatus=shipmentEntry(shipments,"key",changedShipment);
        JsonNode changedOutcome=shipmentEntry(history,"shipment",changedShipment);
        available=appendProjectionEntry(includedShipments,changedStatus,available);
        available=appendProjectionEntry(includedHistory,changedOutcome,available);
        for (var shipment:shipments) {
            if (!shipment.equals(changedStatus)) available=appendProjectionEntry(includedShipments,shipment,available);
        }
        for (var outcome:history) {
            if (!outcome.equals(changedOutcome)) available=appendProjectionEntry(includedHistory,outcome,available);
        }
        return db.write(aggregate);
    }

    private static JsonNode shipmentEntry(JsonNode entries,String field,String key) {
        for (var entry:entries) {
            if (key.equals(entry.path(field).asText())) return entry;
        }
        return null;
    }

    private int appendProjectionEntry(ArrayNode entries,JsonNode item,int available) {
        if (item==null) return available;
        int size=db.write(item).length()+(entries.isEmpty()?0:1);
        if (size>available) return available;
        entries.add(item);
        return available-size;
    }

    void evidenceChanged(UUID tenant,List<UUID> proofs) {
        for (var change:db.rows("""
            select distinct on (d.order_id) a.delivery_id,d.execution_state=a.outcome as current_outcome
            from proof_intents p join delivery_attempts a on a.tenant_id=p.tenant_id
              and (a.id=p.attempt_id or a.event_id=p.reconciliation_event_id)
            join deliveries d on (d.tenant_id,d.id)=(a.tenant_id,a.delivery_id)
            join lateral (
                select id from delivery_attempts where tenant_id=a.tenant_id and delivery_id=a.delivery_id
                order by applied_revision desc limit 1
            ) latest on latest.id=a.id
            where p.tenant_id=? and p.id in (select value::uuid from jsonb_array_elements_text(cast(? as jsonb)))
            order by d.order_id,current_outcome desc,a.delivery_id
            """,tenant,db.write(proofs))) {
            enqueueProjection(tenant,(UUID)change.get("delivery_id"),Boolean.TRUE.equals(change.get("current_outcome")));
        }
    }

    private JsonNode projectionDetails(UUID tenant,UUID order,boolean includeProofs,boolean includeSigner) {
        return db.read(db.one("""
            select coalesce(jsonb_agg(jsonb_strip_nulls(jsonb_build_object('shipment',d.delivery_key,'outcome',a.outcome,
                'occurred_at',a.occurred_at,'documentation',doc.status,'documentation_exception',doc.exception,
                'proofs',p.files)) order by d.delivery_key),'[]') history
            from deliveries d
            join lateral (select id,event_id,outcome,occurred_at from delivery_attempts where tenant_id=d.tenant_id
              and delivery_id=d.id order by applied_revision desc limit 1) a on true
            left join delivery_documentation doc on (doc.tenant_id,doc.event_id)=(d.tenant_id,a.event_id)
            left join lateral (
                select jsonb_agg(jsonb_strip_nulls(jsonb_build_object('id',x.id,'kind',x.kind,
                  'signer_first_name',case when ? then x.signer_first_name end,
                  'signer_last_name',case when ? then x.signer_last_name end)) order by x.id) files
                from proof_intents x where ? and x.tenant_id=d.tenant_id and (x.attempt_id=a.id or x.reconciliation_event_id=a.event_id)
                  and x.sha256 is not null and x.erase_requested_at is null
            ) p on true
            where d.tenant_id=? and d.order_id=? and d.source_primary_id is null
            """,includeSigner,includeSigner,includeProofs,tenant,order).get("history"));
    }

    private ObjectNode logisticsState(UUID tenant,UUID order) {
        return (ObjectNode)db.read(db.one("""
            with shipments as (
              select d.id,d.delivery_key,op.stage,op.custody from deliveries d join delivery_operation op
                on (op.tenant_id,op.id)=(d.tenant_id,d.id)
              where d.tenant_id=? and d.order_id=? and d.source_primary_id is null
            )
            select jsonb_build_object('version','1','stage',case
              when count(distinct stage)=1 then min(stage)
              when bool_or(stage='at_stop') then 'at_stop'
              when bool_or(stage='en_route') then 'en_route'
              when bool_or(stage='loaded') then 'loaded'
              else 'mixed' end,
              'shipments',jsonb_agg(jsonb_build_object('key',delivery_key,'stage',stage,'custody',custody) order by delivery_key)) projection
            from shipments
            """,tenant,order).get("projection"));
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
            var result=db.json.createObjectNode();
            if ("PENDING".equals(current.get("state"))) {
                var active=load(tenant,connection,null);
                var field=(String)current.get("projection_field");
                if (field==null || !field.equals(active.mapping().path("result_field").asText()))
                    throw Problem.conflict("CRM_PROJECTION_FIELD_CHANGED");
                String value=Problem.text(payload,"value",PROJECTION_MAX_LENGTH);
                boolean stageAllowed=!payload.path("stage_only").asBoolean() || active.mapping().path("project_stages").asBoolean();
                BooleanSupplier eligible=()->stageAllowed && projectionPending(tenant,out) && proofDetailsAllowed(active,value);
                var revision=db.one("select qualification_revision from source_profiles where tenant_id=? and id=?",tenant,connection)
                    .get("qualification_revision").toString();
                boolean applied=eligible.getAsBoolean() && profile.applyProjection(active,field,object,value,eligible);
                int updated=db.run("update outbox set state=? where tenant_id=? and id=? and state='PENDING'",
                    applied?"SENT":"SUPERSEDED",tenant,out);
                if (applied && updated==1) result.put("source_instance_id",connection.toString()).put("qualification_revision",revision);
            }
            var state=db.one("select state from outbox where tenant_id=? and id=?",tenant,out).get("state");
            boolean sent="SENT".equals(state);
            result.put("applied",sent);
            if (sent && payload.path("projection_truncated").asBoolean()) result.put("projection_truncated",true);
            jobs.complete(work,result);
            return null;
        });
    }

    private boolean projectionPending(UUID tenant,UUID out) {
        return db.optional("select id from outbox where tenant_id=? and id=? and state='PENDING'",tenant,out).isPresent();
    }

    private boolean proofDetailsAllowed(CrmProfile.Connection connection,String value) {
        if (!value.startsWith("{")) return true;
        if (!connection.mapping().path("project_details").asBoolean()) return false;
        boolean signerAllowed=connection.mapping().path("project_signer").asBoolean();
        var proofIds=new HashSet<UUID>();
        for (var attempt:db.read(value).path("history")) for (var proof:attempt.path("proofs")) {
            if (!signerAllowed && (proof.hasNonNull("signer_first_name") || proof.hasNonNull("signer_last_name"))) return false;
            proofIds.add(Problem.id(proof,"id"));
        }
        if (proofIds.isEmpty()) return true;
        var count=(Number)db.one("""
            select count(*) total from proof_intents where tenant_id=? and sha256 is not null and erase_requested_at is null
              and id in (select value::uuid from jsonb_array_elements_text(cast(? as jsonb)))
            """,connection.tenant(),db.write(proofIds)).get("total");
        return count.longValue()==proofIds.size();
    }
}
