package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Component
final class Imports {
    private final Db db;
    private final Jobs jobs;
    private final TechnicalBudget budget;

    Imports(Db db, Jobs jobs,TechnicalBudget budget) { this.db=db; this.jobs=jobs;this.budget=budget; }

    UUID fileConnection(UUID tenant) {
        return fileConnection(tenant,"files","CSV / XLSX");
    }

    UUID fileConnection(UUID tenant,String account,String name) {
        db.run("""
            insert into connections(tenant_id,id,provider,external_account_id,name,status)
            values(?,?,'FILE',?,?,'READY') on conflict do nothing
            """,tenant,UUID.randomUUID(),account,name);
        return (UUID)db.one("select id from connections where tenant_id=? and provider='FILE' and external_account_id=?",
            tenant,account).get("id");
    }

    UUID queue(UUID tenant,UUID connection,String key,JsonNode items, boolean file) {
        if (!items.isArray() || items.isEmpty() || items.size()>(file?10_000:500)) throw Problem.bad("INVALID_BATCH_SIZE");
        var payload=db.json.createObjectNode().put("connection",connection.toString()).put("file",file);
        payload.set("items",items);
        String fingerprint=db.hash(payload);
        return db.tx(()->{
            var job=jobs.create(tenant,"IMPORT",(file?"file":"api")+":"+connection+":"+key,fingerprint,payload);
            if (job.fresh()) budget.consume(tenant,TechnicalBudget.Resource.IMPORT_ROWS,items.size());
            return job.id();
        });
    }

