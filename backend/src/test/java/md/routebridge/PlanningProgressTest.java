package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named="RB_CRM_INTEGRATION_DB", matches="jdbc:postgresql:.+")
@SpringBootTest(properties={"spring.datasource.url=${RB_CRM_INTEGRATION_DB}","routebridge.demo=false","debug=false",
    "routebridge.poll-minutes=1440"})
@DirtiesContext
class PlanningProgressTest {
    @Autowired Db db;
    @Autowired PlanningApi api;
    @Autowired PlanEdits edits;
    @MockitoBean(enforceOverride=true) Roads roads;
    @MockitoSpyBean Planning planning;

    @Test void cancellationKeepsTheLastPhaseAndDiscardsTheLateSolverResult() throws Exception {
        Operator operator=operator();
        var matrixStarted=new CountDownLatch(1);
        var releaseMatrix=new CountDownLatch(1);
        var solverStarted=new CountDownLatch(1);
        var releaseSolver=new CountDownLatch(1);
        doAnswer(call->{
            matrixStarted.countDown();
            assertTrue(releaseMatrix.await(12,TimeUnit.SECONDS));
            return new Roads.PlanMatrix(db.json.createObjectNode(),0,1);
        }).when(roads).planMatrix(eq(operator.tenant),anyList(),any(),any());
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
            assertTrue(((Number)completed.get("proposal_ms")).longValue()>=((Number)completed.get("queue_ms")).longValue());
            assertEquals(409,assertThrows(Problem.class,()->cancel(operator,next)).status);
            var cancelled=status(operator,id);
            assertEquals("CANCELLED",cancelled.get("state"));
            assertEquals("SOLVER",cancelled.get("phase"));
            assertNull(cancelled.get("proposal_ms"));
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
            .when(roads).planMatrix(eq(operator.tenant),anyList(),any(),any());
        UUID id=requestPlan(operator,Instant.now().plusSeconds(300));
        var queued=status(operator,id);
        assertEquals("QUEUED",queued.get("state"));
        assertNull(queued.get("phase"));
        assertNull(queued.get("phase_started_at"));
        assertNull(queued.get("queue_ms"));
        db.run("update jobs set available_at=now() where tenant_id=? and id=?",operator.tenant,id);
        var failed=await(operator,id,"FAILED");
        assertEquals("MATRIX",failed.get("phase"));
        assertNotNull(failed.get("phase_started_at"));
        assertEquals("OSRM_NOT_CONFIGURED",failed.get("error_code"));
    }

    @Test void anOccupiedSolverReturnsThePlanToTheDurableQueue() throws Exception {
        Operator operator=operator();
        var entered=new CountDownLatch(1);
        when(roads.planMatrix(eq(operator.tenant),anyList(),any(),any()))
            .thenReturn(new Roads.PlanMatrix(db.json.createObjectNode(),0,1));
        when(roads.solve(any())).thenAnswer(call->{
            entered.countDown();
            throw Problem.unavailable("OPTIMIZER_BUSY");
        }).thenAnswer(call->db.tree(Map.of("status","NO_SOLUTION_FOUND","routes",List.of(),"unassigned",List.of())));

        UUID id=requestPlan(operator,Instant.now());
        assertTrue(entered.await(12,TimeUnit.SECONDS));
        var queued=await(operator,id,"QUEUED");
        assertEquals("OPTIMIZER_BUSY",queued.get("error_code"));
        assertEquals("SOLVER",queued.get("phase"));
        assertEquals(1,queued.get("attempts"));
        long firstQueue=((Number)queued.get("queue_ms")).longValue();
        assertNull(queued.get("proposal_ms"));
        db.run("""
            update jobs set available_at=now(),updated_at=updated_at-interval '3 seconds',
              created_at=created_at-interval '3 seconds' where tenant_id=? and id=?
            """,operator.tenant,id);
        var done=await(operator,id,"DONE");
        assertEquals(2,done.get("attempts"));
        assertEquals("NO_SOLUTION_FOUND",db.tree(done.get("result")).path("status").asText());
        long totalQueue=((Number)done.get("queue_ms")).longValue();
        long proposal=((Number)done.get("proposal_ms")).longValue();
        assertTrue(totalQueue>=firstQueue+3_000);
        assertTrue(proposal>=totalQueue);
    }

