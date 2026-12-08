package md.routebridge;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.ZoneId;
import java.util.*;

@Component
final class JsonSources {
    static final String PROFILE="generic-json-http-v1";
    private static final Set<String> REQUIRED=Set.of("source_record_id","source_revision","source_updated_at","delivery_date");
    private static final List<String> DIMENSIONS=List.of("length_mm","width_mm","height_mm");
    private static final Set<String> FIELDS=Set.of("source_record_id","source_revision","source_updated_at","delivery_key","delivery_date",
        "address","locality","district","street","house_number","building","entrance","floor","apartment","country_code","contact_name",
        "phone","instructions","recipient_company","recipient_role","order_number","source_url","weight_grams","volume_cm3",
        "length_mm","width_mm","height_mm",
        "package_category","cod_minor","currency","source_status","operation","window_start","window_end","window_rule",
        "service_seconds","activity_type","pickup_delivery_key","required");
    private static final Set<String> LINE_REQUIRED=Set.of("line_id","name","quantity","unit");
    private static final Set<String> LINE_FIELDS=Set.of("line_id","name","quantity","unit","allocated_quantity","sku",
        "package_count","weight_grams","volume_cm3","length_mm","width_mm","height_mm");
    private static final Set<String> MEASUREMENTS=Set.of("weight_grams","volume_cm3","cod_minor","length_mm","width_mm","height_mm");
    private static final Set<String> LINE_MEASUREMENTS=Set.of("package_count","weight_grams","volume_cm3","length_mm","width_mm","height_mm");
    private final Db db;
    private final Imports imports;
    private record Converted(ArrayNode items,ArrayNode origins) {}

    JsonSources(Db db,Imports imports) {
        this.db=db;this.imports=imports;
    }

    boolean registered(UUID tenant,UUID source) {
        var row=db.one("select adapter_profile from connections where tenant_id=? and id=? and status<>'DISABLED'",tenant,source);
        return PROFILE.equals(row.get("adapter_profile"));
    }

    private void require(UUID tenant,UUID source) {
        if (!registered(tenant,source)) throw Problem.missing("RESOURCE_NOT_FOUND");
    }

    Map<String,?> current(UUID tenant,UUID source) {
        require(tenant,source);
        return db.optional("""
            select version,rules,schema_hash from mapping_versions where tenant_id=? and connection_id=?
            order by version desc limit 1
            """,tenant,source).<Map<String,?>>map(row->Map.of("version",row.get("version"),"mapping",db.read(row.get("rules")),
                "schema_fingerprint",row.get("schema_hash"))).orElseGet(()->Map.of("version",0));
    }

    Map<String,?> update(Identity.Actor actor,UUID source,String expected,JsonNode body) {
        var mapping=rules(body.path("mapping"));
        String hash=db.hash(mapping);
        return db.locked(actor.tenant(),()->{
            var prior=current(actor.tenant(),source);
            Operations.checkVersion(prior.get("version"),expected);
            if (hash.equals(prior.get("schema_fingerprint"))) return prior;
            int version=((Number)prior.get("version")).intValue()+1;
            db.run("""
                insert into mapping_versions(tenant_id,connection_id,version,rules,schema_hash,actor_id)
                values(?,?,?,cast(? as jsonb),?,?)
                """,actor.tenant(),source,version,db.write(mapping),hash,actor.user());
            db.run("""
                update connections set source_schema_hash=?,qualification='unqualified' where tenant_id=? and id=?
                """,hash,actor.tenant(),source);
            db.audit(actor.tenant(),actor.user(),"HTTP_SOURCE_MAPPING_UPDATED",source,Map.of("version",version));
            return Map.of("version",version,"mapping",mapping,"schema_fingerprint",hash);
        });
    }

    Map<String,?> preview(Identity.Actor actor,UUID source,JsonNode batch) {
        require(actor.tenant(),source);
        var mapping=rules(batch.path("mapping"));
        var samples=convert(batch.path("records"),mapping,12);
        var rows=new ArrayList<Map<String,?>>();
        for (int i=0;i<samples.items.size();i++) {
            var item=samples.items.get(i);
            var result=imports.reviewCrm(item,actor.zone());
            rows.add(Map.of("record",item,"classification",result.classification(),"issues",result.issues(),
                "field_provenance",samples.origins.get(i)));
        }
        return Map.of("samples",rows,"preview_fingerprint",db.hash(mapping));
    }

