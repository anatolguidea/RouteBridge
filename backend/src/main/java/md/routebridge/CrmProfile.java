package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

@Component
final class CrmProfile {
    record Connection(UUID tenant,UUID id,String provider,String host,String encrypted,JsonNode mapping,Integer mappingVersion) {}
    record Page(List<JsonNode> items,Integer next) {}
    record CatalogOption(String id,String name) {}
    private record AmoAccess(String token,String integration) {}
    private static final Pattern PIPELINE_ID=Pattern.compile("0|[1-9][0-9]{0,17}");
    static final Set<String> FIELDS=Set.of("address","date","weight_grams","volume_cm3","phone","contact_name",
        "locality","street","house_number","window_start","window_end","service_seconds","cod_minor","instructions");
    private final Db db;
    private final CrmTransport transport;
    CrmProfile(Db db,CrmTransport transport) { this.db=db;this.transport=transport; }

    JsonNode schema(Connection connection) {
        if (bitrix(connection)) {
            var fields=bitrix(connection,"crm.item.fields",Map.of("entityTypeId",2)).path("result").path("fields");
            if (!fields.isObject() || fields.isEmpty()) throw Problem.bad("CRM_SCHEMA_NOT_AVAILABLE");
            return fields;
        }
        var fields=db.json.createArrayNode();
        for (int page=1;page<=40;page++) {
            var response=amo(connection,"GET","/api/v4/leads/custom_fields?limit=100&page="+page,null);
            var items=response.path("_embedded").path("custom_fields");
            if (!items.isArray() && !response.isNull()) throw Problem.bad("CRM_SCHEMA_NOT_AVAILABLE");
            items.forEach(fields::add);
            if (!response.path("_links").has("next")) return fields;
        }
        throw Problem.bad("CRM_SCHEMA_PAGE_LIMIT");
    }

    List<CatalogOption> pipelines(Connection c) {
        if (bitrix(c)) {
            return catalog(bitrixCatalog(c,"crm.category.list",Map.of("entityTypeId",2),"/result/categories"),
                "id","name","sort",true);
        }
        var response=amo(c,"GET","/api/v4/leads/pipelines",null);
        if (response.isNull()) return List.of();
        return catalog(catalogRows(response.path("_embedded").path("pipelines")),"id","name","sort",true);
    }

    List<CatalogOption> stages(Connection c,String pipeline) {
        if (!PIPELINE_ID.matcher(pipeline).matches()) throw Problem.bad("INVALID_CRM_PIPELINE");
        if (bitrix(c)) {
            String entity=pipeline.equals("0")?"DEAL_STAGE":"DEAL_STAGE_"+pipeline;
            var request=Map.of("order",Map.of("SORT","ASC"),"filter",Map.of("ENTITY_ID",entity));
            var rows=bitrixCatalog(c,"crm.status.list",request,"/result");
            for (var row:rows) {
                if (!entity.equals(row.path("ENTITY_ID").asText())) throw Problem.unavailable("CRM_CATALOG_INVALID");
            }
            return catalog(rows,"STATUS_ID","NAME","SORT",false);
        }
        var response=amo(c,"GET","/api/v4/leads/pipelines/"+pipeline,null);
        if (response.isNull()) throw Problem.missing("CRM_PIPELINE_NOT_VISIBLE");
        if (!pipeline.equals(response.path("id").asText())) throw Problem.unavailable("CRM_CATALOG_INVALID");
        var rows=catalogRows(response.path("_embedded").path("statuses"));
        for (var row:rows) {
            if (!pipeline.equals(row.path("pipeline_id").asText())) throw Problem.unavailable("CRM_CATALOG_INVALID");
        }
        return catalog(rows,"id","name","sort",true);
    }

