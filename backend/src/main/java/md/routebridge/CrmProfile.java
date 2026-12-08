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
final class CrmProfile implements SourceAdapter<CrmProfile.Connection,CrmProfile.Page> {
    record Connection(UUID tenant,UUID id,String provider,String host,String encrypted,JsonNode mapping,Integer mappingVersion,
                      BitrixSource bitrixSource) {
        Connection(UUID tenant,UUID id,String provider,String host,String encrypted,JsonNode mapping,Integer mappingVersion) {
            this(tenant,id,provider,host,encrypted,mapping,mappingVersion,
                "BITRIX24".equals(provider)?new BitrixSource(BitrixSource.CLASSIC,2):null);
        }
        Connection withMapping(JsonNode rules) { return new Connection(tenant,id,provider,host,encrypted,rules,mappingVersion,bitrixSource); }
        Connection withCredential(String credential) { return new Connection(tenant,id,provider,host,credential,mapping,mappingVersion,bitrixSource); }
    }
    record Page(List<JsonNode> items,Integer next) {}
    record CatalogOption(String id,String name) {}
    private record AmoAccess(String token,String integration) {}
    private static final Pattern PIPELINE_ID=Pattern.compile("0|[1-9][0-9]{0,17}");
    private static final int BITRIX_PAGE_SIZE=50;
    static final Set<String> FIELDS=Set.of("address","date","weight_grams","volume_cm3","phone","contact_name",
        "locality","street","house_number","window_start","window_end","service_seconds","cod_minor","instructions",
        "order_number","delivery_key","package_category","recipient_company");
    private final Db db;
    private final CrmTransport transport;
    private final BitrixSale sale;
    CrmProfile(Db db,CrmTransport transport) { this.db=db;this.transport=transport;this.sale=new BitrixSale(db.json); }

    public JsonNode discoverSchema(Connection connection) {
        if (bitrixSale(connection)) {
            var parameters=Map.of("filter",Map.of("active","Y"),"select",List.of("id","name","type","active","multiple"));
            var orderProperties=bitrixCatalog(connection,"sale.property.list",parameters,"/result/properties");
            List<JsonNode> shipmentProperties;
            try { shipmentProperties=bitrixCatalog(connection,"sale.shipmentproperty.list",parameters,"/result/properties"); }
            catch (Problem error) {
                if (!"BITRIX_METHOD_UNAVAILABLE".equals(error.getMessage())) throw error;
                shipmentProperties=List.of();
            }
            return sale.schema(orderProperties,shipmentProperties);
        }
        if (bitrixV3(connection)) return bitrixV3Schema(connection);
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

    private JsonNode bitrixV3Schema(Connection c) {
        var fields=db.json.createObjectNode();
        var result=bitrixV3(c,c.bitrixSource.method("field.list"),
            Map.of("select",List.of("name","type","title","multiple","editable","sortable","filterable")));
        for (var row:catalogRows(result.at("/result/items"))) {
            String name=row.path("name").asText("");
            if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,99}") || fields.has(name))
                throw Problem.unavailable("CRM_CATALOG_INVALID");
            var field=fields.putObject(name).put("type",row.path("type").asText(""))
                .put("title",row.path("title").asText(name)).put("isMultiple",row.path("multiple").asBoolean(true))
                .put("isReadOnly",!row.path("editable").asBoolean());
            field.put("filterable",row.path("filterable").asBoolean());
            field.put("sortable",row.path("sortable").asBoolean());
        }
        if (!fields.has("stageId") || !fields.path("id").path("filterable").asBoolean()
            || !fields.path("id").path("sortable").asBoolean()
            || !fields.path("updatedTime").path("filterable").asBoolean()
            || !c.bitrixSource.lead() && !fields.path("categoryId").path("filterable").asBoolean())
            throw Problem.bad("BITRIX_ENTITY_CAPABILITIES_REQUIRED");
        return fields;
    }

