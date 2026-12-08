package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

final class RestrictedRoads {
    private static final int PARALLEL_REQUESTS=6;
    private record Edge(String profile,int from,int to) {}

    private final Roads roads;
    private final ObjectNode matrix;
    private final Map<String,JsonNode> stops;
    private final Map<String,JsonNode> vehicles;
    private final List<Roads.Point> points;
    private long remainingTime=Duration.ofSeconds(45).toNanos();
    private final Map<Edge,Optional<Roads.Leg>> checked=new HashMap<>();
    private boolean blocked;

    RestrictedRoads(Roads roads,ObjectNode snapshot,ObjectNode matrix) {
        this.roads=roads;
        this.matrix=matrix;
        stops=PlanValidator.byId(snapshot.path("stops"));
        vehicles=PlanValidator.byId(snapshot.path("vehicles"));
        points=new ArrayList<>(Collections.nCopies(stops.size()+1,null));
        points.set(0,Planning.point(snapshot.path("depot")));
        stops.values().forEach(stop->points.set(stop.path("node").asInt(),Planning.point(stop)));
    }

    boolean blocked() { return blocked; }
    long lookupMillis() { return TimeUnit.NANOSECONDS.toMillis(Duration.ofSeconds(45).toNanos()-remainingTime); }

    boolean verify(JsonNode edits,BooleanSupplier active) {
        var pending=new LinkedHashSet<Edge>();
        for (var route:edits) for (var edge:edges(route)) if (!checked.containsKey(edge)) pending.add(edge);
        if (pending.isEmpty()) return false;
        boolean changed=false;
        long started=System.nanoTime();
        try (var workers=Executors.newFixedThreadPool(PARALLEL_REQUESTS,Thread.ofVirtual().factory())) {
            var remaining=pending.iterator();
            while (remaining.hasNext()) {
                if (!active.getAsBoolean()) throw Problem.conflict("CLAIM_LOST");
                var batch=new ArrayList<Edge>(PARALLEL_REQUESTS);
                while (remaining.hasNext() && batch.size()<PARALLEL_REQUESTS) batch.add(remaining.next());
                var tasks=batch.stream().<Callable<Optional<Roads.Leg>>>map(edge->{
                    String version=Roads.profileMatrix(matrix,edge.profile()).path("matrix_version").asText();
                    return ()->roads.restrictedLeg(points.get(edge.from()),points.get(edge.to()),edge.profile(),version);
                }).toList();
                var results=workers.invokeAll(tasks,Math.max(0,remainingTime-(System.nanoTime()-started)),TimeUnit.NANOSECONDS);
                for (int i=0;i<batch.size();i++) {
                    var leg=results.get(i).get();
                    var edge=batch.get(i);
                    checked.put(edge,leg);
                    changed |= update("durations",edge,leg.map(Roads.Leg::seconds).orElse(null));
                    changed |= update("distances",edge,leg.map(Roads.Leg::meters).orElse(null));
                    blocked |= leg.isEmpty();
                }
            }
        } catch (CancellationException error) {
            throw Problem.conflict("ROAD_RESTRICTION_SEARCH_LIMIT");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw Problem.unavailable("OSRM_UNAVAILABLE");
        } catch (ExecutionException error) {
            if (error.getCause() instanceof RuntimeException failure) throw failure;
            throw Problem.unavailable("OSRM_UNAVAILABLE");
        } finally {
            remainingTime=Math.max(0,remainingTime-(System.nanoTime()-started));
        }
        return changed;
    }

    private boolean update(String field,Edge edge,Integer value) {
        var row=(ArrayNode)Roads.profileMatrix(matrix,edge.profile()).path(field).path(edge.from());
        var before=row.get(edge.to());
        if (value==null?before.isNull():before.isIntegralNumber() && before.asInt()==value) return false;
        row.set(edge.to(),value);
        return true;
    }

    void assemble(JsonNode solution,JsonNode edits) {
        for (int i=0;i<edits.size();i++) {
            var route=(ObjectNode)solution.path("routes").get(i);
            var geometry=route.putObject("geometry").put("type","LineString");
            var points=geometry.putArray("coordinates");
            for (var edge:edges(edits.get(i))) {
                var leg=checked.getOrDefault(edge,Optional.empty()).orElseThrow(()->Problem.conflict("NO_ROAD_LINK"));
                var line=leg.coordinates();
                if (!points.isEmpty() && !samePoint(points.get(points.size()-1),line.get(0)))
                    throw Problem.conflict("ROUTE_SNAP_MISMATCH");
                for (int j=points.isEmpty()?0:1;j<line.size();j++) points.add(line.get(j));
            }
            if (!samePoint(points.get(0),points.get(points.size()-1))) throw Problem.conflict("ROUTE_SNAP_MISMATCH");
        }
    }

    private static boolean samePoint(JsonNode a,JsonNode b) {
        return a.isArray() && a.size()==2 && b.isArray() && b.size()==2
            && a.get(0).asDouble()==b.get(0).asDouble() && a.get(1).asDouble()==b.get(1).asDouble();
    }

    private List<Edge> edges(JsonNode route) {
        var result=new ArrayList<Edge>();
        String profile=Roads.vehicleProfile(vehicles.get(route.path("vehicle").asText()));
        int from=0;
        for (var id:route.path("stop_ids")) {
            int to=stops.get(id.asText()).path("node").asInt();
            result.add(new Edge(profile,from,to));
            from=to;
        }
        result.add(new Edge(profile,from,0));
        return result;
    }
}
