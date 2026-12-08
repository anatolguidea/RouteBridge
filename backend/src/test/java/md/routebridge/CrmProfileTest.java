package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CrmProfileTest {
    private static final ZoneId CHISINAU=ZoneId.of("Europe/Chisinau");
    private final ObjectMapper mapper=new ObjectMapper();
    private final Db db=new Db(mapper,null,null);
    private final CrmTransport transport=mock(CrmTransport.class);
    private final CrmProfile profile=new CrmProfile(db,transport);

    @Test void bitrixParsesEveryProviderPageAndRecognizesFilterExits() throws Exception {
        UUID identity=UUID.randomUUID();
        String host="pilot.bitrix24.example";
        var mapping=profile.verifyMapping(mapper.readTree("""
            {"pipeline":"0","ready_statuses":["READY"],"cancel_statuses":["CANCEL"],
             "fields":{"date":"ufCrmDate","address":"ufCrmAddress","weight_grams":"ufCrmWeight"}}
            """),"BITRIX24");
        var connection=new CrmProfile.Connection(UUID.randomUUID(),identity,"BITRIX24",host,"test-encrypted",mapping,1);
        when(transport.open(identity,"test-encrypted")).thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        AtomicInteger calls=new AtomicInteger();
        when(transport.call(eq("BITRIX24"),eq(host),eq("POST"),eq("/rest/1/fixture008/crm.item.list.json"),any(JsonNode.class),isNull()))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                int start=request.path("start").asInt();
                assertEquals(calls.getAndIncrement()*50,start);
                assertEquals("ASC",request.path("order").path("id").asText());
                assertEquals(2,request.path("entityTypeId").asInt());
                var response=mapper.createObjectNode();
                if(start==0)response.put("next","50");
                if(start==50)response.put("next",100);
                var items=response.putObject("result").putArray("items");
                IntStream.range(start+1,start+51).forEach(id->items.addObject().put("id",id)
                    .put("stageId",id==1?"CANCEL":id==2?"DRAFT":"READY").put("categoryId",0)
                    .put("ufCrmDate","2026-12-03").put("ufCrmAddress","Address fixture").put("ufCrmWeight",350));
                return response;
            });
        Integer cursor=0;
        var results=new HashMap<String,JsonNode>();
        while(cursor!=null) {
            var page=profile.readSnapshot(connection,cursor);
            for(var record:page.items()) {
                var item=profile.sample(connection,record,false,CHISINAU);
                results.put(item.path("source_record_id").asText(),item);
            }
            cursor=page.next();
        }
        assertEquals(150,results.size());
        assertEquals("cancel",results.get("1").path("operation").asText());
        assertEquals("excluded",results.get("2").path("_eligibility").asText());
        assertEquals(350,results.get("3").path("weight_grams").asInt());
    }

    @Test void bitrixDeltaAndProductRowsPreserveConfiguredUnitsAndOrderIdentity() throws Exception {
        var mapping=profile.verifyMapping(mapper.readTree("""
            {"pipeline":"0","ready_statuses":["READY"],"cancel_statuses":["CANCEL"],"read_products":true,"use_delta":true,
             "fields":{"date":"ufCrmDate","address":"ufCrmAddress","order_number":"ufCrmNumber","weight_grams":"ufCrmWeight"},
             "units":{"weight_grams":"kg"}}
            """),"BITRIX24");
        var connection=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"BITRIX24","pilot.bitrix24.example",
            "test-encrypted",mapping,1);
        when(transport.open(connection.id(),connection.encrypted()))
            .thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        when(transport.call(eq(connection.provider()),eq(connection.host()),eq("POST"),endsWith("/crm.item.list.json"),any(),isNull()))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                assertEquals("2026-12-04T10:00:00Z",request.path("filter").path(">=updatedTime").asText());
                assertEquals("2026-12-04T12:00:00Z",request.path("filter").path("<=updatedTime").asText());
                return mapper.readTree("""
                    {"result":{"items":[{"id":42,"stageId":"READY","categoryId":0,"ufCrmDate":"2026-12-08",
                      "ufCrmAddress":"Fixture address","ufCrmNumber":"000042","ufCrmWeight":"1.25"}]}}
                    """);
            });
        when(transport.call(eq(connection.provider()),eq(connection.host()),eq("POST"),endsWith("/crm.item.productrow.list.json"),any(),isNull()))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                assertEquals("D",request.path("filter").path("=ownerType").asText());
                assertEquals(42,request.path("filter").path("=ownerId").asInt());
                return mapper.readTree("""
                    {"result":{"productRows":[{"id":12,"productId":100,"productName":"Profil","quantity":"1.25","measureName":"m"},
                      {"id":13,"productId":101,"productName":"Rășină","quantity":2.375,"measureName":"kg"}]}}
                    """);
            });
        var page=profile.readChanges(connection,Instant.parse("2026-12-04T10:00:00Z"),Instant.parse("2026-12-04T12:00:00Z"),0);
        var normalized=profile.sample(connection,page.items().getFirst(),true,CHISINAU);
        assertEquals("000042",normalized.path("order_number").asText());
        assertEquals(1250,normalized.path("weight_grams").asInt());
        assertEquals("m",normalized.path("items").path(0).path("unit").asText());
        assertEquals("1.25",normalized.path("items").path(0).path("quantity").asText());
        assertEquals("kg",normalized.path("items").path(1).path("unit").asText());
        assertEquals("2.375",normalized.path("items").path(1).path("quantity").asText());
    }

    @Test void rejectsInvalidBitrixCursorInsteadOfReportingTheScanComplete() throws Exception {
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"BITRIX24","pilot.bitrix24.example",
            "test-encrypted",mapper.createObjectNode(),1);
        when(transport.open(c.id(),c.encrypted())).thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        when(transport.call(eq(c.provider()),eq(c.host()),eq("POST"),endsWith("/crm.item.list.json"),any(),isNull()))
            .thenReturn(mapper.readTree("{\"result\":{\"items\":[]},\"next\":\"repeat\"}"));
        var error=assertThrows(Problem.class,()->profile.readSnapshot(c,50));
        assertEquals("INVALID_BITRIX_CURSOR",error.getMessage());
    }

    @Test void bitrixSaleChecksTheDeltaWindowAndKeepsTheOrderDeliveryKeyStable() throws Exception {
        var rules=mapper.createObjectNode().put("pipeline","0");
        rules.putArray("ready_statuses").add("R");
        rules.putArray("cancel_statuses").add("SALE_CANCELLED");
        var fields=rules.putObject("fields").put("address","prop_26").put("date","dateInsert");
        var source=BitrixSource.requested(BitrixSource.SALE,mapper.createObjectNode());
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"BITRIX24","sale.bitrix24.example","test",
            profile.verifyMapping(rules,"BITRIX24",source),1,source);
        when(transport.open(c.id(),c.encrypted())).thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        var since=Instant.parse("2026-12-04T10:00:00Z");
        var through=Instant.parse("2026-12-04T12:00:00Z");
        var remoteUpdate=new java.util.concurrent.atomic.AtomicReference<>("2026-12-04T13:00:00+02:00");
        when(transport.call(eq(c.provider()),eq(c.host()),eq("POST"),endsWith("/sale.order.list.json"),any(),isNull()))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                assertEquals(since.toString(),request.at("/filter/>=dateUpdate").asText());
                assertEquals(through.toString(),request.at("/filter/<=dateUpdate").asText());
                assertEquals(60,request.at("/filter/>id").asInt());
                return mapper.readTree("""
                    {"result":{"orders":[{"id":61,"statusId":"R","canceled":"Y","dateUpdate":"%s"}]}}
                    """.formatted(remoteUpdate.get()));
            });
        var item=profile.readChanges(c,since,through,60).items().getFirst();
        var cancel=profile.sample(c,profile.prepareSample(c,item),true,CHISINAU);
        assertEquals("cancel",cancel.path("operation").asText());
        assertEquals("main",cancel.path("delivery_key").asText());
        remoteUpdate.set("2026-12-04T12:00:00+03:00");
        assertEquals("INVALID_BITRIX_SALE_DELTA",assertThrows(Problem.class,()->profile.readChanges(c,since,through,60)).getMessage());
        fields.put("delivery_key","prop_26");
        assertEquals("BITRIX_SALE_MAPPING_UNSUPPORTED",assertThrows(Problem.class,()->profile.verifyMapping(rules,"BITRIX24",source)).getMessage());
    }

    @Test void amoUsesFieldIdsAndRejectsUnprioritizedMultipleValues() throws Exception {
        var mapping=profile.verifyMapping(mapper.readTree("""
            {"pipeline":"7","ready_statuses":["11"],"cancel_statuses":["143"],"fields":{"address":"5","date":"12"}}
            """),"AMOCRM");
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"AMOCRM","example.amocrm.ru","test",mapping,1);
        var sample=mapper.readTree("""
            {"id":18,"pipeline_id":7,"status_id":11,"updated_at":1796330900,"custom_fields_values":[
             {"field_id":5,"field_name":"Unrelated renamed label","values":[{"value":"Address sample"}]},
             {"field_id":12,"values":[{"value":1796330900}]}]}
            """);
        var item=profile.sample(c,sample,false,CHISINAU);
        assertEquals("Address sample",item.path("address").path("raw_text").asText());
        assertFalse(item.has("_error"));
        ((com.fasterxml.jackson.databind.node.ArrayNode)sample.path("custom_fields_values").path(0).path("values"))
            .addObject().put("value","another address");
        assertEquals("CRM_MULTIPLE_VALUES",profile.sample(c,sample,false,CHISINAU).path("_error").asText());
    }

    @Test void exchangesAnAmoCodeForAPairWithoutRetainingTheCode() throws Exception {
        var input=mapper.readTree("""
            {"authorization_code":"fixture-code","client_id":"fixture-client","client_secret":"fixture-secret",
             "redirect_uri":"https://bridge.example/callback"}
            """);
        String host="example.amocrm.ru";
        when(transport.call(eq("AMOCRM"),eq(host),eq("POST"),eq("/oauth2/access_token"),any(),isNull(),eq("fixture-client")))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                assertEquals("authorization_code",request.path("grant_type").asText());
                assertEquals("fixture-code",request.path("code").asText());
                assertEquals(input.path("redirect_uri"),request.path("redirect_uri"));
                return mapper.readTree("{\"access_token\":\"fixture-access\",\"refresh_token\":\"fixture-refresh\"}");
            });
        var saved=profile.exchangeOAuthCode("AMOCRM",host,input);
        assertEquals("fixture-access",saved.path("access_token").asText());
        assertEquals("fixture-refresh",saved.path("refresh_token").asText());
        assertFalse(saved.has("code"));
        assertFalse(saved.has("authorization_code"));
    }

    @Test void keepsKommoCredentialsOnTheApprovedWorkspaceDomain() throws Exception {
        String host="pilot.kommo.com";
        var policy=new CrmTransport(db,null,"pilot.kommo.com,www.kommo.com,pilot.amocrm.ru,multi.level.kommo.com", "");
        assertEquals(host,policy.host("PILOT.KOMMO.COM","KOMMO"));
        for (String rejected:List.of("www.kommo.com","pilot.amocrm.ru","multi.level.kommo.com","unapproved.kommo.com"))
            assertEquals("CRM_HOST_NOT_APPROVED",assertThrows(Problem.class,()->policy.host(rejected,"KOMMO")).getMessage());
        assertEquals("CRM_HOST_NOT_APPROVED",assertThrows(Problem.class,()->policy.host(host,"AMOCRM")).getMessage());
        assertEquals("CRM_HOST_NOT_APPROVED",assertThrows(Problem.class,()->policy.host(host,"BITRIX24")).getMessage());
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"KOMMO",host,"encrypted",mapper.nullNode(),null);
        when(transport.open(c.id(),c.encrypted())).thenReturn(mapper.readTree("{\"access_token\":\"kommo-fixture\"}"));
        when(transport.call(eq("KOMMO"),eq(host),eq("GET"),eq("/api/v4/account"),isNull(),eq("kommo-fixture"),isNull()))
            .thenReturn(mapper.readTree("{\"id\":308,\"subdomain\":\"pilot\"}"),mapper.readTree("{\"id\":308,\"subdomain\":\"other\"}"));
        assertEquals("308",profile.probe(c));
        assertEquals("CRM_ACCOUNT_NOT_VERIFIED",assertThrows(Problem.class,()->profile.probe(c)).getMessage());
    }

    @Test void kommoSharesAnEgressBudgetWithoutChangingAmoCrmBudgets() {
        var first=CrmBudget.request("KOMMO","first.kommo.com","/api/v4/account","first-key");
        var second=CrmBudget.request("KOMMO","second.kommo.com","/api/v4/leads",null);
        var amo=CrmBudget.request("AMOCRM","first.amocrm.ru","/api/v4/leads","first-key");
        assertEquals(first.integration(),second.integration());
        assertNotEquals(first.portal().key(),second.portal().key());
        assertNotEquals(amo.integration().key(),first.integration().key());
        assertTrue(first.integration().intervalMs()>=Math.ceil(1000.0/7));
        assertTrue(CrmProfile.supportsDelta("AMOCRM"));
        assertEquals("configuration_required",SourceAdapter.describe("kommo-lead-v4").capabilities().get("read_changes"));
    }

    @Test void listsBitrixStagesByCategoryUsingStatusCodesAcrossPages() throws Exception {
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"BITRIX24","pilot.bitrix24.example",
            "test-encrypted",mapper.createObjectNode(),null);
        when(transport.open(c.id(),c.encrypted())).thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        var offsets=new ArrayList<Integer>();
        when(transport.call(eq(c.provider()),eq(c.host()),eq("POST"),endsWith("/crm.category.list.json"),any(),isNull()))
            .thenReturn(mapper.readTree("""
                {"result":{"categories":[{"id":7,"name":"Service","sort":200},{"id":0,"name":"General","sort":100}]}}
                """));
        when(transport.call(eq(c.provider()),eq(c.host()),eq("POST"),endsWith("/crm.status.list.json"),any(),isNull()))
            .thenAnswer(invocation->{
                JsonNode request=invocation.getArgument(4);
                int start=request.path("start").asInt();
                offsets.add(start);
                if (request.path("filter").path("ENTITY_ID").asText().equals("DEAL_STAGE"))
                    return mapper.readTree("""
                        {"result":[{"ID":"24","ENTITY_ID":"DEAL_STAGE","STATUS_ID":"NEW","NAME":"New","SORT":"10"}]}
                        """);
                assertEquals("DEAL_STAGE_7",request.path("filter").path("ENTITY_ID").asText());
                return start==0?mapper.readTree("""
                    {"result":[{"ID":"88","ENTITY_ID":"DEAL_STAGE_7","STATUS_ID":"C7:NEW","NAME":"New","SORT":"10"}],"next":50}
                    """):mapper.readTree("""
                    {"result":[{"ID":"89","ENTITY_ID":"DEAL_STAGE_7","STATUS_ID":"C7:READY","NAME":"Ready","SORT":"30"}]}
                    """);
            });
        assertEquals(List.of(new CrmProfile.CatalogOption("0","General"),new CrmProfile.CatalogOption("7","Service")),profile.pipelines(c));
        assertEquals(List.of(new CrmProfile.CatalogOption("NEW","New")),profile.stages(c,"0"));
        assertEquals(List.of(new CrmProfile.CatalogOption("C7:NEW","New"),new CrmProfile.CatalogOption("C7:READY","Ready")),
            profile.stages(c,"7"));
        assertEquals(List.of(0,0,50),offsets);
    }
}