    UUID queue(UUID tenant,UUID source,String key,JsonNode body) {
        int version=(int)Problem.integer(body,"mapping_version",1,Integer.MAX_VALUE);
        return db.locked(tenant,()->{
            require(tenant,source);
            int active=((Number)current(tenant,source).get("version")).intValue();
            if (active!=version && db.optional("""
                select id from jobs where tenant_id=? and kind='IMPORT' and dedupe_key=?
                """,tenant,"api:"+source+":"+key).isEmpty())
                throw Problem.conflict("SOURCE_MAPPING_CHANGED");
            var row=db.optional("""
                select rules from mapping_versions where tenant_id=? and connection_id=? and version=?
                """,tenant,source,version).orElseThrow(()->Problem.conflict("SOURCE_MAPPING_CHANGED"));
            var converted=convert(body.path("records"),db.read(row.get("rules")),500);
            return imports.queue(tenant,source,key,converted.items,false,version,converted.origins);
        });
    }

    private ObjectNode rules(JsonNode body) {
        if (!body.isObject()) throw Problem.bad("INVALID_MAPPING");
        var normalized=db.json.createObjectNode();
        var fields=paths(body.path("fields"),FIELDS,REQUIRED);
        if (!fields.has("address") && !(fields.has("locality") && fields.has("street"))) throw Problem.bad("REQUIRED_MAPPING");
        requireCompleteDimensions(fields);
        normalized.set("fields",fields);
        var constants=body.path("defaults");
        if (!constants.isMissingNode()) {
            if (!constants.isObject()) throw Problem.bad("INVALID_MAPPING");
            var output=normalized.putObject("defaults");
            for (var pair:constants.properties()) {
                if (!Set.of("source_status","currency","country_code","window_rule","delivery_key","timezone").contains(pair.getKey()))
                    throw Problem.bad("INVALID_MAPPING");
                output.put(pair.getKey(),Problem.text(constants,pair.getKey(),150));
            }
        }
        if (body.has("item_path") || body.has("item_fields")) {
            normalized.put("item_path",pointer(Problem.text(body,"item_path",180)));
            var lineFields=paths(body.path("item_fields"),LINE_FIELDS,LINE_REQUIRED);
            requireCompleteDimensions(lineFields);
            normalized.set("item_fields",lineFields);
        }
        var operations=body.path("operations");
        if (!operations.isMissingNode()) {
            if (!operations.isObject() || operations.isEmpty() || operations.size()>20 || !fields.has("operation"))
                throw Problem.bad("INVALID_MAPPING");
            var output=normalized.putObject("operations");
            for (var entry:operations.properties()) {
                if (!entry.getKey().matches("[\\p{L}\\p{N}][\\p{L}\\p{N}_. -]{0,39}")
                    || !Set.of("upsert","cancel").contains(entry.getValue().asText()))
                    throw Problem.bad("INVALID_MAPPING");
                output.put(entry.getKey(),entry.getValue().asText());
            }
        }
        multipliers(body,normalized,"multipliers",fields,MEASUREMENTS);
        multipliers(body,normalized,"item_multipliers",normalized.path("item_fields"),LINE_MEASUREMENTS);
        return normalized;
    }

    private static void requireCompleteDimensions(JsonNode fields) {
        if (DIMENSIONS.stream().anyMatch(fields::has) && !DIMENSIONS.stream().allMatch(fields::has))
            throw Problem.bad("REQUIRED_MAPPING");
    }

    private static void multipliers(JsonNode body,ObjectNode mapping,String key,JsonNode fields,Set<String> allowed) {
        if (!body.has(key)) return;
        var input=body.path(key);
        if (!input.isObject() || !fields.isObject()) throw Problem.bad("INVALID_MAPPING");
        var output=mapping.putObject(key);
        for (var pair:input.properties()) {
            String field=pair.getKey();
            if (!allowed.contains(field) || !fields.has(field)) throw Problem.bad("INVALID_MAPPING");
            output.put(field,Problem.integer(input,field,1,1_000_000));
        }
    }

    private ObjectNode paths(JsonNode fields,Set<String> names,Set<String> required) {
        if (!fields.isObject() || !required.stream().allMatch(fields::has)) throw Problem.bad("REQUIRED_MAPPING");
        var result=db.json.createObjectNode();
        for (var entry:fields.properties()) {
            if (!names.contains(entry.getKey())) throw Problem.bad("INVALID_FIELD_MAPPING");
            result.put(entry.getKey(),pointer(Problem.text(fields,entry.getKey(),180)));
        }
        return result;
    }

    private static String pointer(String path) {
        // This profile reads JSON properties and array indices through JSON Pointer.
        if (!path.matches("(/(?:[^~/\\p{Cntrl}]|~[01]){1,40}){1,8}")) throw Problem.bad("INVALID_SOURCE_FIELD_PATH");
        JsonPointer.compile(path);
        return path;
    }