    private List<JsonNode> bitrixCatalog(Connection c,String method,Map<String,?> params,String pointer) {
        var records=new ArrayList<JsonNode>();
        var request=new HashMap<String,Object>(params);
        int start=0;
        for (int page=0;page<40;page++) {
            request.put("start",start);
            var response=bitrix(c,method,request);
            records.addAll(catalogRows(response.at(pointer)));
            Integer cursor=bitrixNext(response,start);
            if (cursor==null) return records;
            start=cursor;
        }
        throw Problem.bad("CRM_CATALOG_PAGE_LIMIT");
    }

    private static List<JsonNode> catalogRows(JsonNode rows) {
        if (!rows.isArray()) throw Problem.unavailable("CRM_CATALOG_INVALID");
        return list(rows);
    }

    private static Integer bitrixNext(JsonNode response,int start) {
        var next=response.path("next");
        if (next.isMissingNode() || next.isNull()) return null;
        if (next.isIntegralNumber() && next.canConvertToInt() && next.intValue()>start) return next.intValue();
        if (next.isTextual() && next.textValue().matches("[0-9]{1,10}")) {
            long offset=Long.parseLong(next.textValue());
            if (offset>start && offset<=Integer.MAX_VALUE) return (int)offset;
        }
        throw Problem.unavailable("INVALID_BITRIX_CURSOR");
    }

    private static List<CatalogOption> catalog(List<JsonNode> rows,String idKey,String nameKey,String sortKey,boolean numericIds) {
        var ordered=new ArrayList<>(rows);
        ordered.sort(Comparator.comparingInt(row->row.path(sortKey).asInt(Integer.MAX_VALUE)));
        var result=new ArrayList<CatalogOption>();
        var seen=new HashSet<String>();
        for (var row:ordered) {
            String id=row.path(idKey).asText("");
            String name=row.path(nameKey).asText("").strip();
            if (id.isBlank() || id.length()>100 || numericIds && !PIPELINE_ID.matcher(id).matches()
                || name.isEmpty() || !row.path(nameKey).isTextual() || !seen.add(id))
                throw Problem.unavailable("CRM_CATALOG_INVALID");
            result.add(new CatalogOption(id,name));
        }
        return result;
    }

    void validateStageRules(Connection c) {
        if (!c.mapping.path("verify_stage_catalog").asBoolean()) return;
        var available=new HashSet<String>();
        for (var stage:stages(c,c.mapping.path("pipeline").asText())) available.add(stage.id());
        for (String rule:List.of("ready_statuses","cancel_statuses")) {
            for (var status:c.mapping.path(rule)) {
                if (!available.contains(status.asText()))
                    throw new Problem(409,"CRM_MAPPING_STAGE_MISSING",Map.of("stage_id",status.asText()));
            }
        }
    }

    void validateSchema(Connection c,JsonNode schema) {
        var available=new HashMap<String,JsonNode>();
        if (bitrix(c)) schema.fields().forEachRemaining(field->available.put(field.getKey(),field.getValue()));
        else schema.forEach(field->available.put(field.path("id").asText(),field));
        c.mapping.path("fields").fields().forEachRemaining(rule->{
            String field=rule.getValue().asText();
            if (!available.containsKey(field) && !(field.equals("name") && !bitrix(c)))
                throw Problem.bad("CRM_MAPPING_FIELD_MISSING");
        });
        if (c.mapping.has("result_field")) {
            JsonNode field=available.get(c.mapping.path("result_field").asText());
            if (field==null || !Set.of("text","textarea","string").contains(field.path("type").asText())
                || field.path("isMultiple").asBoolean() || field.path("isReadOnly").asBoolean())
                throw Problem.bad("CRM_PROJECTION_FIELD_NOT_WRITABLE");
        }
    }

    String account(Connection connection) {
        if (bitrix(connection)) {
            schema(connection);
            return connection.host;
        }
        var access=access(transport.open(connection.id,connection.encrypted));
        JsonNode account=transport.call(connection.provider,connection.host,"GET","/api/v4/account",null,
            access.token(),access.integration());
        if (!account.path("id").isIntegralNumber()) throw Problem.bad("CRM_ACCOUNT_NOT_VERIFIED");
        return account.path("id").asText();
    }

