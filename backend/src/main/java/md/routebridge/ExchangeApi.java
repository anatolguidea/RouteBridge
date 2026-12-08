package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/v1")
final class ExchangeApi {
    private final Db db;
    private final Identity identity;
    private final ApiCredentials credentials;
    private static final Set<String> PROFILES=Set.of("onec-odata3-agent","onec-http-exchange");
    private static final String FIRST_PENDING_REVISION="""
        and not exists (
            select 1 from source_projection_feed earlier
            where (earlier.tenant_id,earlier.connection_id,earlier.order_id)=
                  (pending.tenant_id,pending.connection_id,pending.order_id)
              and earlier.acknowledged_at is null and earlier.revision<pending.revision
        )
        """;

    ExchangeApi(Db db,Identity identity,ApiCredentials credentials) {
        this.db=db;this.identity=identity;this.credentials=credentials;
    }

    private ApiCredentials.Access authorize(HttpServletRequest request,boolean includeUniversal) {
        String auth=request.getHeader("Authorization");
        if (auth==null || !auth.startsWith("Bearer ")) throw Problem.denied();
        var access=credentials.authorize(auth.substring(7));
        var profile=db.one("select adapter_profile from connections where tenant_id=? and id=?",access.tenant(),access.connection());
        String configured=Objects.toString(profile.get("adapter_profile"),"");
        if (!PROFILES.contains(configured) && !(includeUniversal&&JsonSources.PROFILE.equals(configured))) throw Problem.denied();
        return access;
    }

    @GetMapping("/exchange/status") Map<String,?> status(HttpServletRequest req) {
        var actor=authorize(req,false);
        return db.one("""
            select id,external_account_id,adapter_profile,source_schema_hash,
              coalesce(source_schema_hash=source_detected_schema_hash,false) schema_ready
            from connections where tenant_id=? and id=? and status<>'DISABLED'
            """,actor.tenant(),actor.connection());
    }

    @PostMapping("/exchange/heartbeat") Map<String,?> heartbeat(HttpServletRequest req,@RequestBody JsonNode body) {
        var actor=authorize(req,false);
        String version=Problem.text(body,"protocol",10);
        if (!"1".equals(version)) throw Problem.bad("INVALID_SOURCE_PROTOCOL");
        String fingerprint=hash(body,"schema_fingerprint");
        String agent=Problem.text(body,"agent_version",40);
        if (!agent.matches("[A-Za-z0-9._-]{1,40}")) throw Problem.bad("INVALID_AGENT_VERSION");
        long queue=Problem.integer(body,"queued",0,1_000_000);
        String instance=Problem.text(body,"source_instance",80);
        if (!instance.matches("[a-z0-9][a-z0-9._-]{0,79}")) throw Problem.bad("INVALID_SOURCE_INSTANCE_KEY");
        return db.tx(()->{
            var profile=db.optional("""
                update connections set source_detected_schema_hash=?,source_agent_version=?,source_agent_queue=?,
                  source_last_heartbeat=statement_timestamp(),source_schema_hash=coalesce(source_schema_hash,?)
                where tenant_id=? and id=? and external_account_id=? and status<>'DISABLED'
                returning id,external_account_id,adapter_profile,source_schema_hash
                """,fingerprint,agent,queue,fingerprint,actor.tenant(),actor.connection(),"onec:"+instance).orElseThrow(Problem::denied);
            profile.put("schema_ready",fingerprint.equals(profile.get("source_schema_hash")));
            return profile;
        });
    }

