package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named="RB_CRM_INTEGRATION_DB", matches="jdbc:postgresql:.+")
@SpringBootTest(properties={"spring.datasource.url=${RB_CRM_INTEGRATION_DB}", "routebridge.demo=false", "debug=false",
    "routebridge.poll-minutes=1440"})
@AutoConfigureMockMvc
@DirtiesContext
class CrmRecoveryTest {
    private static final String BITRIX="pilot.bitrix24.example";
    private static final String AMO="pilot.amocrm.ru";
    private static final String REST="/rest/1/fixture008/";
    private static final String OLD_ACCESS="fixture-old-access";
    private static final String NEW_ACCESS="fixture-new-access";
    private static final String VALID_REAUTH="fixture-valid-reauth";
    private static final String OTHER_ACCOUNT="fixture-other-account";
    private static final String FIELDS="/api/v4/leads/custom_fields?limit=100&page=1";

    @Autowired Db db;
    @Autowired Crm crm;
    @Autowired CrmBudget budget;
    @Autowired CrmProfile profile;
    @Autowired Jobs jobs;
    @Autowired Imports imports;
    @Autowired ConnectionsApi connections;
    @Autowired MockMvc http;
    @MockitoBean(enforceOverride=true) CrmTransport transport;

    @BeforeEach void keepCredentialSealingAndStubProviderAccess() {
        var crypto=new CrmTransport(db,budget,"","AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        doAnswer(invocation->crypto.seal(invocation.getArgument(0),invocation.getArgument(1)))
            .when(transport).seal(any(),any());
        doAnswer(invocation->crypto.open(invocation.getArgument(0),invocation.getArgument(1)))
            .when(transport).open(any(),anyString());
        doAnswer(invocation->crypto.secret()).when(transport).secret();
        doAnswer(invocation->{ throw Problem.bad("UNEXPECTED_CRM_TEST_REQUEST"); })
            .when(transport).call(anyString(),anyString(),anyString(),anyString(),any(),nullable(String.class));
        doAnswer(invocation->{ throw Problem.bad("UNEXPECTED_CRM_TEST_REQUEST"); })
            .when(transport).call(anyString(),anyString(),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));
    }