    JsonNode exchangeAmoCode(String host,JsonNode input) {
        var credentials=db.json.createObjectNode();
        for (String field:List.of("client_id","client_secret","redirect_uri"))
            credentials.put(field,Problem.text(input,field,8192));
        var request=credentials.deepCopy().put("grant_type","authorization_code")
            .put("code",Problem.text(input,"authorization_code",8192));
        JsonNode tokens;
        try {
            tokens=transport.call("AMOCRM",host,"POST","/oauth2/access_token",request,null,
                credentials.path("client_id").asText());
        } catch (Problem error) {
            if (error.status==400 || error.status==401) throw Problem.bad("CRM_OAUTH_CODE_REJECTED");
            throw error;
        }
        return credentials.put("access_token",Problem.text(tokens,"access_token",8192))
            .put("refresh_token",Problem.text(tokens,"refresh_token",8192));
    }

    Page page(Connection connection,int cursor) {
        return page(connection,cursor,null);
    }

    List<JsonNode> examples(Connection connection) {
        String pipeline=connection.mapping.path("pipeline").asText();
        return page(connection,0,pipeline).items().stream().limit(30).toList();
    }

    private Page page(Connection connection,int cursor,String pipeline) {
        if (bitrix(connection)) {
            var select=new LinkedHashSet<>(List.of("id","stageId","categoryId","updatedTime","title","contactId"));
            connection.mapping.path("fields").elements().forEachRemaining(field->select.add(field.asText()));
            var request=new LinkedHashMap<String,Object>(Map.of("entityTypeId",2,"select",select,"order",Map.of("id","ASC"),"start",cursor));
            if (pipeline!=null) request.put("filter",Map.of("=categoryId",Long.parseLong(pipeline)));
            JsonNode data=bitrix(connection,"crm.item.list",request);
            JsonNode items=data.path("result").path("items");
            if (!items.isArray()) throw Problem.unavailable("INVALID_BITRIX_PAGE");
            return new Page(list(items),bitrixNext(data,cursor));
        }
        int page=Math.max(1,cursor);
        String filter=pipeline==null?"":"&filter%5Bpipeline_id%5D%5B0%5D="+pipeline;
        JsonNode response=amo(connection,"GET","/api/v4/leads?limit=100&order%5Bid%5D=asc&with=contacts&page="+page+filter,null);
        JsonNode items=response.path("_embedded").path("leads");
        if (!items.isArray() && !response.isNull()) throw Problem.unavailable("INVALID_AMOCRM_PAGE");
        return new Page(list(items),response.path("_links").has("next")?page+1:null);
    }

    JsonNode get(Connection connection,String id) {
        long key=numericId(id);
        JsonNode item=bitrix(connection)
            ? bitrix(connection,"crm.item.get",Map.of("entityTypeId",2,"id",key)).path("result").path("item")
            : amo(connection,"GET","/api/v4/leads/"+key+"?with=contacts",null);
        if (!bitrix(connection) && item.isNull()) throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
        if (!id.equals(item.path("id").asText())) throw Problem.unavailable("CRM_OBJECT_ID_MISMATCH");
        return item;
    }

