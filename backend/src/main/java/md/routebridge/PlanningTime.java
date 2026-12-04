package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/v1/planning-time")
final class PlanningTime {
    private final Db db;
    private final Identity identity;

    PlanningTime(Db db,Identity identity) { this.db=db;this.identity=identity; }

    Optional<Map<String,Object>> active(UUID tenant,LocalDate day,UUID replaces) {
        return db.optional("""
            select id,started_at from planning_time_sessions where tenant_id=? and plan_date=?
              and replaces_route_id is not distinct from cast(? as uuid)
              and cancelled_at is null and published_plan_id is null
            """,tenant,day,replaces);
    }

    @PostMapping Map<String,Object> start(Principal p,HttpServletRequest req,@RequestHeader("Idempotency-Key") String key,
        @RequestBody JsonNode body) {
        var actor=planner(p,req);
        Jobs.requireKey(key);
        UUID tenant=actor.tenant();
        LocalDate day=Problem.date(Problem.text(body,"date",10));
        UUID replaces=body.hasNonNull("replaces_route_id")?Problem.id(body,"replaces_route_id"):null;
        UUID id=UUID.nameUUIDFromBytes(("planning-time:"+tenant+":"+key).getBytes(StandardCharsets.UTF_8));
        return db.locked(tenant,()->{
            var prior=db.optional("""
                select id,plan_date,replaces_route_id,started_at,cancelled_at,published_plan_id
                from planning_time_sessions where tenant_id=? and id=?
                """,tenant,id);
            if (prior.isPresent()) {
                var start=prior.get();
                if (!day.toString().equals(start.get("plan_date").toString()) || !Objects.equals(replaces,start.get("replaces_route_id")))
                    throw Problem.conflict("IDEMPOTENCY_CONFLICT");
                return start;
            }
            if (replaces!=null) db.one("""
                select id from route_versions where tenant_id=? and id=? and route_date=?
                  and state='revision_required' and loaded_at is null
                """,tenant,replaces,day);
            if (active(tenant,day,replaces).isPresent()) throw Problem.conflict("PLANNING_TIME_ALREADY_ACTIVE");
            var started=db.one("""
                insert into planning_time_sessions(tenant_id,id,plan_date,replaces_route_id,started_by)
                values(?,?,?,?,?)
                returning id,plan_date,replaces_route_id,started_at,cancelled_at,published_plan_id
                """,tenant,id,day,replaces,actor.user());
            db.audit(tenant,actor.user(),"PLANNING_TIME_STARTED",id,Map.of("date",day.toString()));
            return started;
        });
    }

    @DeleteMapping("/{id}") ResponseEntity<Void> cancel(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=planner(p,req);
        db.locked(actor.tenant(),()->{
            var session=db.one("""
                select cancelled_at,published_plan_id from planning_time_sessions where tenant_id=? and id=?
                """,actor.tenant(),id);
            if (session.get("published_plan_id")!=null) throw Problem.conflict("PLANNING_TIME_ALREADY_PUBLISHED");
            if (session.get("cancelled_at")==null) {
                db.run("update planning_time_sessions set cancelled_at=clock_timestamp() where tenant_id=? and id=?",actor.tenant(),id);
                db.audit(actor.tenant(),actor.user(),"PLANNING_TIME_CANCELLED",id,Map.of());
            }
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    void finish(Identity.Actor actor,UUID plan,UUID session) {
        if (session==null) return;
        int completed=db.run("""
            update planning_time_sessions set published_plan_id=?
            where tenant_id=? and id=? and cancelled_at is null and published_plan_id is null
            """,plan,actor.tenant(),session);
        if (completed!=0) db.audit(actor.tenant(),actor.user(),"PLANNING_TIME_MEASURED",session,Map.of("plan_id",plan));
    }

    private Identity.Actor planner(Principal p,HttpServletRequest req) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return actor;
    }
}