    private Converted convert(JsonNode records,JsonNode mapping,int maximum) {
        if (!records.isArray() || records.isEmpty() || records.size()>maximum) throw Problem.bad("INVALID_BATCH_SIZE");
        var output=db.json.createArrayNode();
        var provenance=db.json.createArrayNode();
        int row=0;
        for (JsonNode source:records) {
            row++;
            try {
                var normalized=record(source,mapping).put("_row",row);
                var fields=origins(source,mapping,normalized);
                output.add(normalized);
                provenance.add(fields);
            }
            catch (Problem error) {
                String key=source.at(mapping.path("fields").path("source_record_id").asText()).asText("");
                output.addObject().put("_row",row).put("source_record_id",key.length()>150?"":key).put("_error",error.getMessage());
                provenance.addObject();
            }
        }
        return new Converted(output,provenance);
    }

    private ObjectNode origins(JsonNode source,JsonNode mapping,JsonNode item) {
        var output=db.json.createObjectNode();
        if (!"upsert".equals(item.path("operation").asText())) return output;
        for (var field:mapping.path("fields").properties()) {
            String reference=field.getValue().asText();
            String path=FieldProvenance.path(field.getKey());
            var sourceValue=source.at(reference);
            if (sourceValue.isNull() || sourceValue.isMissingNode() || sourceValue.isTextual() && sourceValue.asText().isBlank()
                || !FieldProvenance.present(item,path)) continue;
            long multiplier=mapping.path("multipliers").path(field.getKey()).asLong(1);
            FieldProvenance.mark(output,path,"JSON_POINTER",reference,"",multiplier);
        }
        if (!output.has("/address/raw_text")) FieldProvenance.mark(output,"/address/raw_text","GENERATED","/address");
        for (String field:List.of("source_status","currency","country_code","window_rule","delivery_key")) {
            String path=FieldProvenance.path(field);
            if (FieldProvenance.present(item,path) && !output.has(path))
                FieldProvenance.mark(output,path,"DEFAULT",mapping.path("defaults").has(field)?"defaults."+field:"");
        }
        if (mapping.has("item_path")) {
            String reference=mapping.path("item_path").asText();
            FieldProvenance.mark(output,"/items","JSON_POINTER",reference);
            for (var field:mapping.path("item_fields").properties()) {
                String path=FieldProvenance.path(field.getKey());
                if (FieldProvenance.anyItemHas(item,field.getKey())) {
                    long multiplier=mapping.path("item_multipliers").path(field.getKey()).asLong(1);
                    FieldProvenance.mark(output,"/items/*"+path,"JSON_POINTER",reference+"/*"+field.getValue().asText(),"",multiplier);
                }
            }
        }
        FieldProvenance.defaults(output,item);
        return output;
    }

