package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
    private static final String KOMMO="pilot.kommo.com";
    private static final String REST="/rest/1/fixture008/";
    private static final String REST_V3="/rest/api/1/fixture008/";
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
    @Autowired ExchangeApi exchange;
    @Autowired MockMvc http;
    @Autowired ApplicationContext context;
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

    @Test void sourceProjectionsExposeOnlyTheOldestUnconfirmedRevisionPerOrder() throws Exception {
        UUID tenant=UUID.randomUUID(),connection=UUID.randomUUID();
        UUID firstOrder=UUID.randomUUID(),secondOrder=UUID.randomUUID();
        UUID accepted=UUID.randomUUID(),loaded=UUID.randomUUID(),independent=UUID.randomUUID();
        String token="qa-"+UUID.randomUUID().toString().replace("-","")+"-fixture";
        var meters=new SimpleMeterRegistry();
        var ops=new OpsMetrics(db,context.getBean(SourceHealth.class),context.getBean(Roads.class),meters,"metrics-fixture");
        var readyGauge=meters.get("routebridge.source.projections.ready").gauge();
        var deferredGauge=meters.get("routebridge.source.projections.deferred").gauge();
        var ageGauge=meters.get("routebridge.source.projections.oldest.pending").gauge();
        ops.refresh();
        double initialReady=readyGauge.value(),initialDeferred=deferredGauge.value();
        db.tx(()->{
            db.run("insert into tenants(id,name) values(?,'Projection sequencing QA')",tenant);
            db.run("""
                insert into connections(tenant_id,id,provider,external_account_id,name,adapter_profile)
                values(?,?,'API','onec:sequencing-qa','Exchange QA','onec-http-exchange')
                """,tenant,connection);
            db.run("insert into api_credentials(tenant_id,connection_id,generation,key_hash) values(?,?,1,?)",
                tenant,connection,Db.sha(token));
            db.run("""
                insert into orders(tenant_id,id,connection_id,entity_type,external_id)
                values(?,?,?,'DOCUMENT','first'),(?,?,?,'DOCUMENT','second')
                """,tenant,firstOrder,connection,tenant,secondOrder,connection);
            db.run("""
                insert into source_projection_feed(tenant_id,id,connection_id,order_id,revision,external_id,payload,created_at)
                values(?,?,?,?,1,'first','{}',statement_timestamp()-interval '2 hours'),
                      (?,?,?,?,2,'first','{}',statement_timestamp()-interval '3 hours'),
                      (?,?,?,?,1,'second','{}',statement_timestamp()-interval '1 hour')
                """,tenant,accepted,connection,firstOrder,tenant,loaded,connection,firstOrder,
                    tenant,independent,connection,secondOrder);
            return null;
        });
        var source=new MockHttpServletRequest();
        source.addHeader("Authorization","Bearer "+token);
        assertEquals(List.of(accepted),projectionIds(source,1));
        assertEquals(List.of(accepted,independent),projectionIds(source,10));
        var blocked=assertThrows(Problem.class,()->exchange.acknowledge(source,loaded));
        assertEquals(409,blocked.status);
        assertEquals("SOURCE_PROJECTION_PREDECESSOR_PENDING",blocked.getMessage());
        var delay=db.tree(Map.of("retry_after_seconds",120));
        assertEquals("SOURCE_PROJECTION_PREDECESSOR_PENDING",
            assertThrows(Problem.class,()->exchange.defer(source,loaded,delay)).getMessage());
        assertTrue(exchange.defer(source,accepted,delay).get("deferred"));
        var scheduled=db.one("select retry_at from source_projection_feed where tenant_id=? and id=?",tenant,accepted).get("retry_at");
        assertTrue(exchange.defer(source,accepted,db.tree(Map.of("retry_after_seconds",300))).get("deferred"));
        assertEquals(scheduled,db.one("select retry_at from source_projection_feed where tenant_id=? and id=?",tenant,accepted).get("retry_at"));
        assertEquals(List.of(independent),projectionIds(source,1));
        ops.refresh();
        assertEquals(initialReady+1,readyGauge.value());
        assertEquals(initialDeferred+1,deferredGauge.value());
        assertTrue(ageGauge.value()>=7200);
        db.run("update connections set status='DISABLED' where tenant_id=? and id=?",tenant,connection);
        ops.refresh();
        assertEquals(initialReady,readyGauge.value());
        assertEquals(initialDeferred,deferredGauge.value());
        db.run("update connections set status='CONNECTED' where tenant_id=? and id=?",tenant,connection);
        assertEquals("SOURCE_PROJECTION_PREDECESSOR_PENDING",
            assertThrows(Problem.class,()->exchange.acknowledge(source,loaded)).getMessage());
        db.run("update source_projection_feed set retry_at=clock_timestamp()-interval '1 second' where tenant_id=? and id=?",
            tenant,accepted);
        assertEquals(List.of(independent,accepted),projectionIds(source,10));
        ops.refresh();
        assertEquals(initialReady+2,readyGauge.value());
        assertEquals(initialDeferred,deferredGauge.value());
        assertTrue(exchange.acknowledge(source,independent).get("acknowledged"));
        assertEquals(List.of(accepted),projectionIds(source,10));

        try (var threads=Executors.newFixedThreadPool(2)) {
            var ready=new CyclicBarrier(2);
            var attempt=(java.util.concurrent.Callable<Boolean>)()->{
                var request=new MockHttpServletRequest();
                request.addHeader("Authorization","Bearer "+token);
                ready.await(5,TimeUnit.SECONDS);
                return exchange.acknowledge(request,accepted).get("acknowledged");
            };
            var first=threads.submit(attempt);
            var retry=threads.submit(attempt);
            assertTrue(first.get(5,TimeUnit.SECONDS));
            assertTrue(retry.get(5,TimeUnit.SECONDS));
        }
        assertFalse(exchange.defer(source,accepted,delay).get("deferred"));
        assertEquals(List.of(loaded),projectionIds(source,10));
        assertTrue(exchange.acknowledge(source,loaded).get("acknowledged"));
        assertEquals(List.of(),projectionIds(source,10));
        ops.refresh();
        assertEquals(initialReady,readyGauge.value());
        assertEquals(initialDeferred,deferredGauge.value());
        meters.close();
    }

    @Test void schemaApprovalWaitsForBothQueuesAndAnAcceptedBatchCanStillBeReplayed() throws Exception {
        var source=new Source(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        String before="a".repeat(64), after="b".repeat(64);
        String token="qa-"+UUID.randomUUID().toString().replace("-","")+"-fixture";
        db.tx(()->{
            db.run("insert into tenants(id,name) values(?,'1C schema transition QA')",source.tenant);
            db.run("insert into users(id,email,name,password_hash) values(?,?,'1C owner QA','test')",
                source.actor,source.actor+"@qa.routebridge.local");
            db.run("insert into memberships(tenant_id,user_id,role) values(?,?,'OWNER')",source.tenant,source.actor);
            db.run("""
                insert into connections(tenant_id,id,provider,external_account_id,name,adapter_profile,
                  source_schema_hash,source_detected_schema_hash,source_agent_queue)
                values(?,?,'API','onec:dock-a','1C schema QA','onec-odata3-agent',?,?,1)
                """,source.tenant,source.id,before,after);
            db.run("insert into api_credentials(tenant_id,connection_id,generation,key_hash) values(?,?,1,?)",
                source.tenant,source.id,Db.sha(token));
            return null;
        });
        var approval=db.json.createObjectNode().put("schema_fingerprint",after);
        var localPending=assertThrows(Problem.class,()->exchange.approve(source.actor::toString,ownerRequest(),source.id,approval));
        assertEquals("SOURCE_SCHEMA_QUEUE_PENDING",localPending.getMessage());

        var authenticated=new MockHttpServletRequest();
        authenticated.addHeader("Authorization","Bearer "+token);
        var heartbeat=db.json.createObjectNode().put("protocol","1").put("schema_fingerprint",after)
            .put("agent_version","1.2.1").put("source_instance","dock-a").put("queued",0);
        exchange.heartbeat(authenticated,heartbeat);
        var batch=db.json.createObjectNode().put("schema_version","1.1");
        var item=batch.putArray("items").addObject().put("operation","cancel").put("source_record_id","000041")
            .put("delivery_key","main").put("source_revision",17).put("source_updated_at","2026-12-07T10:00:00Z");
        var request=post("/v1/import-batches").servletPath("/v1/import-batches").header("Authorization","Bearer "+token)
            .header("X-RouteBridge-Source-Schema",before).header("Idempotency-Key","stable-1c-lot")
            .contentType(MediaType.APPLICATION_JSON);
        var accepted=new AtomicReference<JsonNode>();
        UUID id=db.tx(()->{
            try {
                var reply=http.perform(request.content(db.write(batch))).andExpect(status().isAccepted()).andReturn();
                var response=db.read(reply.getResponse().getContentAsString());
                accepted.set(response);
                UUID job=UUID.fromString(response.path("job_id").asText());
                db.run("update jobs set available_at=now()+interval '1 hour' where tenant_id=? and id=?",source.tenant,job);
                return job;
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
        var serverPending=assertThrows(Problem.class,()->exchange.approve(source.actor::toString,ownerRequest(),source.id,approval));
        assertEquals("SOURCE_SCHEMA_QUEUE_PENDING",serverPending.getMessage());
        assertEquals(before,exchange.status(authenticated).get("source_schema_hash"));

        restart(source,id);
        awaitState(source,id,"IMPORT","DONE");
        assertEquals(after,exchange.approve(source.actor::toString,ownerRequest(),source.id,approval).get("schema_fingerprint"));
        var replay=http.perform(request.content(db.write(batch))).andExpect(status().isAccepted()).andReturn();
        assertEquals(accepted.get(),db.read(replay.getResponse().getContentAsString()));
        item.put("source_revision",18);
        var changed=http.perform(request.content(db.write(batch))).andExpect(status().isConflict()).andReturn();
        assertEquals("IDEMPOTENCY_CONFLICT",db.read(changed.getResponse().getContentAsString()).path("code").asText());
        var old=http.perform(post("/v1/import-batches").servletPath("/v1/import-batches").header("Authorization","Bearer "+token)
            .header("X-RouteBridge-Source-Schema",before).header("Idempotency-Key","never-accepted")
            .contentType(MediaType.APPLICATION_JSON).content(db.write(batch))).andExpect(status().isConflict()).andReturn();
        assertEquals("SOURCE_SCHEMA_CHANGED",db.read(old.getResponse().getContentAsString()).path("code").asText());
    }

    private List<?> projectionIds(MockHttpServletRequest source,int limit) {
        return db.tree(exchange.projections(source,limit)).path("items").valueStream()
            .map(item->Problem.id(item,"id")).toList();
    }

    @Test void amoCrmUsesAnOptInDeltaAndRestartsAsAFullScanWhenTheProviderIgnoresOrRejectsTheFilter() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        var scenario=new AtomicInteger();
        var snapshots=new AtomicInteger();
        var deferSnapshot=new java.util.concurrent.atomic.AtomicBoolean(true);
        var filteredPages=new CopyOnWriteArrayList<Integer>();
        var query=java.util.regex.Pattern.compile(".*[&?]page=(\\d+)&filter\\[updated_at\\]\\[from\\]=(\\d+)&filter\\[updated_at\\]\\[to\\]=(\\d+)");
        doAnswer(call->{
            String path=call.getArgument(3);
            if (FIELDS.equals(path)) return amoFields();
            if (path.equals("/api/v4/leads/42?with=contacts")) return amoLead(42);
            if (path.startsWith("/api/v4/leads?")) {
                if (path.contains("filter%5Bupdated_at")) {
                    var match=query.matcher(java.net.URLDecoder.decode(path,java.nio.charset.StandardCharsets.UTF_8));
                    assertTrue(match.matches());
                    int page=Integer.parseInt(match.group(1));
                    long since=Long.parseLong(match.group(2)), through=Long.parseLong(match.group(3));
                    assertTrue(through>=since);
                    filteredPages.add(page);
                    if (scenario.get()==3) throw Problem.bad("CRM_REQUEST_REJECTED");
                    if (scenario.get()>=4) throw new Problem(403,"CRM_PERMISSION_LOST",Map.of());
                    if (page==2) return leadsPage(((com.fasterxml.jackson.databind.node.ObjectNode)amoLead(99))
                        .put("updated_at",since-1),false);
                    return leadsPage(((com.fasterxml.jackson.databind.node.ObjectNode)amoLead(42))
                        .put("updated_at",through).put("status_id",143),scenario.get()==2);
                }
                if (scenario.get()==2 && deferSnapshot.getAndSet(false)) throw new Crm.RateLimit(60,false);
                if (scenario.get()==5) throw new Problem(403,"CRM_PERMISSION_LOST",Map.of());
                snapshots.incrementAndGet();
                var body=db.json.createObjectNode();
                body.putObject("_embedded").putArray("leads").add(amoLead(42)).add(amoLead(43));
                return body;
            }
            throw new AssertionError(path);
        }).when(transport).call(eq("AMOCRM"),eq(AMO),eq("GET"),anyString(),isNull(),nullable(String.class),nullable(String.class));

        var request=ownerRequest();
        var schema=connections.schema(source.actor::toString,request,source.id);
        assertEquals(true,schema.get("can_read_changes"));
        assertFalse(((JsonNode)schema.get("mapping")).path("use_delta").asBoolean());
        assertEquals("configuration_required",SourceAdapter.describe("amocrm-lead-v4").capabilities().get("read_changes"));
        var mapping=db.read("""
            {"pipeline":"7","ready_statuses":["11"],"cancel_statuses":["143"],"use_delta":true,
             "fields":{"address":"5","date":"12"}}
            """);
        var preview=connections.preview(source.actor::toString,request,source.id,
            db.tree(Map.of("mapping",mapping,"sample_ids",List.of("42"))));
        var version=db.tx(()->{
            var activated=connections.mapping(source.actor::toString,request,source.id,"1",db.tree(Map.of(
                "mapping",mapping,"schema_hash",preview.get("schema_hash"),"mapping_hash",preview.get("mapping_hash"))));
            db.run("update connections set last_attempt_at=now() where tenant_id=? and id=?",source.tenant,source.id);
            return activated.get("version");
        });
        assertEquals(2,version);

        UUID bootstrap=crm.enqueuePoll(source.tenant,source.id,"amo-bootstrap");
        assertEquals("ACCESSIBLE_RECORDS",((JsonNode)awaitState(source,bootstrap,"DONE").get("result")).path("scope").asText());
        assertEquals(2,snapshots.get());
        var untouched=deliveries(source).stream().filter(row->row.get("external_id").equals("43")).findFirst().orElseThrow();

        scenario.set(1);
        UUID delta=crm.enqueuePoll(source.tenant,source.id,"amo-delta");
        var changes=(JsonNode)awaitState(source,delta,"DONE").get("result");
        assertEquals("CHANGED_RECORDS",changes.path("scope").asText());
        assertEquals("cancelled",changes.path("items").path(0).path("classification").asText());
        assertEquals(2,snapshots.get());
        assertTrue(deliveries(source).contains(untouched));

        for (int reason:List.of(2,3,4)) {
            scenario.set(reason);
            UUID repair=crm.enqueuePoll(source.tenant,source.id,"amo-reconcile-"+reason);
            if (reason==2) {
                var queued=awaitState(source,repair,"QUEUED");
                assertEquals("CRM_RATE_LIMITED",queued.get("error_code"));
                assertTrue(db.read(run(source,repair).get("checkpoint")).isEmpty());
                restart(source,repair);
            }
            var full=(JsonNode)awaitState(source,repair,"DONE").get("result");
            assertEquals("ACCESSIBLE_RECORDS",full.path("scope").asText());
            assertEquals(2,full.path("total").asInt());
            assertEquals(2,deliveries(source).size());
            var checkpoint=db.read(run(source,repair).get("checkpoint"));
            assertEquals(2,checkpoint.path("pass").asInt());
            assertEquals(2,checkpoint.path("pages").asInt());
        }
        scenario.set(5);
        UUID denied=crm.enqueuePoll(source.tenant,source.id,"amo-permission-lost");
        assertEquals("CRM_PERMISSION_LOST",awaitState(source,denied,"FAILED").get("error_code"));
        assertEquals("PERMISSION_LOST",connection(source).get("status"));
        assertEquals(8,snapshots.get());
        assertEquals(List.of(1,1,2,1,1,1),filteredPages);
    }

    @Test void kommoKeepsItsAccountAndResumesPagedImportAfterTokenRotationAndRateLimit() throws Exception {
        var amo=source("AMOCRM",AMO,amoCredentials());
        var other=source("AMOCRM",AMO,amoCredentials());
        var hostPolicy=new CrmTransport(db,budget,KOMMO,"");
        doAnswer(invocation->hostPolicy.host(invocation.getArgument(0),invocation.getArgument(1)))
            .when(transport).host(anyString(),eq("KOMMO"));
        var account=new AtomicInteger(308);
        var exchanges=new AtomicInteger();
        var refreshes=new AtomicInteger();
        var earlyPages=new AtomicInteger();
        var deferred=new AtomicInteger();
        var writes=new AtomicInteger();
        var projection=new AtomicReference<>("");
        var missing=new java.util.concurrent.atomic.AtomicBoolean();
        var deltaCalls=new AtomicInteger();
        var deltaStarted=new CountDownLatch(1);
        var releaseDelta=new CountDownLatch(1);
        var fetchedBySignal=new CountDownLatch(1);
        doAnswer(invocation->{
            String method=invocation.getArgument(2),path=invocation.getArgument(3),token=invocation.getArgument(5);
            JsonNode body=invocation.getArgument(4);
            if (path.equals("/oauth2/access_token")) {
                assertEquals("POST",method);
                if ("authorization_code".equals(body.path("grant_type").asText())) {
                    assertEquals("kommo-code-fixture",body.path("code").asText());
                    exchanges.incrementAndGet();
                    return db.tree(Map.of("access_token","kommo-old","refresh_token","kommo-refresh-a"));
                }
                assertEquals("refresh_token",body.path("grant_type").asText());
                assertEquals("kommo-refresh-a",body.path("refresh_token").asText());
                refreshes.incrementAndGet();
                return db.tree(Map.of("access_token","kommo-new","refresh_token","kommo-refresh-b"));
            }
            if (path.equals("/api/v4/account")) return db.tree(Map.of("id",account.get(),"subdomain","pilot"));
            if (path.equals(FIELDS)) return db.read("""
                {"_embedded":{"custom_fields":[{"id":501,"type":"text"},{"id":502,"type":"date"},
                  {"id":503,"type":"numeric"},{"id":504,"type":"text"}]}}
                """);
            if (path.contains("filter%5Bupdated_at%5D")) {
                deltaCalls.incrementAndGet();
                assertTrue(path.matches(".*updated_at%5D%5Bfrom%5D=\\d+&filter%5Bupdated_at%5D%5Bto%5D=\\d+"));
                deltaStarted.countDown();
                assertTrue(releaseDelta.await(8,TimeUnit.SECONDS));
                return leadsPage(kommoLead(42,13,projection.get()),false);
            }
            if (path.startsWith("/api/v4/leads?") && path.endsWith("page=1")) {
                earlyPages.incrementAndGet();
                return leadsPage(kommoLead(42,11,projection.get()),true);
            }
            if (path.startsWith("/api/v4/leads?") && path.endsWith("page=2")) {
                if ("kommo-old".equals(token)) throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
                assertEquals("kommo-new",token);
                if (deferred.getAndIncrement()==0) throw new Crm.RateLimit(60,false);
                return leadsPage(kommoLead(43,11,projection.get()),false);
            }
            if (path.equals("/api/v4/leads/42?with=contacts")) return kommoLead(42,11,projection.get());
            if (path.equals("/api/v4/leads/43?with=contacts")) {
                if (missing.get()) {
                    fetchedBySignal.countDown();
                    throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
                }
                return kommoLead(43,11,projection.get());
            }
            if (path.equals("/api/v4/leads/43") && method.equals("PATCH")) {
                assertEquals(504,body.path("custom_fields_values").path(0).path("field_id").asInt());
                projection.set(body.path("custom_fields_values").path(0).path("values").path(0).path("value").asText());
                writes.incrementAndGet();
                return db.tree(Map.of("id",43));
            }
            if (path.equals("/api/v4/contacts/22")) return db.read("""
                {"id":22,"name":"Ana Ceban","custom_fields_values":[{"field_code":"PHONE","values":[{"value":"+37322300000"}]}]}
                """);
            if (path.equals("/api/v4/companies/81")) return db.tree(Map.of("id",81,"name","Atelier QA"));
            if (path.contains("/links?")) return db.read("""
                {"_embedded":{"links":[{"to_entity_id":617,"to_entity_type":"catalog_elements","metadata":{"catalog_id":91,"quantity":2.75}}]}}
                """);
            if (path.equals("/api/v4/catalogs/91/elements/617")) return db.tree(Map.of("id",617,"name","Profil QA"));
            throw new AssertionError(method+" "+path);
        }).when(transport).call(eq("KOMMO"),eq(KOMMO),anyString(),anyString(),nullable(JsonNode.class),nullable(String.class),nullable(String.class));

        var request=ownerRequest();
        var created=connections.create(amo.actor::toString,request,db.read("""
            {"provider":"KOMMO","name":"Kommo QA","domain":"pilot.kommo.com","authorization_code":"kommo-code-fixture",
             "client_id":"kommo-client","client_secret":"kommo-secret-fixture","redirect_uri":"https://bridge.example/return"}
            """));
        var source=new Source(amo.tenant,(UUID)created.get("id"),amo.actor);
        String callback=(String)created.get("callback_path");
        assertEquals("kommo-lead-v4",created.get("adapter_profile"));
        assertTrue(callback.startsWith("/callbacks/kommo/"));
        assertNotEquals(amo.id,source.id);
        assertEquals("308",connections.details(source.actor::toString,request,source.id).get("external_account_id"));
        assertEquals("308",connections.details(amo.actor::toString,request,amo.id).get("external_account_id"));
        assertEquals(404,assertThrows(Problem.class,()->connections.details(other.actor::toString,request,source.id)).status);
        assertEquals(1,exchanges.get());
        assertTrue((Boolean)connections.schema(source.actor::toString,request,source.id).get("can_read_changes"));

        var mapping=db.read("""
            {"pipeline":"7","ready_statuses":["11"],"cancel_statuses":["13"],"use_delta":true,
             "fields":{"address":"501","date":"502","weight_grams":"503"},"units":{"weight_grams":"kg"},
             "use_primary_contact":true,"use_contact_name":true,"use_company":true,"read_products":true,
             "product_catalog_id":"91","product_unit":"m","result_field":"504","link_order":true}
            """);
        var tested=connections.preview(source.actor::toString,request,source.id,
            db.tree(Map.of("mapping",mapping,"sample_ids",List.of("42"))));
        var sample=db.tree(tested).path("samples").path(0).path("normalized");
        assertEquals("Atelier QA",sample.path("recipient").path("company").asText());
        assertEquals("91:617",sample.path("items").path(0).path("line_id").asText());
        assertEquals(2.75,sample.path("items").path(0).path("quantity").asDouble());
        assertEquals("https://pilot.kommo.com/leads/detail/42",sample.path("source_url").asText());
        connections.mapping(source.actor::toString,request,source.id,"0",db.tree(Map.of("mapping",mapping,
            "schema_hash",tested.get("schema_hash"),"mapping_hash",tested.get("mapping_hash"))));
        UUID full=crm.enqueue(source.tenant,source.id,"kommo-bootstrap");
        awaitState(source,full,"QUEUED");
        assertEquals(1,earlyPages.get());
        assertEquals(1,refreshes.get());
        assertEquals(1,deliveries(source).size());
        restart(source,full);
        var imported=(JsonNode)awaitState(source,full,"DONE").get("result");
        assertEquals("ACCESSIBLE_RECORDS",imported.path("scope").asText());
        assertEquals(2,imported.path("total").asInt());
        assertEquals(2,earlyPages.get());
        var first=db.one("""
            select d.weight_grams,d.contact_name,d.phone,d.id from deliveries d join source_records s
              on (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id) where s.tenant_id=? and s.connection_id=? and s.external_id='42'
            """,source.tenant,source.id);
        assertEquals(1250L,first.get("weight_grams"));
        assertEquals("Ana Ceban",first.get("contact_name"));
        assertEquals("+37322300000",first.get("phone"));

        UUID deltaId=crm.enqueuePoll(source.tenant,source.id,"kommo-fixture"),manualId;
        try {
            assertTrue(deltaStarted.await(6,TimeUnit.SECONDS));
            var manual=(Map<?,?>)connections.sync(source.actor::toString,request,source.id,"poll:kommo-fixture").getBody();
            manualId=(UUID)manual.get("job_id");
            assertNotEquals(deltaId,manualId);
            assertEquals("QUEUED",jobs.status(source.tenant,manualId,"CRM_SYNC").get("state"));
        } finally {
            releaseDelta.countDown();
        }
        var delta=(JsonNode)awaitState(source,deltaId,"DONE").get("result");
        assertEquals("CHANGED_RECORDS",delta.path("scope").asText());
        assertEquals(1,deltaCalls.get());
        assertEquals("cancelled",delta.path("items").path(0).path("classification").asText());
        assertEquals(2,deliveries(source).size());

        var manualResult=(JsonNode)awaitState(source,manualId,"DONE").get("result");
        assertEquals("ACCESSIBLE_RECORDS",manualResult.path("scope").asText());
        assertEquals(1,deltaCalls.get());

        var delivery=(UUID)deliveries(source).stream().filter(row->row.get("external_id").equals("43")).findFirst().orElseThrow().get("id");
        UUID output=project(source,delivery,"delivered",false);
        assertEquals("SENT",awaitState(source,output,"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals("delivered",projection.get());
        assertEquals(1,writes.get());

        String signal="leads%5Bupdate%5D%5B0%5D%5Bid%5D=43";
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(signal+"&leads%5Bupdate%5D%5B0%5D%5Baccount_id%5D=309")).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(signal+"&account%5Bsubdomain%5D=other")).andExpect(status().isForbidden());
        missing.set(true);
        String deleted="leads%5Bdelete%5D%5B0%5D%5Bid%5D=43";
        for (int duplicate=0;duplicate<2;duplicate++) http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(deleted)).andExpect(status().isAccepted());
        assertTrue(fetchedBySignal.await(10,TimeUnit.SECONDS));
        var job=db.one("""
            select id from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key like ?
            """,source.tenant,source.id+":inbox:%");
        var scoped=(JsonNode)awaitState(source,(UUID)job.get("id"),"DONE").get("result");
        assertEquals("SIGNALLED_RECORDS",scoped.path("scope").asText());
        assertEquals("CRM_OBJECT_NOT_VISIBLE",scoped.path("items").path(0).path("code").asText());
        assertEquals(1L,db.one("select count(*) count from inbox where tenant_id=? and connection_id=?",source.tenant,source.id).get("count"));
        account.set(309);
        assertEquals("CRM_ACCOUNT_CHANGED",assertThrows(Problem.class,()->connections.reconnect(source.actor::toString,
            request,source.id,db.tree(Map.of("access_token","rejected-new-account")))).getMessage());
    }

    private JsonNode leadsPage(JsonNode lead,boolean hasNext) {
        var page=db.json.createObjectNode();
        page.putObject("_embedded").putArray("leads").add(lead);
        if (hasNext) page.putObject("_links").putObject("next").put("href","https://pilot.kommo.com/api/v4/leads?page=2");
        return page;
    }

    private JsonNode kommoLead(int id,int stage,String result) {
        return db.tree(Map.of("id",id,"pipeline_id",7,"status_id",stage,"updated_at",1760000000+(stage==13?30:0),
            "custom_fields_values",List.of(Map.of("field_id",501,"values",List.of(Map.of("value","Adresa QA"))),
                Map.of("field_id",502,"values",List.of(Map.of("value","2026-12-08"))),
                Map.of("field_id",503,"values",List.of(Map.of("value","1.25"))),
                Map.of("field_id",504,"values",List.of(Map.of("value",result)))),
            "_embedded",Map.of("contacts",List.of(Map.of("id",22,"is_main",true),Map.of("id",23,"is_main",false)),
                "companies",List.of(Map.of("id",81)))));
    }

    @Test void bitrixV3ResumesAfterRateLimitAndKeepsDealLeadAndSmartProcessSeparate() throws Exception {
        var owner=source("AMOCRM",AMO,amoCredentials());
        var other=source("AMOCRM",AMO,amoCredentials());
        var policy=new CrmTransport(db,budget,BITRIX,"");
        doAnswer(call->policy.host(call.getArgument(0),call.getArgument(1))).when(transport).host(anyString(),eq("BITRIX24"));
        var earlyPages=new AtomicInteger();
        var retries=new AtomicInteger();
        var remotePagePending=new CountDownLatch(1);
        var releaseRemotePage=new CountDownLatch(1);
        var written=new AtomicReference<>("");
        var updates=new AtomicInteger();
        doAnswer(call->{
            String path=call.getArgument(3);
            JsonNode body=call.getArgument(4);
            if (path.equals(REST+"crm.item.fields.json")) return bitrixFields();
            if (path.equals(REST+"crm.status.list.json")) {
                assertEquals("STATUS",body.at("/filter/ENTITY_ID").asText());
                return db.tree(Map.of("result",List.of(Map.of("ENTITY_ID","STATUS","STATUS_ID","READY","NAME","Pregătit","SORT",10),
                    Map.of("ENTITY_ID","STATUS","STATUS_ID","CANCEL","NAME","Anulat","SORT",20))));
            }
            assertTrue(path.startsWith(REST_V3),"REST 3.0 paths use /rest/api and no .json suffix");
            String method=path.substring(REST_V3.length());
            if (method.endsWith(".field.list")) return bitrixV3Fields(body);
            if (method.endsWith(".category.list")) return v3Rows(List.of(Map.of("id",7,"name","Livrări","sort",10)));
            if (method.endsWith(".category.stage.list")) {
                assertEquals(db.tree(List.of("categoryId","=",7L)),body.path("filter"));
                return v3Rows(List.of(Map.of("categoryId",7,"stageId","READY","name","Pregătit","sort",10),
                    Map.of("categoryId",7,"stageId","CANCEL","name","Anulat","sort",20)));
            }
            if (method.endsWith(".productrow.list")) {
                assertEquals("ownerId",body.at("/filter/0/0").asText());
                assertTrue(body.at("/filter/0/2").asInt()>0);
                return v3Rows(List.of(Map.of("id",706,"productId",22,"productName","Profil QA","measureName","m","quantity",1.375)));
            }
            if (method.equals("crm.contact.get")) return v3Item(Map.of("id",23,"name","Ana","lastName","Ceban",
                "phone",List.of(Map.of("value","+37322300000"))));
            if (method.equals("crm.company.get")) return v3Item(Map.of("id",81,"title","Atelier QA"));
            if (method.endsWith(".get")) {
                assertTrue(body.path("select").toString().contains("UF_CRM_RESULT"));
                int id=body.path("id").asInt();
                return v3Item(bitrixV3Record(method,id,"READY",id==51?written.get():""));
            }
            if (method.endsWith(".update")) {
                assertEquals("crm.deal.update",method);
                assertEquals(51,body.path("id").asInt());
                assertEquals(db.tree(Map.of("UF_CRM_RESULT","delivered")),body.path("fields"));
                written.set(body.at("/fields/UF_CRM_RESULT").asText());
                updates.incrementAndGet();
                return db.tree(Map.of("result",true));
            }
            assertTrue(method.endsWith(".list"));
            if (body.at("/pagination/limit").asInt()==1) {
                assertEquals(db.tree(List.of("id")),body.path("select"));
                return v3Rows(List.of(Map.of("id",42)));
            }
            assertEquals("ASC",body.at("/order/id").asText());
            assertEquals(50,body.at("/pagination/limit").asInt());
            assertFalse(body.has("start"));
            assertFalse(body.has("entityTypeId"));
            if (!method.equals("crm.deal.list")) return v3Rows(List.of(bitrixV3Record(method,42,"READY","")));

            var filters=body.path("filter");
            for (var filter:filters) if (filter.path(0).asText().equals("updatedTime")) {
                assertEquals(">=",filter.path(1).asText());
                var lower=Instant.parse(filter.path(2).asText());
                assertEquals("<=",filters.get(1).path(1).asText());
                var upper=Instant.parse(filters.get(1).path(2).asText());
                assertFalse(upper.isBefore(lower));
                return v3Rows(List.of(bitrixV3Record(method,42,"CANCEL","").put("updatedTime",upper.toString())));
            }
            if (!filters.isMissingNode()) {
                assertEquals(db.tree(List.of(List.of("id",">",50))),filters);
                int attempt=retries.getAndIncrement();
                if (attempt==0) throw new Crm.RateLimit(60,false);
                if (attempt==1) {
                    remotePagePending.countDown();
                    assertTrue(releaseRemotePage.await(8,TimeUnit.SECONDS));
                }
                return v3Rows(List.of(bitrixV3Record(method,51,"READY","")));
            }
            earlyPages.incrementAndGet();
            return v3Rows(java.util.stream.IntStream.rangeClosed(1,50).mapToObj(id->bitrixV3Record(method,id,id==42?"READY":"DRAFT","")).toList());
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        var request=ownerRequest();
        var dealRequest=bitrixV3Request(BitrixSource.DEAL);
        var dealResponse=connections.create(owner.actor::toString,request,dealRequest);
        var deal=new Source(owner.tenant,(UUID)dealResponse.get("id"),owner.actor);
        assertEquals("CRM_ALREADY_CONNECTED",assertThrows(Problem.class,()->connections.create(owner.actor::toString,request,dealRequest)).getMessage());
        assertEquals("CRM_ALREADY_CONNECTED",assertThrows(Problem.class,()->connections.create(owner.actor::toString,request,
            bitrixV3Request(BitrixSource.CLASSIC))).getMessage());
        var leadResponse=connections.create(owner.actor::toString,request,bitrixV3Request(BitrixSource.LEAD));
        var lead=new Source(owner.tenant,(UUID)leadResponse.get("id"),owner.actor);
        var spaResponse=connections.create(owner.actor::toString,request,bitrixV3Request(BitrixSource.SPA).put("entity_type_id",1038));
        var spa=new Source(owner.tenant,(UUID)spaResponse.get("id"),owner.actor);
        var metadata=connections.details(spa.actor::toString,request,spa.id);
        assertEquals(1038,metadata.get("entity_type_id"));
        assertEquals("rest-3.0",metadata.get("api_version"));
        assertEquals(BITRIX,metadata.get("external_account_id"));
        assertEquals(404,assertThrows(Problem.class,()->connections.details(other.actor::toString,request,spa.id)).status);
        var invalid=bitrixV3Mapping("7").put("result_field","UF_CRM_LOCKED");
        assertEquals("CRM_PROJECTION_FIELD_NOT_WRITABLE",assertThrows(Problem.class,()->connections.preview(deal.actor::toString,request,
            deal.id,db.tree(Map.of("mapping",invalid,"sample_ids",List.of("42"))))).getMessage());
        for (var entity:List.of(deal,lead,spa)) {
            String pipeline=entity.equals(lead)?"0":"7";
            var catalog=db.tree(connections.pipelines(entity.actor::toString,request,entity.id));
            assertEquals(pipeline,catalog.at("/items/0/id").asText());
            var mapping=bitrixV3Mapping(pipeline);
            var preview=connections.preview(entity.actor::toString,request,entity.id,db.tree(Map.of("mapping",mapping,"sample_ids",List.of("42"))));
            var normalized=db.tree(preview).at("/samples/0/normalized");
            assertEquals(1.375,normalized.at("/items/0/quantity").asDouble());
            assertEquals("Atelier QA",normalized.at("/recipient/company").asText());
            assertEquals("Ana Ceban",normalized.path("contact_name").asText());
            connections.mapping(entity.actor::toString,request,entity.id,"0",db.tree(Map.of("mapping",mapping,
                "schema_hash",preview.get("schema_hash"),"mapping_hash",preview.get("mapping_hash"))));
        }
        String dealToken="fixture-deal-event-token";
        connections.configureCallback(deal.actor::toString,request,deal.id,db.tree(Map.of("application_token",dealToken)));
        UUID job=crm.enqueue(deal.tenant,deal.id,"v3-deal-full");
        awaitState(deal,job,"QUEUED");
        assertEquals(50,db.read(run(deal,job).get("checkpoint")).path("cursor").asInt());
        assertEquals(1,earlyPages.get());
        restart(deal,job);
        try {
            assertTrue(remotePagePending.await(8,TimeUnit.SECONDS));
            long started=System.nanoTime();
            http.perform(post((String)dealResponse.get("callback_path")).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("auth%5Bdomain%5D="+BITRIX+"&auth%5Bapplication_token%5D="+dealToken
                    +"&event=ONCRMDEALUPDATE&data%5BFIELDS%5D%5BID%5D=51")).andExpect(status().isAccepted());
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            assertTrue(elapsed<3000,()->"Callback ACK took "+elapsed+" ms while a remote import page was held");
        } finally {
            releaseRemotePage.countDown();
        }
        awaitState(deal,job,"DONE");
        assertEquals(2,earlyPages.get());
        assertEquals(2,deliveries(deal).size());
        UUID dealSignal=(UUID)db.one("select id from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key like ?",
            deal.tenant,deal.id+":inbox:%").get("id");
        assertEquals("SIGNALLED_RECORDS",((JsonNode)awaitState(deal,dealSignal,"DONE").get("result")).path("scope").asText());
        var delta=(JsonNode)awaitState(deal,crm.enqueuePoll(deal.tenant,deal.id,"v3-deal"),"DONE").get("result");
        assertEquals("CHANGED_RECORDS",delta.path("scope").asText());
        assertEquals("cancelled",delta.at("/items/0/classification").asText());
        var delivery=(UUID)deliveries(deal).stream().filter(row->row.get("external_id").equals("51")).findFirst().orElseThrow().get("id");
        assertEquals("SENT",awaitState(deal,project(deal,delivery,"delivered",false),"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals(1,updates.get());
        assertEquals("delivered",written.get());

        String appToken="fixture-app-token";
        connections.configureCallback(spa.actor::toString,request,spa.id,db.tree(Map.of("application_token",appToken)));
        String callback=(String)spaResponse.get("callback_path");
        String form="auth%5Bdomain%5D="+BITRIX+"&auth%5Bapplication_token%5D="+appToken
            +"&event=ONCRMDYNAMICITEMUPDATE_1038&data%5BFIELDS%5D%5BID%5D=42&data%5BFIELDS%5D%5BENTITY_TYPE_ID%5D=1038";
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace("1038","1039"))).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace("ONCRMDYNAMICITEMUPDATE_1038","ONCRMDEALUPDATE"))).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace(appToken,"invalid-token"))).andExpect(status().isForbidden());
        for (int duplicate=0;duplicate<2;duplicate++) http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form)).andExpect(status().isAccepted());
        UUID signalled=inboxJob(spa,null);
        assertEquals("SIGNALLED_RECORDS",((JsonNode)awaitState(spa,signalled,"DONE").get("result")).path("scope").asText());
        awaitState(lead,crm.enqueue(lead.tenant,lead.id,"v3-lead-full"),"DONE");
        assertEquals(1,deliveries(lead).size());
        assertEquals(1,deliveries(spa).size());
        assertEquals(3,db.rows("select entity_type from source_records where tenant_id=? and external_id='42'",owner.tenant).stream()
            .map(row->row.get("entity_type")).distinct().count());
    }

    private JsonNode bitrixV3Fields(JsonNode request) {
        assertTrue(request.path("select").toString().contains("editable"));
        var fields=List.of("id","categoryId","updatedTime","stageId","contactId","companyId","UF_CRM_ADDRESS","UF_CRM_DATE",
            "UF_CRM_WEIGHT","UF_CRM_RESULT","UF_CRM_LOCKED");
        return v3Rows(fields.stream().map(name->Map.of("name",name,"type","string","title",name,"multiple",false,
            "editable",!name.equals("UF_CRM_LOCKED"),"filterable",true,"sortable",true)).toList());
    }

    private com.fasterxml.jackson.databind.node.ObjectNode bitrixV3Request(String profile) {
        return db.json.createObjectNode().put("name",profile).put("provider","BITRIX24").put("adapter_profile",profile)
            .put("domain",BITRIX).put("webhook","1/fixture008");
    }

    private com.fasterxml.jackson.databind.node.ObjectNode bitrixV3Mapping(String pipeline) {
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)db.read("""
            {"ready_statuses":["READY"],"cancel_statuses":["CANCEL"],"verify_stage_catalog":true,"use_delta":true,
              "fields":{"address":"UF_CRM_ADDRESS","date":"UF_CRM_DATE","weight_grams":"UF_CRM_WEIGHT"},"use_primary_contact":true,"use_contact_name":true,
              "use_company":true,"read_products":true,"result_field":"UF_CRM_RESULT","link_order":true}
            """);
        return rules.put("pipeline",pipeline);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode bitrixV3Record(String method,int id,String stage,String result) {
        var item=db.json.createObjectNode().put("id",id).put("stageId",stage).put("updatedTime","2026-12-04T10:00:00Z")
            .put("UF_CRM_ADDRESS","Adresa QA").put("UF_CRM_DATE","2026-12-18").put("UF_CRM_RESULT",result).put("UF_CRM_WEIGHT",2000)
            .put("contactId",23).put("companyId",81);
        if (!method.startsWith("crm.lead.")) item.put("categoryId",7);
        return item;
    }

    private JsonNode v3Rows(List<?> items) { return db.tree(Map.of("result",Map.of("items",items))); }
    private JsonNode v3Item(Object item) { return db.tree(Map.of("result",Map.of("item",item))); }

    @Test void bitrixSaleImportsPropertiesAndAllocatedItemsAndScopesCancellationToOrders() throws Exception {
        String host="sale-"+UUID.randomUUID().toString().substring(0,8)+".bitrix24.example";
        var classic=source("BITRIX24",host,"{\"webhook\":\"1/fixture008\"}");
        var cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        var reads=new CopyOnWriteArrayList<Long>();
        var secondPages=new AtomicInteger();
        var listRequests=new AtomicInteger();
        doAnswer(inv->host).when(transport).host(eq(host),eq("BITRIX24"));
        doAnswer(inv->{
            JsonNode body=inv.getArgument(4);
            String path=inv.getArgument(3);
            return switch (path) {
                case REST+"sale.property.list.json" -> db.read("""
                    {"result":{"properties":[{"id":26,"name":"Adresă QA","active":"Y","multiple":"N","type":"STRING"},
                      {"id":62,"name":"Adresă QA","active":"Y","multiple":"N","type":"STRING"},
                      {"id":21,"name":"Telefon QA","active":"Y","multiple":"N","type":"STRING"}]}}
                    """);
                case REST+"sale.shipmentproperty.list.json" -> db.read("{\"result\":{\"properties\":[]}}");
                case REST+"sale.status.list.json" -> db.read("""
                    {"result":{"statuses":[{"type":"O","id":"N","sort":10},{"type":"O","id":"R","sort":20}]}}
                    """);
                case REST+"sale.statuslang.list.json" -> db.read("""
                    {"result":{"statusLangs":[{"lid":"en","statusId":"R","name":"Ready"}]}}
                    """);
                case REST+"sale.order.list.json" -> {
                    listRequests.incrementAndGet();
                    int after=body.at("/filter/>id").asInt(0);
                    assertEquals(0,body.path("start").asInt(-1));
                    var result=db.json.createObjectNode();
                    var items=result.putObject("result").putArray("orders");
                    if (after==0) {
                        result.put("next",50).put("total",51);
                        for (int id=1;id<=50;id++) items.addObject().put("id",id).put("statusId",id==42?"R":"N")
                            .put("canceled","N").put("dateUpdate","2026-12-04T12:00:00+02:00");
                    } else {
                        assertEquals(50,after);
                        if (secondPages.getAndIncrement()==0) throw new Crm.RateLimit(60,false);
                        items.addObject().put("id",51).put("statusId","R").put("canceled","N").put("dateUpdate","2026-12-04T12:00:00+02:00");
                    }
                    yield result;
                }
                case REST+"sale.order.get.json" -> {
                    long id=body.path("id").asLong();
                    reads.add(id);
                    assertTrue(id==42 || id==51);
                    yield db.read("""
                        {"result":{"order":{"id":%1$d,"statusId":"R","canceled":"%2$s","accountNumber":"000%1$d",
                          "dateUpdate":"%3$s","dateInsert":"2026-12-18T09:00:00+02:00",
                          "propertyValues":[{"orderPropsId":62,"value":"Adresă pentru alt tip"},
                            {"orderPropsId":26,"value":"Adresa QA"},{"orderPropsId":21,"value":"+37322300000"}],
                          "basketItems":[{"id":"12","orderId":"%1$d","productId":100,"name":"Profil QA","quantity":1.375,"measureName":"m"}],
                          "shipments":[{"id":338,"orderId":%1$d,"system":"N","canceled":"N",
                            "shipmentItems":[{"id":320,"orderDeliveryId":338,"basketId":12,"quantity":%4$s}]}]}}}
                        """.formatted(id,cancelled.get()?"Y":"N",cancelled.get()?"2026-12-04T12:01:00+02:00":"2026-12-04T12:00:00+02:00",
                            id==42?"1.375":"1.0"));
                }
                default -> throw new AssertionError("Unexpected Sale request: "+path);
            };
        }).when(transport).call(eq("BITRIX24"),eq(host),eq("POST"),anyString(),any(),isNull());
        var request=ownerRequest();
        var started=connections.create(classic.actor::toString,request,bitrixV3Request(BitrixSource.SALE).put("domain",host));
        var sale=new Source(classic.tenant,(UUID)started.get("id"),classic.actor);
        assertFalse(sale.id.equals(classic.id));
        assertEquals(false,connections.schema(sale.actor::toString,request,sale.id).get("can_request_projection"));
        var metadata=db.tree(connections.details(sale.actor::toString,request,sale.id));
        assertEquals("unavailable",metadata.at("/capabilities/apply_projection").asText());
        var mapping=(com.fasterxml.jackson.databind.node.ObjectNode)db.read("""
            {"pipeline":"0","ready_statuses":["R"],"cancel_statuses":["SALE_CANCELLED"],"read_products":true,
              "fields":{"date":"dateInsert","address":"prop_26","phone":"prop_21","order_number":"accountNumber"}}
            """);
        assertEquals("BITRIX_SALE_READ_ONLY",assertThrows(Problem.class,()->connections.preview(sale.actor::toString,request,sale.id,
            db.tree(Map.of("mapping",mapping.deepCopy().put("result_field","prop_26"))))).getMessage());
        var preview=connections.preview(sale.actor::toString,request,sale.id,db.tree(Map.of("mapping",mapping,"sample_ids",List.of("42","51"))));
        var examples=db.tree(preview).path("samples");
        assertEquals("Adresa QA",examples.at("/0/normalized/address/raw_text").asText());
        assertEquals(1.375,examples.at("/0/normalized/items/0/quantity").asDouble());
        assertEquals("BITRIX_SALE_ALLOCATION_INCOMPLETE",examples.at("/1/normalized/_error").asText());
        connections.mapping(sale.actor::toString,request,sale.id,"0",db.tree(Map.of("mapping",mapping,
            "schema_hash",preview.get("schema_hash"),"mapping_hash",preview.get("mapping_hash"))));
        var job=crm.enqueue(sale.tenant,sale.id,"bitrix-sale-initial");
        awaitState(sale,job,"QUEUED");
        assertEquals(50,db.read(run(sale,job).get("checkpoint")).path("cursor").asInt());
        restart(sale,job);
        awaitState(sale,job,"DONE");
        assertEquals(1,deliveries(sale).size());
        assertTrue(reads.stream().allMatch(id->id==42 || id==51));
        int listed=listRequests.get();
        String token="sale-application-fixture";
        String callback=callbackPath(sale,token);
        String classicCallback=callbackPath(classic,token);
        String payload="auth%5Bdomain%5D="+host+"&auth%5Bapplication_token%5D="+token
            +"&event=ONSALEORDERSAVED&data%5BFIELDS%5D%5BID%5D=42";
        http.perform(post(classicCallback).contentType(MediaType.APPLICATION_FORM_URLENCODED).content(payload)).andExpect(status().isForbidden());
        cancelled.set(true);
        acceptedForm(callback,payload);
        awaitState(sale,inboxJob(sale,job),"DONE");
        assertEquals(listed,listRequests.get());
        assertEquals("cancelled",deliveries(sale).getFirst().get("eligibility_state"));
    }

    @Test void bitrixSaleKeepsShipmentIdentityThroughReallocationAndBothCancellationScopes() throws Exception {
        String host="split-"+UUID.randomUUID().toString().substring(0,8)+".bitrix24.example";
        var classic=source("BITRIX24",host,"{\"webhook\":\"1/fixture008\"}");
        var phase=new AtomicInteger();
        doAnswer(inv->host).when(transport).host(eq(host),eq("BITRIX24"));
        doAnswer(inv->{
            String path=inv.getArgument(3);
            JsonNode body=inv.getArgument(4);
            int step=phase.get();
            String when="2026-12-04T12:0"+step+":00+02:00";
            return switch (path) {
                case REST+"sale.property.list.json" -> db.read("""
                    {"result":{"properties":[{"id":26,"name":"Adresă comandă","active":"Y","multiple":"N","type":"STRING"}]}}
                    """);
                case REST+"sale.shipmentproperty.list.json" -> db.read("""
                    {"result":{"properties":[{"id":26,"name":"Adresă expediere","active":"Y","multiple":"N","type":"STRING"},
                      {"id":27,"name":"Ramburs expediere","active":"Y","multiple":"N","type":"NUMBER"}]}}
                    """);
                case REST+"sale.status.list.json" -> db.read("{\"result\":{\"statuses\":[{\"id\":\"R\",\"type\":\"O\",\"sort\":1}]}}");
                case REST+"sale.statuslang.list.json" -> db.read("{\"result\":{\"statusLangs\":[]}}");
                case REST+"sale.order.list.json" -> db.tree(Map.of("result",Map.of("orders",List.of(
                    Map.of("id",42,"statusId","R","canceled",step==4?"Y":"N","dateUpdate",when)))));
                case REST+"sale.order.get.json" -> {
                    assertEquals(42,body.path("id").asInt());
                    var order=(com.fasterxml.jackson.databind.node.ObjectNode)db.read("""
                        {"id":42,"statusId":"R","canceled":"N","dateInsert":"2026-12-18T09:00:00+02:00",
                         "propertyValues":[{"orderPropsId":26,"value":"Adresa comenzii"}],
                         "basketItems":[{"id":20,"orderId":42,"productId":31,"name":"Profil QA","measureName":"m","quantity":2.125}]}
                        """);
                    order.put("dateUpdate",when);
                    var shipments=order.putArray("shipments");
                    if (step!=1) shipments.add(saleShipment(101,"0.75",step==3));
                    shipments.add(saleShipment(102,step==1?"2.125":step==3?"1.0":"1.375",false));
                    yield db.tree(Map.of("result",Map.of("order",order)));
                }
                case REST+"sale.shipmentpropertyvalue.list.json" -> {
                    var ids=body.at("/filter/@shipmentId");
                    assertTrue(ids.isArray() && ids.size()==(step==1 || step==3?1:2));
                    var values=db.json.createArrayNode();
                    for (var raw:ids) {
                        int id=raw.asInt();
                        assertTrue(id==101 || id==102);
                        values.addObject().put("shipmentId",id).put("shipmentPropsId",26).put("value","Adresă QA "+id);
                        values.addObject().put("shipmentId",id).put("shipmentPropsId",27).put("value",id==101?22500:17000);
                    }
                    yield db.tree(Map.of("result",Map.of("propertyValues",values)));
                }
                default -> throw new AssertionError("Unexpected shipment request: "+path);
            };
        }).when(transport).call(eq("BITRIX24"),eq(host),eq("POST"),anyString(),any(),isNull());
        var request=ownerRequest();
        var started=connections.create(classic.actor::toString,request,bitrixV3Request(BitrixSource.SALE).put("domain",host));
        var sale=new Source(classic.tenant,(UUID)started.get("id"),classic.actor);
        var mapping=(com.fasterxml.jackson.databind.node.ObjectNode)db.read("""
            {"pipeline":"0","ready_statuses":["R"],"cancel_statuses":["SALE_CANCELLED"],"read_products":true,"sale_shipments":true,
             "fields":{"date":"dateInsert","address":"ship_prop_26","cod_minor":"ship_prop_27"}}
            """);
        var preview=connections.preview(sale.actor::toString,request,sale.id,db.tree(Map.of("mapping",mapping,"sample_ids",List.of("42"))));
        var samples=db.tree(preview).path("samples");
        assertEquals(2,samples.size());
        assertEquals("shipment:101",samples.at("/0/normalized/delivery_key").asText());
        assertEquals("Adresă QA 101",samples.at("/0/normalized/address/raw_text").asText());
        assertEquals(2.125,samples.at("/0/normalized/items/0/quantity").asDouble());
        assertEquals(0.75,samples.at("/0/normalized/items/0/allocated_quantity").asDouble());
        assertEquals(17000,samples.at("/1/normalized/cod/amount_minor").asInt());
        connections.mapping(sale.actor::toString,request,sale.id,"0",db.tree(Map.of("mapping",mapping,
            "schema_hash",preview.get("schema_hash"),"mapping_hash",preview.get("mapping_hash"))));
        UUID initial=crm.enqueue(sale.tenant,sale.id,"sale-shipment-0");
        var first=(JsonNode)awaitState(sale,initial,"DONE").get("result");
        assertEquals(2,first.path("total").asInt());
        var provenance=db.read(db.one("""
            select field_provenance from source_records where tenant_id=? and connection_id=? and external_id='42' and delivery_key='shipment:101'
            """,sale.tenant,sale.id).get("field_provenance"));
        assertEquals("ship_prop_26",provenance.at("/fields/~1address~1raw_text/reference").asText());
        assertEquals("ship_prop_27",provenance.at("/fields/~1cod~1amount_minor/reference").asText());
        assertEquals("shipments.shipmentItems.quantity",provenance.at("/fields/~1items~1*~1allocated_quantity/reference").asText());
        var ids=deliveries(sale).stream().map(row->row.get("id")).collect(java.util.stream.Collectors.toSet());
        assertEquals(2,ids.size());
        assertEquals(1,db.one("select count(distinct order_id)::int n from deliveries where tenant_id=?",sale.tenant).get("n"));
        assertEquals(true,connections.schema(sale.actor::toString,request,sale.id).get("sale_shipment_mode_locked"));
        var legacy=mapping.deepCopy().put("sale_shipments",false);
        legacy.putObject("fields").put("date","dateInsert").put("address","prop_26");
        var legacyPreview=connections.preview(sale.actor::toString,request,sale.id,db.tree(Map.of("mapping",legacy,"sample_ids",List.of("42"))));
        assertEquals("BITRIX_SALE_SHIPMENT_MODE_LOCKED",assertThrows(Problem.class,()->connections.mapping(sale.actor::toString,request,sale.id,
            "1",db.tree(Map.of("mapping",legacy,"schema_hash",legacyPreview.get("schema_hash"),"mapping_hash",legacyPreview.get("mapping_hash"))))).getMessage());
        phase.set(1);
        var missing=(JsonNode)awaitState(sale,crm.enqueue(sale.tenant,sale.id,"sale-shipment-1"),"DONE").get("result");
        assertEquals("BITRIX_SALE_SHIPMENT_NOT_VISIBLE",missing.at("/items/0/code").asText());
        assertEquals(2,missing.path("total").asInt());
        phase.set(2);
        awaitState(sale,crm.enqueue(sale.tenant,sale.id,"sale-shipment-2"),"DONE");
        phase.set(3);
        var cancelled=(JsonNode)awaitState(sale,crm.enqueue(sale.tenant,sale.id,"sale-shipment-3"),"DONE").get("result");
        assertEquals("cancelled",cancelled.at("/items/0/classification").asText());
        assertEquals("BITRIX_SALE_ALLOCATION_INCOMPLETE",cancelled.at("/items/1/code").asText());
        phase.set(4);
        var whole=(JsonNode)awaitState(sale,crm.enqueue(sale.tenant,sale.id,"sale-shipment-4"),"DONE").get("result");
        assertEquals(2,whole.at("/classification/cancelled").asInt());
        phase.set(0);
        awaitState(sale,crm.enqueue(sale.tenant,sale.id,"sale-shipment-stale"),"DONE");
        assertTrue(deliveries(sale).stream().allMatch(row->"cancelled".equals(row.get("eligibility_state"))));
        assertEquals(ids,deliveries(sale).stream().map(row->row.get("id")).collect(java.util.stream.Collectors.toSet()));
    }

    private JsonNode saleShipment(int id,String quantity,boolean cancelled) {
        return db.tree(Map.of("id",id,"orderId",42,"system","N","canceled",cancelled?"Y":"N","shipmentItems",
            List.of(Map.of("id",id+100,"basketId",20,"orderDeliveryId",id,"quantity",quantity))));
    }

    @Test void bitrixV3DistinguishesMethodAvailabilityPermissionAndResourceBudget() {
        var real=new CrmTransport(db,budget,"","");
        String portal="v3-"+UUID.randomUUID()+".bitrix24.example";
        var request=CrmBudget.request("BITRIX24",portal,REST_V3+"crm.deal.list",null);
        var permission=assertThrows(Problem.class,()->real.response(request,response(403,"""
            {"error":{"code":"BITRIX_REST_V3_EXCEPTION_INSUFFICIENTSCOPEEXCEPTION","message":"raw upstream data"}}
            """)));
        assertEquals("CRM_PERMISSION_LOST",permission.getMessage());
        var missing=assertThrows(Problem.class,()->real.response(request,response(400,"""
            {"error":{"code":"BITRIX_REST_V3_EXCEPTION_ENTITYNOTFOUNDEXCEPTION"}}
            """)));
        assertEquals("CRM_OBJECT_NOT_VISIBLE",missing.getMessage());
        var method=assertThrows(Problem.class,()->real.response(request,response(404,"""
            {"error":{"code":"BITRIX_REST_V3_EXCEPTION_METHODNOTFOUNDEXCEPTION"}}
            """)));
        assertEquals("BITRIX_METHOD_UNAVAILABLE",method.getMessage());
        var over=response(429,"""
            {"error":{"code":"BITRIX_REST_V3_EXCEPTION_RATELIMITEXCEPTION"}}
            """);
        over.addHeader("Retry-After","21");
        assertEquals(21,assertThrows(Crm.RateLimit.class,()->real.response(request,over)).seconds);
        assertEquals(1L,db.one("select count(*) count from crm_request_budgets where scope_key=? and blocked_until_ms>0",
            request.method().key()).get("count"));
        assertEquals(0L,db.one("select count(*) count from crm_request_budgets where scope_key=? and blocked_until_ms>0",
            request.portal().key()).get("count"));
    }

    @Test void rereadsABitrixCallbackThatArrivesAfterTheLastListReadHasStarted() throws Exception {
        String host="callback-"+UUID.randomUUID()+".bitrix24.example";
        var source=source("BITRIX24",host,"{\"webhook\":\"1/fixture008\"}");
        String callback=callbackPath(source,"fixture-app-token");
        String form="auth%5Bdomain%5D="+host+"&auth%5Bapplication_token%5D=fixture-app-token"
            +"&event=ONCRMDEALMOVETOCATEGORY&data%5BFIELDS%5D%5BID%5D=42&data%5BFIELDS%5D%5BSTAGE_ID%5D=READY";
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace("fixture-app-token","fixture-invalid"))).andExpect(status().isForbidden());
        http.perform(post(callback).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .content(form.replace(host,"another.example"))).andExpect(status().isForbidden());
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
        }).when(transport).call(eq("BITRIX24"),eq(host),eq("POST"),anyString(),any(),isNull());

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
        UUID manual;
        var peer=new Jobs(db,context.getBeanProvider(Imports.class),context.getBeanProvider(Planning.class),
            context.getBeanProvider(Crm.class),context.getBean(OpsMetrics.class));
        try {
            assertTrue(reading.await(6,TimeUnit.SECONDS));
            acceptedForm(callback,form);
            var accepted=(Map<?,?>)connections.sync(source.actor::toString,ownerRequest(),source.id,"callback-explicit-full").getBody();
            manual=(UUID)accepted.get("job_id");
            assertNotEquals(targeted,manual);
            assertEquals("/v1/sync-jobs/"+manual,accepted.get("status_url"));
            assertEquals(manual,crm.enqueue(source.tenant,source.id,"callback-explicit-full"));
            assertEquals(manual,crm.enqueue(source.tenant,source.id,"callback-other-key"));
            db.run("update jobs set available_at=timestamptz '2000-01-01' where tenant_id=? and id=?",source.tenant,manual);
            peer.schedule();
            var queued=jobs.status(source.tenant,manual,"CRM_SYNC");
            assertEquals("QUEUED",queued.get("state"));
            assertEquals(0,queued.get("attempts"));
            assertEquals(0,lists.get());
            assertNull(connection(source).get("last_success_at"));
        } finally {
            peer.shutdown();
            release.countDown();
        }
        var direct=awaitState(source,targeted,"DONE");
        assertEquals("SIGNALLED_RECORDS",((JsonNode)direct.get("result")).path("scope").asText());
        var full=awaitState(source,manual,"DONE");
        assertEquals("ACCESSIBLE_RECORDS",((JsonNode)full.get("result")).path("scope").asText());
        assertEquals(List.of(50,51),gets);
        assertEquals(2,lists.get());
        assertEquals(2,deliveries(source).size());
        assertEquals(0L,pendingInbox(source));
        assertNotNull(connection(source).get("last_success_at"));
        assertEquals(manual,crm.enqueue(source.tenant,source.id,"callback-explicit-full"));
        assertEquals(manual,crm.enqueue(source.tenant,source.id,"callback-other-key"));
        db.run("update jobs set dedupe_key=? where tenant_id=? and id=?",source.id+":callback-explicit-full",source.tenant,manual);
        assertEquals(manual,crm.enqueue(source.tenant,source.id,"callback-explicit-full"));
        assertEquals(2L,syncCount(source));
    }

    @Test void rereadsAnAmoContactChangedWhileTheSameCallbackIsWaitingForRetry() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        db.run("""
            update mapping_versions set rules=rules || '{"use_primary_contact":true,"use_contact_name":true}'::jsonb
            where tenant_id=? and connection_id=? and version=1
            """,source.tenant,source.id);
        String callback=callbackPath(source,null);
        String form="account%5Bid%5D=308&contacts%5Bupdate%5D%5B0%5D%5Bid%5D=7001";
        var phone=new AtomicReference<>("+37369123123");
        var lastPages=new AtomicInteger();
        var linkedLead=(com.fasterxml.jackson.databind.node.ObjectNode)amoLead(50);
        linkedLead.putObject("_embedded").putArray("contacts")
            .addObject().put("id",7001).put("is_main",true);
        doAnswer(call->{
            String path=call.getArgument(3);
            if (FIELDS.equals(path)) return amoFields();
            if (path.equals("/api/v4/contacts/7001")) return db.tree(Map.of("id",7001,"name","Ana Test",
                "custom_fields_values",List.of(Map.of("field_code","PHONE","values",List.of(Map.of("value",phone.get()))))));
            assertTrue(path.startsWith("/api/v4/leads?"),path);
            if (path.contains("&page=1")) return leadsPage(linkedLead,true);
            assertTrue(path.contains("&page=2"),path);
            if (lastPages.incrementAndGet()==2) throw new Crm.RateLimit(60,true);
            return leadsPage(amoLead(51),false);
        }).when(transport).call(eq("AMOCRM"),eq(AMO),eq("GET"),anyString(),isNull(),nullable(String.class),nullable(String.class));

        acceptedForm(callback,form);
        UUID first=inboxJob(source,null);
        assertEquals("CRM_RATE_LIMITED",awaitState(source,first,"QUEUED").get("error_code"));
        assertEquals(db.tree(Map.of("pass",1,"cursor",2,"pages",3)),db.read(run(source,first).get("checkpoint")));
        var before=deliveries(source).getFirst();
        assertEquals(phone.get(),before.get("phone"));
        assertEquals(1L,pendingInbox(source));

        phone.set("+37369123124");
        acceptedForm(callback,form);
        assertEquals(true,db.one("""
            select i.received_at>r.started_at deferred from inbox i join sync_runs r using (tenant_id,connection_id)
            where i.tenant_id=? and i.connection_id=? and r.job_id=?
            """,source.tenant,source.id,first).get("deferred"));
        restart(source,first);
        awaitState(source,first,"DONE");
        var following=awaitState(source,inboxJob(source,first),"DONE");
        assertEquals("ACCESSIBLE_RECORDS",((JsonNode)following.get("result")).path("scope").asText());
        var after=deliveries(source);
        assertEquals(2,after.size());
        assertEquals(before.get("id"),after.getFirst().get("id"));
        assertEquals(phone.get(),after.getFirst().get("phone"));
        assertEquals(0L,pendingInbox(source));
        assertEquals(2L,syncCount(source));
        assertEquals(5,lastPages.get());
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
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,1,cast(? as jsonb))",
            source.tenant,source.id,db.write(rule));
        awaitState(source,inboxJob(source,null),"DONE");
        assertEquals(1,reads.get());
        assertEquals(1,deliveries(source).size());
        assertEquals(0L,pendingInbox(source));
    }

    @Test void commitsCallbackWhileImportHoldsTheFirmLockAndDispatchesAfterward() throws Exception {
        String host="busy-import-"+UUID.randomUUID()+".bitrix24.example";
        var source=source("BITRIX24",host,"{\"webhook\":\"1/fixture008\"}");
        String callback=callbackPath(source,"fixture-app-token");
        String form="auth%5Bdomain%5D="+host+"&auth%5Bapplication_token%5D=fixture-app-token"
            +"&event=ONCRMDEALUPDATE&data%5BFIELDS%5D%5BID%5D=42";
        var reads=new AtomicInteger();
        doAnswer(invocation->switch ((String)invocation.getArgument(3)) {
            case REST+"crm.item.fields.json" -> bitrixFields();
            case REST+"crm.item.get.json" -> {
                reads.incrementAndGet();
                yield db.tree(Map.of("result",Map.of("item",deal(42,"READY",0))));
            }
            default -> throw new AssertionError((String)invocation.getArgument(3));
        }).when(transport).call(eq("BITRIX24"),eq(host),eq("POST"),anyString(),any(),isNull());
        var locked=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try (var executor=Executors.newFixedThreadPool(2)) {
            var importTransaction=executor.submit(()->db.locked(source.tenant,()->{
                locked.countDown();
                try { assertTrue(release.await(10,TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                return null;
            }));
            try {
                assertTrue(locked.await(5,TimeUnit.SECONDS));
                executor.submit(()->{ acceptedForm(callback,form); acceptedForm(callback,form); return null; })
                    .get(2,TimeUnit.SECONDS);
                assertEquals(1L,pendingInbox(source));
                executor.submit(crm::dispatchInbox).get(2,TimeUnit.SECONDS);
                assertEquals(0L,syncCount(source));
                assertEquals(0,reads.get());
            } finally {
                release.countDown();
            }
            importTransaction.get(3,TimeUnit.SECONDS);
        }
        awaitState(source,inboxJob(source,null),"DONE");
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

    private UUID inboxJob(Source source,UUID except) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime()<deadline) {
            var job=db.optional("""
                select id from jobs where tenant_id=? and kind='CRM_SYNC' and dedupe_key like ?
                  and (cast(? as uuid) is null or id<>?) order by created_at desc limit 1
                """,source.tenant,source.id+":inbox:%",except,except);
            if (job.isPresent()) return (UUID)job.get().get("id");
            Thread.sleep(40);
        }
        return fail("Timed out waiting for the pending CRM callback to be dispatched");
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
        assertEquals(db.tree(Map.of("pass",2,"cursor",0,"pages",3,"reconcile_after","12","objects_reconciled",1)),
            db.read(run(source,id).get("checkpoint")));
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

    @Test void completesALargeScanWithoutHoldingUpAnotherSource() throws Exception {
        var large=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        String smallHost="other.bitrix24.example";
        var small=source("BITRIX24",smallHost,"{\"webhook\":\"1/fixture008\"}");
        int pages=205;
        int rowsPerPage=Math.clamp(Integer.getInteger("routebridge.test.crm-rows-per-page",1),1,50);
        var firstPage=new CountDownLatch(1);
        var releasePage=new CountDownLatch(1);
        var cursors=new CopyOnWriteArrayList<Integer>();
        var readsWhenSmallStarted=new AtomicInteger();
        var throttled=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.fields.json")) return bitrixFields();
            assertEquals(REST+"crm.item.list.json",path);
            JsonNode body=invocation.getArgument(4);
            int cursor=body.path("start").asInt();
            if (smallHost.equals(invocation.getArgument(1))) {
                readsWhenSmallStarted.compareAndSet(0,cursors.size());
                return bitrixPage(null,deal(42,"READY",0));
            }
            cursors.add(cursor);
            if (cursors.size()==1) {
                firstPage.countDown();
                assertTrue(releasePage.await(8,TimeUnit.SECONDS));
            }
            int index=cursor/50;
            if (index==30 && throttled.getAndIncrement()==0) throw new Crm.RateLimit(1,true);
            var orders=new JsonNode[rowsPerPage];
            for (int row=0;row<rowsPerPage;row++) orders[row]=deal(index*rowsPerPage+row+1,"READY",0);
            return bitrixPage(index+1==pages?null:cursor+50,orders);
        }).when(transport).call(eq("BITRIX24"),anyString(),eq("POST"),anyString(),any(),isNull());

        UUID largeJob=crm.enqueue(large.tenant,large.id,"large-scan");
        UUID smallJob;
        try {
            assertTrue(firstPage.await(8,TimeUnit.SECONDS));
            smallJob=crm.enqueue(small.tenant,small.id,"small-scan");
        } finally {
            releasePage.countDown();
        }
        assertEquals(1,((JsonNode)awaitState(small,smallJob,"DONE").get("result")).path("total").asInt());
        assertTrue(readsWhenSmallStarted.get()>0 && readsWhenSmallStarted.get()<=24);
        assertNull(connection(large).get("last_success_at"));

        var status=awaitState(large,largeJob,"CRM_SYNC","DONE",rowsPerPage==1?40:300);
        assertEquals(1,status.get("attempts"));
        JsonNode report=(JsonNode)status.get("result");
        assertEquals("ACCESSIBLE_RECORDS",report.path("scope").asText());
        assertEquals(pages*2,report.path("pages_scanned").asInt());
        assertEquals(pages*rowsPerPage,report.path("total").asInt());
        var deliveryIds=new HashSet<String>();
        for (var row:report.path("items")) assertTrue(deliveryIds.add(row.path("delivery_id").asText()));
        assertEquals(pages*rowsPerPage,deliveries(large).size());
        var expected=new ArrayList<Integer>();
        for (int pass=0;pass<2;pass++) for (int page=0;page<pages;page++) {
            expected.add(page*50);
            if (pass==0 && page==30) expected.add(page*50);
        }
        assertEquals(expected,cursors);
    }

    @Test void reconcilesMoreThanTwoThousandMissingOrdersAndLetsAnotherSourceRun() throws Exception {
        String largeHost="large-reconcile.bitrix24.example",smallHost="short-reconcile.bitrix24.example";
        String credential="{\"webhook\":\"1/fixture008\"}";
        var large=source("BITRIX24",largeHost,credential);
        var small=source("BITRIX24",smallHost,credential);
        int firstId=10_000,count=2_005,retryId=10_030,invisibleId=10_002,cancelledId=10_005;
        var zone=java.time.ZoneOffset.UTC;
        var profileForImport=crm.load(large.tenant,large.id,null);
        db.locked(large.tenant,()->{
            for (int id=firstId;id<firstId+count;id++) {
                var item=profile.sample(profileForImport,deal(id,"READY",0),false,zone);
                assertEquals("created",imports.apply(large.tenant,large.id,"deal",item,true,1,zone).get("result"));
            }
            return null;
        });
        var priorIds=deliveries(large).stream().map(row->row.get("id")).toList();
        db.run("update deliveries set eligibility_state='ready',issues='[]'::jsonb where tenant_id=? and id=?",
            large.tenant,priorIds.get(invisibleId-firstId));
        var firstRead=new CountDownLatch(1);
        var releaseRead=new CountDownLatch(1);
        var reads=Collections.synchronizedList(new ArrayList<Integer>());
        var readsAtShortScan=new AtomicInteger();
        var retryRequests=new AtomicInteger();
        var listRequests=new AtomicInteger();
        doAnswer(call->{
            String path=call.getArgument(3);
            if (path.equals(REST+"crm.item.fields.json")) return bitrixFields();
            if (smallHost.equals(call.getArgument(1))) {
                assertEquals(REST+"crm.item.list.json",path);
                readsAtShortScan.compareAndSet(0,reads.size());
                return bitrixPage(null,deal(42,"READY",0));
            }
            assertEquals(largeHost,call.getArgument(1));
            if (path.equals(REST+"crm.item.list.json")) {
                listRequests.incrementAndGet();
                return bitrixPage(null);
            }
            assertEquals(REST+"crm.item.get.json",path);
            JsonNode request=call.getArgument(4);
            int id=request.path("id").asInt();
            reads.add(id);
            if (id==firstId) {
                firstRead.countDown();
                assertTrue(releaseRead.await(8,TimeUnit.SECONDS));
            }
            if (id==retryId && retryRequests.incrementAndGet()==1) throw new Crm.RateLimit(60,true);
            if (id==invisibleId) throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
            return db.tree(Map.of("result",Map.of("item",deal(id,id==cancelledId?"CANCEL":"READY",0))));
        }).when(transport).call(eq("BITRIX24"),anyString(),eq("POST"),anyString(),any(),isNull());

        UUID largeJob=crm.enqueue(large.tenant,large.id,"large-reconcile");
        UUID smallJob;
        try {
            assertTrue(firstRead.await(8,TimeUnit.SECONDS));
            smallJob=crm.enqueue(small.tenant,small.id,"short-reconcile");
        } finally {
            releaseRead.countDown();
        }
        awaitState(small,smallJob,"DONE");
        assertTrue(readsAtShortScan.get()>0 && readsAtShortScan.get()<=24);
        assertEquals("CRM_RATE_LIMITED",awaitState(large,largeJob,"QUEUED").get("error_code"));
        assertNull(connection(large).get("last_success_at"));
        var checkpoint=db.read(run(large,largeJob).get("checkpoint"));
        assertEquals(Integer.toString(retryId-1),checkpoint.path("reconcile_after").asText());
        assertEquals(retryId-firstId,checkpoint.path("objects_reconciled").asInt());
        restart(large,largeJob);

        var status=awaitState(large,largeJob,"CRM_SYNC","DONE",120);
        var result=(JsonNode)status.get("result");
        assertEquals(1,status.get("attempts"));
        assertEquals("ACCESSIBLE_RECORDS",result.path("scope").asText());
        assertEquals(2,result.path("pages_scanned").asInt());
        assertEquals(count,result.path("objects_reconciled").asInt());
        assertEquals(count,result.path("total").asInt());
        assertEquals(2,listRequests.get());
        var expected=new ArrayList<Integer>();
        for (int id=firstId;id<firstId+count;id++) {
            expected.add(id);
            if (id==retryId) expected.add(id);
        }
        assertEquals(expected,reads);
        var rows=deliveries(large);
        assertEquals(priorIds,rows.stream().map(row->row.get("id")).toList());
        assertEquals("blocked",rows.get(invisibleId-firstId).get("eligibility_state"));
        assertEquals("CRM_OBJECT_NOT_VISIBLE",db.read(db.one("select issues from deliveries where tenant_id=? and id=?",
            large.tenant,priorIds.get(invisibleId-firstId)).get("issues")).get(0).asText());
        assertEquals("cancelled",rows.get(cancelledId-firstId).get("eligibility_state"));
        assertNotNull(connection(large).get("last_success_at"));
    }

    @Test void aScanAtTheConfiguredPageCeilingDoesNotReportSuccess() throws Exception {
        var source=source("BITRIX24",BITRIX,"{\"webhook\":\"1/fixture008\"}");
        var pageRequests=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.fields.json")) return bitrixFields();
            pageRequests.incrementAndGet();
            return bitrixPage(null);
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());
        int ceiling=Math.clamp(context.getEnvironment().getRequiredProperty("routebridge.crm-scan-page-limit",Integer.class),2,2400);
        var checkpoint=db.tree(Map.of("pass",0,"cursor",50,"pages",ceiling));
        UUID id=db.locked(source.tenant,()->{
            UUID job=crm.enqueue(source.tenant,source.id,"scan-at-limit");
            db.run("""
                insert into sync_runs(tenant_id,job_id,connection_id,mapping_version,started_at,checkpoint)
                values(?,?,?,1,clock_timestamp(),cast(? as jsonb))
                """,source.tenant,job,source.id,db.write(checkpoint));
            return job;
        });
        var failed=awaitState(source,id,"FAILED");
        assertEquals("CRM_SCAN_PAGE_LIMIT",failed.get("error_code"));
        assertEquals(0,pageRequests.get());
        assertEquals(checkpoint,db.read(run(source,id).get("checkpoint")));
        assertNull(connection(source).get("last_success_at"));
        assertTrue(((JsonNode)failed.get("result")).isNull());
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
        var error=assertThrows(Problem.class,()->db.locked(source.tenant,()->profile.discoverSchema(connection)));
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
            var first=callers.submit(()->profile.discoverSchema(connection));
            var second=callers.submit(()->profile.discoverSchema(connection));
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

    @Test void anOversizeOrderSupersedesThePreviousWriteAndPublishesTheCurrentState() throws Exception {
        var source=projectionSource();
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
        rules.put("project_details",true);
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,3,cast(? as jsonb))",
            source.tenant,source.id,db.write(profile.verifyMapping(rules,"BITRIX24")));
        UUID delivery=projectionDelivery(source);
        UUID previous=project(source,delivery,"rescheduled",true);

        var connection=crm.load(source.tenant,source.id,null);
        var zone=java.time.ZoneId.of("Europe/Chisinau");
        var record=(com.fasterxml.jackson.databind.node.ObjectNode)profile.sample(connection,deal(42,"READY",0),false,zone);
        int extraShipments=120;
        db.locked(source.tenant,()->{
            for (int i=0;i<extraShipments;i++) {
                var shipment=record.deepCopy().put("delivery_key","fixture-"+"a".repeat(68)+"-"+i);
                assertEquals("created",imports.apply(source.tenant,source.id,"deal",shipment,true,3,zone).get("result"));
            }
            db.run("update deliveries set execution_state='delivered' where tenant_id=? and id<>?",source.tenant,delivery);
            return null;
        });

        var remote=new AtomicReference<>("");
        var writes=new AtomicInteger();
        doAnswer(invocation->{
            String path=invocation.getArgument(3);
            if (path.equals(REST+"crm.item.get.json")) return itemWithResult(remote.get());
            assertEquals(REST+"crm.item.update.json",path);
            remote.set(invocation.<JsonNode>getArgument(4).at("/fields/ufCrmResult").asText());
            assertTrue(remote.get().length()<=Crm.PROJECTION_MAX_LENGTH);
            writes.incrementAndGet();
            throw Problem.unavailable("CRM_CONNECTION_FAILED");
        }).when(transport).call(eq("BITRIX24"),eq(BITRIX),eq("POST"),anyString(),any(),isNull());

        UUID newest=project(source,delivery,"delivered",false);
        assertNotEquals(previous,newest);
        assertEquals("SUPERSEDED",jobs.status(source.tenant,previous,"CRM_WRITE").get("outbox_state"));
        var interrupted=awaitState(source,newest,"CRM_WRITE","QUEUED");
        assertEquals("CRM_CONNECTION_FAILED",interrupted.get("error_code"));
        assertEquals("PENDING",interrupted.get("outbox_state"));
        restart(source,newest);
        var confirmed=awaitState(source,newest,"CRM_WRITE","DONE");
        assertEquals("SENT",confirmed.get("outbox_state"));
        assertTrue(((JsonNode)confirmed.get("result")).path("projection_truncated").asBoolean());
        var projection=db.read(remote.get());
        assertEquals("delivered",projection.path("stage").asText());
        assertTrue(projection.path("truncated").asBoolean());
        assertEquals(extraShipments+1,projection.path("shipments_total").asInt());
        assertEquals("main",projection.at("/shipments/0/key").asText());
        assertTrue(projection.path("shipments").size()<extraShipments+1);
        restart(source,previous);
        assertEquals("SUPERSEDED",awaitState(source,previous,"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals(1,writes.get());
    }

    @Test void compactionKeepsTheChangedShipmentAndItsCompleteAuthorizedOutcome() {
        var aggregate=db.json.createObjectNode().put("version","1").put("stage","mixed");
        var shipments=aggregate.putArray("shipments");
        var history=db.json.createArrayNode();
        for (int i=0;i<125;i++) {
            String key="Expediere-"+i;
            shipments.addObject().put("key",key).put("stage","failed").put("custody","warehouse_returned");
            history.addObject().put("shipment",key).put("outcome","failed");
        }
        String changed="Последняя \"проверенная\"";
        var shipment=shipments.addObject().put("key",changed).put("stage","delivered").put("custody","recipient");
        var outcome=history.addObject().put("shipment",changed).put("outcome","delivered")
            .put("occurred_at","2026-12-06T18:00:00Z").put("documentation","complete");
        outcome.putArray("proofs").addObject().put("id",UUID.randomUUID().toString()).put("kind","RECEIPT")
            .put("signer_first_name","Ana").put("signer_last_name","Țurcanu");
        String serialized=crm.detailedProjection(aggregate,history,changed);
        assertTrue(serialized.length()<=Crm.PROJECTION_MAX_LENGTH);
        var compact=db.read(serialized);
        assertTrue(compact.path("truncated").asBoolean());
        assertEquals("mixed",compact.path("stage").asText());
        assertEquals(126,compact.path("shipments_total").asInt());
        assertEquals(126,compact.path("history_total").asInt());
        assertEquals(shipment,compact.at("/shipments/0"));
        assertEquals(outcome,compact.at("/history/0"));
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
        String revision=db.one("select qualification_revision from source_profiles where tenant_id=? and id=?",source.tenant,source.id)
            .get("qualification_revision").toString();
        UUID id=project(source,delivery,"delivered",false);
        assertEquals("SENT",awaitState(source,id,"CRM_WRITE","DONE").get("outbox_state"));
        var evidence=(JsonNode)jobs.status(source.tenant,id,"CRM_WRITE").get("result");
        assertEquals(source.id.toString(),evidence.path("source_instance_id").asText());
        assertEquals(revision,evidence.path("qualification_revision").asText());
        assertEquals(List.of("GET","PATCH","GET"),requests);
        db.run("""
            insert into mapping_versions(tenant_id,connection_id,version,rules)
            select tenant_id,connection_id,3,rules from mapping_versions where tenant_id=? and connection_id=? and version=2
            """,source.tenant,source.id);
        assertNotEquals(revision,db.one("select qualification_revision from source_profiles where tenant_id=? and id=?",source.tenant,source.id)
            .get("qualification_revision"));
        assertEquals(evidence,jobs.status(source.tenant,id,"CRM_WRITE").get("result"));
    }

    @Test void publishesBothShipmentStagesToTheSameAmoOrder() throws Exception {
        var source=source("AMOCRM",AMO,amoCredentials());
        installProjectionField(source,"99");
        var connection=crm.load(source.tenant,source.id,null);
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)connection.mapping();
        rules.put("project_details",true);
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,3,cast(? as jsonb))",
            source.tenant,source.id,db.write(profile.verifyMapping(rules,"AMOCRM")));
        var zone=java.time.ZoneId.of("Europe/Chisinau");
        var record=db.read("""
            {"id":42,"pipeline_id":7,"status_id":11,"updated_at":1796330900,
             "custom_fields_values":[{"field_id":5,"values":[{"value":"Test address"}]},
               {"field_id":12,"values":[{"value":"2026-12-18"}]}]}
            """);
        var main=(com.fasterxml.jackson.databind.node.ObjectNode)profile.sample(connection,record,false,zone);
        var secondary=main.deepCopy().put("delivery_key","second");
        UUID first=(UUID)db.locked(source.tenant,()->imports.apply(source.tenant,source.id,"lead",main,true,3,zone)).get("delivery_id");
        UUID second=(UUID)db.locked(source.tenant,()->imports.apply(source.tenant,source.id,"lead",secondary,true,3,zone)).get("delivery_id");
        assertNotEquals(first,second);
        db.run("update deliveries set execution_state='delivered' where tenant_id=? and id=?",source.tenant,first);
        var remote=new AtomicReference<>("");
        doAnswer(invocation->{
            String method=invocation.getArgument(2),path=invocation.getArgument(3);
            if ("GET".equals(method)) {
                assertEquals("/api/v4/leads/42?with=contacts",path);
                return db.tree(Map.of("id",42,"custom_fields_values",List.of(Map.of("field_id",99,"values",List.of(Map.of("value",remote.get()))))));
            }
            assertEquals("PATCH",method);
            assertEquals("/api/v4/leads/42",path);
            JsonNode body=invocation.getArgument(4);
            assertEquals(1,body.size());
            assertEquals(99,body.at("/custom_fields_values/0/field_id").asInt());
            remote.set(body.at("/custom_fields_values/0/values/0/value").asText());
            return db.json.createObjectNode();
        }).when(transport).call(eq("AMOCRM"),eq(AMO),anyString(),anyString(),any(),nullable(String.class),nullable(String.class));

        assertEquals("SENT",awaitState(source,project(source,second,"failed",false),"CRM_WRITE","DONE").get("outbox_state"));
        var mixed=db.read(remote.get());
        assertEquals("mixed",mixed.path("stage").asText());
        assertEquals("main",mixed.at("/shipments/0/key").asText());
        assertEquals("delivered",mixed.at("/shipments/0/stage").asText());
        assertEquals("second",mixed.at("/shipments/1/key").asText());
        assertEquals("failed",mixed.at("/shipments/1/stage").asText());
        assertEquals("SENT",awaitState(source,project(source,second,"delivered",false),"CRM_WRITE","DONE").get("outbox_state"));
        assertEquals("delivered",db.read(remote.get()).path("stage").asText());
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

    @Test void aQueuedStageIsSupersededWhenTheCrmMappingRevokesStages() throws Exception {
        String portal="revoked-stages.bitrix24.example";
        var source=source("BITRIX24",portal,"{\"webhook\":\"1/fixture008\"}");
        installProjectionField(source,"ufCrmResult");
        UUID delivery=projectionDelivery(source);
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
        rules.put("project_stages",true);
        UUID job=db.locked(source.tenant,()->{
            db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,3,cast(? as jsonb))",
                source.tenant,source.id,db.write(profile.verifyMapping(rules,"BITRIX24")));
            crm.enqueueProjection(source.tenant,delivery,false);
            var queued=db.one("""
                select j.id,o.payload->>'value' as value,o.payload->>'stage_only' as stage_only from outbox o
                join jobs j on j.tenant_id=o.tenant_id and j.dedupe_key=o.id::text
                where o.tenant_id=? and o.delivery_id=? and j.kind='CRM_WRITE'
                """,source.tenant,delivery);
            assertEquals("blocked",queued.get("value"));
            assertEquals("true",queued.get("stage_only"));
            db.run("update jobs set available_at=now()+interval '1 hour' where tenant_id=? and id=?",source.tenant,queued.get("id"));
            return (UUID)queued.get("id");
        });
        rules.put("project_stages",false);
        crm.changeConnection(source.tenant,source.id,()->db.run("""
            insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,4,cast(? as jsonb))
            """,source.tenant,source.id,db.write(profile.verifyMapping(rules,"BITRIX24"))));

        restart(source,job);
        assertEquals("SUPERSEDED",awaitState(source,job,"CRM_WRITE","DONE").get("outbox_state"));
        org.mockito.Mockito.verify(transport,org.mockito.Mockito.never())
            .call(eq("BITRIX24"),eq(portal),anyString(),anyString(),any(),nullable(String.class));
    }

    @Test void aQueuedProjectionCannotSendUnavailableProofsToCrm() throws Exception {
        var source=projectionSource();
        var rules=(com.fasterxml.jackson.databind.node.ObjectNode)crm.load(source.tenant,source.id,null).mapping();
        rules.put("project_details",true).put("project_signer",true);
        db.run("insert into mapping_versions(tenant_id,connection_id,version,rules) values(?,?,3,cast(? as jsonb))",
            source.tenant,source.id,db.write(profile.verifyMapping(rules,"BITRIX24")));
        UUID job=project(source,projectionDelivery(source),"delivered",true);
        UUID unavailable=UUID.randomUUID();
        var queuedDetails=db.tree(Map.of("stage","delivered","history",List.of(Map.of("proofs",List.of(
            Map.of("id",unavailable,"signer_first_name","QA","signer_last_name","Fixture"))))));
        db.run("""
            update outbox o set payload=jsonb_set(o.payload,'{value}',to_jsonb(cast(? as text)))
            from jobs j where j.tenant_id=o.tenant_id and j.id=? and j.dedupe_key=o.id::text
            """,db.write(queuedDetails),job);

        restart(source,job);
        var finished=awaitState(source,job,"CRM_WRITE","DONE");
        assertEquals("SUPERSEDED",finished.get("outbox_state"));
        assertFalse(db.tree(finished.get("result")).path("applied").asBoolean());
        org.mockito.Mockito.verify(transport,org.mockito.Mockito.never())
            .call(eq("BITRIX24"),eq(BITRIX),anyString(),anyString(),any(),nullable(String.class));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="RB_CRM_BACKUP_FIXTURE_ID_FILE", matches=".+")
    void createsPendingWriteForBackupRecovery() throws Exception {
        var source=projectionSource();
        UUID job=project(source,projectionDelivery(source),"delivered",true);
        var status=jobs.status(source.tenant,job,"CRM_WRITE");
        assertEquals("QUEUED",status.get("state"));
        assertEquals("PENDING",status.get("outbox_state"));
        Files.writeString(Path.of(System.getenv("RB_CRM_BACKUP_FIXTURE_ID_FILE")),job.toString(),StandardOpenOption.CREATE_NEW);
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
        var evidence=(JsonNode)confirmed.get("result");
        assertEquals(source.id.toString(),evidence.path("source_instance_id").asText());
        assertEquals(db.one("select qualification_revision from source_profiles where tenant_id=? and id=?",source.tenant,source.id)
            .get("qualification_revision"),evidence.path("qualification_revision").asText());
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
            crm.enqueueProjection(source.tenant,delivery,true);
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
        return awaitState(source,id,kind,state,12);
    }

    private Map<String,Object> awaitState(Source source,UUID id,String kind,String state,int seconds) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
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