    void process(Jobs.Work work) {
        db.locked(work.tenant(), () -> {
            if (!jobs.lockClaim(work)) return null;
            UUID connection=Problem.id(work.payload(),"connection");
            boolean file=work.payload().path("file").asBoolean();
            var tenant=db.one("select timezone from tenants where id=?", work.tenant());
            var results=db.json.createArrayNode();
            int row=0;
            for (JsonNode item : work.payload().path("items")) {
                row++;
                var result=apply(work.tenant(),connection,file?"file":"external",item,file,null,
                    ZoneId.of(tenant.get("timezone").toString()));
                var line=db.tree(result).deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) line).put("row",item.path("_row").asInt(row));
                results.add(line);
            }
            jobs.complete(work,summary(results,file?"FILE_ROWS":"SUBMITTED_ROWS"));
            return null;
        });
    }

    Map<String,Object> summary(ArrayNode items, String scope) {
        var counts=new TreeMap<String,Integer>();
        var classification=new TreeMap<String,Integer>();
        for (JsonNode item:items) {
            counts.merge(item.path("result").asText(),1,Integer::sum);
            classification.merge(item.path("classification").asText(),1,Integer::sum);
        }
        return Map.of("total",items.size(),"results",counts,"classification",classification,
            "scope",scope,"items",items);
    }

    Map<String,Object> apply(UUID tenant,UUID connection,String entity,JsonNode item,boolean trustedRead,Integer mappingVersion,ZoneId zone) {
        if (item.has("_error")) return result(item.path("source_record_id").asText(""),"rejected","invalid",
            item.path("_error").asText(),null);
        String external=item.path("source_record_id").asText("");
        try {
            String id=Problem.text(item,"source_record_id",150);
            String key=Problem.text(item,"delivery_key",120);
            String operation=Problem.text(item,"operation",16);
            if (!Set.of("cancel","upsert").contains(operation)) throw Problem.bad("INVALID_OPERATION");
            var projection=item.deepCopy();
            if (!projection.isObject()) throw Problem.bad("INVALID_RECORD");
            ((com.fasterxml.jackson.databind.node.ObjectNode) projection).remove(List.of("_row","source_revision","source_updated_at"));
            String hash=db.hash(projection);

            var prior=db.optional("""
                select s.id,s.source_revision,s.source_updated_at,s.payload_hash,s.classification,d.source_primary_id
                from source_records s left join deliveries d on (d.tenant_id,d.source_record_id)=(s.tenant_id,s.id)
                where s.tenant_id=? and s.connection_id=? and s.entity_type=? and s.external_id=? and s.delivery_key=?
                """,tenant,connection,entity,id,key).orElse(null);
            var primary=prior==null?null:(UUID)prior.get("source_primary_id");
            Instant observed=sourceTime(item,trustedRead);
            long previous=prior==null?0:((Number)prior.get("source_revision")).longValue();
            long revision=trustedRead?previous+1:Problem.integer(item,"source_revision",1,Long.MAX_VALUE);
            if (prior!=null && (revision<previous || trustedRead && item.has("source_updated_at")
                && observed.isBefore(Db.instant(prior.get("source_updated_at"))))) {
                return sourceResult(id,"unchanged",prior.get("classification").toString(),"STALE_SOURCE_REVISION",null,primary);
            }
            if (prior!=null && revision==previous && !hash.equals(prior.get("payload_hash")))
                return result(id,"conflict","conflict","SOURCE_VERSION_CONFLICT",null);
            if (prior!=null && hash.equals(prior.get("payload_hash"))) {
                if (revision>previous) db.run("""
                    update source_records set source_revision=?,source_updated_at=?,mapping_version=? where tenant_id=? and id=?
                    """,revision,Timestamp.from(observed),mappingVersion,tenant,prior.get("id"));
                return sourceResult(id,"unchanged",prior.get("classification").toString(),null,null,primary);
            }
            boolean filtered=trustedRead && "excluded".equals(item.path("_eligibility").asText());
            Delivery data="cancel".equals(operation)||filtered?null:parse(item,zone);
            UUID source=prior==null?UUID.randomUUID():(UUID)prior.get("id");
            var old=db.optional("""
                select d.*,a.raw_text,a.components,a.state
                from deliveries d join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
                where d.tenant_id=? and d.source_record_id=?
                """,tenant,source).orElse(null);
            String classification=data==null?(filtered?"excluded":"cancelled"):data.state;
            List<String> issues=data==null?List.of():new ArrayList<>(data.issues);
            if (data!=null && !Set.of("cancelled","excluded").contains(classification)) {
                boolean same=old!=null && data.raw.equals(old.get("raw_text"))
                    && data.components.equals(db.read(old.get("components")));
                if (!same || !Set.of("confirmed_pin","building_match").contains(old.get("state"))) {
                    issues.add(old!=null && !same?"ADDRESS_CHANGED":"ADDRESS_UNVERIFIED");
                    classification="blocked";
                }
            }
            db.run("""
                insert into source_records(tenant_id,id,connection_id,entity_type,external_id,delivery_key,source_revision,
                  source_updated_at,payload_hash,classification,mapping_version) values(?,?,?,?,?,?,?,?,?,?,?)
                on conflict(tenant_id,id) do update set source_revision=excluded.source_revision,
                  source_updated_at=excluded.source_updated_at,payload_hash=excluded.payload_hash,
                  classification=excluded.classification,mapping_version=excluded.mapping_version
                """,tenant,source,connection,entity,id,key,revision,Timestamp.from(observed),hash,classification,mappingVersion);

            if (data==null) {
                if (old!=null) {
                    UUID delivery=(UUID)old.get("id");
                    db.run("""
                        update deliveries set eligibility_state=?,source_status=?,
                        version=version+1,updated_at=now() where tenant_id=? and id=?
                        """,classification,item.path("source_status").asText(classification),tenant,delivery);
                    exception(tenant,delivery,filtered?"SOURCE_NO_LONGER_ELIGIBLE":"SOURCE_CANCELLED");
                    db.audit(tenant,null,filtered?"DELIVERY_SOURCE_FILTERED":"DELIVERY_SOURCE_CANCELLED",delivery,
                        Map.of("source_revision",revision,"eligibility_state",classification));
                }
                return sourceResult(id,old==null?"unchanged":"updated",classification,null,null,primary);
            }
            UUID proposedOrder=UUID.randomUUID();
            db.run("""
                insert into orders(tenant_id,id,connection_id,entity_type,external_id)
                values(?,?,?,?,?) on conflict do nothing
                """,tenant,proposedOrder,connection,entity,id);
            UUID order=(UUID)db.one("""
                select id from orders where tenant_id=? and connection_id=? and entity_type=? and external_id=?
                """,tenant,connection,entity,id).get("id");
            db.run("""
                insert into order_source_refs(tenant_id,order_id,source_record_id) values(?,?,?) on conflict do nothing
                """,tenant,order,source);
            UUID address=old==null?UUID.randomUUID():(UUID)old.get("address_id");
            boolean addressChanged=old!=null && (!data.raw.equals(old.get("raw_text"))
                || !data.components.equals(db.read(old.get("components"))));
            if (old==null) {
                db.run("insert into addresses(tenant_id,id,raw_text,components) values(?,?,?,cast(? as jsonb))",
                    tenant,address,data.raw,db.write(data.components));
            } else if (addressChanged) {
                db.run("""
                    update addresses set raw_text=?,components=cast(? as jsonb),state='unresolved',
                    prior_point=coalesce(point,prior_point),point=null,confirmed_by=null,confirmed_at=null where tenant_id=? and id=?
                    """,data.raw,db.write(data.components),tenant,address);
            }
            UUID delivery=old==null?UUID.randomUUID():(UUID)old.get("id");
            boolean logisticChange=old!=null && (addressChanged || logisticChange(old,data,classification));
            db.run("""
                insert into deliveries(tenant_id,id,order_id,source_record_id,delivery_key,address_id,delivery_date,
                  eligibility_state,window_start,window_end,window_rule,service_seconds,weight_grams,volume_cm3,
                  cod_minor,currency,contact_name,phone,instructions,issues,required,tags,source_status)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,cast(? as jsonb),?,cast(? as jsonb),?)
                on conflict(tenant_id,id) do update set delivery_date=excluded.delivery_date,
                  eligibility_state=excluded.eligibility_state, window_start=excluded.window_start,window_end=excluded.window_end,
                  window_rule=excluded.window_rule,service_seconds=excluded.service_seconds,weight_grams=excluded.weight_grams,
                  volume_cm3=excluded.volume_cm3,cod_minor=excluded.cod_minor,currency=excluded.currency,
                  contact_name=excluded.contact_name,phone=excluded.phone,instructions=excluded.instructions,
                  issues=excluded.issues,required=excluded.required,tags=excluded.tags,source_status=excluded.source_status,
                  version=deliveries.version+case when ? then 1 else 0 end, updated_at=now()
                """,tenant,delivery,order,source,key,address,data.day,classification,data.start,data.end,data.rule,data.seconds,
                data.weight,data.volume,data.cash,data.currency,data.name,data.phone,data.instructions,db.write(issues),
                data.required,db.write(data.tags),data.sourceStatus,logisticChange);
            if (logisticChange) exception(tenant,delivery,addressChanged?"SOURCE_ADDRESS_CHANGED":"SOURCE_DELIVERY_CHANGED");
            String action=old==null?"DELIVERY_IMPORTED":addressChanged?"DELIVERY_SOURCE_ADDRESS_CHANGED":"DELIVERY_SOURCE_UPDATED";
            db.audit(tenant,null,action,delivery,Map.of("source_revision",revision,"eligibility_state",classification));
            return sourceResult(id,old==null?"created":"updated",classification,null,delivery,primary);
        } catch (Problem error) {
            return result(external,"rejected","invalid",error.getMessage(),null);
        }
    }

    private boolean logisticChange(Map<String,Object> old, Delivery next, String classification) {
        return !classification.equals(old.get("eligibility_state"))
            || !next.day.toString().equals(old.get("delivery_date").toString())
            || !next.start.equals(LocalTime.parse(old.get("window_start").toString()))
            || !next.end.equals(LocalTime.parse(old.get("window_end").toString()))
            || !next.rule.equals(old.get("window_rule"))
            || next.seconds!=((Number)old.get("service_seconds")).intValue()
            || !Objects.equals(next.weight,old.get("weight_grams"))
            || !Objects.equals(next.volume,old.get("volume_cm3"))
            || !Objects.equals(next.cash,old.get("cod_minor"))
            || !Objects.equals(next.currency,old.get("currency"))
            || next.required!=(Boolean)old.get("required")
            || !next.tags.equals(db.read(old.get("tags")));
    }

    void exception(UUID tenant, UUID delivery,String reason) {
        db.run("""
            insert into route_exceptions(tenant_id,id,stop_id,reason)
            select s.tenant_id,gen_random_uuid(),s.id,? from route_stops s join route_versions r
              on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
            where s.tenant_id=? and s.delivery_id=? and s.active and r.state in ('published','revision_required')
            on conflict do nothing
            """,reason,tenant,delivery);
        db.run("""
            update route_versions r set state='revision_required' from route_stops s
            where (r.tenant_id,r.id)=(s.tenant_id,s.route_id) and r.state='published'
              and s.tenant_id=? and s.delivery_id=? and s.active
            """,tenant,delivery);
    }

    private static Instant sourceTime(JsonNode item,boolean trustedRead) {
        if (trustedRead && !item.has("source_updated_at")) return Instant.now();
        try { return OffsetDateTime.parse(Problem.text(item,"source_updated_at",80)).toInstant(); }
        catch (DateTimeException error) { throw Problem.bad("INVALID_SOURCE_UPDATED_AT"); }
    }

    record CrmReview(String classification,List<String> issues,Map<String,Object> defaults) {}

    CrmReview reviewCrm(JsonNode item,ZoneId zone) {
        if (item.has("_error")) return new CrmReview("invalid",List.of(item.path("_error").asText()),Map.of());
        try {
            sourceTime(item,true);
            if ("cancel".equals(item.path("operation").asText())) return new CrmReview("cancelled",List.of(),Map.of());
            if ("excluded".equals(item.path("_eligibility").asText())) return new CrmReview("excluded",List.of(),Map.of());
            var delivery=parse(item,zone);
            var defaults=new LinkedHashMap<String,Object>();
            if (!item.has("window")) {
                defaults.put("window_start",delivery.start.toString());
                defaults.put("window_end",delivery.end.toString());
            }
            if (!item.has("service_seconds")) defaults.put("service_seconds",delivery.seconds);
            if (!item.has("window_rule")) defaults.put("window_rule",delivery.rule);
            return new CrmReview("ready".equals(delivery.state)?"mapped":"blocked",delivery.issues,defaults);
        } catch (Problem error) {
            return new CrmReview("invalid",List.of(error.getMessage()),Map.of());
        }
    }

    private record Delivery(LocalDate day,String raw,JsonNode components,LocalTime start,LocalTime end,String rule,
                            int seconds,Long weight,Long volume,Long cash,String currency,String name,String phone,
                            String instructions,boolean required,JsonNode tags,String sourceStatus,String state,List<String> issues) {}

    private Delivery parse(JsonNode item, ZoneId zone) {
        if (!"full_snapshot".equals(item.path("mode").asText())) throw Problem.bad("INVALID_IMPORT_MODE");
        if (item.has("timezone") && !zone.toString().equals(item.path("timezone").asText()))
            throw Problem.bad("INVALID_TIMEZONE");
        LocalDate day=Problem.date(Problem.text(item,"delivery_date",10));
        var address=item.path("address");
        String raw=Problem.nullable(address,"raw_text",500);
        if (raw==null) throw Problem.bad("ADDRESS_REQUIRED");
        var components=db.json.createObjectNode();
        for (String field:List.of("country_code","district","locality","street","house_number","building","entrance","floor","apartment")) {
            String value=Problem.nullable(address,field,120);
            if (value!=null) components.put(field,value);
        }
        var issues=new ArrayList<String>();
        if (!"MD".equals(components.path("country_code").asText("MD"))) issues.add("OUT_OF_SERVICE_AREA");
        var window=item.path("window");
        LocalTime start=window.isMissingNode()?LocalTime.of(8,0):Problem.time(Problem.text(window,"start",8));
        LocalTime end=window.isMissingNode()?LocalTime.of(18,0):Problem.time(Problem.text(window,"end",8));
        if (!start.isBefore(end)) throw Problem.bad("INVALID_TIME_WINDOW");
        Problem.at(day,start,zone); Problem.at(day,end,zone);
        String rule=item.path("window_rule").asText("service_start");
        if (!Set.of("service_start","service_end").contains(rule)) throw Problem.bad("INVALID_WINDOW_RULE");
        int seconds=item.has("service_seconds")?(int)Problem.integer(item,"service_seconds",0,14400):300;
        Long weight=number(item,"weight_grams",2_000_000_000L);
        Long volume=number(item,"volume_cm3",2_000_000_000L);
        if (weight==null) issues.add("WEIGHT_REQUIRED");
        var cod=item.path("cod");
        Long cash=number(cod,"amount_minor",100_000_000_000L);
        String currency=cash==null?null:Problem.text(cod,"currency",3).toUpperCase(Locale.ROOT);
        if (cash!=null && !currency.matches("[A-Z]{3}")) throw Problem.bad("INVALID_CURRENCY");
        if ((item.path("requires_cod").asBoolean() || !cod.isMissingNode() && !cod.isNull()) && cash==null)
            issues.add("COD_AMOUNT_REQUIRED");
        String status=Problem.text(item,"source_status",150);
        String state=item.path("_eligibility").asText(switch(status) {
            case "ready_for_delivery" -> "ready";
            case "excluded" -> "excluded";
            case "cancelled" -> "cancelled";
            default -> "blocked";
        });
        if (!Set.of("ready","excluded","cancelled","blocked").contains(state)) throw Problem.bad("UNKNOWN_STATUS");
        if ("blocked".equals(state)) issues.add("UNKNOWN_STATUS");
        if ("ready".equals(state) && !issues.isEmpty()) state="blocked";
        JsonNode tags=item.path("tags").isMissingNode()?db.json.createArrayNode():item.path("tags");
        if (!tags.isArray() || tags.size()>20) throw Problem.bad("INVALID_TAGS");
        for (var tag:tags) if (!tag.isTextual() || !tag.asText().matches("[a-z0-9_-]{1,50}")) throw Problem.bad("INVALID_TAGS");
        if (item.has("required") && !item.path("required").isBoolean()) throw Problem.bad("INVALID_REQUIRED");
        return new Delivery(day,raw,components,start,end,rule,seconds,weight,volume,cash,currency,
            Problem.nullable(item,"contact_name",150),Problem.nullable(item,"phone",48),
            Problem.nullable(item,"instructions",500),item.path("required").asBoolean(true),tags,status,state,issues);
    }

    static Long number(JsonNode item,String key,long max) {
        return item.path(key).isMissingNode() || item.path(key).isNull()?null:Problem.integer(item,key,0,max);
    }

    private Map<String,Object> result(String external,String action,String classification,String error,UUID delivery) {
        var result=new LinkedHashMap<String,Object>();
        result.put("source_record_id",external); result.put("result",action); result.put("classification",classification);
        if (error!=null) result.put("code",error);
        if (delivery!=null) result.put("delivery_id",delivery);
        return result;
    }

    private Map<String,Object> sourceResult(String external,String action,String classification,String error,UUID delivery,UUID primary) {
        var result=result(external,action,classification,error,delivery);
        if (primary!=null) result.put("source_primary_id",primary);
        return result;
    }
}