    @Test void rereadsABitrixCallbackThatArrivesAfterTheLastListReadHasStarted() throws Exception {
        var source=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        String callback=callbackPath(source,"fixture-app-token");
        String form="auth%5Bdomain%5D="+BITRIX+"&auth%5Bapplication_token%5D=fixture-app-token"
            +"&event=ONCRMDEALMOVETOCATEGORY&data%5BFIELDS%5D%5BID%5D=42&data%5BFIELDS%5D%5BSTAGE_ID%5D=READY";
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace("fixture-app-token","fixture-invalid"))).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace(BITRIX,"another.example"))).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form+"&auth%5Bdomain%5D=another.example")).andExpect(status().isBadRequest());
        assertEquals(0L,pendingInbox(source));

        var secondList=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var lists=new AtomicInteger();
        var reads=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            return switch(path) {
                case REST+"crm.item.fields.json" -> bitrixFields();
                case REST+"crm.item.list.json" -> {
                    if (lists.incrementAndGet()==2) {
                        secondList.countDown();
                        assertTrue(release.await(8,TimeUnit.SECONDS));
                    }
                    yield bitrixPage(null,deal(42,"READY",0));
                }
                case REST+"crm.item.get.json" -> {
                    JsonNode body=invocation.getArgument(4);
                    assertEquals(42,body.path("id").asInt());
                    reads.incrementAndGet();
                    yield db.tree(Map.of("result",Map.of("item",deal(42,"CANCEL",0))));
                }
                default -> throw new AssertionError(path);
            };
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        UUID full=crm.enqueue(source.tenant,source.id,"callback-full");
        try {
            assertTrue(secondList.await(6,TimeUnit.SECONDS));
            acceptedForm(callback,form);
            acceptedForm(callback,form);
            assertEquals(1L,pendingInbox(source));
            assertEquals(1L,syncCount(source));
        } finally {
            release.countDown();
        }
        awaitState(source,full,"DONE");
        var targeted=awaitState(source,inboxJob(source,full),"DONE");
        assertEquals("SIGNALLED_RECORDS",((JsonNode)targeted.get("result")).path("scope").asText());
        assertEquals("cancelled",deliveries(source).getFirst().get("eligibility_state"));
        assertEquals(2,lists.get());
        assertEquals(1,reads.get());
        acceptedForm(callback,form);
        assertEquals(2L,syncCount(source));
        assertEquals(0L,pendingInbox(source));
    }

    @Test void deduplicatesAmoLeadIdsAndHonorsAFullScanRequestedDuringTheirRead() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        String previous=callbackPath(source,null);
        String callback=callbackPath(source,null);
        String form="account%5Bid%5D=308&leads%5Bupdate%5D%5B0%5D%5Bid%5D=50"
            +"&leads%5Bstatus%5D%5B0%5D%5Bid%5D=50&leads%5Badd%5D%5B1%5D%5Bid%5D=51";
        http.perform(post(previous).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(form))
            .andExpect(status().isNotFound());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(form.replace("308","309")))
            .andExpect(status().isForbidden());
        assertEquals(0L,pendingInbox(source));
        var reading=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var gets=new CopyOnWriteArrayList<Integer>();
        var lists=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(FIELDS)) return amoFields();
            if (path.startsWith("/api/v4/leads?")) {
                lists.incrementAndGet();
                return db.tree(Map.of("_embedded",Map.of("leads",List.of(amoLead(50),amoLead(51)))));
            }
            int id=Integer.parseInt(path.substring(path.lastIndexOf('/')+1,path.indexOf('?')));
            gets.add(id);
            if (id==50) {
                reading.countDown();
                assertTrue(release.await(8,TimeUnit.SECONDS));
            }
            return amoLead(id);
        }).when(transport).call(eq("AMOCRM"),eq(AMO),eq("GET"),anyString(),any(),nullable(String.class),nullable(String.class));
        acceptedForm(callback,form);
        UUID targeted=inboxJob(source,null);
        try {
            assertTrue(reading.await(6,TimeUnit.SECONDS));
            acceptedForm(callback,form);
            assertEquals(targeted,crm.enqueue(source.tenant,source.id,"callback-explicit-full"));
            assertNull(connection(source).get("last_success_at"));
        } finally {
            release.countDown();
        }
        var direct=awaitState(source,targeted,"DONE");
        assertEquals("SIGNALLED_RECORDS",((JsonNode)direct.get("result")).path("scope").asText());
        var full=awaitState(source,inboxJob(source,targeted),"DONE");
        assertEquals("ACCESSIBLE_RECORDS",((JsonNode)full.get("result")).path("scope").asText());
        assertEquals(List.of(50,51),gets);
        assertEquals(2,lists.get());
        assertEquals(2,deliveries(source).size());
        assertEquals(0L,pendingInbox(source));
        assertNotNull(connection(source).get("last_success_at"));
    }

    @Test void retainsAnAuthenticatedSignalBeforeTheInitialMapping() throws Exception {
        var source=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        String callback=callbackPath(source,"fixture-app-token");
        var rule=crm.load(source.tenant,source.id,null).mapping();
        db.run("delete from mapping_versions where tenant_id=? and connection_id=?",source.tenant,source.id);
        String notice="""
            {"auth":{"domain":"pilot.bitrix24.example","application_token":"fixture-app-token"},
             "event":"ONCRMDEALUPDATE","data":{"FIELDS":{"ID":42,"STAGE_ID":"CANCEL"}}}
            """;
        http.perform(post(callback).contentType(MediaType.APPLICATION_JSON).content(notice)).andExpect(status().isAccepted());
        assertEquals(1L,pendingInbox(source));
        assertEquals(0L,syncCount(source));
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,1,cast(? as jsonb))",
            source.tenant,source.id,db.write(rule));
        var reads=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            return switch(path) {
                case REST+"crm.item.fields.json" -> bitrixFields();
                case REST+"crm.item.list.json" -> bitrixPage(null);
                case REST+"crm.item.get.json" -> {
                    reads.incrementAndGet();
                    yield db.tree(Map.of("result",Map.of("item",deal(42,"READY",0))));
                }
                default -> throw new AssertionError(path);
            };
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());
        awaitState(source,crm.enqueue(source.tenant,source.id,"initial-after-callback"),"DONE");
        assertEquals(1,reads.get());
        assertEquals(1,deliveries(source).size());
        assertEquals(0L,pendingInbox(source));
    }

    private JsonNode amoLead(int id) {
        return db.tree(Map.of("id",id,"pipeline_id",7,"status_id",11,"updated_at",1796330900,
            "custom_fields_values",List.of(Map.of("field_id",5,"values",List.of(Map.of("value","Test street "+id))),
                Map.of("field_id",12,"values",List.of(Map.of("value","2026-12-18"))))));
    }

    private String callbackPath(Source source,String application) {
        var change=db.json.createObjectNode().put("rotate",true);
        if (application!=null) change.put("application_token",application);
        return (String)connections.configureCallback(source.actor::toString,ownerRequest(),source.id,change).get("callback_path");
    }

    private void acceptedForm(String callback,String body) throws Exception {
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(body)).andExpect(status().isAccepted());
    }

    private long pendingInbox(Source source) {
        return ((Number)db.one("select count(*) total from inbox where tenant_id=? and connection_id=? and processed_at is null",
            source.tenant,source.id).get("total")).longValue();
    }

    private long syncCount(Source source) {
        return ((Number)db.one("select count(*) total from jobs where tenant_id=? and kind='CRM_SYNC'",source.tenant)
            .get("total")).longValue();
    }

    private UUID inboxJob(Source source,UUID except) {
        return (UUID)db.one("""
            select id from jobs where tenant_id=? and kind='CRM_SYNC' and (cast(? as uuid) is null or id<>?) order by created_at desc limit 1
            """,source.tenant,except,except).get("id");
    }

    @Test void resumesCommittedPageAndReconcilesLatestAccessibleRecords() throws Exception {
        var source=source("BITRIX24", BITRIX, "{\"webhook\":\"1/fixture008\"}");
        var cursors=new CopyOnWriteArrayList<Integer>();
        var phoneReads=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            JsonNode body=invocation.getArgument(4);
            return switch(path) {
                case REST+"crm.item.fields.json" -> bitrixFields();
                case REST+"crm.item.list.json" -> {
                    cursors.add(body.path("start").asInt());
                    yield switch(cursors.size()) {
                        case 1 -> bitrixPage(50,deal(11,"READY",41),deal(12,"READY",0));
                        case 2 -> throw Problem.unavailable("CRM_CONNECTION_FAILED");
                        case 3 -> bitrixPage(null,deal(13,"READY",0));
                        case 4 -> bitrixPage(null,deal(11,"READY",41),deal(13,"READY",0));
                        default -> throw new AssertionError("Unexpected scan page");
                    };
                }
                case REST+"crm.item.get.json" -> {
                    assertEquals(12,body.path("id").asInt());
                    yield db.tree(Map.of("result",Map.of("item",deal(12,"CANCEL",0))));
                }
                case REST+"crm.contact.get.json" -> db.tree(Map.of("result",Map.of("PHONE",
                    List.of(Map.of("VALUE","+3732200010"+phoneReads.incrementAndGet())))));
                default -> throw new AssertionError("Unexpected Bitrix method: "+path);
            };
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        db.run("update connections set last_attempt_at=now()-interval '2 days' where tenant_id=? and id=?",source.tenant,source.id);
        crm.poll();
        var id=(UUID)db.one("select id from jobs where tenant_id=? and kind='CRM_SYNC'",source.tenant).get("id");
        awaitState(source,id,"QUEUED");
        var paused=run(source,id);
        assertEquals(db.tree(Map.of("pass",0,"cursor",50,"pages",1)),db.read(paused.get("checkpoint")));
        assertEquals("DEGRADED",paused.get("state"));
        assertEquals(2,deliveries(source).size());
        assertNull(connection(source).get("last_success_at"));

        db.run("update jobs set available_at=now() where tenant_id=? and id=?",source.tenant,id);
        var finished=awaitState(source,id,"DONE");
        assertEquals(2,finished.get("attempts"));
        assertEquals(List.of(0,50,50,0),cursors);
        assertEquals(db.tree(Map.of("pass",2,"cursor",0,"pages",3)),db.read(run(source,id).get("checkpoint")));
        var restored=deliveries(source);
        assertEquals(3,restored.size());
        assertEquals("+37322000102",restored.get(0).get("phone"));
        assertEquals("cancelled",restored.get(1).get("eligibility_state"));
        assertEquals("READY",connection(source).get("status"));
        assertNotNull(connection(source).get("last_success_at"));

        var parser=new CrmTransport(db,budget,BITRIX,"");
        doAnswer(invocation->parser.response(CrmBudget.request("BITRIX24",BITRIX,REST+"crm.item.fields.json",null),
            response(400,"{\"error\":\"REST_API_ACCESS_DENIED\"}")))
            .when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),eq(REST+"crm.item.fields.json"),any(),isNull());
        var denied=awaitState(source,crm.enqueue(source.tenant,source.id,"permission-removed"),"FAILED");
        assertEquals("CRM_PERMISSION_LOST",denied.get("error_code"));
        assertEquals(1,denied.get("attempts"));
        assertEquals("PERMISSION_LOST",connection(source).get("status"));
        assertEquals(restored,deliveries(source));
    }

    @Test void rotatesAmoCredentialsDuringScanAndValidatesTheSuppliedReauthorization() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        var oldCalls=new AtomicInteger();
        var refreshes=new AtomicInteger();
        doAnswer(invocation->{
            String method=invocation.getArgument(2),path=invocation.getArgument(3),token=invocation.getArgument(5);
            if (path.equals("/api/v4/account")) {
                if (VALID_REAUTH.equals(token)) return db.tree(Map.of("id",308));
                if (OTHER_ACCOUNT.equals(token)) return db.tree(Map.of("id",309));
                if (NEW_ACCESS.equals(token)) throw new AssertionError("Candidate check fell back to the active token");
                throw unauthorized();
            }
            if (path.equals("/oauth2/access_token")) {
                assertEquals("POST",method);
                JsonNode body=invocation.getArgument(4);
                assertEquals("fixture-old-refresh",body.path("refresh_token").asText());
                return rotated(refreshes);
            }
            if (path.equals(FIELDS)) return amoFields();
            if (OLD_ACCESS.equals(token)) {
                oldCalls.incrementAndGet();
                throw unauthorized();
            }
            assertEquals(NEW_ACCESS,token);
            assertEquals("/api/v4/leads?limit=100&order%5Bid%5D=asc&with=contacts&page=1",path);
            return db.read("""
                {"_embedded":{"leads":[{"id":50,"pipeline_id":7,"status_id":11,"updated_at":1796330900,
                  "custom_fields_values":[{"field_id":5,"values":[{"value":"Test street 5"}]},
                    {"field_id":12,"values":[{"value":"2026-12-18"}]}]}]}}
                """);
        }).when(transport).call(eq("AMOCRM"),eq(AMO),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));

        var completed=awaitState(source,crm.enqueue(source.tenant,source.id,"amo-refresh"),"DONE");
        assertEquals(1,completed.get("attempts"));
        assertEquals(1,oldCalls.get());
        assertEquals(1,refreshes.get());
        assertEquals("fixture-new-refresh",credential(source).path("refresh_token").asText());
        var delivery=deliveries(source).getFirst().get("id");

        var request=new MockHttpServletRequest();
        request.getSession().setAttribute(Identity.AUTHENTICATED_AT,Instant.now());
        var bad=assertThrows(Problem.class,()->connections.reconnect(source.actor::toString,request,source.id,
            db.tree(Map.of("access_token","fixture-invalid"))));
        assertEquals("CRM_REAUTH_REQUIRED",bad.getMessage());
        assertEquals(NEW_ACCESS,credential(source).path("access_token").asText());

        var other=assertThrows(Problem.class,()->connections.reconnect(source.actor::toString,request,source.id,
            db.tree(Map.of("access_token",OTHER_ACCOUNT))));
        assertEquals("CRM_ACCOUNT_CHANGED",other.getMessage());
        assertEquals(NEW_ACCESS,credential(source).path("access_token").asText());

        var reauthorized=connections.reconnect(source.actor::toString,request,source.id,
            db.tree(Map.of("access_token",VALID_REAUTH)));
        assertEquals(source.id,reauthorized.get("id"));
        assertEquals(VALID_REAUTH,credential(source).path("access_token").asText());
        assertEquals("308",connection(source).get("external_account_id"));
        assertEquals(delivery,deliveries(source).getFirst().get("id"));
        db.run("update connections set last_attempt_at=now() where tenant_id=? and id=?",source.tenant,source.id);
    }

    @Test void keepsTheRotatedPairWhenTheCallingTransactionFails() {
        var source=source("AMOCRM",AMO,amoCredentials());
        var refreshes=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3),token=invocation.getArgument(5);
            if (path.equals("/oauth2/access_token")) return rotated(refreshes);
            assertEquals(FIELDS,path);
            if (OLD_ACCESS.equals(token)) throw unauthorized();
            assertEquals(NEW_ACCESS,token);
            throw Problem.unavailable("CRM_TEMPORARY_FAILURE");
        }).when(transport).call(eq("AMOCRM"),eq(AMO),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));

        var connection=crm.load(source.tenant,source.id,null);
        var error=assertThrows(Problem.class,()->db.locked(source.tenant,()->profile.schema(connection)));
        assertEquals("CRM_TEMPORARY_FAILURE",error.getMessage());
        assertEquals(1,refreshes.get());
        assertEquals(NEW_ACCESS,credential(source).path("access_token").asText());
        assertEquals("fixture-new-refresh",credential(source).path("refresh_token").asText());
    }

    @Test void concurrentExpiredCallsRefreshOnlyOnce() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        var refreshes=new AtomicInteger();
        var expired=new CyclicBarrier(2);
        doAnswer(invocation->{
            String path=invocation.getArgument(3),token=invocation.getArgument(5);
            if (path.equals("/oauth2/access_token")) return rotated(refreshes);
            assertEquals(FIELDS,path);
            if (OLD_ACCESS.equals(token)) {
                expired.await(5,TimeUnit.SECONDS);
                throw unauthorized();
            }
            assertEquals(NEW_ACCESS,token);
            return amoFields();
        }).when(transport).call(eq("AMOCRM"),eq(AMO),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));

        var connection=crm.load(source.tenant,source.id,null);
        try (var callers=Executors.newFixedThreadPool(2)) {
            var first=callers.submit(()->profile.schema(connection));
            var second=callers.submit(()->profile.schema(connection));
            assertEquals(2,first.get(10,TimeUnit.SECONDS).size());
            assertEquals(2,second.get(10,TimeUnit.SECONDS).size());
        }
        assertEquals(1,refreshes.get());
        assertEquals(NEW_ACCESS,credential(source).path("access_token").asText());
    }

    @Test void independentWorkersSharePortalAndIntegrationPacing() throws Exception {
        String host=UUID.randomUUID()+".example";
        var left=CrmBudget.request("BITRIX24",host,"/rest/1/fixture101/crm.item.list.json",null);
        var right=CrmBudget.request("BITRIX24",host,"/rest/2/fixture102/crm.item.list.json",null);
        var otherWorker=new CrmBudget(db);
        var start=new CyclicBarrier(2);
        try (var callers=Executors.newFixedThreadPool(2)) {
            var first=callers.submit(()->{ start.await(5,TimeUnit.SECONDS); budget.acquire(left); return null; });
            var second=callers.submit(()->{ start.await(5,TimeUnit.SECONDS); otherWorker.acquire(right); return null; });
            first.get(10,TimeUnit.SECONDS);
            second.get(10,TimeUnit.SECONDS);
        }
        assertTrue(Math.abs(requestTime(left.method())-requestTime(right.method()))>=750);

        String integration=UUID.randomUUID().toString();
        var amo=CrmBudget.request("AMOCRM",host,"/api/v4/account",integration);
        var sameApplication=CrmBudget.request("AMOCRM","second-"+host,"/api/v4/leads",integration);
        var otherApplication=CrmBudget.request("AMOCRM",host,"/api/v4/leads",UUID.randomUUID().toString());
        budget.pause(amo.requestGates(),5);
        assertTrue(assertThrows(Crm.RateLimit.class,()->otherWorker.acquire(sameApplication)).deferred);
        assertTrue(assertThrows(Crm.RateLimit.class,()->otherWorker.acquire(otherApplication)).deferred);
        assertEquals(amo.integration(),sameApplication.integration());
        assertNotEquals(integration,amo.integration().key());
        assertDoesNotThrow(()->otherWorker.acquire(CrmBudget.request("AMOCRM","another-"+host,"/api/v4/account","another-"+integration)));
    }

    @Test void readsBitrixLimitCodesBeforeGenericHttpErrors() throws Exception {
        String host=UUID.randomUUID()+".example";
        String list="/rest/1/fixture101/crm.item.list.json";
        var limits=CrmBudget.request("BITRIX24",host,list,null);
        var methodNext=CrmBudget.request("BITRIX24",host,"/rest/1/fixture101/crm.contact.get.json",null);
        var secondWebhook=CrmBudget.request("BITRIX24",host,"/rest/2/fixture102/crm.item.list.json",null);
        var parser=new CrmTransport(db,budget,host,"");

        var nearLimit=response(200,"{\"result\":{},\"time\":{\"operating\":362,\"operating_reset_at\":"
            +Instant.now().plusSeconds(60).getEpochSecond()+"}}");
        assertTrue(parser.response(limits,nearLimit).has("result"));
        assertTrue(assertThrows(Crm.RateLimit.class,()->budget.acquire(limits)).deferred);
        assertDoesNotThrow(()->budget.acquire(methodNext));

        var methodLimit=response(429,"{\"error\":\"OPERATION_TIME_LIMIT\"}");
        var methodError=assertThrows(Crm.RateLimit.class,()->parser.response(limits,methodLimit));
        assertEquals(300,methodError.seconds);
        assertDoesNotThrow(()->budget.acquire(secondWebhook));

        var portalLimit=response(503,"{\"error\":\"QUERY_LIMIT_EXCEEDED\"}");
        portalLimit.addHeader("Retry-After","42");
        var portalError=assertThrows(Crm.RateLimit.class,()->parser.response(limits,portalLimit));
        assertEquals(42,portalError.seconds);
        assertFalse(portalError.deferred);
        assertTrue(assertThrows(Crm.RateLimit.class,()->parser.call("BITRIX24",host,"POST",list,null,null)).deferred);
        assertTrue(assertThrows(Crm.RateLimit.class,()->budget.acquire(secondWebhook)).deferred);
        assertDoesNotThrow(()->budget.acquire(CrmBudget.request("BITRIX24","other-"+host,list,null)));
    }

    @Test void defersWithoutBurningAttemptsAndStopsPollingExpiredSubscriptions() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        var parser=new CrmTransport(db,budget,"","");
        var calls=new AtomicInteger();
        doAnswer(invocation->{
            if (calls.incrementAndGet()==1) throw new Crm.RateLimit(90,true);
            var limits=CrmBudget.request("AMOCRM",AMO,FIELDS,"fixture-client");
            return parser.response(limits,response(402,"{}"));
        }).when(transport).call(eq("AMOCRM"),eq(AMO),eq("GET"),eq(FIELDS),any(),nullable(String.class),nullable(String.class));

        var id=crm.enqueue(source.tenant,source.id,"deferred-subscription");
        assertEquals(0,awaitState(source,id,"QUEUED").get("attempts"));
        db.run("update jobs set available_at=now() where tenant_id=? and id=?",source.tenant,id);
        var finished=awaitState(source,id,"FAILED");
        assertEquals(1,finished.get("attempts"));
        assertEquals("CRM_SUBSCRIPTION_EXPIRED",finished.get("error_code"));
        assertEquals("SUBSCRIPTION_EXPIRED",connection(source).get("status"));
        db.run("update connections set last_attempt_at=now()-interval '2 days' where tenant_id=? and id=?",source.tenant,source.id);
        crm.poll();
        assertEquals(1L,db.one("select count(*) total from jobs where tenant_id=?",source.tenant).get("total"));
    }

    @Test void retriesALostWriteResponseAfterReadingTheProvider() throws Exception {
        var source=projectionSource();
        UUID delivery=projectionDelivery(source);
        assertThrows(Problem.class,()->db.tx(()->{
            project(source,delivery,"rescheduled",true);
            throw Problem.conflict("FIXTURE_ROLLBACK");
        }));
        assertEquals(0L,db.one("select count(*) total from outbox where tenant_id=?",source.tenant).get("total"));
        assertEquals(0L,db.one("select count(*) total from jobs where tenant_id=? and kind='CRM_WRITE'",source.tenant).get("total"));
        var value=new AtomicReference<>("");
        var reads=new AtomicInteger();
        var writes=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.get.json")) {
                reads.incrementAndGet();
                return itemWithResult(value.get());
            }
            assertEquals(REST+"crm.item.update.json",path);
            JsonNode body=invocation.getArgument(4);
            assertEquals(db.tree(Map.of("entityTypeId",2,"id",42L,"fields",Map.of("ufCrmResult","delivered"))),body);
            writes.incrementAndGet();
            value.set("delivered");
            throw Problem.unavailable("CRM_CONNECTION_FAILED");
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        UUID id=project(source,delivery,"delivered",false);
        var queued=awaitState(source,id,"CRM_WRITE","QUEUED");
        assertEquals("PENDING",queued.get("outbox_state"));
        assertEquals("delivered",value.get());
        restart(source,id);
        var confirmed=awaitState(source,id,"CRM_WRITE","DONE");
        assertEquals("SENT",confirmed.get("outbox_state"));
        assertTrue(((JsonNode)confirmed.get("result")).path("applied").asBoolean());
        assertEquals(2,reads.get());
        assertEquals(1,writes.get());
        assertEquals("SENT",connections.syncStatus(source.actor::toString,ownerRequest(),id).get("outbox_state"));
    }

    @Test void keepsTheFirmWritableWhileAnOlderProjectionReadsTheProvider() throws Exception {
        var source=projectionSource();
        UUID delivery=projectionDelivery(source);
        var reading=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var reads=new AtomicInteger();
        var sent=new CopyOnWriteArrayList<String>();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.get.json")) {
                if (reads.incrementAndGet()==1) {
                    reading.countDown();
                    assertTrue(release.await(6,TimeUnit.SECONDS));
                }
                return itemWithResult(sent.isEmpty()?"":sent.getLast());
            }
            assertEquals(REST+"crm.item.update.json",path);
            JsonNode body=invocation.getArgument(4);
            sent.add(body.path("fields").path("ufCrmResult").asText());
            return db.tree(Map.of("result",true));
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        UUID first=project(source,delivery,"rescheduled",false);
        assertTrue(reading.await(5,TimeUnit.SECONDS));
        UUID next;
        try (var caller=Executors.newSingleThreadExecutor()) {
            try {
                next=caller.submit(()->project(source,delivery,"delivered",false)).get(3,TimeUnit.SECONDS);
                assertEquals("SUPERSEDED",jobs.status(source.tenant,first,"CRM_WRITE").get("outbox_state"));
            } finally {
                release.countDown();
            }
        }
        var obsolete=awaitState(source,first,"CRM_WRITE","DONE");
        assertFalse(((JsonNode)obsolete.get("result")).path("applied").asBoolean());
        assertEquals("SENT",awaitState(source,next,"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals(List.of("delivered"),sent);
    }

    @Test void keepsTheWritePendingUntilTheDedicatedFieldCanBeReadBack() throws Exception {
        var source=projectionSource();
        UUID delivery=projectionDelivery(source);
        var visible=new AtomicReference<>("");
        var attempts=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.get.json")) return itemWithResult(visible.get());
            assertEquals(REST+"crm.item.update.json",path);
            attempts.incrementAndGet();
            return db.tree(Map.of("result",true));
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());
        UUID id=project(source,delivery,"delivered",false);
        var paused=awaitState(source,id,"CRM_WRITE","QUEUED");
        assertEquals("CRM_PROJECTION_UNCONFIRMED",paused.get("error_code"));
        assertEquals("PENDING",paused.get("outbox_state"));
        visible.set("delivered");
        restart(source,id);
        assertEquals("SENT",awaitState(source,id,"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals(1,attempts.get());
    }

    @Test void projectsOnlyTheApprovedAmoFieldAndConfirmsItById() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        installProjectionField(source,"99");
        UUID delivery=projectionDelivery(source,db.read("""
            {"id":42,"pipeline_id":7,"status_id":11,"updated_at":1796330900,
             "custom_fields_values":[{"field_id":5,"values":[{"value":"Test address"}]},
               {"field_id":12,"values":[{"value":"2026-12-18"}]}]}
            """));
        var requests=new CopyOnWriteArrayList<String>();
        var value=new AtomicReference<>("");
        doAnswer(invocation->{
            String method=invocation.getArgument(2),path=invocation.getArgument(3);
            requests.add(method);
            if (method.equals("GET")) {
                assertEquals("/api/v4/leads/42?with=contacts",path);
                return db.tree(Map.of("id",42,"custom_fields_values",List.of(Map.of("field_id",99,"values",List.of(Map.of("value",value.get()))))));
            }
            assertEquals("PATCH",method);
            assertEquals("/api/v4/leads/42",path);
            JsonNode body=invocation.getArgument(4);
            assertEquals(db.tree(Map.of("custom_fields_values",
                List.of(Map.of("field_id",99L,"values",List.of(Map.of("value","delivered")))))),body);
            value.set("delivered");
            return db.json.createObjectNode();
        }).when(transport).call(eq("AMOCRM"),eq(AMO),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));
        UUID id=project(source,delivery,"delivered",false);
        assertEquals("SENT",awaitState(source,id,"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals(List.of("GET","PATCH","GET"),requests);
    }

    @Test void aRemappedOrDisabledDestinationDoesNotReceiveQueuedWrites() throws Exception {
        var source=projectionSource();
        UUID delivery=projectionDelivery(source);
        UUID stale=project(source,delivery,"rescheduled",true);
        var calls=new CopyOnWriteArrayList<String>();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            calls.add(path);
            if (path.equals(REST+"crm.item.fields.json")) return db.read("""
                {"result":{"fields":{"ufCrmDate":{},"ufCrmAddress":{},"ufCrmWeight":{},
                    "ufCrmNewResult":{"type":"string"}}}}
                """);
            if (path.equals(REST+"crm.item.list.json")) {
                JsonNode filter=invocation.<JsonNode>getArgument(4).path("filter");
                assertTrue(filter.has("=categoryId"));
                assertEquals(0,filter.path("=categoryId").asInt());
                return bitrixPage(null,deal(42,"READY",0));
            }
            throw new AssertionError("An unapproved projection attempted remote I/O: "+path);
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());
        var request=ownerRequest();
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
        rules.put("result_field","ufCrmNewResult");
        var body=db.json.createObjectNode().set("mapping",rules);
        var preview=connections.preview(source.actor::toString,request,source.id,body);
        var activation=db.tree(Map.of("mapping",rules,"schema_hash",preview.get("schema_hash"),"mapping_hash",preview.get("mapping_hash")));
        assertEquals(3,connections.mapping(source.actor::toString,request,source.id,"2",activation).get("version"));
        var mappingCalls=List.copyOf(calls);
        restart(source,stale);
        assertEquals("CRM_PROJECTION_FIELD_CHANGED",awaitState(source,stale,"CRM_WRITE","FAILED").get("error_code"));

        UUID newWrite=project(source,delivery,"delivered",true);
        assertEquals("SUPERSEDED",jobs.status(source.tenant,stale,"CRM_WRITE").get("outbox_state"));
        assertEquals("JOB_NOT_RETRYABLE",assertThrows(Problem.class,()->connections.retry(source.actor::toString,request,stale)).getMessage());
        assertEquals(204,connections.disable(source.actor::toString,request,source.id).getStatusCode().value());
        assertEquals("CANCELLED",awaitState(source,newWrite,"CRM_WRITE","CANCELLED").get("outbox_state"));
        assertEquals(mappingCalls,calls);
    }

    @Test void reviewShowsSourceAndNormalizedValuesAndBindsActivationToAValidReview() {
        var source=source("AMOCRM",AMO,amoCredentials());
        db.run("update tenants set timezone='Pacific/Kiritimati' where id=?",source.tenant);
        var fieldList=db.read("""
            {"_embedded":{"custom_fields":[{"id":5,"name":"Address","type":"text"},{"id":12,"name":"Date","type":"date"}]}}
            """);
        long timestamp=Instant.parse("2026-12-05T22:30:00Z").getEpochSecond();
        var documented=db.tree(Map.of("id",42,"pipeline_id",7,"status_id",11,"updated_at",timestamp,
            "custom_fields_values",List.of(Map.of("field_id",5,"values",List.of(Map.of("value","  Address example  "))),
                Map.of("field_id",12,"values",List.of(Map.of("value",timestamp))))));
        var cancelled=db.tree(Map.of("id",43,"pipeline_id",7,"status_id",143,"updated_at",timestamp));
        var calls=new AtomicInteger();
        doAnswer(invocation->{
            calls.incrementAndGet();
            String path=invocation.getArgument(3);
            if (path.equals(FIELDS)) return fieldList;
            if (path.equals("/api/v4/leads/pipelines")) return db.read("""
                {"_embedded":{"pipelines":[{"id":7,"name":"Retail","sort":10}]}}
                """);
            if (path.equals("/api/v4/leads/pipelines/7")) return db.read("""
                {"id":7,"_embedded":{"statuses":[{"id":11,"name":"Ready","pipeline_id":7,"sort":10},
                  {"id":143,"name":"Cancelled","pipeline_id":7,"sort":11000}]}}
                """);
            if (path.startsWith("/api/v4/leads?")) {
                assertTrue(path.endsWith("filter%5Bpipeline_id%5D%5B0%5D=7"));
                return db.tree(Map.of("_embedded",Map.of("leads",List.of(documented,cancelled))));
            }
            if (path.equals("/api/v4/leads/42?with=contacts")) return documented;
            if (path.equals("/api/v4/leads/99?with=contacts")) return db.json.nullNode();
            throw new AssertionError(path);
        }).when(transport).call(eq("AMOCRM"),eq(AMO),eq("GET"),anyString(),any(),nullable(String.class),nullable(String.class));
        var request=ownerRequest();
        var rules=crm.load(source.tenant,source.id,null).mapping();
        var activation=db.tree(Map.of("mapping",rules,"schema_hash",db.hash(fieldList.path("_embedded").path("custom_fields")),
            "mapping_hash",db.hash(rules)));
        assertEquals("MAPPING_PREVIEW_REQUIRED",assertThrows(Problem.class,()->
            connections.mapping(source.actor::toString,request,source.id,"1",activation)).getMessage());
        assertEquals(0,calls.get());
        assertEquals(List.of(new CrmProfile.CatalogOption("7","Retail")),
            connections.pipelines(source.actor::toString,request,source.id).get("items"));
        assertEquals(List.of(new CrmProfile.CatalogOption("11","Ready"),new CrmProfile.CatalogOption("143","Cancelled")),
            connections.stages(source.actor::toString,request,source.id,"7").get("items"));
        var preview=connections.preview(source.actor::toString,request,source.id,db.tree(Map.of("mapping",rules)));
        var samples=db.tree(preview.get("samples"));
        assertEquals(2,samples.size());
        var first=samples.path(0);
        assertEquals("2026-12-06",first.path("normalized").path("delivery_date").asText());
        assertEquals("blocked",first.path("classification").asText());
        assertEquals("WEIGHT_REQUIRED",first.path("issues").path(0).asText());
        assertEquals(300,first.path("defaults").path("service_seconds").asInt());
        assertEquals("cancelled",samples.path(1).path("classification").asText());
        assertTrue(samples.path(1).path("fields").isEmpty());
        var address=first.path("fields").valueStream().filter(field->"address".equals(field.path("key").asText())).findFirst().orElseThrow();
        assertEquals("5",address.path("source_field").asText());
        assertEquals("  Address example  ",address.path("source_value").asText());
        assertEquals("Address example",address.path("normalized_value").asText());
        assertTrue(deliveries(source).isEmpty());
        var other=UUID.randomUUID();
        db.run("insert into users(id,email,name,password_hash) values(?,?,'Another administrator','test')",other,other+"@qa.routebridge.local");
        db.run("insert into memberships(tenant_id,user_id,role) values(?,?,'ADMIN')",source.tenant,other);
        assertEquals("MAPPING_PREVIEW_REQUIRED",assertThrows(Problem.class,()->
            connections.mapping(other::toString,ownerRequest(),source.id,"1",activation)).getMessage());
        db.run("update tenants set timezone='UTC' where id=?",source.tenant);
        assertEquals("MAPPING_PREVIEW_REQUIRED",assertThrows(Problem.class,()->
            connections.mapping(source.actor::toString,request,source.id,"1",activation)).getMessage());
        db.run("update tenants set timezone='Pacific/Kiritimati' where id=?",source.tenant);
        db.run("update crm_mapping_previews set expires_at=now() where tenant_id=?",source.tenant);
        assertEquals("MAPPING_PREVIEW_REQUIRED",assertThrows(Problem.class,()->
            connections.mapping(source.actor::toString,request,source.id,"1",activation)).getMessage());

        db.run("update tenants set timezone='UTC' where id=?",source.tenant);
        var byId=connections.preview(source.actor::toString,request,source.id,
            db.tree(Map.of("mapping",rules,"sample_ids",List.of("42","99"))));
        var selected=db.tree(byId.get("samples"));
        assertEquals("SELECTED_IDS",byId.get("scope"));
        assertEquals("2026-12-05",selected.path(0).path("normalized").path("delivery_date").asText());
        assertEquals("CRM_OBJECT_NOT_VISIBLE",selected.path(1).path("issues").path(0).asText());
        assertEquals(2,connections.mapping(source.actor::toString,request,source.id,"1",activation).get("version"));
        assertFalse(db.optional("select 1 from crm_mapping_previews where tenant_id=?",source.tenant).isPresent());
        assertTrue(deliveries(source).isEmpty());
    }

    @Test void checksSelectedStageCodesAgainBeforeActivatingAGuidedMapping() {
        var source=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        var other=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        var calls=new AtomicInteger();
        var label=new AtomicReference<>("Ready to dispatch");
        doAnswer(invocation->{
            calls.incrementAndGet();
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.fields.json")) return bitrixFields();
            if (path.equals(REST+"crm.item.list.json")) return bitrixPage(null,deal(42,"READY",0));
            if (path.equals(REST+"crm.status.list.json")) {
                var rows=db.json.createObjectNode();
                var stages=rows.putArray("result");
                if (label.get()!=null) stages.addObject().put("STATUS_ID","READY").put("NAME",label.get()).put("ENTITY_ID","DEAL_STAGE");
                stages.addObject().put("STATUS_ID","CANCEL").put("NAME","Cancelled").put("ENTITY_ID","DEAL_STAGE");
                return rows;
            }
            throw new AssertionError(path);
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());
        var request=ownerRequest();
        assertEquals(404,assertThrows(Problem.class,()->connections.stages(other.actor::toString,request,source.id,"0")).status);
        assertEquals(400,assertThrows(Problem.class,()->connections.stages(source.actor::toString,request,source.id,"0&invalid=true")).status);
        assertEquals(0,calls.get());
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
        rules.put("verify_stage_catalog",true);
        var tested=connections.preview(source.actor::toString,request,source.id,db.tree(Map.of("mapping",rules)));
        var activation=db.tree(Map.of("mapping",rules,"schema_hash",tested.get("schema_hash"),"mapping_hash",tested.get("mapping_hash")));
        label.set(null);
        var missing=assertThrows(Problem.class,()->connections.mapping(source.actor::toString,request,source.id,"1",activation));
        assertEquals("CRM_MAPPING_STAGE_MISSING",missing.getMessage());
        assertEquals(1,crm.load(source.tenant,source.id,null).mappingVersion());
        label.set("Renamed stage");
        assertEquals(2,connections.mapping(source.actor::toString,request,source.id,"1",activation).get("version"));
        assertTrue(crm.load(source.tenant,source.id,null).mapping().path("verify_stage_catalog").asBoolean());
    }

    @Test void aNewOutcomeSupersedesEarlierWorkWithProjectionTurnedOff() {
        var source=projectionSource();
        UUID delivery=projectionDelivery(source);
        UUID old=project(source,delivery,"rescheduled",true);
        crm.changeConnection(source.tenant,source.id,()->{
            var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
            rules.remove("result_field");
            db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,3,cast(? as jsonb))",
                source.tenant,source.id,db.write(rules));
            return null;
        });
        assertEquals(old,project(source,delivery,"delivered",false));
        assertEquals("SUPERSEDED",jobs.status(source.tenant,old,"CRM_WRITE").get("outbox_state"));
        assertEquals(1L,db.one("select count(*) total from jobs where tenant_id=? and kind='CRM_WRITE'",source.tenant).get("total"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="RB_CRM_RESTORED_WRITE", matches="[0-9a-f-]{36}")
    void resumesAnOutboxJobRestoredFromBackup() throws Exception {
        UUID job=UUID.fromString(System.getenv("RB_CRM_RESTORED_WRITE"));
        var restored=db.one("""
            select o.tenant_id,o.connection_id,o.state,o.projection_field from outbox o
            join jobs j on j.tenant_id=o.tenant_id and j.dedupe_key=o.id::text where j.id=?
            """,job);
        var source=new Source((UUID)restored.get("tenant_id"),(UUID)restored.get("connection_id"),null);
        assertEquals("PENDING",restored.get("state"));
        assertEquals("ufCrmResult",restored.get("projection_field"));
        var value=new AtomicReference<>("");
        var writes=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.get.json")) return itemWithResult(value.get());
            assertEquals(REST+"crm.item.update.json",path);
            JsonNode body=invocation.getArgument(4);
            assertEquals(db.tree(Map.of("ufCrmResult","delivered")),body.path("fields"));
            writes.incrementAndGet();
            value.set("delivered");
            return db.tree(Map.of("result",true));
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        restart(source,job);
        var confirmed=awaitState(source,job,"CRM_WRITE","DONE");
        assertEquals("SENT",confirmed.get("outbox_state"));
        assertEquals(1,writes.get());
        assertEquals(1,confirmed.get("attempts"));
    }

    private Source projectionSource() {
        var source=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        installProjectionField(source,"ufCrmResult");
        return source;
    }

    private void installProjectionField(Source source,String field) {
        var c=crm.load(source.tenant,source.id,null);
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)c.mapping();
        rules.put("result_field",field);
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,2,cast(? as jsonb))",
            source.tenant,source.id,db.write(profile.verifyMapping(rules,c.provider())));
    }

    private UUID projectionDelivery(Source source) {
        return projectionDelivery(source,deal(42,"READY",0));
    }

    private UUID projectionDelivery(Source source,JsonNode record) {
        var connection=crm.load(source.tenant,source.id,null);
        String entity=CrmProfile.bitrix(connection)?"deal":"lead";
        var zone=java.time.ZoneId.of("Europe/Chisinau");
        db.locked(source.tenant,()->imports.apply(source.tenant,source.id,entity,profile.sample(connection,record,false,zone),
            true,connection.mappingVersion(),zone));
        return (UUID)deliveries(source).getFirst().get("id");
    }

    private UUID project(Source source,UUID delivery,String outcome,boolean held) {
        return db.locked(source.tenant,()->{
            db.run("update deliveries set execution_state=?,version=version+1 where tenant_id=? and id=?",
                outcome,source.tenant,delivery);
            crm.enqueueProjection(source.tenant,delivery,outcome);
            UUID id=(UUID)db.one("""
                select j.id from jobs j join outbox o on j.tenant_id=o.tenant_id and j.dedupe_key=o.id::text
                where j.tenant_id=? and o.delivery_id=? order by o.desired_version desc limit 1
                """,source.tenant,delivery).get("id");
            if (held) db.run("update jobs set available_at=now()+interval '1 hour' where tenant_id=? and id=?",source.tenant,id);
            return id;
        });
    }

    private void restart(Source source,UUID id) {
        db.run("update jobs set available_at=now() where tenant_id=? and id=?",source.tenant,id);
    }

    private JsonNode itemWithResult(String value) {
        return db.tree(Map.of("result",Map.of("item",deal(42,"READY",0).put("ufCrmResult",value))));
    }

    private MockHttpServletRequest ownerRequest() {
        var request=new MockHttpServletRequest();
        request.getSession().setAttribute(Identity.AUTHENTICATED_AT,Instant.now());
        return request;
    }

    private long requestTime(CrmBudget.Gate gate) {
        return ((Number)db.one("select next_request_ms from crm_request_budgets where scope_key=?",gate.key())
            .get("next_request_ms")).longValue();
    }

    private BasicClassicHttpResponse response(int status,String json) {
        var result=new BasicClassicHttpResponse(status);
        result.setEntity(new StringEntity(json,ContentType.APPLICATION_JSON));
        return result;
    }

    private record Source(UUID tenant,UUID id,UUID actor) {}

    private Source source(String provider,String host,String credentials) {
        var source=new Source(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        boolean bitrix=provider.equals("BITRIX24");
        db.tx(()->{
            db.run("insert into tenants(id,name) values(?,'CRM recovery QA')",source.tenant);
            db.run("insert into users(id,email,name,password_hash) values(?,?,'CRM recovery QA','test')",
                source.actor,source.actor+"@qa.routebridge.local");
            db.run("insert into memberships(tenant_id,user_id,role) values(?,?,'OWNER')",source.tenant,source.actor);
            db.run("""
                insert into connections(tenant_id,id,provider,external_account_id,name,domain,credential,last_attempt_at)
                values(?,?,?,?,'CRM recovery QA',?,?,now())
                """,source.tenant,source.id,provider,bitrix?host:"308",host,transport.seal(source.id,db.read(credentials)));
            var mapping=bitrix?db.read("""
                {"pipeline":"0","ready_statuses":["READY"],"cancel_statuses":["CANCEL"],"use_primary_contact":true,
                 "fields":{"date":"ufCrmDate","address":"ufCrmAddress","weight_grams":"ufCrmWeight"}}
                """):db.read("""
                {"pipeline":"7","ready_statuses":["11"],"cancel_statuses":["143"],"fields":{"address":"5","date":"12"}}
                """);
            db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,1,cast(? as jsonb))",
                source.tenant,source.id,db.write(profile.verifyMapping(mapping,provider)));
            return null;
        });
        return source;
    }

    private Map<String,Object> awaitState(Source source,UUID id,String state) throws InterruptedException {
        return awaitState(source,id,"CRM_SYNC",state);
    }

    private Map<String,Object> awaitState(Source source,UUID id,String kind,String state) throws InterruptedException {
        long deadline=System.nanoTime()+java.time.Duration.ofSeconds(12).toNanos();
        while (System.nanoTime()<deadline) {
            var job=jobs.status(source.tenant,id,kind);
            String current=job.get("state").toString();
            if (state.equals(current) && (!"QUEUED".equals(state) || job.get("error_code")!=null)) return job;
            if (Set.of("FAILED","DONE","CANCELLED").contains(current)) fail(job.toString());
            Thread.sleep(40);
        }
        return fail("Timed out waiting for CRM job "+id+" to reach "+state);
    }

    private Map<String,Object> run(Source source,UUID id) {
        return db.one("select checkpoint,state from sync_runs where tenant_id=? and job_id=?",source.tenant,id);
    }

    private Map<String,Object> connection(Source source) {
        return db.one("select credential,status,external_account_id,last_success_at from connections where tenant_id=? and id=?",
            source.tenant,source.id);
    }

    private JsonNode credential(Source source) {
        return transport.open(source.id,connection(source).get("credential").toString());
    }

    private List<Map<String,Object>> deliveries(Source source) {
        return db.rows("""
            select d.id,s.external_id,d.phone,d.eligibility_state,d.version from deliveries d
            join source_records s on (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
            where s.tenant_id=? and s.connection_id=? order by s.external_id
            """,source.tenant,source.id);
    }

    private JsonNode bitrixFields() {
        return db.read("{\"result\":{\"fields\":{\"ufCrmDate\":{},\"ufCrmAddress\":{},\"ufCrmWeight\":{}}}}");
    }

    private com.fasterxml.jackson.databind.node.ObjectNode deal(int id,String status,int contact) {
        return db.json.createObjectNode().put("id",id).put("stageId",status).put("categoryId",0).put("contactId",contact)
            .put("updatedTime","2026-12-04T00:00:00Z").put("ufCrmDate","2026-12-18")
            .put("ufCrmAddress","Sample address "+id).put("ufCrmWeight",350);
    }

    private JsonNode bitrixPage(Integer next,JsonNode... deals) {
        var page=db.json.createObjectNode();
        if (next!=null) page.put("next",next);
        page.putObject("result").putArray("items").addAll(Arrays.asList(deals));
        return page;
    }

    private JsonNode amoFields() {
        return db.read("{\"_embedded\":{\"custom_fields\":[{\"id\":5},{\"id\":12}]}}");
    }

    private String amoCredentials() {
        return """
            {"access_token":"fixture-old-access","refresh_token":"fixture-old-refresh",
             "client_id":"fixture-client","client_secret":"fixture-private","redirect_uri":"https://pilot.example/callback"}
            """;
    }

    private JsonNode rotated(AtomicInteger refreshes) {
        refreshes.incrementAndGet();
        return db.tree(Map.of("access_token",NEW_ACCESS,"refresh_token","fixture-new-refresh"));
    }

    private Problem unauthorized() {
        return new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
    }
}
