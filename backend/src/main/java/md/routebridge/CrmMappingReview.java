package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.util.*;

@Component
final class CrmMappingReview {
    private final Db db;
    private final Crm crm;
    private final CrmProfile profile;
    private final Imports imports;

    CrmMappingReview(Db db,Crm crm,CrmProfile profile,Imports imports) {
        this.db=db;
        this.crm=crm;
        this.profile=profile;
        this.imports=imports;
    }

    private record Baseline(CrmProfile.Connection connection,ZoneId zone,String hash) {
        int version() { return Objects.requireNonNullElse(connection.mappingVersion(),0); }
    }

    private Baseline baseline(UUID tenant,UUID id) {
        var source=crm.load(tenant,id,null);
        var metadata=db.one("""
            select t.timezone,c.checked_at from connections c join tenants t on t.id=c.tenant_id
            where c.tenant_id=? and c.id=?
            """,tenant,id);
        ZoneId zone=ZoneId.of(metadata.get("timezone").toString());
        var checked=metadata.get("checked_at");
        String authorized=checked==null?"":Db.instant(checked).toString();
        return new Baseline(source,zone,Db.sha(Objects.toString(source.mappingVersion(),"0")+"\n"+zone+"\n"+authorized));
    }

    Map<String,?> preview(Identity.Actor actor,UUID id,JsonNode request) {
        UUID tenant=actor.tenant();
        var baseline=crm.changeConnection(tenant,id,()->baseline(tenant,id));
        var candidate=mapped(baseline.connection,request);
        var ids=reviewIds(request.path("sample_ids"));
        var schema=profile.discoverSchema(candidate);
        profile.validateSchema(candidate,schema);
        profile.validateStageRules(candidate);
        String schemaHash=db.hash(schema),mappingHash=db.hash(candidate.mapping());
        var samples=new ArrayList<Map<String,?>>();
        if (ids.isEmpty()) {
            for (var row:profile.examples(candidate)) {
                samples.addAll(reviews(candidate,row,baseline.zone));
                if (samples.size()>=30) break;
            }
        } else {
            for (String external:ids) {
                JsonNode row;
                try { row=profile.fetchByIds(candidate,external); }
                catch (Problem failure) {
                    if (failure.status!=404) throw failure;
                    var missing=db.json.createObjectNode().put("source_record_id",external).put("_error","CRM_OBJECT_NOT_VISIBLE");
                    samples.add(result(external,"","",missing,imports.reviewCrm(missing,baseline.zone),List.of(),false));
                    continue;
                }
                samples.addAll(reviews(candidate,row,baseline.zone));
            }
        }
        var counts=new TreeMap<String,Integer>();
        for (var sample:samples) counts.merge(sample.get("classification").toString(),1,Integer::sum);
        var expires=crm.changeConnection(tenant,id,()->{
            if (!baseline(tenant,id).hash.equals(baseline.hash)) throw Problem.conflict("MAPPING_PREVIEW_REQUIRED");
            return Db.instant(db.one("""
                insert into crm_mapping_previews(tenant_id,connection_id,actor_id,baseline_hash,schema_hash,mapping_hash,expires_at)
                values(?,?,?,?,?,?,clock_timestamp()+interval '30 minutes')
                on conflict (tenant_id,connection_id,actor_id) do update set baseline_hash=excluded.baseline_hash,
                    schema_hash=excluded.schema_hash,mapping_hash=excluded.mapping_hash,expires_at=excluded.expires_at
                returning expires_at
                """,tenant,id,actor.user(),baseline.hash,schemaHash,mappingHash).get("expires_at")).toString();
        });
        return Map.of("schema_hash",schemaHash,"mapping_hash",mappingHash,"samples",samples,
            "counts",counts,"timezone",baseline.zone.toString(),"expires_at",expires,
            "scope",ids.isEmpty()?"PIPELINE_SAMPLE":"SELECTED_IDS");
    }

