package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.math.*;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/v1/reports")
final class PlanComparison {
    private final Db db;
    private final Identity identity;
    PlanComparison(Db db,Identity identity) { this.db=db;this.identity=identity; }

    @GetMapping("/comparable-plans")
    Map<String,?> options(Principal p,HttpServletRequest req,@RequestParam String date) {
        var actor=reporter(p,req);
        return Map.of("items",db.rows("""
            select p.id,j.created_at,p.published_at,jsonb_array_length(p.solution->'routes') routes
            from planning_jobs p join jobs j on (j.tenant_id,j.id)=(p.tenant_id,p.id)
            where p.tenant_id=? and p.plan_date=? and p.solution->>'status' in ('FEASIBLE','FEASIBLE_TIME_LIMIT')
            order by j.created_at desc limit 30
            """,actor.tenant(),Problem.date(date)));
    }

    @GetMapping("/plan-comparison")
    Map<String,Object> compare(Principal p,HttpServletRequest req,@RequestParam UUID baseline,@RequestParam UUID proposal) {
        var actor=reporter(p,req);
        if (baseline.equals(proposal)) throw Problem.bad("SELECT_DISTINCT_PLANS");
        return db.snapshot(()->compare(actor.tenant(),baseline,proposal));
    }

    private Map<String,Object> compare(UUID tenant,UUID baseline,UUID proposal) {
        var origin=plan(tenant,baseline);
        var target=plan(tenant,proposal);
        for (String key:List.of("date","depot","stops","vehicles","timezone","ruleset_version")) {
            if (!origin.snapshot.path(key).equals(target.snapshot.path(key)))
                throw Problem.conflict("PLANS_NOT_COMPARABLE");
        }
        if (!origin.matrix.equals(target.matrix) || !origin.visits.equals(target.visits))
            throw Problem.conflict("PLANS_NOT_COMPARABLE");
        BigDecimal pct=origin.distance==0?null:BigDecimal.valueOf(origin.distance-target.distance)
            .multiply(BigDecimal.valueOf(100)).divide(BigDecimal.valueOf(origin.distance),2,RoundingMode.HALF_UP);
        var result=new LinkedHashMap<String,Object>();
        result.put("baseline",summary(baseline,origin));
        result.put("proposal",summary(proposal,target));
        result.put("distance_difference_meters",origin.distance-target.distance);
        result.put("distance_difference_percent",pct);
        result.put("cost_difference_scaled",origin.cost-target.cost);
        result.put("date",LocalDate.parse(origin.snapshot.path("date").asText()).toString());
        result.put("cost_scale",3000);
        result.put("currency","MDL");
        return result;
    }

    private record Totals(JsonNode snapshot,String matrix,Set<String> visits,long distance,long cost,int seconds) {}

    private Totals plan(UUID tenant,UUID id) {
        var row=db.one("""
            select snapshot,solution,matrix->>'matrix_id' matrix_id from planning_jobs
            where tenant_id=? and id=? and solution->>'status' in ('FEASIBLE','FEASIBLE_TIME_LIMIT')
            """,tenant,id);
        JsonNode solution=db.read(row.get("solution"));
        var visits=new HashSet<String>();
        long distance=0,cost=0;
        int seconds=0;
        for (JsonNode route:solution.path("routes")) {
            distance+=route.path("distance_meters").asLong();
            cost+=route.path("cost_scaled").asLong();
            seconds+=route.path("duration_seconds").asInt();
            route.path("stops").forEach(stop->visits.add(stop.path("id").asText()));
        }
        return new Totals(db.read(row.get("snapshot")),Objects.toString(row.get("matrix_id"),""),visits,distance,cost,seconds);
    }

    private Map<String,Object> summary(UUID id,Totals total) {
        return Map.of("id",id,"stops",total.visits.size(),"distance_meters",total.distance,
            "duration_seconds",total.seconds,"cost_scaled",total.cost);
    }

    private Identity.Actor reporter(Principal p,HttpServletRequest req) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER","FINANCE");
        return actor;
    }
}
