package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

final class DraftRoutes {
    private DraftRoutes() {}

    static void validateSelection(JsonNode problem, JsonNode edits) {
        if (!edits.isArray() || edits.isEmpty() || edits.size()>10) throw Problem.bad("INVALID_DRAFT_ROUTES");
        var stops=PlanValidator.byId(problem.path("stops"));
        var vehicles=PlanValidator.byId(problem.path("vehicles"));
        var usedVehicles=new HashSet<String>();
        var usedStops=new HashSet<String>();
        for (var edit:edits) {
            String vehicle=Problem.text(edit,"vehicle",36);
            var visits=edit.path("stop_ids");
            if (!vehicles.containsKey(vehicle) || !usedVehicles.add(vehicle) || !visits.isArray()
                || visits.isEmpty() || visits.size()>200) throw Problem.bad("INVALID_DRAFT_ROUTE");
            for (var visit:visits) {
                if (!visit.isTextual() || !stops.containsKey(visit.textValue()) || !usedStops.add(visit.textValue()))
                    throw Problem.bad("INVALID_DRAFT_STOP");
            }
        }
        if (stops.entrySet().stream().anyMatch(stop->stop.getValue().path("required").asBoolean(true)
            && !usedStops.contains(stop.getKey()))) throw Problem.bad("MANUAL_REQUIRED_STOPS_UNASSIGNED");
    }

    static ObjectNode build(Db db, JsonNode problem, JsonNode edits) {
        validateSelection(problem,edits);
        var stops=PlanValidator.byId(problem.path("stops"));
        var fleet=PlanValidator.byId(problem.path("vehicles"));
        ObjectNode result=db.json.createObjectNode().put("status","FEASIBLE").put("solver_version","manual-1")
            .put("solver_ms",0).put("matrix_version",problem.path("matrix_version").asText())
            .put("snapshot_id",problem.path("snapshot_id").asText()).put("input_hash",problem.path("input_hash").asText());
        var routes=result.putArray("routes");
        var used=new HashSet<String>();
        long operating=0;
        for (var edit:edits) {
            String id=edit.path("vehicle").asText();
            var vehicle=fleet.get(id);
            List<JsonNode> visits=new ArrayList<>();
            edit.path("stop_ids").forEach(visit->{used.add(visit.asText());visits.add(stops.get(visit.asText()));});
            JsonNode matrix=Roads.profileMatrix(problem,Roads.vehicleProfile(vehicle));
            ObjectNode route=compactSchedule(db,matrix,vehicle,visits).put("vehicle",id);
            routes.add(route);
            operating+=route.path("cost_scaled").asLong();
        }
        var omitted=result.putArray("unassigned");
        long penalty=0;
        for (var stop:stops.entrySet()) {
            if (used.contains(stop.getKey())) continue;
            omitted.addObject().put("id",stop.getKey()).put("reason","OPTIONAL_UNASSIGNED");
            penalty+=stop.getValue().path("skip_penalty_scaled").asLong();
        }
        return result.put("objective_scaled",operating+penalty).put("operating_cost_scaled",operating)
            .put("omission_penalty_scaled",penalty);
    }

    private static ObjectNode compactSchedule(Db db,JsonNode problem,JsonNode vehicle,List<JsonNode> visits) {
        int low=get(vehicle,"start");
        var best=schedule(db,problem,vehicle,visits,low);
        if (best==null || get(best,"end")>get(vehicle,"end")) throw Problem.conflict("PLAN_CONSTRAINT_VIOLATION");
        int deadline=get(best,"end"),high=deadline;
        // Preserve the earliest return while moving departure past avoidable waiting at the depot.
        while (low<high) {
            int middle=low+(high-low+1)/2;
            var candidate=schedule(db,problem,vehicle,visits,middle);
            if (candidate!=null && get(candidate,"end")<=deadline) {
                best=candidate;
                low=middle;
            } else high=middle-1;
        }
        return best;
    }

    private static ObjectNode schedule(Db db,JsonNode problem,JsonNode vehicle,List<JsonNode> visits,int departure) {
        var route=db.json.createObjectNode();
        var times=route.putArray("stops");
        int breakStart=get(vehicle,"break_start"),rest=get(vehicle,"break_seconds");
        int loading=get(vehicle,"loading_seconds"),start=avoidBreak(departure,loading,breakStart,rest);
        int ready=start+loading,previous=0;
        long meters=0;
        for (var stop:visits) {
            int node=get(stop,"node"),service=get(stop,"service_seconds");
            int arrives=travel(ready,edge(problem,"durations",previous,node),breakStart,rest);
            int eta=avoidBreak(Math.max(arrives,get(stop,"earliest")),service,breakStart,rest);
            if (eta>get(stop,"latest")) return null;
            ready=eta+service;
            times.addObject().put("id",stop.path("id").asText()).put("eta",eta).put("service_end",ready);
            meters+=edge(problem,"distances",previous,node);
            previous=node;
        }
        int end=travel(ready,edge(problem,"durations",previous,0),breakStart,rest);
        meters+=edge(problem,"distances",previous,0);
        long cost=meters*get(vehicle,"cost_per_km_minor")*3L
            +(end-start)*get(vehicle,"cost_per_min_minor")*50L+get(vehicle,"fixed_cost_minor")*3000L;
        return route.put("start",start).put("end",end).put("distance_meters",meters)
            .put("duration_seconds",end-start).put("cost_scaled",cost);
    }

    private static int get(JsonNode item,String field) { return PlanValidator.integer(item,field); }
    private static int edge(JsonNode matrix,String field,int a,int b) {
        JsonNode value=matrix.path(field).path(a).path(b);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt()<0) throw Problem.conflict("NO_ROAD_LINK");
        return value.asInt();
    }
    private static int avoidBreak(int from,int duration,int start,int rest) {
        return rest>0 && duration>0 && from<start+rest && from+duration>start?start+rest:from;
    }
    private static int travel(int from,int duration,int start,int rest) {
        if (rest==0 || duration==0 || from>=start+rest || from+duration<=start) return from+duration;
        return from+duration+start+rest-Math.max(from,start);
    }
}