@RestController
@RequestMapping("/v1/import-batches")
class ImportApi {
    private final Db db;
    private final Identity identity;
    private final Imports imports;
    private final Jobs jobs;
    ImportApi(Db db,Identity identity,Imports imports,Jobs jobs) {
        this.db=db; this.identity=identity; this.imports=imports; this.jobs=jobs;
    }

    private record Scope(UUID tenant,UUID connection) {}
    private Scope scope(Principal principal,HttpServletRequest request,UUID connection) {
        if (SecurityConfig.bearerImport(request)) {
            String token=request.getHeader("Authorization").substring(7);
            if (!token.matches("[A-Za-z0-9_-]{43}")) throw Problem.denied();
            var row=db.optional("""
                select tenant_id,id from connections where key_hash=? and provider='API' and status<>'DISABLED'
                """,Db.sha(token)).orElseThrow(Problem::denied);
            return new Scope((UUID)row.get("tenant_id"),(UUID)row.get("id"));
        }
        var actor=identity.current(principal,request);
        actor.require("OWNER","ADMIN","DISPATCHER");
        if (connection!=null) db.one("""
            select id from connections where tenant_id=? and id=? and provider='API' and status<>'DISABLED'
            """,actor.tenant(),connection);
        return new Scope(actor.tenant(),connection);
    }

