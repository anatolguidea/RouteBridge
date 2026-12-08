package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

final class PlanValidator {
    private PlanValidator() {}

    static void verify(JsonNode problem,JsonNode solution) {
        require(solution.path("input_hash").asText().equals(problem.path("input_hash").asText()));
        require(solution.path("matrix_version").asText().equals(problem.path("matrix_version").asText()));
        var stopById=byId(problem.path("stops"));
        var vehicleById=byId(problem.path("vehicles"));
        var visited=new HashSet<String>();
        var used=new HashSet<String>();
        long total=0;
        for (JsonNode route:solution.path("routes")) {
            String id=route.path("vehicle").asText();
            JsonNode vehicle=vehicleById.get(id);
            require(vehicle!=null && used.add(id) && route.path("stops").isArray() && !route.path("stops").isEmpty());
            JsonNode matrix=Roads.profileMatrix(problem,Roads.vehicleProfile(vehicle));
            int start=integer(route,"start"), finish=integer(route,"end");
            require(start>=integer(vehicle,"start") && finish<=integer(vehicle,"end") && finish>=start);
            int nextReady=start+integer(vehicle,"loading_seconds"), previous=0;
            require(noOverlap(start,nextReady,vehicle));
            long grams=0,volume=0,meters=0;
            var inVehicle=new HashSet<String>();
            for (JsonNode visit:route.path("stops")) {
                var stop=stopById.get(visit.path("id").asText());
                require(stop!=null && stop.path("grams").isIntegralNumber() && stop.path("grams").asLong()>=0);
                if (!stop.has("activity_type")) {
                    grams+=stop.path("grams").asLong();
                    volume+=stop.path("volume_cm3").asLong();
                }
            }
            checkLoad(vehicle,grams,volume);
            for (JsonNode visit:route.path("stops")) {
                String stopId=visit.path("id").asText();
                JsonNode stop=stopById.get(stopId);
                require(stop!=null && visited.add(stopId));
                require(contains(stop.path("allowed"),id));
                int node=integer(stop,"node"), eta=integer(visit,"eta"), end=integer(visit,"service_end");
                require(eta>=integer(stop,"earliest") && eta<=integer(stop,"latest"));
                require(end==eta+integer(stop,"service_seconds") && noOverlap(eta,end,vehicle));
                verifyLeg(matrix,vehicle,previous,node,nextReady,eta);
                meters+=edge(matrix,"distances",previous,node);
                String activity=stop.path("activity_type").asText("delivery");
                int change="pickup".equals(activity)?1:-1;
                if ("pickup".equals(activity)) require(inVehicle.add(stopId));
                if ("dropoff".equals(activity)) require(inVehicle.remove(stop.path("paired_stop").asText()));
                require(vehicle.path("capacity_cm3").isNull() || stop.path("volume_cm3").isIntegralNumber());
                grams+=change*stop.path("grams").asLong();
                volume+=change*stop.path("volume_cm3").asLong();
                checkLoad(vehicle,grams,volume);
                previous=node;
                nextReady=end;
            }
            verifyLeg(matrix,vehicle,previous,0,nextReady,finish);
            meters+=edge(matrix,"distances",previous,0);
            require(inVehicle.isEmpty() && grams==0 && volume==0);
            require(meters==route.path("distance_meters").asLong(-1));
            require(finish-start==integer(route,"duration_seconds"));
            long cost=meters*vehicle.path("cost_per_km_minor").asLong()*3
                +(finish-start)*vehicle.path("cost_per_min_minor").asLong()*50
                +vehicle.path("fixed_cost_minor").asLong()*3000;
            require(cost==route.path("cost_scaled").asLong(-1));
            total+=cost;
        }
        var skipped=new HashSet<String>();
        for (JsonNode item:solution.path("unassigned")) {
            String id=item.path("id").asText();
            require(stopById.containsKey(id) && !stopById.get(id).path("required").asBoolean(true)
                && !visited.contains(id) && skipped.add(id));
        }
        require(visited.size()+skipped.size()==stopById.size());
        long omission=skipped.stream().mapToLong(id->stopById.get(id).path("skip_penalty_scaled").asLong()).sum();
        require(total+omission==solution.path("objective_scaled").asLong(-1));
    }

    private static void checkLoad(JsonNode vehicle,long grams,long volume) {
        require(grams>=0 && grams<=vehicle.path("capacity_grams").asLong(-1));
        require(volume>=0 && (vehicle.path("capacity_cm3").isNull() || volume<=vehicle.path("capacity_cm3").asLong(-1)));
    }

    private static void verifyLeg(JsonNode p,JsonNode v,int previous,int next,int ready,int until) {
        int travel=edge(p,"durations",previous,next);
        int overlap=overlap(ready,until,integer(v,"break_start"),integer(v,"break_seconds"));
        require(until-ready-overlap>=travel);
    }
    private static boolean noOverlap(int from,int until,JsonNode v) {
        return overlap(from,until,integer(v,"break_start"),integer(v,"break_seconds"))==0;
    }
    private static int overlap(int from,int until,int start,int size) {
        return Math.max(0,Math.min(until,start+size)-Math.max(from,start));
    }
    static int integer(JsonNode node,String key) {
        var value=node.path(key);
        require(value.isIntegralNumber() && value.canConvertToInt());
        return value.asInt();
    }
    private static int edge(JsonNode problem,String field,int a,int b) {
        JsonNode value=problem.path(field).path(a).path(b);
        require(value.isIntegralNumber() && value.canConvertToInt() && value.asInt()>=0);
        return value.asInt();
    }
    private static boolean contains(JsonNode values,String test) {
        for (JsonNode value:values) if (value.asText().equals(test)) return true;
        return false;
    }
    static Map<String,JsonNode> byId(JsonNode rows) {
        var result=new LinkedHashMap<String,JsonNode>();
        for (JsonNode row:rows) require(result.put(row.path("id").asText(),row)==null);
        return result;
    }
    private static void require(boolean condition) {
        if (!condition) throw Problem.conflict("PLAN_CONSTRAINT_VIOLATION");
    }
}