    @Test void draftSaveRejectsAnInputChangeDuringRouteCalculation() {
        Operator operator=operator();
        UUID id=requestPlan(operator,Instant.now().plusSeconds(300));
        var prior=db.read("""
            {"status":"FEASIBLE","matrix_version":"edit-qa","solver_version":"manual-1","routes":[]}
            """);
        db.tx(()->{
            db.run("update jobs set state='DONE',result=cast(? as jsonb) where tenant_id=? and id=?",db.write(prior),operator.tenant,id);
            db.run("update planning_jobs set matrix='{}',solution=cast(? as jsonb) where tenant_id=? and id=?",
                db.write(prior),operator.tenant,id);
            return null;
        });
        when(roads.planVersion(any())).thenReturn("edit-qa");
        doAnswer(call->{
            db.locked(operator.tenant,()->{
                db.run("update depots set version=version+1 where tenant_id=? and id=?",operator.tenant,operator.depot);
                return null;
            });
            return prior.deepCopy();
        }).when(planning).manualSolution(any(),any(),any(),any(),any());

        var failure=assertThrows(Problem.class,()->edits.replace(operator.user::toString,session(),id,"1",
            db.read("{\"routes\":[]}")));
        verify(planning).manualSolution(any(),any(),any(),any(),any());
        assertEquals(409,failure.status);
        assertEquals("PLAN_STALE",failure.getMessage());
        assertEquals(true,failure.details.get("fleet_changed"));
        var unchanged=status(operator,id);
        assertEquals(1,unchanged.get("draft_revision"));
        assertEquals(prior,unchanged.get("result"));
    }

    private enum Refinement { VALID, BLOCKED, TIMED_OUT, OSRM_UNAVAILABLE, OPTIMIZER_UNAVAILABLE, OPTIMIZER_BUSY, DATASET_CHANGED }