    List<CatalogOption> pipelines(Connection c) {
        if (bitrixSale(c)) return List.of(new CatalogOption("0","Bitrix24 Sale"));
        if (bitrixV3(c)) return c.bitrixSource.lead()?List.of(new CatalogOption("0","Lead")):
            catalog(bitrixV3Catalog(c,c.bitrixSource.method("category.list"),Map.of(),40),"id","name","sort",true);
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
        if (bitrixSale(c)) return saleStages(c,pipeline);
        if (bitrixV3(c) && !c.bitrixSource.lead()) {
            var rows=bitrixV3Catalog(c,c.bitrixSource.method("category.stage.list"),
                Map.of("filter",List.of("categoryId","=",Long.parseLong(pipeline))),40);
            for (var row:rows) if (!pipeline.equals(row.path("categoryId").asText()))
                throw Problem.unavailable("CRM_CATALOG_INVALID");
            return catalog(rows,"stageId","name","sort",false);
        }
        if (bitrix(c)) {
            if (c.bitrixSource.lead() && !pipeline.equals("0")) throw Problem.bad("INVALID_CRM_PIPELINE");
            String entity=c.bitrixSource.lead()?"STATUS":pipeline.equals("0")?"DEAL_STAGE":"DEAL_STAGE_"+pipeline;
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

    private List<CatalogOption> saleStages(Connection c,String pipeline) {
        if (!"0".equals(pipeline)) throw Problem.bad("INVALID_CRM_PIPELINE");
        var names=new HashMap<String,String>();
        for (var row:bitrixCatalog(c,"sale.statuslang.list",Map.of("filter",Map.of("lid","en")),"/result/statusLangs")) {
            var id=row.path("statusId").asText("");
            var name=row.path("name").asText("").strip();
            if (!id.isBlank() && !name.isBlank() && "en".equals(row.path("lid").asText())) names.put(id,name);
        }
        var rows=bitrixCatalog(c,"sale.status.list",Map.of("filter",Map.of("type","O")),"/result/statuses");
        var statuses=new ArrayList<JsonNode>();
        for (var status:rows) {
            String id=status.path("id").asText("");
            if (!"O".equals(status.path("type").asText()) || BitrixSale.CANCELLED.equals(id))
                throw Problem.unavailable("CRM_CATALOG_INVALID");
            statuses.add(db.json.createObjectNode().put("id",id).put("name",names.getOrDefault(id,id))
                .put("sort",status.path("sort").asInt(Integer.MAX_VALUE)));
        }
        var result=catalog(statuses,"id","name","sort",false);
        result.add(new CatalogOption(BitrixSale.CANCELLED,"Bitrix24: canceled"));
        return result;
    }

    private List<JsonNode> bitrixV3Catalog(Connection c,String method,Map<String,?> params,int pages) {
        var records=new ArrayList<JsonNode>();
        var request=new HashMap<String,Object>(params);
        for (int page=1;page<=pages;page++) {
            request.put("pagination",Map.of("limit",BITRIX_PAGE_SIZE,"page",page));
            var rows=catalogRows(bitrixV3(c,method,request).at("/result/items"));
            if (rows.size()>BITRIX_PAGE_SIZE) throw Problem.unavailable("CRM_CATALOG_INVALID");
            records.addAll(rows);
            if (rows.size()<BITRIX_PAGE_SIZE) return records;
        }
        throw Problem.bad("CRM_CATALOG_PAGE_LIMIT");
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
        if (!bitrixSale(c) && !c.mapping.path("verify_stage_catalog").asBoolean()) return;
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
        if (bitrixV3(c) && (c.mapping.path("use_primary_contact").asBoolean() && !schema.has("contactId")
            || c.mapping.path("use_company").asBoolean() && !schema.has("companyId")))
            throw Problem.bad("BITRIX_ENTITY_CAPABILITIES_REQUIRED");
    }

    public String probe(Connection connection) {
        if (bitrix(connection)) {
            discoverSchema(connection);
            if (bitrixSale(connection)) {
                saleStages(connection,"0");
                readSnapshot(connection,0);
            } else if (bitrixV3(connection)) {
                var items=bitrixV3(connection,connection.bitrixSource.method("list"),
                    Map.of("select",List.of("id"),"pagination",Map.of("limit",1))).at("/result/items");
                var id=items.path(0).path("id");
                if (!items.isArray() || items.size()>1 || !items.isEmpty() && (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue()<1))
                    throw Problem.unavailable("INVALID_BITRIX_PAGE");
            }
            return connection.host;
        }
        var access=access(transport.open(connection.id,connection.encrypted));
        JsonNode account=transport.call(connection.provider,connection.host,"GET","/api/v4/account",null,
            access.token(),access.integration());
        if (!account.path("id").isIntegralNumber()) throw Problem.bad("CRM_ACCOUNT_NOT_VERIFIED");
        if ("KOMMO".equals(connection.provider) && (account.path("id").asLong()<=0
            || !connection.host.equalsIgnoreCase(account.path("subdomain").asText()+".kommo.com")))
            throw Problem.bad("CRM_ACCOUNT_NOT_VERIFIED");
        return account.path("id").asText();
    }

    JsonNode exchangeOAuthCode(String provider,String host,JsonNode input) {
        var credentials=db.json.createObjectNode();
        for (String field:List.of("client_id","client_secret","redirect_uri"))
            credentials.put(field,Problem.text(input,field,8192));
        var request=credentials.deepCopy().put("grant_type","authorization_code")
            .put("code",Problem.text(input,"authorization_code",8192));
        JsonNode tokens;
        try {
            tokens=transport.call(provider,host,"POST","/oauth2/access_token",request,null,
                credentials.path("client_id").asText());
        } catch (Problem error) {
            if (error.status==400 || error.status==401) throw Problem.bad("CRM_OAUTH_CODE_REJECTED");
            throw error;
        }
        return credentials.put("access_token",Problem.text(tokens,"access_token",8192))
            .put("refresh_token",Problem.text(tokens,"refresh_token",8192));
    }

    public Page readSnapshot(Connection connection,int cursor) {
        return page(connection,cursor,null,null,null);
    }

    public Page readChanges(Connection connection,Instant since,Instant through,int cursor) {
        if (!supportsDelta(connection.provider)) throw Problem.bad("CRM_DELTA_UNAVAILABLE");
        if (through.isBefore(since)) throw Problem.bad("INVALID_CRM_DELTA_WINDOW");
        boolean amoCrm="AMOCRM".equals(connection.provider);
        Page result;
        try {
            result=page(connection,cursor,null,since,through);
        } catch (Problem error) {
            if (amoCrm && Set.of("CRM_REQUEST_REJECTED","CRM_PERMISSION_LOST","CRM_SUBSCRIPTION_EXPIRED").contains(error.getMessage()))
                throw Problem.bad("CRM_DELTA_FILTER_REJECTED");
            throw error;
        }
        if (amoCrm) for (var item:result.items()) {
            var modified=item.path("updated_at");
            if (!modified.isIntegralNumber() || !modified.canConvertToLong()
                || modified.asLong()<since.getEpochSecond() || modified.asLong()>through.getEpochSecond())
                throw Problem.bad("CRM_DELTA_FILTER_REJECTED");
        }
        return result;
    }

    public CrmCallbacks.Signal parseVerifiedCallback(CrmCallbacks.Signal verified) {
        return new CrmCallbacks.Signal(verified.account(),null,List.copyOf(verified.ids()));
    }

    public Map<String,?> health(Connection source) {
        return db.one("""
            select status,last_attempt_at,last_success_at,checked_at from connections where tenant_id=? and id=?
            """,source.tenant,source.id);
    }

    List<JsonNode> examples(Connection connection) {
        String pipeline=connection.mapping.path("pipeline").asText();
        return page(connection,0,pipeline,null,null).items().stream().limit(30).toList();
    }

    private Page page(Connection connection,int cursor,String pipeline,Instant since,Instant through) {
        if (bitrixSale(connection)) return sale.page((method,params)->bitrix(connection,method,params),cursor,since,through);
        if (bitrixV3(connection)) return bitrixV3Page(connection,cursor,pipeline,since,through);
        if (bitrix(connection)) {
            var select=new LinkedHashSet<>(List.of("id","stageId","categoryId","updatedTime","title","contactId","companyId"));
            connection.mapping.path("fields").elements().forEachRemaining(field->select.add(field.asText()));
            var request=new LinkedHashMap<String,Object>(Map.of("entityTypeId",2,"select",select,"order",Map.of("id","ASC"),"start",cursor));
            var filters=new LinkedHashMap<String,Object>();
            if (pipeline!=null) filters.put("=categoryId",Long.parseLong(pipeline));
            if (since!=null) {
                filters.put(">=updatedTime",since.toString());
                filters.put("<=updatedTime",through.toString());
            }
            if (!filters.isEmpty()) request.put("filter",filters);
            JsonNode data=bitrix(connection,"crm.item.list",request);
            JsonNode items=data.path("result").path("items");
            if (!items.isArray()) throw Problem.unavailable("INVALID_BITRIX_PAGE");
            return new Page(list(items),bitrixNext(data,cursor));
        }
        int page=Math.max(1,cursor);
        String filter=pipeline==null?"":"&filter%5Bpipeline_id%5D%5B0%5D="+pipeline;
        if (since!=null) filter+="&filter%5Bupdated_at%5D%5Bfrom%5D="+since.getEpochSecond()
            +"&filter%5Bupdated_at%5D%5Bto%5D="+through.getEpochSecond();
        JsonNode response=amo(connection,"GET","/api/v4/leads?limit=100&order%5Bid%5D=asc&with=contacts&page="+page+filter,null);
        JsonNode items=response.path("_embedded").path("leads");
        if (!items.isArray() && !response.isNull()) throw Problem.unavailable("KOMMO".equals(connection.provider)?"INVALID_KOMMO_PAGE":"INVALID_AMOCRM_PAGE");
        return new Page(list(items),response.path("_links").has("next")?page+1:null);
    }

    private Page bitrixV3Page(Connection c,int cursor,String pipeline,Instant since,Instant through) {
        var filters=new ArrayList<List<?>>();
        if (cursor>0) filters.add(List.of("id",">",cursor));
        if (pipeline!=null && !c.bitrixSource.lead()) filters.add(List.of("categoryId","=",Long.parseLong(pipeline)));
        if (since!=null) {
            filters.add(List.of("updatedTime",">=",since.toString()));
            filters.add(List.of("updatedTime","<=",through.toString()));
        }
        var request=new LinkedHashMap<String,Object>();
        request.put("select",bitrixV3Select(c));
        request.put("order",Map.of("id","ASC"));
        request.put("pagination",Map.of("limit",BITRIX_PAGE_SIZE));
        if (!filters.isEmpty()) request.put("filter",filters);
        var items=bitrixV3(c,c.bitrixSource.method("list"),request).at("/result/items");
        if (!items.isArray() || items.size()>BITRIX_PAGE_SIZE) throw Problem.unavailable("INVALID_BITRIX_PAGE");
        int last=cursor;
        for (var item:items) {
            var id=item.path("id");
            if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue()<=last)
                throw Problem.unavailable("INVALID_BITRIX_CURSOR");
            last=id.intValue();
        }
        return new Page(list(items),items.size()==BITRIX_PAGE_SIZE?last:null);
    }

    private static Set<String> bitrixV3Select(Connection c) {
        var fields=new LinkedHashSet<>(List.of("id","stageId","updatedTime"));
        if (!c.bitrixSource.lead()) fields.add("categoryId");
        if (c.mapping.path("use_primary_contact").asBoolean()) fields.add("contactId");
        if (c.mapping.path("use_company").asBoolean()) fields.add("companyId");
        c.mapping.path("fields").forEach(field->fields.add(field.asText()));
        if (c.mapping.hasNonNull("result_field")) fields.add(c.mapping.path("result_field").asText());
        return fields;
    }

    public JsonNode fetchByIds(Connection connection,String id) {
        long key=numericId(id);
        if (bitrixSale(connection)) return sale.order(bitrix(connection,"sale.order.get",Map.of("id",key)).at("/result/order"),key);
        JsonNode item=bitrixV3(connection)?bitrixV3Get(connection,connection.bitrixSource.method("get"),key,bitrixV3Select(connection)):
            bitrix(connection)
            ? bitrix(connection,"crm.item.get",Map.of("entityTypeId",2,"id",key)).path("result").path("item")
            : amo(connection,"GET","/api/v4/leads/"+key+"?with=contacts",null);
        if (!bitrix(connection) && item.isNull()) throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
        if (!id.equals(item.path("id").asText())) throw Problem.unavailable("CRM_OBJECT_ID_MISMATCH");
        return item;
    }

    JsonNode prepareSample(Connection connection,JsonNode record) {
        if (!bitrixSale(connection) || record.has("shipments")
            || !has(connection.mapping.path("ready_statuses"),record.path("stageId").asText())) return record;
        try { return fetchByIds(connection,record.path("id").asText()); }
        catch (Problem failure) {
            if (failure.status!=404) throw failure;
            return ((ObjectNode)record.deepCopy()).put("stageId","").put("read_error","CRM_OBJECT_NOT_VISIBLE");
        }
    }

    List<JsonNode> prepareSamples(Connection connection,JsonNode example) {
        var order=prepareSample(connection,example);
        if (!saleShipments(connection) || order.has("read_error")
            || !has(connection.mapping.path("ready_statuses"),order.path("stageId").asText())) return List.of(order);
        try {
            var shipments=sale.shipmentRows(order,connection.mapping);
            var fields=connection.mapping.path("fields");
            var mapped=new HashSet<String>();
            for (var field:fields) if (field.asText().startsWith(BitrixSale.SHIPMENT_PROPERTY)) mapped.add(field.asText());
            if (!mapped.isEmpty()) readSaleShipmentProperties(connection,shipments,mapped);
            return shipments;
        } catch (Problem error) {
            if (error.status>=500 || error.status==429 || error.status>=401 && error.status<=403) throw error;
            return List.of(((ObjectNode)order.deepCopy()).put("read_error",error.getMessage()));
        }
    }

    private void readSaleShipmentProperties(Connection connection,List<JsonNode> shipments,Set<String> mapped) {
        var byId=new LinkedHashMap<String,ObjectNode>();
        for (var row:shipments) if (!row.path("_shipment_cancelled").asBoolean() && !row.has("read_error"))
            byId.put(row.path("_shipment_id").asText(),(ObjectNode)row);
        if (byId.isEmpty()) return;
        var values=bitrixCatalog(connection,"sale.shipmentpropertyvalue.list",Map.of(
            "filter",Map.of("@shipmentId",byId.keySet().stream().map(CrmProfile::numericId).toList()),
            "select",List.of("shipmentId","shipmentPropsId","value"),"order",Map.of("id","asc")),"/result/propertyValues");
        for (var value:values) {
            var row=byId.get(value.path("shipmentId").asText());
            String key=BitrixSale.SHIPMENT_PROPERTY+numericId(value.path("shipmentPropsId").asText());
            if (row==null || row.has(key) || !value.has("value")) throw Problem.unavailable("INVALID_BITRIX_SALE_SHIPMENT_PROPERTIES");
            if (mapped.contains(key)) row.set(key,value.get("value"));
        }
    }

    private JsonNode bitrixV3Get(Connection c,String method,long id,Collection<String> select) {
        var item=bitrixV3(c,method,Map.of("id",id,"select",select)).at("/result/item");
        if (!Long.toString(id).equals(item.path("id").asText())) throw Problem.unavailable("CRM_OBJECT_ID_MISMATCH");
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
            String pipeline=bitrix(connection)&&connection.bitrixSource.lead()?"0":
                record.path(bitrix(connection)?"categoryId":"pipeline_id").asText("");
            String updated=bitrix(connection)?record.path("updatedTime").asText(""):
                record.path("updated_at").canConvertToLong()?Instant.ofEpochSecond(record.path("updated_at").asLong()).toString():"";
            if (!updated.isBlank()) result.put("source_updated_at",updated);
            if (saleShipments(connection) && record.hasNonNull("_shipment_id")) {
                result.put("delivery_key","shipment:"+record.path("_shipment_id").asText());
                if (record.path("_shipment_cancelled").asBoolean())
                    return result.put("operation","cancel").put("source_status",BitrixSale.SHIPMENT_CANCELLED);
            }
            if (bitrixSale(connection) && record.has("read_error")) throw Problem.bad(record.path("read_error").asText());
            if (status.isBlank() || pipeline.isBlank()) throw Problem.bad("CRM_STATUS_UNKNOWN");
            boolean pipelineMatches=mapping.path("pipeline").asText("").equals(pipeline);
            if (pipelineMatches && has(mapping.path("cancel_statuses"),status)) {
                if (bitrixSale(connection)) result.put("source_status",status);
                return result.put("operation","cancel");
            }
            boolean ready=pipelineMatches && has(mapping.path("ready_statuses"),status);
            if (!ready) return result.put("_eligibility","excluded").put("source_status",status);
            result.put("_eligibility","ready").put("source_status",status);
            var origins=result.putObject(FieldProvenance.INTERNAL);
            FieldProvenance.mark(origins,"/source_record_id","CRM_FIELD","id");
            FieldProvenance.mark(origins,"/source_status","CRM_FIELD",bitrixSale(connection)?"statusId":bitrix(connection)?"stageId":"status_id");
            if (!updated.isBlank()) {
                String updatedField=bitrix(connection)?"updatedTime":"updated_at";
                if (bitrixSale(connection)) updatedField=record.hasNonNull("dateUpdate")?"dateUpdate":"dateInsert";
                FieldProvenance.mark(origins,"/source_updated_at","CRM_FIELD",updatedField);
            }
            FieldProvenance.mark(origins,"/address/country_code","DEFAULT","");
            if (saleShipments(connection)) FieldProvenance.mark(origins,"/delivery_key","GENERATED","shipments.id");
            if (bitrixSale(connection)) {
                var items=saleShipments(connection)?record.path("_shipment_items"):sale.lines(record,mapping);
                if (mapping.path("read_products").asBoolean()) result.set("items",items);
            }
            var fields=mapping.path("fields");
            for (String field:List.of("order_number","delivery_key","package_category")) {
                String value=field(connection,record,fields,field,zone,origins);
                if (!value.isBlank()) result.put(field,value);
            }
            result.put("delivery_date",field(connection,record,fields,"date",zone,origins).replaceFirst("T.*$",""));
            var address=result.putObject("address").put("country_code","MD").put("raw_text",field(connection,record,fields,"address",zone,origins));
            for (String name:List.of("locality","street","house_number")) {
                String value=field(connection,record,fields,name,zone,origins);
                if (!value.isBlank()) address.put(name,value);
            }
            for (String field:List.of("weight_grams","volume_cm3","service_seconds","cod_minor")) {
                String value=field(connection,record,fields,field,zone,origins);
                if (value.isBlank() && saleShipments(connection) && field.equals("cod_minor") && fields.has(field))
                    throw Problem.bad("BITRIX_SALE_SHIPMENT_COD_REQUIRED");
                if (value.isBlank()) continue;
                var numeric=new BigDecimal(value.replace(',','.'));
                String unit=mapping.path("units").path(field).asText();
                long factor=switch (unit) {case "kg","L" -> 1000; case "m3" -> 1_000_000; default -> 1;};
                long valueLong=numeric.multiply(BigDecimal.valueOf(factor)).longValueExact();
                if (field.equals("cod_minor")) {
                    result.putObject("cod").put("amount_minor",valueLong).put("currency",mapping.path("currency").asText("MDL"));
                    FieldProvenance.mark(origins,"/cod/currency","DEFAULT","currency");
                } else result.put(field,valueLong);
                FieldProvenance.mark(origins,FieldProvenance.path(field),"CRM_FIELD",fields.path(field).asText(),unit,factor);
            }
            String start=field(connection,record,fields,"window_start",zone,origins),end=field(connection,record,fields,"window_end",zone,origins);
            if (!start.isBlank() || !end.isBlank()) result.putObject("window").put("start",start).put("end",end);
            for (String field:List.of("phone","contact_name","instructions")) {
                String value=field(connection,record,fields,field,zone,origins);
                if (!value.isBlank()) result.put(field,value);
            }
            String company=field(connection,record,fields,"recipient_company",zone,origins);
            if (resolveContact && !bitrixSale(connection)) {
                boolean fetchContact=!result.has("phone")||mapping.path("use_contact_name").asBoolean()&&!result.has("contact_name");
                var relations=readRelations(connection,record,fetchContact);
                for (String field:List.of("phone","contact_name")) if (!result.has(field) && relations.hasNonNull(field)) {
                    result.set(field,relations.get(field));
                    FieldProvenance.mark(origins,FieldProvenance.path(field),"CRM_RELATION","primary_contact."+(field.equals("phone")?"phone":"name"));
                }
                if (company.isBlank() && relations.hasNonNull("company")) {
                    company=relations.path("company").asText("");
                    FieldProvenance.mark(origins,"/recipient/company","CRM_RELATION","company.name");
                }
                if (relations.has("items")) result.set("items",relations.get("items"));
            }
            if (!company.isBlank()) result.putObject("recipient").put("company",company);
            if (mapping.path("link_order").asBoolean()) {
                result.put("source_url","https://"+connection.host+(bitrix(connection)?connection.bitrixSource.cardPath(id):"/leads/detail/"+id));
                FieldProvenance.mark(origins,"/source_url","GENERATED","id");
            }
            if (!origins.has("/delivery_key")) FieldProvenance.mark(origins,"/delivery_key","DEFAULT","");
            if (result.has("items")) productOrigins(connection,result,origins);
            FieldProvenance.defaults(origins,result);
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

    private void productOrigins(Connection c,JsonNode record,ObjectNode origin) {
        String relation=bitrixSale(c)?"sale.order.get.basketItems":bitrixV3(c)?c.bitrixSource.method("productrow.list"):
            bitrix(c)?"crm.item.productrow.list":"lead.catalog_elements";
        FieldProvenance.mark(origin,"/items","CRM_RELATION",relation);
        for (String key:FieldProvenance.ITEM_FIELDS) if (FieldProvenance.anyItemHas(record,key)) {
            String source=switch (key) {
                case "line_id" -> bitrix(c)?"id":"catalog_id + to_entity_id";
                case "sku" -> bitrix(c)?"productId":"to_entity_id";
                case "name" -> bitrix(c)&&!bitrixSale(c)?"productName":"name";
                case "allocated_quantity" -> "shipments.shipmentItems.quantity";
                case "quantity" -> bitrix(c)?"quantity":"metadata.quantity";
                case "unit" -> bitrix(c)?"measureName / product_unit":"product_unit";
                default -> key;
            };
            FieldProvenance.mark(origin,"/items/*/"+key,"CRM_RELATION",source);
        }
    }

    public JsonNode readRelations(Connection connection,JsonNode record) {
        return readRelations(connection,record,true);
    }

    private JsonNode readRelations(Connection connection,JsonNode record,boolean fetchContact) {
        var related=db.json.createObjectNode();
        JsonNode mapping=connection.mapping;
        if (bitrixSale(connection)) {
            if (mapping.path("read_products").asBoolean())
                related.set("items",saleShipments(connection)?record.path("_shipment_items"):sale.lines(record,mapping));
            return related;
        }
        if (fetchContact && mapping.path("use_primary_contact").asBoolean()) {
            JsonNode contact=primaryContact(connection,record);
            String phone=contactPhone(connection,contact);
            if (phone!=null) related.put("phone",phone);
            if (mapping.path("use_contact_name").asBoolean()) {
                String name=bitrixV3(connection)?(contact.path("name").asText("")+" "+contact.path("lastName").asText("")).strip():
                    bitrix(connection)?(contact.path("NAME").asText("")+" "+contact.path("LAST_NAME").asText("")).strip()
                    :contact.path("name").asText("");
                if (!name.isBlank()) related.put("contact_name",name);
            }
        }
        if (mapping.path("use_company").asBoolean()) {
            long id=bitrix(connection)?record.path("companyId").asLong():record.path("_embedded").path("companies").path(0).path("id").asLong();
            if (id>0) {
                var name=bitrixV3(connection)?bitrixV3Get(connection,"crm.company.get",id,List.of("id","title")).path("title"):
                    bitrix(connection)?bitrix(connection,"crm.company.get",Map.of("id",id)).path("result").path("TITLE")
                    :amo(connection,"GET","/api/v4/companies/"+id,null).path("name");
                if (name.isTextual()) related.set("company",name);
            }
        }
        if (mapping.path("read_products").asBoolean()) related.set("items",products(connection,record));
        return related;
    }

    private JsonNode primaryContact(Connection connection,JsonNode row) {
        if (bitrix(connection)) {
            long id=row.path("contactId").asLong();
            if (bitrixV3(connection)) return id<=0?db.json.nullNode():
                bitrixV3Get(connection,"crm.contact.get",id,List.of("id","name","lastName","phone"));
            return id<=0?db.json.nullNode():bitrix(connection,"crm.contact.get",Map.of("id",id)).path("result");
        }
        long id=0;
        var contacts=row.path("_embedded").path("contacts");
        for (JsonNode contact:contacts) if (contact.path("is_main").asBoolean()) id=contact.path("id").asLong();
        if (id==0 && contacts.size()==1) id=contacts.path(0).path("id").asLong();
        return id<=0?db.json.nullNode():amo(connection,"GET","/api/v4/contacts/"+id,null);
    }

    private String contactPhone(Connection connection,JsonNode contact) {
        if (bitrix(connection)) {
            boolean modern=bitrixV3(connection);
            var values=contact.path(modern?"phone":"PHONE");
            return values.size()==1?values.path(0).path(modern?"value":"VALUE").asText(null):null;
        }
        for (var field:contact.path("custom_fields_values")) {
            if ("PHONE".equals(field.path("field_code").asText())) {
                var values=field.path("values");
                return values.size()==1?values.path(0).path("value").asText(null):null;
            }
        }
        return null;
    }

    private JsonNode products(Connection connection,JsonNode record) {
        long id=numericId(record.path("id").asText());
        var items=db.json.createArrayNode();
        if (bitrix(connection)) {
            var rows=bitrixV3(connection)?bitrixV3Catalog(connection,connection.bitrixSource.method("productrow.list"),
                Map.of("filter",List.of(List.of("ownerId","=",id)),"order",Map.of("id","asc"),
                    "select",List.of("id","productId","productName","measureName","quantity")),5):
                bitrixCatalog(connection,"crm.item.productrow.list",Map.of("filter",Map.of("=ownerType","D",
                "=ownerId",id),"order",Map.of("id","asc")),"/result/productRows");
            if (rows.size()>200) throw Problem.bad("CRM_PRODUCT_LIMIT");
            for (var row:rows) {
                String unit=row.path("measureName").asText("").strip();
                if (unit.isBlank()) unit=connection.mapping.path("product_unit").asText("");
                var line=items.addObject().put("line_id",row.path("id").asText()).put("sku",row.path("productId").asText())
                    .put("name",row.path("productName").asText()).put("unit",unit);
                line.set("quantity",row.path("quantity"));
            }
            return items;
        }
        long catalog=numericId(connection.mapping.path("product_catalog_id").asText());
        String unit=connection.mapping.path("product_unit").asText();
        for (int page=1;page<=5;page++) {
            var response=amo(connection,"GET","/api/v4/leads/"+id+"/links?limit=50&page="+page+"&filter%5Bto_catalog_id%5D="+catalog,null);
            if (response.isNull()) return items;
            var links=catalogRows(response.path("_embedded").path("links"));
            for (var link:links) {
                var metadata=link.path("metadata");
                if (!"catalog_elements".equals(link.path("to_entity_type").asText()) || metadata.path("catalog_id").asLong()!=catalog) continue;
                if (items.size()>=200) throw Problem.bad("CRM_PRODUCT_LIMIT");
                long element=numericId(link.path("to_entity_id").asText());
                var source=amo(connection,"GET","/api/v4/catalogs/"+catalog+"/elements/"+element,null);
                if (source.path("id").asLong()!=element) throw Problem.unavailable("CRM_PRODUCT_NOT_VISIBLE");
                items.addObject().put("line_id",catalog+":"+element).put("sku",Long.toString(element))
                    .put("name",source.path("name").asText()).put("unit",unit).set("quantity",metadata.path("quantity"));
            }
            if (!response.path("_links").has("next")) return items;
        }
        throw Problem.bad("CRM_PRODUCT_LIMIT");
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

    private String field(Connection connection,JsonNode record,JsonNode fields,String field,ZoneId zone,ObjectNode origins) {
        String key=fields.path(field).asText("");
        if (key.isBlank()) return "";
        JsonNode value=singleValue(rawField(connection,record,key));
        if (bitrixV3(connection) && field.equals("phone") && key.equals("phone")) value=value.path("value");
        String normalized=bitrix(connection) || !field.equals("date") || !value.isIntegralNumber()?value.asText("").strip():
            Instant.ofEpochSecond(value.asLong()).atZone(zone).toLocalDate().toString();
        if (!normalized.isBlank()) FieldProvenance.mark(origins,FieldProvenance.path(field),"CRM_FIELD",key);
        return normalized;
    }

    private static JsonNode singleValue(JsonNode value) {
        if (value.isArray()) {
            if (value.size()>1) throw Problem.bad("CRM_MULTIPLE_VALUES");
            return value.path(0);
        }
        return value;
    }

    public boolean applyProjection(Connection c,String field,String external,String value,BooleanSupplier pending) {
        if (bitrixSale(c)) throw Problem.bad("BITRIX_SALE_READ_ONLY");
        long id=numericId(external);
        var existing=fetchByIds(c,external);
        if (!pending.getAsBoolean()) return false;
        if (value.equals(singleValue(rawField(c,existing,field)).asText("").strip())) return true;
        if (bitrixV3(c)) bitrixV3(c,c.bitrixSource.method("update"),Map.of("id",id,"fields",Map.of(field,value)));
        else if (bitrix(c)) bitrix(c,"crm.item.update",Map.of("entityTypeId",2,"id",id,"fields",Map.of(field,value)));
        else amo(c,"PATCH","/api/v4/leads/"+id,db.tree(Map.of("custom_fields_values",
            List.of(Map.of("field_id",Long.parseLong(field),"values",List.of(Map.of("value",value)))))));
        if (!pending.getAsBoolean()) return false;
        if (!value.equals(singleValue(rawField(c,fetchByIds(c,external),field)).asText("").strip()))
            throw Problem.unavailable("CRM_PROJECTION_UNCONFIRMED");
        return true;
    }

    JsonNode verifyMapping(JsonNode input,String provider) {
        return verifyMapping(input,provider,null);
    }

    JsonNode verifyMapping(JsonNode input,String provider,BitrixSource source) {
        if (!input.isObject()) throw Problem.bad("INVALID_MAPPING");
        boolean sale=source!=null && source.sale();
        String pipeline=Problem.text(input,"pipeline",18);
        if (!PIPELINE_ID.matcher(pipeline).matches() || (sale || source!=null && source.lead()) && !pipeline.equals("0"))
            throw Problem.bad("INVALID_CRM_PIPELINE");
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
                if (sale && field.equals("ready_statuses") && BitrixSale.CANCELLED.equals(value)) throw Problem.bad("INVALID_STATUS_RULE");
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
        for (String flag:List.of("use_contact_name","use_company","read_products","link_order","use_delta","project_stages","project_details","project_signer")) {
            if (input.has(flag) && !input.path(flag).isBoolean()) throw Problem.bad("INVALID_MAPPING");
            if (input.path(flag).asBoolean()) mapping.put(flag,true);
        }
        if (mapping.path("use_delta").asBoolean() && !supportsDelta(provider)) throw Problem.bad("CRM_DELTA_UNAVAILABLE");
        if (mapping.path("use_contact_name").asBoolean() && !mapping.path("use_primary_contact").asBoolean())
            throw Problem.bad("CRM_CONTACT_RULE_REQUIRED");
        String unit=Problem.nullable(input,"product_unit",30);
        if (unit!=null) mapping.put("product_unit",unit);
        if (mapping.path("read_products").asBoolean() && !bitrix) {
            String catalog=Problem.text(input,"product_catalog_id",18);
            numericId(catalog);
            mapping.put("product_catalog_id",catalog);
            if (unit==null) throw Problem.bad("CRM_PRODUCT_UNIT_REQUIRED");
        }
        var units=input.path("units");
        if (!units.isMissingNode()) {
            if (!units.isObject()) throw Problem.bad("INVALID_CRM_UNIT");
            var normalized=mapping.putObject("units");
            units.fields().forEachRemaining(rule->{
                var values=switch(rule.getKey()) {
                    case "weight_grams" -> Set.of("g","kg");
                    case "volume_cm3" -> Set.of("cm3","L","m3");
                    default -> Set.<String>of();
                };
                if (!accepted.has(rule.getKey())||!values.contains(rule.getValue().asText()))
                    throw Problem.bad("INVALID_CRM_UNIT");
                normalized.put(rule.getKey(),rule.getValue().asText());
            });
        }
        if (input.has("verify_stage_catalog")) {
            var verify=input.path("verify_stage_catalog");
            if (!verify.isBoolean()) throw Problem.bad("INVALID_MAPPING");
            if (verify.booleanValue()) mapping.put("verify_stage_catalog",true);
        }
        String projected=Problem.nullable(input,"result_field",100);
        if (sale) {
            if (input.has("sale_shipments") && !input.path("sale_shipments").isBoolean()) throw Problem.bad("INVALID_MAPPING");
            if (input.path("sale_shipments").asBoolean()) mapping.put("sale_shipments",true);
            else for (var field:accepted) if (field.asText().startsWith(BitrixSale.SHIPMENT_PROPERTY))
                throw Problem.bad("BITRIX_SALE_SHIPMENT_MAPPING_REQUIRED");
            if (projected!=null || mapping.path("project_stages").asBoolean() || mapping.path("project_details").asBoolean()
                || mapping.path("project_signer").asBoolean()) throw Problem.bad("BITRIX_SALE_READ_ONLY");
            if (mapping.path("use_primary_contact").asBoolean() || mapping.path("use_company").asBoolean()
                || mapping.path("link_order").asBoolean() || accepted.has("delivery_key"))
                throw Problem.bad("BITRIX_SALE_MAPPING_UNSUPPORTED");
        }
        if (projected!=null) {
            String pattern=source!=null && source.v3()?"UF_CRM_[A-Z0-9_]{1,80}":bitrix?"ufCrm[A-Za-z0-9_]{1,80}":"[0-9]{1,18}";
            if (!projected.matches(pattern))
                throw Problem.bad("INVALID_CRM_PROJECTION_FIELD");
            for (JsonNode value:accepted) if (value.asText().equals(projected)) throw Problem.bad("CRM_FIELD_AUTHORITY_CONFLICT");
            mapping.put("result_field",projected);
        }
        if (mapping.path("project_details").asBoolean() && projected==null
            || mapping.path("project_signer").asBoolean() && !mapping.path("project_details").asBoolean())
            throw Problem.bad("CRM_PROJECTION_FIELD_NOT_WRITABLE");
        String currency=input.path("currency").asText("MDL");
        if (!currency.matches("[A-Z]{3}")) throw Problem.bad("INVALID_CURRENCY");
        return mapping.put("currency",currency);
    }

    private JsonNode bitrix(Connection c,String method,Object params) {
        return bitrixRequest(c,method,params,false);
    }

    private JsonNode bitrixV3(Connection c,String method,Object params) {
        return bitrixRequest(c,method,params,true);
    }

    private JsonNode bitrixRequest(Connection c,String method,Object params,boolean v3) {
        JsonNode credential=transport.open(c.id,c.encrypted);
        String secret=Problem.text(credential,"webhook",260);
        if (!Pattern.matches("[1-9][0-9]{0,17}/[A-Za-z0-9]{8,150}",secret)) throw Problem.bad("INVALID_BITRIX_CREDENTIAL");
        String path=v3?"/rest/api/"+secret+"/"+method:"/rest/"+secret+"/"+method+".json";
        return transport.call(c.provider,c.host,"POST",path,db.tree(params),null);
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
    private static boolean bitrixV3(Connection c) { return bitrix(c) && c.bitrixSource.v3(); }
    static boolean bitrixSale(Connection c) { return bitrix(c) && c.bitrixSource.sale(); }
    static boolean saleShipments(Connection c) { return bitrixSale(c) && c.mapping.path("sale_shipments").asBoolean(); }
    static boolean supportsDelta(String provider) {
        return "BITRIX24".equals(provider) || "KOMMO".equals(provider) || "AMOCRM".equals(provider);
    }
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
