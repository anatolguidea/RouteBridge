package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
            var page=profile.page(connection,cursor);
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

    @Test void rejectsInvalidBitrixCursorInsteadOfReportingTheScanComplete() throws Exception {
        var c=new CrmProfile.Connection(UUID.randomUUID(),UUID.randomUUID(),"BITRIX24","pilot.bitrix24.example",
            "test-encrypted",mapper.createObjectNode(),1);
        when(transport.open(c.id(),c.encrypted())).thenReturn(mapper.readTree("{\"webhook\":\"1/fixture008\"}"));
        when(transport.call(eq(c.provider()),eq(c.host()),eq("POST"),endsWith("/crm.item.list.json"),any(),isNull()))
            .thenReturn(mapper.readTree("{\"result\":{\"items\":[]},\"next\":\"repeat\"}"));
        var error=assertThrows(Problem.class,()->profile.page(c,50));
        assertEquals("INVALID_BITRIX_CURSOR",error.getMessage());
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
        var saved=profile.exchangeAmoCode(host,input);
        assertEquals("fixture-access",saved.path("access_token").asText());
        assertEquals("fixture-refresh",saved.path("refresh_token").asText());
        assertFalse(saved.has("code"));
        assertFalse(saved.has("authorization_code"));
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
