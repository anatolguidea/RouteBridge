package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

@Component
final class Roads {
    static final String DEMO_MATRIX_VERSION="demo-graph-1";
    private static final String UNCONFIGURED="unconfigured";

    record Point(double lat,double lon) {
        Point {
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat<45.4 || lat>48.6 || lon<26.5 || lon>30.2)
                throw Problem.bad("OUT_OF_SERVICE_AREA");
        }
        String osrm() { return Double.toString(lon)+","+lat; }
        List<Double> geo() { return List.of(lon,lat); }
    }

    // Fixed road graph for the synthetic Chișinău training tenant. Edge weights are fixture data.
    static final List<Point> DEMO_POINTS=List.of(
        new Point(47.0166,28.8534), new Point(47.0225,28.8379), new Point(47.0285,28.8253), new Point(47.0380,28.8247),
        new Point(47.0454,28.8328), new Point(47.0484,28.8541), new Point(47.0528,28.8724), new Point(47.0444,28.8912),
        new Point(47.0330,28.8854), new Point(47.0236,28.8793), new Point(47.0137,28.8801), new Point(47.0055,28.8668),
        new Point(46.9991,28.8498), new Point(47.0054,28.8331), new Point(47.0143,28.8233), new Point(47.0259,28.8539),
        new Point(47.0341,28.8549), new Point(47.0380,28.8704), new Point(47.0153,28.8655),new Point(47.0098,28.8492));
    private static final int[][] EDGES={
        {0,1,1600,245},{1,2,1210,185},{2,3,1260,170},{3,4,1150,180},{4,5,1950,240},
        {5,6,1900,250},{6,7,2360,280},{7,8,1710,250},{8,9,1320,172},{9,10,1620,210},
        {10,11,1430,195},{11,12,1820,250},{12,13,1600,205},{13,14,1410,203},{14,1,1620,210},
        {0,15,1150,175},{15,16,940,140},{16,17,1275,185},{17,8,1450,201},{16,5,1720,225},
        {15,1,1380,180},{2,16,2600,310},{0,18,1110,145},{18,9,1540,215},{18,10,1650,213},
        {0,19,985,134},{19,13,1490,180},{19,12,1410,194},{18,11,1560,220},{17,6,1900,240},{15,17,1830,250}};
    final Db db;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String osrm;
    private final String version;
    private final String optimizer;
    private final String token;
    private final String geocoder;
    private final String serviceArea;
    private final String exclusions;
    private final TechnicalBudget budget;

    Roads(Db db,TechnicalBudget budget,@Value("${routebridge.osrm}") String osrm,@Value("${routebridge.routing-version}") String version,
          @Value("${routebridge.optimizer}") String optimizer,@Value("${routebridge.optimizer-token}") String token,
          @Value("${routebridge.geocoder}") String geocoder,@Value("${RB_SERVICE_AREA_GEOJSON:}") String serviceArea,
          @Value("${RB_EXCLUDED_GEOJSON:}") String exclusions) {
        this.db=db;this.budget=budget;this.osrm=clean(osrm);this.version=version.strip();this.optimizer=clean(optimizer);
        this.token=token;this.geocoder=clean(geocoder);this.serviceArea=serviceArea;this.exclusions=exclusions;
    }

    String activeVersion(boolean demo) {
        boolean noVersion=version.isBlank() || UNCONFIGURED.equals(version);
        if (demo && osrm.isBlank() && noVersion) return DEMO_MATRIX_VERSION;
        if (osrm.isBlank() || noVersion || DEMO_MATRIX_VERSION.equals(version)) return null;
        return version;
    }

    ObjectNode matrix(UUID tenant,List<Point> points,boolean demo,java.util.function.BooleanSupplier active) {
        String map=activeVersion(demo);
        if (map==null) throw Problem.bad("OSRM_NOT_CONFIGURED");
        String id=Db.sha(map+"|driving|snap=150|"+points);
        var cached=db.optional("select value from road_matrices where tenant_id=? and id=? and expires_at>now()",tenant,id);
        if (cached.isPresent()) return (ObjectNode)db.read(cached.get().get("value"));
        int n=points.size();
        var secs=new Integer[n][n];
        var meters=new Integer[n][n];
        if (DEMO_MATRIX_VERSION.equals(map)) {
            var graph=new DemoGraph();
            for (int i=0;i<n;i++) for (int j=0;j<n;j++) {
                int a=demoIndex(points.get(i)), b=demoIndex(points.get(j));
                if (a>=0 && b>=0) {
                    secs[i][j]=graph.time[a][b];
                    meters[i][j]=graph.meters[a][b];
                } else if (i==j) {
                    secs[i][j]=0;
                    meters[i][j]=0;
                }
            }
        } else {
            final int size=40;
            for (int a=0;a<n;a+=size) for (int b=0;b<n;b+=size) {
                if (!active.getAsBoolean()) throw Problem.conflict("CLAIM_LOST");
                int countA=Math.min(size,n-a), countB=Math.min(size,n-b);
                var block=new ArrayList<>(points.subList(a,a+countA));
                block.addAll(points.subList(b,b+countB));
                String uri=osrm+"/table/v1/driving/"+coords(block)+"?annotations=duration,distance&sources="
                    +indices(0,countA)+"&destinations="+indices(countA,countA+countB)+"&radiuses="+radii(block.size());
                JsonNode data=road(uri);
                for (int i=0;i<countA;i++) for (int j=0;j<countB;j++) {
                    JsonNode t=data.path("durations").path(i).path(j), d=data.path("distances").path(i).path(j);
                    if (t.isMissingNode() || d.isMissingNode()) throw Problem.unavailable("INVALID_OSRM_MATRIX");
                    if (!t.isNull() && !d.isNull()) {
                        if (!t.isNumber() || !d.isNumber() || t.asDouble()<0 || d.asDouble()<0)
                            throw Problem.unavailable("INVALID_OSRM_MATRIX");
                        secs[a+i][b+j]=(int)Math.ceil(t.asDouble());
                        meters[a+i][b+j]=(int)Math.ceil(d.asDouble());
                    }
                }
            }
        }
        var result=db.json.createObjectNode().put("matrix_id",id).put("matrix_version",map).put("matrix_profile","driving");
        result.set("durations",db.tree(secs)); result.set("distances",db.tree(meters));
        db.run("""
            insert into road_matrices(tenant_id,id,profile,map_version,value,expires_at)
            values(?,?,'driving',?,cast(? as jsonb),now()+interval '7 days') on conflict(tenant_id,id)
            do update set value=excluded.value,expires_at=excluded.expires_at
            """,tenant,id,map,db.write(result));
        return result;
    }

    JsonNode geometry(List<Point> itinerary,String matrixVersion) {
        if (DEMO_MATRIX_VERSION.equals(matrixVersion)) {
            var path=new ArrayList<List<Double>>();
            var graph=new DemoGraph();
            for (int i=1;i<itinerary.size();i++) {
                int a=demoIndex(itinerary.get(i-1)), b=demoIndex(itinerary.get(i));
                if (a<0 || b<0) throw Problem.bad("DEMO_POINT_NOT_IN_GRAPH");
                if (path.isEmpty()) path.add(DEMO_POINTS.get(a).geo());
                while (a!=b) {
                    a=graph.next[a][b];
                    path.add(DEMO_POINTS.get(a).geo());
                }
            }
            if (path.size()==1) path.add(path.getFirst());
            return db.tree(Map.of("type","LineString","coordinates",path));
        }
        if (!matrixVersion.equals(activeVersion(false))) throw Problem.conflict("PLAN_ROUTING_CHANGED");
        JsonNode geometry=road(osrm+"/route/v1/driving/"+coords(itinerary)
            +"?overview=full&steps=false&geometries=geojson&continue_straight=false&radiuses="+radii(itinerary.size()))
            .path("routes").path(0).path("geometry");
        if (!"LineString".equals(geometry.path("type").asText())) throw Problem.unavailable("INVALID_OSRM_GEOMETRY");
        if (!serviceArea.isBlank() && !checkGeometry("ST_CoveredBy",geometry,serviceArea))
            throw Problem.bad("ROUTE_OUTSIDE_SERVICE_AREA");
        if (!exclusions.isBlank() && checkGeometry("ST_Intersects",geometry,exclusions))
            throw Problem.bad("ROUTE_INTERSECTS_EXCLUSION");
        return geometry;
    }

    void requirePoint(Point point,boolean demo) {
        if (DEMO_MATRIX_VERSION.equals(activeVersion(demo)) || serviceArea.isBlank() && exclusions.isBlank()) return;
        var geometry=db.tree(Map.of("type","Point","coordinates",point.geo()));
        if ((!serviceArea.isBlank() && !checkGeometry("ST_CoveredBy",geometry,serviceArea))
            || (!exclusions.isBlank() && checkGeometry("ST_Intersects",geometry,exclusions)))
            throw Problem.bad("OUT_OF_SERVICE_AREA");
    }

    private boolean checkGeometry(String function,JsonNode geometry,String area) {
        return Boolean.TRUE.equals(db.one("select "+function+"(ST_GeomFromGeoJSON(?),ST_GeomFromGeoJSON(?)) ok",
            db.write(geometry),area).get("ok"));
    }

    JsonNode candidates(UUID tenant,JsonNode components) {
        if (geocoder.isBlank()) throw Problem.bad("GEOCODER_NOT_CONFIGURED");
        URI provider;
        try { provider=URI.create(geocoder); }
        catch (IllegalArgumentException invalid) { throw Problem.bad("GEOCODER_NOT_ALLOWED"); }
        if (provider.getHost()==null || provider.getUserInfo()!=null || provider.getRawQuery()!=null || provider.getRawFragment()!=null
            || !("https".equalsIgnoreCase(provider.getScheme()) || "http".equalsIgnoreCase(provider.getScheme()))
            || "nominatim.openstreetmap.org".equalsIgnoreCase(provider.getHost().replaceFirst("\\.$","")))
            throw Problem.bad("GEOCODER_NOT_ALLOWED");
        var address=MoldovanAddress.from(components);
        if (address.street().isBlank() || address.locality().isBlank()) throw Problem.bad("STRUCTURED_ADDRESS_REQUIRED");
        String uri=geocoder+"/search?format=jsonv2&limit=6&countrycodes=md&addressdetails=1&street="
            +encode((address.house()+" "+address.street()).strip())+"&city="+encode(address.locality())
            +(address.district().isBlank()?"":"&county="+encode(address.district()));
        String key=Db.sha("address-v2|"+uri);
        var cached=db.optional("select candidates from geocoding_cache where tenant_id=? and id=? and expires_at>now()",tenant,key);
        if (cached.isPresent()) return db.read(cached.get().get("candidates"));
        budget.consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
        JsonNode found=get(uri,1_000_000,12,"GEOCODER_UNAVAILABLE");
        if (!found.isArray()) throw Problem.unavailable("INVALID_GEOCODER_RESULT");
        var ranked=new LinkedHashMap<Point,ObjectNode>();
        for (JsonNode candidate:found) {
            try {
                JsonNode details=candidate.path("address");
                String country=details.path("country_code").asText("");
                if (!country.isBlank() && !"md".equalsIgnoreCase(country)) continue;
                Point point=new Point(Double.parseDouble(candidate.path("lat").asText()),Double.parseDouble(candidate.path("lon").asText()));
                requirePoint(point,false);
                String name=candidate.path("display_name").asText("");
                if (name.isBlank() || name.length()>500) continue;
                boolean houseMatch=address.matchesHouse(details.path("house_number").asText(""));
                var existing=ranked.get(point);
                if (existing==null || houseMatch) ranked.put(point,db.json.createObjectNode()
                    .put("lat",point.lat()).put("lon",point.lon()).put("label",name)
                    .put("precision",houseMatch?"house_number_match":"review_required"));
            } catch (IllegalArgumentException | Problem ignored) { }
        }
        var result=db.json.createArrayNode();
        ranked.values().stream().sorted(Comparator.comparing(row->!"house_number_match".equals(row.path("precision").asText())))
            .limit(6).forEach(result::add);
        db.run("""
            insert into geocoding_cache(tenant_id,id,candidates,expires_at) values(?,?,cast(? as jsonb),now()+interval '7 days')
            on conflict(tenant_id,id) do update set candidates=excluded.candidates,expires_at=excluded.expires_at
            """,tenant,key,db.write(result));
        return result;
    }

    JsonNode solve(JsonNode problem) {
        if (token.length()<16) throw Problem.bad("OPTIMIZER_NOT_CONFIGURED");
        HttpRequest request=HttpRequest.newBuilder(URI.create(optimizer+"/solve"))
            .timeout(Duration.ofSeconds(72)).header("Content-Type","application/json")
            .header("Authorization","Bearer "+token).POST(HttpRequest.BodyPublishers.ofString(db.write(problem))).build();
        return exchange(request,2_000_000,"OPTIMIZER_UNAVAILABLE");
    }

    private JsonNode road(String uri) {
        JsonNode body=get(uri,6_000_000,16,"OSRM_UNAVAILABLE");
        if (!"Ok".equals(body.path("code").asText())) throw Problem.unavailable("OSRM_MATRIX_UNAVAILABLE");
        return body;
    }
    private JsonNode get(String uri,int limit,int seconds,String error) {
        return exchange(HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(seconds))
            .header("User-Agent","RouteBridge/0.1").GET().build(),limit,error);
    }
    private JsonNode exchange(HttpRequest request,int limit,String error) {
        try {
            var response=http.send(request,BoundedBody.handler(limit));
            if (response.statusCode()!=200) throw Problem.unavailable(error);
            return db.json.readTree(response.body());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw Problem.unavailable(error);
        } catch (IOException exception) { throw Problem.unavailable(error); }
    }
    private static String clean(String uri) { return uri.strip().replaceFirst("/+$",""); }
    private static String coords(List<Point> points) { return points.stream().map(Point::osrm).collect(Collectors.joining(";")); }
    private static String indices(int lo,int hi) {
        return java.util.stream.IntStream.range(lo,hi).mapToObj(Integer::toString).collect(Collectors.joining(";"));
    }
    private static String radii(int size) { return String.join(";",Collections.nCopies(size,"150")); }
    private static String encode(String s) { return URLEncoder.encode(s,StandardCharsets.UTF_8); }

    private int demoIndex(Point point) {
        return java.util.stream.IntStream.range(0,DEMO_POINTS.size()).filter(i->
            Math.abs(point.lat-DEMO_POINTS.get(i).lat)<0.00002 && Math.abs(point.lon-DEMO_POINTS.get(i).lon)<0.00002)
            .findFirst().orElse(-1);
    }
    private static class DemoGraph {
        final int[][] time,meters,next;
        DemoGraph() {
            int n=DEMO_POINTS.size();
            time=new int[n][n];meters=new int[n][n];next=new int[n][n];
            for (int i=0;i<n;i++) {
                Arrays.fill(time[i],1_000_000);
                time[i][i]=0;
            }
            for (int[] e:EDGES) {
                int a=e[0],b=e[1];
                time[a][b]=e[3];time[b][a]=e[3]+9;
                meters[a][b]=e[2];meters[b][a]=e[2]+13;
                next[a][b]=b;next[b][a]=a;
            }
            for (int k=0;k<n;k++) for (int i=0;i<n;i++) for (int j=0;j<n;j++) {
                if (time[i][k]+time[k][j]<time[i][j]) {
                    time[i][j]=time[i][k]+time[k][j];
                    meters[i][j]=meters[i][k]+meters[k][j];
                    next[i][j]=next[i][k];
                }
            }
        }
    }
}