    @PutMapping("/connections/{id}/source-schema") Map<String,?> approve(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestBody JsonNode body) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN");
        String fingerprint=hash(body,"schema_fingerprint");
        return db.tx(()->{
            var source=db.optional("""
                select source_schema_hash,coalesce(source_agent_queue,0) agent_queue
                from connections where tenant_id=? and id=? and status<>'DISABLED'
                  and adapter_profile in ('onec-odata3-agent','onec-http-exchange') and source_detected_schema_hash=?
                for no key update
                """,actor.tenant(),id,fingerprint).orElseThrow(()->Problem.conflict("SOURCE_SCHEMA_NOT_DETECTED"));
            if (fingerprint.equals(source.get("source_schema_hash"))) return Map.of("schema_fingerprint",fingerprint);
            int agentQueue=((Number)source.get("agent_queue")).intValue();
            boolean serverPending=db.optional("""
                select id from jobs where tenant_id=? and kind='IMPORT' and dedupe_key like ?
                  and state in ('QUEUED','RUNNING') limit 1
                """,actor.tenant(),"api:"+id+":%").isPresent();
            if (agentQueue>0 || serverPending) throw new Problem(409,"SOURCE_SCHEMA_QUEUE_PENDING",
                Map.of("agent_queue",agentQueue,"server_pending",serverPending));
            db.run("update connections set source_schema_hash=?,qualification='unqualified' where tenant_id=? and id=?",
                fingerprint,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),"SOURCE_SCHEMA_APPROVED",id,Map.of("fingerprint",fingerprint));
            return Map.of("schema_fingerprint",fingerprint);
        });
    }

    @GetMapping("/exchange/projections") Map<String,?> projections(HttpServletRequest req,@RequestParam(defaultValue="50") int limit) {
        if (limit<1||limit>100) throw Problem.bad("INVALID_PAGE_SIZE");
        var actor=authorize(req,true);
        var items=db.rows("""
            select pending.id,pending.revision,pending.external_id,pending.payload,pending.created_at
            from source_projection_feed pending
            where pending.tenant_id=? and pending.connection_id=? and pending.acknowledged_at is null
              and (pending.retry_at is null or pending.retry_at<=statement_timestamp())
            """+FIRST_PENDING_REVISION+"""
            order by coalesce(pending.retry_at,pending.created_at),pending.id limit ?
            """,actor.tenant(),actor.connection(),limit);
        items.forEach(item->item.put("payload",db.read(item.get("payload"))));
        return Map.of("protocol","1","items",items,"deferred_retry",true);
    }

    @PutMapping("/exchange/projections/{id}/ack") Map<String,Boolean> acknowledge(HttpServletRequest req,@PathVariable UUID id) {
        var actor=authorize(req,true);
        int updated=db.run("""
            update source_projection_feed pending set acknowledged_at=now(),retry_at=null
            where pending.tenant_id=? and pending.connection_id=? and pending.id=? and pending.acknowledged_at is null
            """+FIRST_PENDING_REVISION,actor.tenant(),actor.connection(),id);
        if (updated==0) requireAcknowledged(actor,id);
        return Map.of("acknowledged",true);
    }

    @PutMapping("/exchange/projections/{id}/defer") Map<String,Boolean> defer(HttpServletRequest req,@PathVariable UUID id,
        @RequestBody JsonNode body) {
        var actor=authorize(req,true);
        long delay=Problem.integer(body,"retry_after_seconds",1,3600);
        int updated=db.run("""
            update source_projection_feed pending set retry_at=case
                when pending.retry_at>statement_timestamp() then pending.retry_at
                else statement_timestamp()+(? * interval '1 second') end
            where pending.tenant_id=? and pending.connection_id=? and pending.id=? and pending.acknowledged_at is null
            """+FIRST_PENDING_REVISION,delay,actor.tenant(),actor.connection(),id);
        if (updated==0) requireAcknowledged(actor,id);
        return Map.of("deferred",updated!=0);
    }

    private void requireAcknowledged(ApiCredentials.Access actor,UUID id) {
        var prior=db.one("""
            select acknowledged_at from source_projection_feed where tenant_id=? and connection_id=? and id=?
            """,actor.tenant(),actor.connection(),id);
        if (prior.get("acknowledged_at")==null) throw Problem.conflict("SOURCE_PROJECTION_PREDECESSOR_PENDING");
    }

    static boolean permitsNewImport(Db db,UUID tenant,UUID connection,String fingerprint,String version) {
        var source=db.optional("""
            select status,source_schema_hash from connections where tenant_id=? and id=?
              and adapter_profile in ('onec-odata3-agent','onec-http-exchange') for no key update
            """,tenant,connection);
        if (source.isEmpty()) return true;
        if ("DISABLED".equals(source.get().get("status"))) throw Problem.denied();
        if (fingerprint==null || !fingerprint.matches("[0-9a-f]{64}")) throw Problem.conflict("SOURCE_SCHEMA_CHANGED");
        if (!"1.1".equals(version)) throw Problem.bad("INVALID_SCHEMA_VERSION");
        return fingerprint.equals(source.get().get("source_schema_hash"));
    }

    static void publish(Db db,UUID tenant,UUID connection,UUID order,String external,JsonNode payload) {
        var current=db.optional("""
            select revision,payload from source_projection_feed where tenant_id=? and connection_id=? and order_id=?
              order by revision desc limit 1
            """,tenant,connection,order).orElse(null);
        if (current!=null && payload.equals(db.read(current.get("payload")))) return;
        long revision=current==null?1:((Number)current.get("revision")).longValue()+1;
        db.run("""
            insert into source_projection_feed(tenant_id,id,connection_id,order_id,external_id,revision,payload)
            values(?,?,?,?,?,?,cast(? as jsonb))
            """,tenant,UUID.randomUUID(),connection,order,external,revision,db.write(payload));
    }

    private static String hash(JsonNode body,String key) {
        String value=Problem.text(body,key,64);
        if (!value.matches("[0-9a-f]{64}")) throw Problem.bad("INVALID_SCHEMA_FINGERPRINT");
        return value;
    }
}