    JsonNode sample(Connection connection,JsonNode record,boolean resolveContact,ZoneId zone) {
        String id=record.path("id").asText("");
        var result=db.json.createObjectNode().put("source_record_id",id).put("delivery_key","main")
            .put("operation","upsert").put("mode","full_snapshot");
        try {
            numericId(id);
            JsonNode mapping=connection.mapping;
            String status=record.path(bitrix(connection)?"stageId":"status_id").asText("");
            String pipeline=record.path(bitrix(connection)?"categoryId":"pipeline_id").asText("");
            if (status.isBlank() || pipeline.isBlank()) throw Problem.bad("CRM_STATUS_UNKNOWN");
            String updated=bitrix(connection)?record.path("updatedTime").asText(""):
                record.path("updated_at").canConvertToLong()?Instant.ofEpochSecond(record.path("updated_at").asLong()).toString():"";
            if (!updated.isBlank()) result.put("source_updated_at",updated);
            boolean pipelineMatches=mapping.path("pipeline").asText("").equals(pipeline);
            if (pipelineMatches && has(mapping.path("cancel_statuses"),status))
                return result.put("operation","cancel");
            boolean ready=pipelineMatches && has(mapping.path("ready_statuses"),status);
            if (!ready) return result.put("_eligibility","excluded").put("source_status",status);
            result.put("_eligibility","ready").put("source_status",status);
            var fields=mapping.path("fields");
            result.put("delivery_date",field(connection,record,fields,"date",zone).replaceFirst("T.*$",""));
            var address=result.putObject("address").put("country_code","MD").put("raw_text",field(connection,record,fields,"address",zone));
            for (String name:List.of("locality","street","house_number")) {
                String value=field(connection,record,fields,name,zone);
                if (!value.isBlank()) address.put(name,value);
            }
            for (String field:List.of("weight_grams","volume_cm3","service_seconds","cod_minor")) {
                String value=field(connection,record,fields,field,zone);
                if (value.isBlank()) continue;
                long valueLong=new BigDecimal(value.replace(',','.')).longValueExact();
                if (field.equals("cod_minor")) result.putObject("cod").put("amount_minor",valueLong)
                    .put("currency",mapping.path("currency").asText("MDL"));
                else result.put(field,valueLong);
            }
            String start=field(connection,record,fields,"window_start",zone),end=field(connection,record,fields,"window_end",zone);
            if (!start.isBlank() || !end.isBlank()) result.putObject("window").put("start",start).put("end",end);
            for (String field:List.of("phone","contact_name","instructions")) {
                String value=field(connection,record,fields,field,zone);
                if (!value.isBlank()) result.put(field,value);
            }
            if (resolveContact && mapping.path("use_primary_contact").asBoolean() && !result.has("phone")) {
                var phone=primaryPhone(connection,record);
                if (phone!=null) result.put("phone",phone);
            }
        } catch (Problem error) {
            if (error.status>=500 || error.status==429 || error.status>=401 && error.status<=403) throw error;
            result.put("_error",error.getMessage());
        } catch (java.time.DateTimeException error) {
            result.put("_error","INVALID_CRM_DATE");
        } catch (IllegalArgumentException | ArithmeticException error) {
            result.put("_error","CRM_INVALID_MAPPED_NUMBER");
        }
        return result;
    }

    private String primaryPhone(Connection c,JsonNode record) {
        JsonNode values;
        if (bitrix(c)) {
            long id=record.path("contactId").asLong();
            if (id<=0) return null;
            values=bitrix(c,"crm.contact.get",Map.of("id",id)).path("result").path("PHONE");
            if (values.size()==1) return values.path(0).path("VALUE").asText(null);
        } else {
            long id=0;
            var contacts=record.path("_embedded").path("contacts");
            for (JsonNode contact:contacts) if (contact.path("is_main").asBoolean()) id=contact.path("id").asLong();
            if (id==0 && contacts.size()==1) id=contacts.path(0).path("id").asLong();
            if (id<=0) return null;
            var contact=amo(c,"GET","/api/v4/contacts/"+id,null);
            for (JsonNode field:contact.path("custom_fields_values")) {
                if ("PHONE".equals(field.path("field_code").asText())) {
                    values=field.path("values");
                    if (values.size()==1) return values.path(0).path("value").asText(null);
                }
            }
        }
        return null;
    }

    JsonNode rawField(Connection connection,JsonNode record,String key) {
        JsonNode value=record.path(key);
        if (!bitrix(connection) && key.matches("[0-9]{1,18}")) {
            for (JsonNode custom:record.path("custom_fields_values")) if (custom.path("field_id").asText().equals(key)) {
                JsonNode values=custom.path("values");
                if (values.size()<=1) return values.path(0).path("value");
                var items=db.json.createArrayNode();
                for (int i=0;i<Math.min(4,values.size());i++) items.add(values.path(i).path("value"));
                return items;
            }
        }
        return value;
    }