    @ParameterizedTest @EnumSource(Refinement.class)
    void improvesOnlyWithVerifiedRoadsAndKeepsTheFirstValidatedRoute(Refinement refinement) throws Exception {
        Operator operator=operator();
        String first=UUID.randomUUID().toString(),second=UUID.randomUUID().toString(),shift=UUID.randomUUID().toString();
        var depot=new Roads.Point(47.01,28.83);
        var a=new Roads.Point(47.02,28.84);
        var b=new Roads.Point(47.03,28.85);
        var shortArcs=List.of(List.of(depot,b),List.of(b,a),List.of(a,depot));
        var calls=new ConcurrentLinkedQueue<Integer>();
        var matrix=db.read("""
            {"matrix_version":"restricted-qa","durations":[[0,10,5],[5,0,10],[10,5,0]],
             "distances":[[0,100,50],[50,0,100],[100,50,0]]}
            """);
        when(roads.restrictLegs("restricted-qa")).thenReturn(true);
        when(roads.planMatrix(eq(operator.tenant),anyList(),any(),any())).thenReturn(new Roads.PlanMatrix((ObjectNode)matrix,1,0));
        doAnswer(call->{
            Roads.Point from=call.getArgument(0),to=call.getArgument(1);
            if (from.equals(b) && to.equals(a)) {
                if (refinement==Refinement.BLOCKED) return Optional.empty();
                if (refinement==Refinement.OSRM_UNAVAILABLE) throw Problem.unavailable("OSRM_UNAVAILABLE");
                if (refinement==Refinement.DATASET_CHANGED) throw Problem.conflict("PLAN_ROUTING_CHANGED");
            }
            int seconds=shortArcs.contains(List.of(from,to))?5:10;
            return Optional.of(new Roads.Leg(seconds,seconds*10,db.tree(List.of(from.geo(),to.geo()))));
        }).when(roads).restrictedLeg(any(),any(),eq("default"),eq("restricted-qa"));
        doAnswer(call->{
            JsonNode problem=call.getArgument(0);
            int seconds=problem.path("search_budget_seconds").asInt();
            calls.add(seconds);
            if (seconds==4 && (refinement==Refinement.OPTIMIZER_UNAVAILABLE || refinement==Refinement.OPTIMIZER_BUSY))
                throw Problem.unavailable(refinement.name());
            if (seconds==4 && refinement==Refinement.TIMED_OUT)
                return db.json.createObjectNode().put("status","TIME_LIMIT_NO_SOLUTION").put("solver_ms",4000);
            var edits=db.tree(List.of(Map.of("vehicle",shift,"stop_ids",seconds==2?List.of(first,second):List.of(second,first))));
            return DraftRoutes.build(db,problem,edits).put("solver_version","fixture").put("solver_ms",seconds*1000);
        }).when(roads).solve(any());

        UUID id=requestPlan(operator,Instant.now(),snapshot->{
            snapshot.put("search_budget_seconds",6).put("input_hash","fixture");
            snapshot.set("vehicles",db.read("""
                [{"start":0,"end":3600,"loading_seconds":0,"break_start":0,"break_seconds":0,
                 "capacity_grams":5000,"capacity_cm3":null,"cost_per_km_minor":25,"cost_per_min_minor":20,"fixed_cost_minor":10}]
                """));
            ((ObjectNode)snapshot.path("vehicles").get(0)).put("id",shift);
            var stops=snapshot.putArray("stops");
            stops.addObject().put("id",first).put("node",1).put("lat",47.02).put("lon",28.84);
            stops.addObject().put("id",second).put("node",2).put("lat",47.03).put("lon",28.85);
            stops.forEach(stop->{
                var shipment=(ObjectNode)stop;
                shipment.put("grams",1000).put("service_seconds",20).put("earliest",0).put("latest",3500).put("required",true);
                shipment.putArray("allowed").add(shift);
            });
        });
        if (refinement==Refinement.DATASET_CHANGED) {
            var failed=await(operator,id,"FAILED");
            assertEquals("PLAN_ROUTING_CHANGED",failed.get("error_code"));
            assertTrue(db.tree(failed.get("result")).isNull());
            return;
        }
        var result=db.tree(await(operator,id,"DONE").get("result"));
        var timings=result.path("proposal_timings");
        assertEquals(1,timings.path("matrix_cache_hits").asInt(-1));
        assertEquals(0,timings.path("matrix_cache_misses").asInt(-1));
        assertTrue(timings.path("validation_ms").asLong(-1)>=result.path("routing_validation_ms").asLong());
        assertTrue(timings.path("geometry_ms").asLong(-1)>=0);
        assertEquals(List.of(2,4),List.copyOf(calls));
        boolean improved=refinement==Refinement.VALID;
        var route=result.path("routes").get(0);
        assertEquals(improved?150:300,route.path("distance_meters").asInt());
        assertEquals(improved?96_250:122_500,result.path("objective_scaled").asLong());
        assertEquals(improved?second:first,route.path("stops").get(0).path("id").asText());
        assertEquals(db.tree(improved?List.of(depot.geo(),b.geo(),a.geo(),depot.geo())
            :List.of(depot.geo(),a.geo(),b.geo(),depot.geo())),route.path("geometry").path("coordinates"));
        assertEquals(improved?"FEASIBLE":"FEASIBLE_TIME_LIMIT",result.path("status").asText());
        if (refinement==Refinement.OSRM_UNAVAILABLE || refinement==Refinement.OPTIMIZER_UNAVAILABLE || refinement==Refinement.OPTIMIZER_BUSY)
            assertEquals(refinement.name(),result.path("routing_refinement_error").asText());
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
        return requestPlan(operator,availableAt,snapshot->{});
    }

    private UUID requestPlan(Operator operator,Instant availableAt,Consumer<ObjectNode> customize) {
        UUID id=UUID.randomUUID();
        LocalDate day=LocalDate.of(2026,12,10);
        ObjectNode snapshot=db.json.createObjectNode().put("date",day.toString());
        snapshot.putObject("depot").put("id",operator.depot.toString()).put("version",1).put("lat",47.01).put("lon",28.83);
        snapshot.putArray("stops");
        snapshot.putArray("vehicles");
        snapshot.putObject("review").put("depot_name","Fixture display label");
        snapshot.putObject("selection").put("filter","READY_UNALLOCATED");
        customize.accept(snapshot);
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