    Map<String,Object> activate(Identity.Actor actor,UUID id,String version,JsonNode request) {
        UUID tenant=actor.tenant();
        var baseline=crm.changeConnection(tenant,id,()->baseline(tenant,id));
        Operations.checkVersion(baseline.version(),version);
        var candidate=mapped(baseline.connection,request);
        String mappingHash=db.hash(candidate.mapping()),schemaHash=request.path("schema_hash").asText();
        if (!mappingHash.equals(request.path("mapping_hash").asText())) throw Problem.conflict("MAPPING_PREVIEW_REQUIRED");
        requireReview(actor,id,baseline,schemaHash,mappingHash);
        var schema=profile.discoverSchema(candidate);
        profile.validateSchema(candidate,schema);
        if (!schemaHash.equals(db.hash(schema))) throw Problem.conflict("MAPPING_PREVIEW_REQUIRED");
        profile.validateStageRules(candidate);
        return crm.changeConnection(tenant,id,()->{
            var current=baseline(tenant,id);
            Operations.checkVersion(current.version(),version);
            requireReview(actor,id,current,schemaHash,mappingHash);
            if (db.optional("""
                select id from jobs where tenant_id=? and kind='CRM_SYNC' and state in ('QUEUED','RUNNING')
                  and payload->>'connection'=? limit 1
                """,tenant,id.toString()).isPresent()) throw Problem.conflict("CRM_SYNC_RUNNING");
            if (CrmProfile.saleShipments(current.connection)!=CrmProfile.saleShipments(candidate) && crm.hasDelivery(tenant,id))
                throw Problem.conflict("BITRIX_SALE_SHIPMENT_MODE_LOCKED");
            int next=current.version()+1;
            db.run("""
                insert into mapping_versions(tenant_id,connection_id,version,rules,schema_hash,actor_id)
                values(?,?,?,cast(? as jsonb),?,?)
                """,tenant,id,next,db.write(candidate.mapping()),schemaHash,actor.user());
            db.run("update connections set last_attempt_at=null,crm_delta_through=null,crm_reconciled_at=null,source_schema_hash=?,qualification='unqualified' where tenant_id=? and id=?",schemaHash,tenant,id);
            db.run("delete from crm_mapping_previews where tenant_id=? and connection_id=?",tenant,id);
            db.audit(tenant,actor.user(),"CRM_MAPPING_ACTIVATED",id,Map.of("version",next));
            return Map.of("id",id,"version",next);
        });
    }

    private void requireReview(Identity.Actor actor,UUID id,Baseline baseline,String schemaHash,String mappingHash) {
        if (db.optional("""
            select 1 as valid from crm_mapping_previews where tenant_id=? and connection_id=? and actor_id=?
                and baseline_hash=? and schema_hash=? and mapping_hash=? and expires_at>clock_timestamp()
            """,actor.tenant(),id,actor.user(),baseline.hash,schemaHash,mappingHash).isEmpty())
            throw Problem.conflict("MAPPING_PREVIEW_REQUIRED");
    }

    @Scheduled(cron="0 13 3 * * *",zone="UTC") void clearExpired() {
        db.run("delete from crm_mapping_previews where expires_at<=clock_timestamp()");
    }

    private CrmProfile.Connection mapped(CrmProfile.Connection source,JsonNode request) {
        var mapping=profile.verifyMapping(request.path("mapping"),source.provider(),source.bitrixSource());
        return source.withMapping(mapping);
    }

    private static Set<String> reviewIds(JsonNode input) {
        if (input.isMissingNode()) return Set.of();
        if (!input.isArray() || input.size()>12) throw Problem.bad("INVALID_CRM_SAMPLE_IDS");
        var result=new LinkedHashSet<String>();
        for (var id:input) {
            if (!id.isTextual() || !id.textValue().matches("[1-9][0-9]{0,17}") || !result.add(id.textValue()))
                throw Problem.bad("INVALID_CRM_SAMPLE_IDS");
        }
        return result;
    }

