package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/v1/plans")
final class PlanEdits {
    private final Db db;
    private final Identity identity;
    private final Roads roads;
    private final Planning planning;
    PlanEdits(Db db,Identity identity,Roads roads,Planning planning) {
        this.db=db;this.identity=identity;this.roads=roads;this.planning=planning;
    }

    @PutMapping("/{id}/draft") Map<String,Object> replace(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=identity.current(p,req);
        a.require("OWNER","ADMIN","DISPATCHER");
        JsonNode edits=body.path("routes");
        if (!edits.isArray() || edits.isEmpty() || edits.size()>10) throw Problem.bad("INVALID_DRAFT_ROUTES");
        Map<String,Object> plan=plan(a.tenant(),id);
        Operations.checkVersion(plan.get("draft_revision"),version);
        checkEditable(plan);
        var snapshot=(ObjectNode)db.read(plan.get("snapshot"));
        planning.requireCurrentSettings(a.tenant(),snapshot);
        var matrix=(ObjectNode)db.read(plan.get("matrix"));
        var prior=db.read(plan.get("solution"));
        if (planning.routingChanged(snapshot,prior)) throw Problem.conflict("PLAN_ROUTING_CHANGED");
        var stops=PlanValidator.byId(snapshot.path("stops"));
        var fleet=PlanValidator.byId(snapshot.path("vehicles"));
        snapshot.setAll(matrix);
        ObjectNode result=db.json.createObjectNode().put("status","FEASIBLE")
            .put("solver_version",prior.path("solver_version").asText()).put("solver_ms",prior.path("solver_ms").asLong())
            .put("matrix_ms",prior.path("matrix_ms").asLong()).put("edited",true)
            .put("matrix_version",matrix.path("matrix_version").asText()).put("snapshot_id",id.toString())
            .put("input_hash",snapshot.path("input_hash").asText());
        var routes=result.putArray("routes");
        var used=new HashSet<String>();
        long total=0;
        var paths=new ArrayList<List<Roads.Point>>();
        for (var edit:edits) {
            String vehicleId=Problem.text(edit,"vehicle",36);
            JsonNode vehicle=fleet.get(vehicleId);
            JsonNode visits=edit.path("stop_ids");
            if (vehicle==null || !visits.isArray() || visits.isEmpty() || visits.size()>200) throw Problem.bad("INVALID_DRAFT_ROUTE");
            var route=routes.addObject().put("vehicle",vehicleId);
            var times=route.putArray("stops");
            var points=new ArrayList<Roads.Point>();
            var depot=point(snapshot.path("depot"));
            points.add(depot);
            int breakStart=get(vehicle,"break_start"),rest=get(vehicle,"break_seconds");
            int loading=get(vehicle,"loading_seconds");
            int start=avoidBreak(get(vehicle,"start"),loading,breakStart,rest);
            int ready=start+loading;
            int previous=0;
            long meters=0;
            for (JsonNode visit:visits) {
                String deliveryId=visit.asText();
                var stop=stops.get(deliveryId);
                if (stop==null || !used.add(deliveryId)) throw Problem.bad("INVALID_DRAFT_STOP");
                int node=get(stop,"node");
                int arrives=travel(ready,edge(snapshot,"durations",previous,node),breakStart,rest);
                int eta=avoidBreak(Math.max(arrives,get(stop,"earliest")),get(stop,"service_seconds"),breakStart,rest);
                ready=eta+get(stop,"service_seconds");
                times.addObject().put("id",deliveryId).put("eta",eta).put("service_end",ready);
                meters+=edge(snapshot,"distances",previous,node);
                previous=node;
                points.add(point(stop));
            }
            points.add(depot);
            paths.add(points);
            int end=travel(ready,edge(snapshot,"durations",previous,0),breakStart,rest);
            meters+=edge(snapshot,"distances",previous,0);
            long scaled=meters*get(vehicle,"cost_per_km_minor")*3L
                +(end-start)*get(vehicle,"cost_per_min_minor")*50L+get(vehicle,"fixed_cost_minor")*3000L;
            route.put("start",start).put("end",end).put("distance_meters",meters).put("duration_seconds",end-start).put("cost_scaled",scaled);
            total+=scaled;
        }
        var omitted=result.putArray("unassigned");
        stops.forEach((key,stop)->{if (!used.contains(key)) omitted.addObject().put("id",key).put("reason","OPTIONAL_UNASSIGNED");});
        long penalty=stops.entrySet().stream().filter(entry->!used.contains(entry.getKey()))
            .mapToLong(entry->entry.getValue().path("skip_penalty_scaled").asLong()).sum();
        result.put("objective_scaled",total+penalty).put("operating_cost_scaled",total).put("omission_penalty_scaled",penalty);
        PlanValidator.verify(snapshot,result);
        for (int i=0;i<paths.size();i++)
            ((ObjectNode)routes.get(i)).set("geometry",roads.geometry(paths.get(i),matrix.path("matrix_version").asText()));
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
    private static int get(JsonNode item,String field) { return PlanValidator.integer(item,field); }
    private static int edge(JsonNode matrix,String field,int a,int b) {
        JsonNode value=matrix.path(field).path(a).path(b);
        if (!value.isIntegralNumber() || value.asInt()<0) throw Problem.conflict("NO_ROAD_LINK");
        return value.asInt();
    }
    private static int avoidBreak(int from,int duration,int restStart,int rest) {
        return rest>0 && duration>0 && from<restStart+rest && from+duration>restStart?restStart+rest:from;
    }
    private static int travel(int from,int duration,int restStart,int rest) {
        if (rest==0 || duration==0 || from>=restStart+rest || from+duration<=restStart) return from+duration;
        return from+duration+restStart+rest-Math.max(from,restStart);
    }
    private static Roads.Point point(JsonNode node) { return new Roads.Point(node.path("lat").asDouble(),node.path("lon").asDouble()); }
}
