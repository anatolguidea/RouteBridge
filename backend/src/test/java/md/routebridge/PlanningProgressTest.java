package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

@EnabledIfEnvironmentVariable(named="RB_CRM_INTEGRATION_DB", matches="jdbc:postgresql:.+")
@SpringBootTest(properties={"spring.datasource.url=${RB_CRM_INTEGRATION_DB}","routebridge.demo=false","debug=false",
    "routebridge.poll-minutes=1440"})
@DirtiesContext
class PlanningProgressTest {
    @Autowired Db db;
    @Autowired PlanningApi api;
    @MockitoBean(enforceOverride=true) Roads roads;

    @Test void cancellationKeepsTheLastPhaseAndDiscardsTheLateSolverResult() throws Exception {
        Operator operator=operator();
        var matrixStarted=new CountDownLatch(1);
        var releaseMatrix=new CountDownLatch(1);
        var solverStarted=new CountDownLatch(1);
        var releaseSolver=new CountDownLatch(1);
        doAnswer(call->{
            matrixStarted.countDown();
            assertTrue(releaseMatrix.await(12,TimeUnit.SECONDS));
            return db.json.createObjectNode();
        }).when(roads).matrix(eq(operator.tenant),anyList(),eq(false),any());
        doAnswer(call->{
            JsonNode request=call.getArgument(0);
            assertFalse(request.has("review"),"Review labels contain addresses and names");
            assertFalse(request.has("selection"),"The selection manifest is used by RouteBridge");
            solverStarted.countDown();
            assertTrue(releaseSolver.await(12,TimeUnit.SECONDS));
            return db.tree(Map.of("status","INFEASIBLE","routes",java.util.List.of(),"unassigned",java.util.List.of()));
        }).when(roads).solve(any());
        UUID id=requestPlan(operator,Instant.now());
        try {
            assertTrue(matrixStarted.await(12,TimeUnit.SECONDS));
            Instant matrixAt=activePhase(operator,id,"MATRIX");
            releaseMatrix.countDown();
            assertTrue(solverStarted.await(12,TimeUnit.SECONDS));
            Instant solverAt=activePhase(operator,id,"SOLVER");
            assertFalse(solverAt.isBefore(matrixAt));
            Operator other=operator();
            assertEquals(404,assertThrows(Problem.class,()->cancel(other,id)).status);
            assertEquals(204,cancel(operator,id));
            assertEquals(204,cancel(operator,id));
            releaseSolver.countDown();
            UUID next=requestPlan(operator,Instant.now());
            var completed=await(operator,next,"DONE");
            assertEquals("VALIDATION",completed.get("phase"));
            assertEquals(409,assertThrows(Problem.class,()->cancel(operator,next)).status);
            var cancelled=status(operator,id);
            assertEquals("CANCELLED",cancelled.get("state"));
            assertEquals("SOLVER",cancelled.get("phase"));
            assertEquals(solverAt,Db.instant(cancelled.get("phase_started_at")));
            assertTrue(db.tree(cancelled.get("result")).isNull());
            var stored=db.one("select matrix,solution from planning_jobs where tenant_id=? and id=?",operator.tenant,id);
            assertNull(stored.get("matrix"));
            assertNull(stored.get("solution"));
            assertEquals(1,db.rows("""
                select id from audit_log where tenant_id=? and actor_id=? and target_id=? and action='PLAN_CANCELLED'
                """,operator.tenant,operator.user,id).size());
        } finally {
            releaseMatrix.countDown();
            releaseSolver.countDown();
        }
    }

    @Test void aRoutingFailureKeepsThePhaseAndTheCause() throws Exception {
        Operator operator=operator();
        doAnswer(call->{throw Problem.bad("OSRM_NOT_CONFIGURED");})
            .when(roads).matrix(eq(operator.tenant),anyList(),eq(false),any());
        UUID id=requestPlan(operator,Instant.now().plusSeconds(300));
        var queued=status(operator,id);
        assertEquals("QUEUED",queued.get("state"));
        assertNull(queued.get("phase"));
        assertNull(queued.get("phase_started_at"));
        db.run("update jobs set available_at=now() where tenant_id=? and id=?",operator.tenant,id);
        var failed=await(operator,id,"FAILED");
        assertEquals("MATRIX",failed.get("phase"));
        assertNotNull(failed.get("phase_started_at"));
        assertEquals("OSRM_NOT_CONFIGURED",failed.get("error_code"));
    }

    private record Operator(UUID tenant,UUID user,UUID depot) {}

    private Operator operator() {
        var operator=new Operator(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        return db.tx(()->{
            db.run("insert into tenants(id,name) values(?,'Planning QA')",operator.tenant);
            db.run("insert into users(id,email,name,password_hash) values(?,?,'Planning QA','test')",
                operator.user,operator.user+"@qa.routebridge.local");
            db.run("insert into memberships(tenant_id,user_id,role) values(?,?,'OWNER')",operator.tenant,operator.user);
            db.run("""
                insert into depots(tenant_id,id,name,address,point,loading_seconds)
                values(?,?,'Planning QA','Planning QA',ST_SetSRID(ST_MakePoint(28.83,47.01),4326),0)
                """,operator.tenant,operator.depot);
            return operator;
        });
    }

    private UUID requestPlan(Operator operator,Instant availableAt) {
        UUID id=UUID.randomUUID();
        LocalDate day=LocalDate.of(2026,12,10);
        ObjectNode snapshot=db.json.createObjectNode().put("date",day.toString());
        snapshot.putObject("depot").put("id",operator.depot.toString()).put("version",1).put("lat",47.01).put("lon",28.83);
        snapshot.putArray("stops");
        snapshot.putArray("vehicles");
        snapshot.putObject("review").put("depot_name","Fixture display label");
        snapshot.putObject("selection").put("filter","READY_UNALLOCATED");
        return db.tx(()->{
            db.run("""
                insert into jobs(tenant_id,id,kind,dedupe_key,request_hash,payload,available_at)
                values(?,?,'PLAN',?,'fixture','{}',?)
                """,operator.tenant,id,id.toString(),java.sql.Timestamp.from(availableAt));
            db.run("""
                insert into planning_jobs(tenant_id,id,plan_date,depot_id,input_hash,snapshot)
                values(?,?,?,?,'fixture',cast(? as jsonb))
                """,operator.tenant,id,day,operator.depot,db.write(snapshot));
            return id;
        });
    }

    private MockHttpServletRequest session() {
        var request=new MockHttpServletRequest();
        request.getSession().setAttribute(Identity.AUTHENTICATED_AT,Instant.now());
        return request;
    }

    private Map<String,Object> status(Operator operator,UUID id) {
        return api.get(operator.user::toString,session(),id);
    }

    private int cancel(Operator operator,UUID id) {
        return api.cancel(operator.user::toString,session(),id).getStatusCode().value();
    }

    private Instant activePhase(Operator operator,UUID id,String phase) {
        var job=status(operator,id);
        assertEquals("RUNNING",job.get("state"));
        assertEquals(phase,job.get("phase"));
        return Db.instant(job.get("phase_started_at"));
    }

    private Map<String,Object> await(Operator operator,UUID id,String state) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        Map<String,Object> job;
        do {
            job=status(operator,id);
            if (state.equals(job.get("state"))) return job;
            Thread.sleep(40);
        } while (System.nanoTime()<deadline);
        return fail("Timed out waiting for "+state+": "+job);
    }
}