    @PostMapping ResponseEntity<?> create(Principal p,HttpServletRequest req,@RequestHeader("Idempotency-Key") String key,
        @RequestParam(required=false) UUID connection_id) throws java.io.IOException {
        Jobs.requireKey(key);
        Scope scope=scope(p,req,connection_id);
        if (scope.connection==null) throw Problem.bad("CONNECTION_REQUIRED");
        byte[] bytes=req.getInputStream().readNBytes(2_097_153);
        if (bytes.length>2_097_152) throw new Problem(413,"IMPORT_TOO_LARGE",Map.of());
        JsonNode body;
        try { body=db.json.readTree(bytes); }
        catch (java.io.IOException error) { throw Problem.bad("INVALID_JSON"); }
        if (body==null || !"1.0".equals(body.path("schema_version").asText())) throw Problem.bad("INVALID_SCHEMA_VERSION");
        var items=db.json.createArrayNode();
        for (var item:body.path("items")) {
            if (!item.isObject()) throw Problem.bad("INVALID_RECORD");
            var sanitized=((com.fasterxml.jackson.databind.node.ObjectNode)item).deepCopy();
            sanitized.remove(List.of("_eligibility","_row","_error"));
            items.add(sanitized);
        }
        UUID job=imports.queue(scope.tenant,scope.connection,key,items,false);
        return accepted(job,"import-batches");
    }

    @GetMapping("/{id}") Map<String,Object> get(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        Scope scope=scope(p,req,null);
        if (scope.connection!=null)
            db.one("select id from jobs where tenant_id=? and id=? and kind='IMPORT' and dedupe_key like ?",
                scope.tenant,id,"api:"+scope.connection+":%");
        return jobs.status(scope.tenant,id,"IMPORT");
    }

    static ResponseEntity<?> accepted(UUID id,String collection) {
        var url="/v1/"+collection+"/"+id;
        return ResponseEntity.accepted().location(java.net.URI.create(url)).body(Map.of("job_id",id,"status_url",url));
    }
}