    private String field(Connection connection,JsonNode record,JsonNode fields,String field,ZoneId zone) {
        String key=fields.path(field).asText("");
        if (key.isBlank()) return "";
        JsonNode value=singleValue(rawField(connection,record,key));
        if (bitrix(connection) || !field.equals("date") || !value.isIntegralNumber()) return value.asText("").strip();
        return Instant.ofEpochSecond(value.asLong()).atZone(zone).toLocalDate().toString();
    }

    private static JsonNode singleValue(JsonNode value) {
        if (value.isArray()) {
            if (value.size()>1) throw Problem.bad("CRM_MULTIPLE_VALUES");
            return value.path(0);
        }
        return value;
    }

    boolean project(Connection c,String field,String external,String value,BooleanSupplier pending) {
        long id=numericId(external);
        var existing=get(c,external);
        if (!pending.getAsBoolean()) return false;
        if (value.equals(singleValue(rawField(c,existing,field)).asText("").strip())) return true;
        if (bitrix(c)) bitrix(c,"crm.item.update",Map.of("entityTypeId",2,"id",id,"fields",Map.of(field,value)));
        else amo(c,"PATCH","/api/v4/leads/"+id,db.tree(Map.of("custom_fields_values",
            List.of(Map.of("field_id",Long.parseLong(field),"values",List.of(Map.of("value",value)))))));
        if (!pending.getAsBoolean()) return false;
        if (!value.equals(singleValue(rawField(c,get(c,external),field)).asText("").strip()))
            throw Problem.unavailable("CRM_PROJECTION_UNCONFIRMED");
        return true;
    }

    JsonNode verifyMapping(JsonNode input,String provider) {
        if (!input.isObject()) throw Problem.bad("INVALID_MAPPING");
        String pipeline=Problem.text(input,"pipeline",18);
        if (!PIPELINE_ID.matcher(pipeline).matches()) throw Problem.bad("INVALID_CRM_PIPELINE");
        var mapping=db.json.createObjectNode().put("pipeline",pipeline);
        for (String field:List.of("ready_statuses","cancel_statuses")) {
            JsonNode statuses=input.path(field);
            if (!statuses.isArray() || statuses.size()>25 || field.equals("ready_statuses") && statuses.isEmpty())
                throw Problem.bad("INVALID_STATUS_RULE");
            var output=mapping.putArray(field);
            var seen=new HashSet<String>();
            for (JsonNode status:statuses) {
                String value=status.asText();
                if (!status.isTextual() || value.isBlank() || value.length()>100 || !seen.add(value))
                    throw Problem.bad("INVALID_STATUS_RULE");
                if (field.equals("cancel_statuses") && has(mapping.path("ready_statuses"),value)) throw Problem.bad("INVALID_STATUS_RULE");
                output.add(value);
            }
        }
        JsonNode fields=input.path("fields");
        if (!fields.isObject() || !fields.has("address") || !fields.has("date")) throw Problem.bad("REQUIRED_MAPPING");
        ObjectNode accepted=mapping.putObject("fields");
        boolean bitrix="BITRIX24".equals(provider);
        fields.fields().forEachRemaining(rule->{
            String name=rule.getValue().asText();
            if (!FIELDS.contains(rule.getKey()) || !(bitrix?name.matches("[A-Za-z][A-Za-z0-9_]{0,99}"):
                name.matches("[0-9]{1,18}|name"))) throw Problem.bad("INVALID_FIELD_MAPPING");
            accepted.put(rule.getKey(),name);
        });
        mapping.put("use_primary_contact",input.path("use_primary_contact").asBoolean());
        if (input.has("verify_stage_catalog")) {
            var verify=input.path("verify_stage_catalog");
            if (!verify.isBoolean()) throw Problem.bad("INVALID_MAPPING");
            if (verify.booleanValue()) mapping.put("verify_stage_catalog",true);
        }
        String projected=Problem.nullable(input,"result_field",100);
        if (projected!=null) {
            if (!(bitrix?projected.matches("ufCrm[A-Za-z0-9_]{1,80}"):projected.matches("[0-9]{1,18}")))
                throw Problem.bad("INVALID_CRM_PROJECTION_FIELD");
            for (JsonNode value:accepted) if (value.asText().equals(projected)) throw Problem.bad("CRM_FIELD_AUTHORITY_CONFLICT");
            mapping.put("result_field",projected);
        }
        String currency=input.path("currency").asText("MDL");
        if (!currency.matches("[A-Z]{3}")) throw Problem.bad("INVALID_CURRENCY");
        return mapping.put("currency",currency);
    }