    private ObjectNode record(JsonNode source,JsonNode mapping) {
        if (!source.isObject()) throw Problem.bad("INVALID_RECORD");
        var values=db.json.createObjectNode();
        mapping.path("defaults").properties().forEach(pair->values.set(pair.getKey(),pair.getValue()));
        for (var entry:mapping.path("fields").properties()) {
            JsonNode value=source.at(entry.getValue().asText());
            if (value.isMissingNode() || value.isNull()) continue;
            if (!value.isValueNode() || value.isBoolean()&&!Set.of("required").contains(entry.getKey()))
                throw Problem.bad("INVALID_MAPPED_VALUE");
            if (MEASUREMENTS.contains(entry.getKey()) || entry.getKey().equals("source_revision") || entry.getKey().equals("service_seconds")) {
                values.put(entry.getKey(),mappedInteger(value,mapping.path("multipliers").path(entry.getKey()).asLong(1)));
            } else if (entry.getKey().equals("required")) {
                if (!value.isBoolean()) throw Problem.bad("INVALID_REQUIRED");
                values.set(entry.getKey(),value);
            } else {
                if (!value.isTextual() && !value.isIntegralNumber()) throw Problem.bad("INVALID_MAPPED_VALUE");
                values.put(entry.getKey(),value.asText());
            }
        }
        Problem.text(values,"source_record_id",150);
        Problem.integer(values,"source_revision",1,Long.MAX_VALUE);
        Problem.text(values,"source_updated_at",80);
        String operation=values.path("operation").asText("upsert");
        if (values.has("operation") && mapping.has("operations")) operation=mapping.path("operations").path(operation).asText("");
        if (!Set.of("upsert","cancel").contains(operation)) throw Problem.bad("INVALID_OPERATION");
        values.put("operation",operation);
        if (!values.has("delivery_key")) values.put("delivery_key","main");
        if ("cancel".equals(operation)) return values;
        values.put("mode","full_snapshot");
        if (!values.has("source_status")) values.put("source_status","ready_for_delivery");
        String address=Problem.nullable(values,"address",500);
        if (address==null) address=structuredAddress(values);
        var addressFields=values.putObject("address").put("raw_text",address);
        move(values,addressFields,List.of("locality","district","street","house_number","building","entrance","floor","apartment","country_code"));
        dimensions(values);
        if (values.has("recipient_company") || values.has("recipient_role")) {
            var recipient=values.putObject("recipient");
            if (values.has("recipient_company")) recipient.set("company",values.remove("recipient_company"));
            if (values.has("recipient_role")) recipient.set("role",values.remove("recipient_role"));
        }
        if (values.has("window_start") || values.has("window_end")) {
            var window=values.putObject("window");
            window.set("start",values.remove("window_start"));
            window.set("end",values.remove("window_end"));
        }
        if (values.has("cod_minor")) {
            var cod=values.putObject("cod");
            cod.set("amount_minor",values.remove("cod_minor"));
            cod.put("currency",values.path("currency").asText("MDL"));
        }
        values.remove("currency");
        if (mapping.has("item_path")) {
            JsonNode list=source.at(mapping.path("item_path").asText());
            if (!list.isArray() || list.size()>200) throw Problem.bad("INVALID_ORDER_ITEMS");
            var lines=values.putArray("items");
            for (JsonNode input:list) {
                if (!input.isObject()) throw Problem.bad("INVALID_ORDER_ITEMS");
                var line=lines.addObject();
                for (var field:mapping.path("item_fields").properties()) {
                    var value=input.at(field.getValue().asText());
                    if (!value.isMissingNode()&&!value.isNull()) {
                        if (!value.isTextual()&&!value.isNumber()) throw Problem.bad("INVALID_MAPPED_VALUE");
                        if (LINE_MEASUREMENTS.contains(field.getKey())) line.put(field.getKey(),
                            mappedInteger(value,mapping.path("item_multipliers").path(field.getKey()).asLong(1)));
                        else if (Set.of("line_id","sku","name","unit").contains(field.getKey())) line.put(field.getKey(),value.asText());
                        else line.set(field.getKey(),value);
                    }
                }
                dimensions(line);
            }
        }
        return values;
    }

    private static void move(ObjectNode from,ObjectNode to,List<String> fields) {
        for (String field:fields) if (from.has(field)) to.set(field,from.remove(field));
    }

    private static long mappedInteger(JsonNode value,long multiplier) {
        String token=value.asText();
        if (!token.matches("[0-9]{1,19}(?:[.][0-9]{1,6})?")) throw Problem.bad("INVALID_MAPPED_NUMBER");
        try { return new BigDecimal(token).multiply(BigDecimal.valueOf(multiplier)).longValueExact(); }
        catch (ArithmeticException invalid) { throw Problem.bad("INVALID_MAPPED_NUMBER"); }
    }

    private static String structuredAddress(JsonNode values) {
        String locality=Problem.text(values,"locality",120),street=Problem.text(values,"street",120);
        String house=Problem.nullable(values,"house_number",120),district=Problem.nullable(values,"district",120);
        return street+(house==null?"":" "+house)+", "+locality+(district==null?"":", "+district);
    }

    private static void dimensions(ObjectNode values) {
        if (DIMENSIONS.stream().noneMatch(values::has)) return;
        var dimensions=values.putObject("dimensions_mm");
        for (String key:DIMENSIONS) if (values.has(key)) dimensions.set(key.substring(0,key.length()-3),values.remove(key));
    }
}

@RestController
@RequestMapping("/v1/connections/{id}/http-mapping")
final class JsonSourceApi {
    private final Identity identity;
    private final JsonSources sources;

    JsonSourceApi(Identity identity,JsonSources sources) {
        this.identity=identity;this.sources=sources;
    }

    @GetMapping Map<String,?> read(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN");
        return sources.current(actor.tenant(),id);
    }

    @PutMapping Map<String,?> edit(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("If-Match") String expected,@RequestBody JsonNode body) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN");
        return sources.update(actor,id,expected,body);
    }

    @PostMapping("/preview") Map<String,?> preview(Principal p,HttpServletRequest req,@PathVariable UUID id,@RequestBody JsonNode body) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN");
        return sources.preview(actor,id,body);
    }
}
