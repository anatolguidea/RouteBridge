package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/v1")
final class ConnectionsApi {
    private final Db db;
    private final Identity identity;
    private final Crm crm;
    private final CrmProfile profile;
    private final CrmTransport transport;
    private final Jobs jobs;
    private final CrmMappingReview mappingReview;
    ConnectionsApi(Db db,Identity identity,Crm crm,CrmProfile profile,CrmTransport transport,Jobs jobs,CrmMappingReview mappingReview) {
        this.db=db;this.identity=identity;this.crm=crm;this.profile=profile;this.transport=transport;this.jobs=jobs;
        this.mappingReview=mappingReview;
    }

    private Identity.Actor admin(Principal p,HttpServletRequest req) {
        var a=identity.current(p,req);a.require("OWNER","ADMIN");return a;
    }

    @GetMapping("/connections") Map<String,?> list(Principal p,HttpServletRequest req) {
        var a=identity.current(p,req);a.require("OWNER","ADMIN","DISPATCHER");
        return Map.of("items",db.rows("""
            select c.id,c.provider,c.name,c.domain,c.status,c.last_success_at,c.last_attempt_at,
              (select max(m.version) from mapping_versions m where m.tenant_id=c.tenant_id and m.connection_id=c.id) mapping_version,
              case when c.status='DISABLED' then false
                   when c.provider='BITRIX24' then c.callback_hash is not null and c.config->>'callback_application_hash' is not null
                   when c.provider='AMOCRM' then c.callback_hash is not null else null end callback_ready
            from connections c where c.tenant_id=? order by c.name
            """,a.tenant()));
    }

    @PatchMapping("/connections/{id}/callback") Map<String,?> configureCallback(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestBody JsonNode body) {
        var a=admin(p,req);
        boolean rotate=body.path("rotate").asBoolean(false);
        String application=Problem.nullable(body,"application_token",240);
        if (!rotate && application==null) throw Problem.bad("CALLBACK_CONFIGURATION_REQUIRED");
        String secret=rotate?transport.secret():null;
        return crm.changeConnection(a.tenant(),id,()->{
            var connection=crm.load(a.tenant(),id,null);
            if (application!=null && !CrmProfile.bitrix(connection)) throw Problem.bad("CALLBACK_APPLICATION_TOKEN_BITRIX_ONLY");
            if (application!=null) db.run("""
                update connections set config=jsonb_set(config,'{callback_application_hash}',to_jsonb(cast(? as text)))
                where tenant_id=? and id=?
                """,Db.sha(application),a.tenant(),id);
            if (rotate) db.run("update connections set callback_hash=? where tenant_id=? and id=?",Db.sha(secret),a.tenant(),id);
            db.audit(a.tenant(),a.user(),"CRM_CALLBACK_UPDATED",id,Map.of("rotated",rotate,"application_token_updated",application!=null));
            var flags=db.one("""
                select callback_hash is not null and (provider<>'BITRIX24' or config->>'callback_application_hash' is not null) callback_ready
                from connections where tenant_id=? and id=?
                """,a.tenant(),id);
            Object ready=flags.get("callback_ready");
            return rotate?Map.of("id",id,"callback_ready",ready,"callback_path",callbackPath(connection.provider(),secret)):
                Map.of("id",id,"callback_ready",ready);
        });
    }

    @PostMapping("/connections") Map<String,Object> create(Principal p,HttpServletRequest req,@RequestBody JsonNode body) {
        var a=admin(p,req);
        String provider=Problem.text(body,"provider",20);
        String name=Problem.text(body,"name",100);
        UUID id=UUID.randomUUID();
        if (provider.equals("API")) {
            String token=transport.secret();
            db.locked(a.tenant(),()->{
                db.run("""
                    insert into connections(tenant_id,id,provider,external_account_id,name,key_hash,status)
                    values(?,?,'API',?,?,?,'READY')
                    """,a.tenant(),id,id.toString(),name,Db.sha(token));
                db.audit(a.tenant(),a.user(),"API_CONNECTION_CREATED",id,Map.of());
                return null;
            });
            return Map.of("id",id,"api_key",token);
        }
        if (!Set.of("BITRIX24","AMOCRM").contains(provider)) throw Problem.bad("UNSUPPORTED_PROVIDER");
        String host=transport.host(Problem.text(body,"domain",190),provider);
        var credentials=credentials(body,provider,host);
        String encrypted=transport.seal(id,credentials);
        var candidate=new CrmProfile.Connection(a.tenant(),id,provider,host,encrypted,db.json.nullNode(),null);
        String account=profile.account(candidate);
        String secret=transport.secret();
        db.locked(a.tenant(),()->{
            if (db.optional("""
                select id from connections where tenant_id=? and provider=? and external_account_id=?
                """,a.tenant(),provider,account).isPresent()) throw Problem.conflict("CRM_ALREADY_CONNECTED");
            db.run("""
                insert into connections(tenant_id,id,provider,external_account_id,name,domain,credential,callback_hash,checked_at)
                values(?,?,?,?,?,?,?,?,now())
                """,a.tenant(),id,provider,account,name,host,encrypted,Db.sha(secret));
            db.audit(a.tenant(),a.user(),"CRM_CONNECTION_CREATED",id,Map.of("provider",provider));
            return null;
        });
        return Map.of("id",id,"callback_path",callbackPath(provider,secret));
    }