    private JsonNode bitrix(Connection c,String method,Object params) {
        JsonNode credential=transport.open(c.id,c.encrypted);
        String secret=Problem.text(credential,"webhook",260);
        if (!Pattern.matches("[1-9][0-9]{0,17}/[A-Za-z0-9]{8,150}",secret)) throw Problem.bad("INVALID_BITRIX_CREDENTIAL");
        return transport.call(c.provider,c.host,"POST","/rest/"+secret+"/"+method+".json",db.tree(params),null);
    }

    private JsonNode amo(Connection c,String method,String path,JsonNode body) {
        var row=db.optional("select credential from connections where tenant_id=? and id=? and status<>'DISABLED'",c.tenant,c.id)
            .orElseThrow(()->Problem.missing("RESOURCE_NOT_FOUND"));
        var access=access(transport.open(c.id,row.get("credential").toString()));
        try { return transport.call(c.provider,c.host,method,path,body,access.token(),access.integration()); }
        catch (Problem error) {
            if (error.status!=401) throw error;
            // The provider has already rotated the refresh token even if the calling job later rolls back.
            var replacement=db.independent(()->refresh(c,access.token()));
            return transport.call(c.provider,c.host,method,path,body,replacement.token(),replacement.integration());
        }
    }

    private AmoAccess refresh(Connection c,String previous) {
        var row=db.optional("select credential from connections where tenant_id=? and id=? and status<>'DISABLED' for update",c.tenant,c.id);
        if (row.isEmpty()) throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
        var credentials=(ObjectNode)transport.open(c.id,row.get().get("credential").toString());
        var current=access(credentials);
        if (!current.token().equals(previous)) return current;
        if (!credentials.hasNonNull("refresh_token")) throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
        try {
            var request=db.json.createObjectNode().put("grant_type","refresh_token");
            for (String field:List.of("client_id","client_secret","refresh_token","redirect_uri"))
                request.put(field,Problem.text(credentials,field,8192));
            var result=transport.call(c.provider,c.host,"POST","/oauth2/access_token",request,null,current.integration());
            credentials.put("access_token",Problem.text(result,"access_token",8192));
            credentials.put("refresh_token",Problem.text(result,"refresh_token",8192));
            db.run("update connections set credential=? where tenant_id=? and id=?",transport.seal(c.id,credentials),c.tenant,c.id);
            return access(credentials);
        } catch (Problem error) {
            if (error.status>=500 || error.status==429 || error.status==402) throw error;
            throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
        }
    }

    private static AmoAccess access(JsonNode credentials) {
        return new AmoAccess(Problem.text(credentials,"access_token",8192),credentials.path("client_id").asText(null));
    }

    static boolean bitrix(Connection c) { return "BITRIX24".equals(c.provider); }
    private static boolean has(JsonNode values,String expected) {
        for (JsonNode value:values) if (value.asText().equals(expected)) return true;
        return false;
    }
    private static List<JsonNode> list(JsonNode items) {
        var list=new ArrayList<JsonNode>();
        items.forEach(list::add);
        return list;
    }
    private static long numericId(String id) {
        if (!id.matches("[1-9][0-9]{0,17}")) throw Problem.bad("INVALID_CRM_OBJECT_ID");
        return Long.parseLong(id);
    }
}
