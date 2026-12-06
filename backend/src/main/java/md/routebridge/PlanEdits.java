package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/v1/plans")
final class PlanEdits {
    private final Db db;
    private final Identity identity;
    private final Planning planning;
    PlanEdits(Db db,Identity identity,Planning planning) {
        this.db=db;this.identity=identity;this.planning=planning;
    }

    @PutMapping("/{id}/draft") Map<String,Object> replace(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=identity.current(p,req);
        a.require("OWNER","ADMIN","DISPATCHER");
        JsonNode edits=body.path("routes");
        var plan=plan(a.tenant(),id);
        Operations.checkVersion(plan.get("draft_revision"),version);
        checkEditable(plan);
        var snapshot=(ObjectNode)db.read(plan.get("snapshot"));
        planning.requireCurrentSettings(a.tenant(),snapshot);
        var matrix=(ObjectNode)db.read(plan.get("matrix"));
        var prior=db.read(plan.get("solution"));
        if (planning.routingChanged(snapshot,prior)) throw Problem.conflict("PLAN_ROUTING_CHANGED");
        snapshot.setAll(matrix);
        var result=DraftRoutes.build(db,snapshot,edits).put("edited",true)
            .put("solver_version",prior.path("solver_version").asText()).put("solver_ms",prior.path("solver_ms").asLong())
            .put("matrix_ms",prior.path("matrix_ms").asLong());
        PlanValidator.verify(snapshot,result);
        var routes=result.path("routes");
        var stops=PlanValidator.byId(snapshot.path("stops"));
        for (var route:routes) planning.addGeometry((ObjectNode)route,snapshot.path("depot"),stops,result.path("matrix_version").asText());
        db.locked(a.tenant(),()->{
            var current=plan(a.tenant(),id);
            Operations.checkVersion(current.get("draft_revision"),version);
            checkEditable(current);
            planning.requireCurrentSettings(a.tenant(),snapshot);
            db.run("update planning_jobs set draft_revision=draft_revision+1,solution=cast(? as jsonb) where tenant_id=? and id=?",
                db.write(result),a.tenant(),id);
            db.run("update jobs set result=cast(? as jsonb),updated_at=now() where tenant_id=? and id=?",db.write(result),a.tenant(),id);
            db.audit(a.tenant(),a.user(),"PLAN_DRAFT_EDITED",id,Map.of("routes",routes.size()));
            return null;
        });
        return planning.details(a.tenant(),id);
    }

    private Map<String,Object> plan(UUID tenant,UUID id) {
        return db.one("""
            select p.*,j.state from planning_jobs p join jobs j on (j.tenant_id,j.id)=(p.tenant_id,p.id)
            where p.tenant_id=? and p.id=?
            """,tenant,id);
    }
    private void checkEditable(Map<String,Object> plan) {
        if (plan.get("published_at")!=null || !"DONE".equals(plan.get("state")) || plan.get("matrix")==null)
            throw Problem.conflict("PLAN_NOT_EDITABLE");
    }
}