    @PostMapping("/connections/{id}/reauthorize") Map<String,Object> reconnect(Principal p,HttpServletRequest req,@PathVariable UUID id,@RequestBody JsonNode body) {
        var a=admin(p,req);
        var old=crm.load(a.tenant(),id,null);
        String encrypted=transport.seal(id,credentials(body,old.provider(),old.host()));
        var candidate=new CrmProfile.Connection(a.tenant(),id,old.provider(),old.host(),encrypted,old.mapping(),old.mappingVersion());
        String actual=profile.account(candidate);
        crm.changeConnection(a.tenant(),id,()->{
            String external=db.one("select external_account_id from connections where tenant_id=? and id=? and status<>'DISABLED'",
                a.tenant(),id).get("external_account_id").toString();
            if (!actual.equals(external)) throw Problem.conflict("CRM_ACCOUNT_CHANGED");
            db.run("update connections set credential=?,status='CONNECTED',checked_at=now(),last_attempt_at=null where tenant_id=? and id=?",
                encrypted,a.tenant(),id);
            db.audit(a.tenant(),a.user(),"CRM_REAUTHORIZED",id,Map.of());
            return null;
        });
        return Map.of("id",id);
    }

    @PatchMapping("/connections/{id}/disable") ResponseEntity<?> disable(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var a=admin(p,req);
        crm.changeConnection(a.tenant(),id,()->{
            if (db.run("update connections set status='DISABLED',crm_full_sync_requested=false where tenant_id=? and id=? and provider<>'FILE'",a.tenant(),id)!=1)
                throw Problem.missing("RESOURCE_NOT_FOUND");
            db.run("""
                update jobs set state='CANCELLED',lease_until=null,updated_at=now() where tenant_id=?
                  and kind in ('CRM_SYNC','CRM_WRITE') and state in ('QUEUED','RUNNING') and payload->>'connection'=?
                """,a.tenant(),id.toString());
            db.run("update outbox set state='CANCELLED' where tenant_id=? and connection_id=? and state='PENDING'",a.tenant(),id);
            db.run("update inbox set processed_at=clock_timestamp() where tenant_id=? and connection_id=? and processed_at is null",a.tenant(),id);
            db.audit(a.tenant(),a.user(),"CONNECTION_DISABLED",id,Map.of());
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/connections/{id}/schema") Map<String,Object> schema(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var c=crm.load(admin(p,req).tenant(),id,null);
        return Map.of("provider",c.provider(),"fields",profile.schema(c),"mapping",c.mapping(),
            "can_read",true,"can_request_projection",true,"notifications","SIGNAL_ONLY");
    }

    @GetMapping("/connections/{id}/pipelines") Map<String,?> pipelines(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        return Map.of("items",profile.pipelines(crm.load(admin(p,req).tenant(),id,null)));
    }

    @GetMapping("/connections/{id}/pipelines/{pipeline}/stages") Map<String,?> stages(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@PathVariable String pipeline) {
        return Map.of("items",profile.stages(crm.load(admin(p,req).tenant(),id,null),pipeline));
    }

    @PostMapping("/connections/{id}/mapping-tests") Map<String,?> preview(Principal p,HttpServletRequest req,@PathVariable UUID id,@RequestBody JsonNode body) {
        return mappingReview.preview(admin(p,req),id,body);
    }

    @PostMapping("/connections/{id}/mappings") Map<String,Object> mapping(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        return mappingReview.activate(admin(p,req),id,version,body);
    }

    @PostMapping("/connections/{id}/sync-jobs") ResponseEntity<?> sync(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("Idempotency-Key") String key) {
        return ImportApi.accepted(crm.enqueue(admin(p,req).tenant(),id,key),"sync-jobs");
    }
    @GetMapping("/sync-jobs/{id}") Map<String,Object> syncStatus(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req); actor.require("OWNER","ADMIN","DISPATCHER");
        String kind=db.one("select kind from jobs where tenant_id=? and id=? and kind in ('CRM_SYNC','CRM_WRITE')",
            actor.tenant(),id).get("kind").toString();
        return jobs.status(actor.tenant(),id,kind);
    }
    @GetMapping("/sync-jobs") Map<String,?> syncList(Principal p,HttpServletRequest req) {
        var a=identity.current(p,req);a.require("OWNER","ADMIN","DISPATCHER");
        return Map.of("items",db.rows("""
            select j.id,j.kind,j.state,j.error_code,j.created_at,j.updated_at,j.payload_purged_at,j.result->>'total' total,
                   o.state outbox_state
            from jobs j left join outbox o on j.tenant_id=o.tenant_id and j.kind='CRM_WRITE' and j.dedupe_key=o.id::text
            where j.tenant_id=? and j.kind in ('CRM_SYNC','CRM_WRITE','IMPORT') order by j.created_at desc limit 80
            """,a.tenant()));
    }

    @PostMapping("/sync-jobs/{id}/retry")
    ResponseEntity<?> retry(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        String resource=db.locked(actor.tenant(),()->{
            var row=db.one("""
                select kind,state,payload,payload_purged_at from jobs where tenant_id=? and id=? and kind in ('IMPORT','CRM_SYNC','CRM_WRITE')
                """,actor.tenant(),id);
            String kind=row.get("kind").toString();
            if (!kind.equals("IMPORT")) actor.require("OWNER","ADMIN");
            if (!"FAILED".equals(row.get("state"))) throw Problem.conflict("JOB_NOT_RETRYABLE");
            if (row.get("payload_purged_at")!=null) throw Problem.conflict("IMPORT_PAYLOAD_PURGED");
            if (!kind.equals("IMPORT")) {
                var payload=db.read(row.get("payload"));
                var connection=crm.load(actor.tenant(),Problem.id(payload,"connection"),null);
                if (kind.equals("CRM_SYNC") && !Objects.equals(connection.mappingVersion(),payload.path("version").asInt()))
                    throw Problem.conflict("CRM_MAPPING_CHANGED_START_NEW_SYNC");
                if (kind.equals("CRM_SYNC") && db.optional("""
                    select id from jobs where tenant_id=? and kind='CRM_SYNC' and state in ('QUEUED','RUNNING') and payload->>'connection'=?
                    limit 1
                    """,actor.tenant(),connection.id().toString()).isPresent()) throw Problem.conflict("CRM_SYNC_RUNNING");
                if (kind.equals("CRM_WRITE") && db.optional("select id from outbox where tenant_id=? and id=? and state='PENDING'",
                    actor.tenant(),Problem.id(payload,"outbox_id")).isEmpty()) throw Problem.conflict("JOB_NOT_RETRYABLE");
            }
            db.run("""
                update jobs set state='QUEUED',attempts=0,error_code=null,available_at=now(),updated_at=now(),lease_until=null
                where tenant_id=? and id=?
                """,actor.tenant(),id);
            db.audit(actor.tenant(),actor.user(),"JOB_RETRIED",id,Map.of("kind",kind));
            return kind.equals("IMPORT")?"import-batches":"sync-jobs";
        });
        return ImportApi.accepted(id,resource);
    }

    private String callbackPath(String provider,String secret) {
        return "/callbacks/"+provider.toLowerCase(Locale.ROOT)+"/"+secret;
    }
    private JsonNode credentials(JsonNode body,String provider,String host) {
        var result=db.json.createObjectNode();
        if (provider.equals("BITRIX24")) return result.put("webhook",Problem.text(body,"webhook",260));
        if (body.hasNonNull("authorization_code")) {
            if (body.hasNonNull("access_token") || body.hasNonNull("refresh_token")) throw Problem.bad("AMBIGUOUS_CRM_CREDENTIALS");
            return profile.exchangeAmoCode(host,body);
        }
        result.put("access_token",Problem.text(body,"access_token",8192));
        String clientId=Problem.nullable(body,"client_id",8192);
        if (clientId!=null) result.put("client_id",clientId);
        if (body.hasNonNull("refresh_token")) for (String field:List.of("refresh_token","client_id","client_secret","redirect_uri"))
            result.put(field,Problem.text(body,field,8192));
        return result;
    }
}