    private List<Map<String,?>> reviews(CrmProfile.Connection candidate,JsonNode example,ZoneId zone) {
        return profile.prepareSamples(candidate,example).stream().<Map<String,?>>map(row->review(candidate,row,zone)).toList();
    }

    private Map<String,?> review(CrmProfile.Connection candidate,JsonNode row,ZoneId zone) {
        JsonNode item=profile.sample(candidate,row,candidate.mapping().path("read_products").asBoolean()||
            candidate.mapping().path("use_company").asBoolean()||candidate.mapping().path("use_contact_name").asBoolean(),zone);
        ((com.fasterxml.jackson.databind.node.ObjectNode)item).remove(FieldProvenance.INTERNAL);
        var validation=imports.reviewCrm(item,zone);
        boolean bitrix=CrmProfile.bitrix(candidate);
        String pipeline=row.path(bitrix?"categoryId":"pipeline_id").asText("");
        String status=row.path(bitrix?"stageId":"status_id").asText("");
        var fields=new ArrayList<Map<String,?>>();
        boolean deferredPhone="ready".equals(item.path("_eligibility").asText()) && !item.has("phone")
            && candidate.mapping().path("use_primary_contact").asBoolean();
        if (pipeline.equals(candidate.mapping().path("pipeline").asText())
            && !Set.of("cancelled","excluded").contains(validation.classification())) {
            candidate.mapping().path("fields").fields().forEachRemaining(field->{
                String key=field.getKey(),source=field.getValue().asText();
                fields.add(Map.of("key",key,"source_field",source,
                    "source_value",boundedValue(profile.rawField(candidate,row,source)),
                    "normalized_value",boundedValue(item.at(normalizedPath(key))),"transform",transformation(key),
                    "source_unit",candidate.mapping().path("units").path(key).asText("")));
            });
        }
        return result(item.path("source_record_id").asText(),pipeline,item.path("source_status").asText(status),item,validation,fields,deferredPhone);
    }

    private Map<String,?> result(String id,String pipeline,String status,JsonNode normalized,Imports.CrmReview review,
                                  List<Map<String,?>> fields,boolean deferredPhone) {
        return Map.of("source_record_id",id,"source_pipeline",pipeline,"source_status",status,"normalized",normalized,
            "classification",review.classification(),"issues",review.issues(),"defaults",review.defaults(),"fields",fields,
            "phone_checked_on_sync",deferredPhone);
    }

    private static String normalizedPath(String key) {
        return switch (key) {
            case "date" -> "/delivery_date";
            case "address" -> "/address/raw_text";
            case "locality","street","house_number" -> "/address/"+key;
            case "window_start" -> "/window/start";
            case "window_end" -> "/window/end";
            case "recipient_company" -> "/recipient/company";
            case "cod_minor" -> "/cod/amount_minor";
            default -> "/"+key;
        };
    }

    private static String transformation(String key) {
        return switch (key) {
            case "date" -> "DELIVERY_DATE";
            case "weight_grams","volume_cm3","service_seconds","cod_minor" -> "INTEGER";
            case "window_start","window_end" -> "LOCAL_TIME";
            default -> "TRIM_TEXT";
        };
    }

    private JsonNode boundedValue(JsonNode value) {
        if (value.isArray()) {
            var shown=db.json.createArrayNode();
            for (int i=0;i<Math.min(value.size(),4);i++) shown.add(scalar(value.path(i)));
            return shown;
        }
        return scalar(value);
    }

    private JsonNode scalar(JsonNode value) {
        if (value.isTextual() && value.textValue().length()>500)
            return db.json.getNodeFactory().textNode(value.textValue().substring(0,500)+"…");
        return value.isTextual() || value.isNumber() || value.isBoolean()?value:db.json.nullNode();
    }
}
