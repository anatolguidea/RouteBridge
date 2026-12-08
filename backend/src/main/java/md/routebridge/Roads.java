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
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

@Component
final class Roads {
    static final String DEMO_MATRIX_VERSION="demo-graph-1";
    static final String DEFAULT_PROFILE="default";
    private static final String UNCONFIGURED="unconfigured";
    private static final String PROFILE_PATTERN="[a-z][a-z0-9_-]{0,30}";
    private static final String EXCLUSIONS_PATTERN="[a-z][a-z0-9_-]*(,[a-z][a-z0-9_-]*){0,7}";

    record Point(double lat,double lon) {
        Point {
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat<45.4 || lat>48.6 || lon<26.5 || lon>30.2)
                throw Problem.bad("OUT_OF_SERVICE_AREA");
        }
        String osrm() { return Double.toString(lon)+","+lat; }
        List<Double> geo() { return List.of(lon,lat); }
    }

    record Leg(int seconds,int meters,JsonNode coordinates) {}
    record PlanMatrix(ObjectNode value,int cacheHits,int cacheMisses) {}
    private record MatrixLookup(ObjectNode value,boolean cached) {}
    private record Dataset(String url,String profile,String version,String exclude) {
        String exclusions() { return exclude.isEmpty()?"":"&exclude="+encode(exclude); }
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
    private final RoutingAreas areas;
    private final TechnicalBudget budget;
    private String secondaryGeocoder="";
    private String profile="driving";
    private String excludedClasses="";
    private Map<String,Dataset> vehicleDatasets=Map.of();

    @Value("${routebridge.geocoder-fallback:}")
    void geocoderFallback(String value) { secondaryGeocoder=clean(value); }

    @Value("${RB_OSRM_PROFILE:driving}")
    void routingProfile(String value) {
        if (!value.matches(PROFILE_PATTERN)) throw new IllegalArgumentException("Invalid RB_OSRM_PROFILE");
        profile=value;
    }

    @Value("${RB_OSRM_EXCLUDE_CLASSES:}")
    void exclusionClasses(String value) {
        if (!value.isEmpty() && !value.matches(EXCLUSIONS_PATTERN))
            throw new IllegalArgumentException("Invalid RB_OSRM_EXCLUDE_CLASSES");
        excludedClasses=value;
    }

    @Value("${RB_OSRM_VEHICLE_PROFILES:}")
    void vehicleProfiles(String value) {
        if (value.isBlank()) return;
        try {
            var definitions=db.json.readTree(value);
            if (!definitions.isObject() || definitions.size()>9) throw invalidProfiles();
            var datasets=new TreeMap<String,Dataset>();
            definitions.properties().forEach(entry->{
                String id=entry.getKey();
                var spec=entry.getValue();
                String url=clean(spec.path("url").asText(""));
                URI endpoint=URI.create(url);
                String mode=spec.path("profile").asText("driving");
                String graph=spec.path("version").asText("");
                String exclude=spec.path("exclude").asText("");
                if (DEFAULT_PROFILE.equals(id) || !id.matches(PROFILE_PATTERN) || !mode.matches(PROFILE_PATTERN)
                    || !graph.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}") || Set.of(UNCONFIGURED,DEMO_MATRIX_VERSION).contains(graph)
                    || (!exclude.isEmpty() && !exclude.matches(EXCLUSIONS_PATTERN))
                    || endpoint.getHost()==null || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                    || endpoint.getUserInfo()!=null || endpoint.getRawQuery()!=null || endpoint.getRawFragment()!=null
                    || url.equals(osrm) || datasets.values().stream().anyMatch(dataset->dataset.url().equals(url)))
                    throw invalidProfiles();
                datasets.put(id,new Dataset(url,mode,graph,exclude));
            });
            vehicleDatasets=Collections.unmodifiableMap(datasets);
        } catch (IOException | IllegalArgumentException invalid) {
            throw invalidProfiles();
        }
    }

    private static IllegalArgumentException invalidProfiles() {
        return new IllegalArgumentException("Invalid RB_OSRM_VEHICLE_PROFILES");
    }

    List<String> profileOptions() {
        var options=new ArrayList<String>();
        options.add(DEFAULT_PROFILE);
        options.addAll(vehicleDatasets.keySet());
        return options;
    }

    String requestedProfile(JsonNode body) {
        if (!body.has("routing_profile")) return DEFAULT_PROFILE;
        String id=Problem.text(body,"routing_profile",31);
        if (!DEFAULT_PROFILE.equals(id) && !vehicleDatasets.containsKey(id)) throw Problem.bad("UNKNOWN_ROUTING_PROFILE");
        return id;
    }

    static String vehicleProfile(JsonNode vehicle) { return vehicle.path("routing_profile").asText(DEFAULT_PROFILE); }

    static JsonNode profileMatrix(JsonNode problem,String id) {
        if (problem.has("profile_matrices")) return problem.path("profile_matrices").path(id);
        return DEFAULT_PROFILE.equals(id)?problem:problem.path("profile_matrices");
    }

    private Dataset dataset(String id) {
        return DEFAULT_PROFILE.equals(id)?new Dataset(osrm,profile,version,excludedClasses):vehicleDatasets.get(id);
    }

    Roads(Db db,TechnicalBudget budget,@Value("${routebridge.osrm}") String osrm,@Value("${routebridge.routing-version}") String version,
          @Value("${routebridge.optimizer}") String optimizer,@Value("${routebridge.optimizer-token}") String token,
          @Value("${routebridge.geocoder}") String geocoder,RoutingAreas areas) {
        this.db=db;this.budget=budget;this.osrm=clean(osrm);this.version=version.strip();this.optimizer=clean(optimizer);
        this.token=token;this.geocoder=clean(geocoder);this.areas=areas;
    }

    String activeVersion(boolean demo) {
        boolean noVersion=version.isBlank() || UNCONFIGURED.equals(version);
        if (demo && osrm.isBlank() && noVersion) return DEMO_MATRIX_VERSION;
        if (osrm.isBlank() || noVersion || DEMO_MATRIX_VERSION.equals(version)) return null;
        if (profile.equals("driving") && excludedClasses.isEmpty() && !areas.configured()) return version;
        return version+"-"+Db.sha(profile+"|"+excludedClasses+areas.versionSuffix()).substring(0,16);
    }

    private String activeVersion(String id,boolean demo) {
        if (DEFAULT_PROFILE.equals(id)) return activeVersion(demo);
        var dataset=vehicleDatasets.get(id);
        if (dataset==null) return null;
        return dataset.version()+"-"+Db.sha(id+"|"+dataset.url()+"|"+dataset.profile()+"|"+dataset.exclude()
            +areas.versionSuffix()+"|snap-150-v1").substring(0,16);
    }

    private static SortedSet<String> planProfiles(JsonNode vehicles) {
        var profiles=new TreeSet<String>();
        vehicles.forEach(vehicle->profiles.add(vehicleProfile(vehicle)));
        return profiles;
    }

    String planVersion(JsonNode snapshot) {
        var profiles=planProfiles(snapshot.path("vehicles"));
        boolean demo=snapshot.path("demo").asBoolean();
        if (profiles.equals(Set.of(DEFAULT_PROFILE))) return activeVersion(demo);
        var versions=new ArrayList<String>();
        for (String id:profiles) {
            String resolved=activeVersion(id,demo);
            if (resolved==null || DEMO_MATRIX_VERSION.equals(resolved)) return null;
            versions.add(id+"="+resolved);
        }
        return "fleet-"+Db.sha(String.join("|",versions));
    }

    PlanMatrix planMatrix(UUID tenant,List<Point> points,JsonNode snapshot,BooleanSupplier active) {
        boolean demo=snapshot.path("demo").asBoolean();
        String planVersion=planVersion(snapshot);
        var profiles=planProfiles(snapshot.path("vehicles"));
        if (planVersion==null) throw Problem.bad(profiles.equals(Set.of(DEFAULT_PROFILE))?"OSRM_NOT_CONFIGURED":"ROUTING_PROFILE_UNAVAILABLE");
        if (snapshot.hasNonNull("routing_version") && !planVersion.equals(snapshot.path("routing_version").asText()))
            throw Problem.conflict("PLAN_ROUTING_CHANGED");
        if (profiles.equals(Set.of(DEFAULT_PROFILE))) {
            var lookup=matrix(tenant,points,demo,DEFAULT_PROFILE,active);
            return new PlanMatrix(lookup.value(),lookup.cached()?1:0,lookup.cached()?0:1);
        }
        var result=db.json.createObjectNode().put("matrix_version",planVersion);
        var matrices=result.putObject("profile_matrices");
        var ids=new ArrayList<String>();
        int cacheHits=0;
        for (String id:profiles) {
            var lookup=matrix(tenant,points,demo,id,active);
            if (lookup.cached()) cacheHits++;
            var value=lookup.value();
            matrices.set(id,value);
            ids.add(value.path("matrix_id").asText());
        }
        return new PlanMatrix(result.put("matrix_id",Db.sha(String.join("|",ids))),cacheHits,profiles.size()-cacheHits);
    }

    boolean restrictLegs(String matrixVersion) {
        return !DEMO_MATRIX_VERSION.equals(matrixVersion) && areas.configured();
    }

    private MatrixLookup matrix(UUID tenant,List<Point> points,boolean demo,String profileId,BooleanSupplier active) {
        if (!active.getAsBoolean()) throw Problem.conflict("CLAIM_LOST");
        var dataset=dataset(profileId);
        String map=Objects.requireNonNull(activeVersion(profileId,demo));
        String id=Db.sha(map+"|"+dataset.profile()+"|snap=150|"+points);
        var cached=db.optional("select value from road_matrices where tenant_id=? and id=? and expires_at>now()",tenant,id);
        if (cached.isPresent()) return new MatrixLookup((ObjectNode)db.read(cached.get().get("value")),true);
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
            var all=java.util.stream.IntStream.range(0,n).boxed().toList();
            if (!readTable(dataset,points,all,secs,meters,active)) {
                for (var row:secs) Arrays.fill(row,null);
                for (var row:meters) Arrays.fill(row,null);
                var snapped=snappedPoints(dataset,points,active);
                if (!readTable(dataset,points,snapped,secs,meters,active)) throw Problem.unavailable("OSRM_MATRIX_UNAVAILABLE");
            }
        }
        var result=db.json.createObjectNode().put("matrix_id",id).put("matrix_version",map)
            .put("matrix_profile",DEMO_MATRIX_VERSION.equals(map)?"driving":dataset.profile());
        result.set("durations",db.tree(secs)); result.set("distances",db.tree(meters));
        db.run("""
            insert into road_matrices(tenant_id,id,profile,map_version,value,expires_at)
            values(?,?,?,?,cast(? as jsonb),now()+interval '7 days') on conflict(tenant_id,id)
            do update set value=excluded.value,expires_at=excluded.expires_at
            """,tenant,id,result.path("matrix_profile").asText(),map,db.write(result));
        return new MatrixLookup(result,false);
    }

    private boolean readTable(Dataset dataset,List<Point> points,List<Integer> included,Integer[][] secs,Integer[][] meters,
                              BooleanSupplier active) {
        final int size=40;
        for (int a=0;a<included.size();a+=size) for (int b=0;b<included.size();b+=size) {
            if (!active.getAsBoolean()) throw Problem.conflict("CLAIM_LOST");
            var origins=included.subList(a,Math.min(a+size,included.size()));
            var destinations=included.subList(b,Math.min(b+size,included.size()));
            var block=new ArrayList<Point>();
            origins.forEach(i->block.add(points.get(i)));
            destinations.forEach(i->block.add(points.get(i)));
            String uri=dataset.url()+"/table/v1/"+dataset.profile()+"/"+coords(block)+"?annotations=duration,distance&sources="
                +indices(0,origins.size())+"&destinations="+indices(origins.size(),block.size())
                +"&radiuses="+radii(block.size())+dataset.exclusions();
            JsonNode data=getRoad(uri,6_000_000,16);
            String code=data.path("code").asText();
            if ("NoSegment".equals(code)) return false;
            if ("NoTable".equals(code)) continue;
            if (!"Ok".equals(code)) throw Problem.unavailable("OSRM_MATRIX_UNAVAILABLE");
            for (int i=0;i<origins.size();i++) for (int j=0;j<destinations.size();j++) {
                JsonNode t=data.path("durations").path(i).path(j), d=data.path("distances").path(i).path(j);
                if (t.isMissingNode() || d.isMissingNode()) throw Problem.unavailable("INVALID_OSRM_MATRIX");
                if (!t.isNull() && !d.isNull()) {
                    secs[origins.get(i)][destinations.get(j)]=roadValue(t);
                    meters[origins.get(i)][destinations.get(j)]=roadValue(d);
                }
            }
        }
        return true;
    }

    private List<Integer> snappedPoints(Dataset dataset,List<Point> points,BooleanSupplier active) {
        var distinct=new ArrayList<>(new LinkedHashSet<>(points));
        var connected=new HashSet<Point>();
        long deadline=System.nanoTime()+Duration.ofSeconds(35).toNanos();
        try (var workers=Executors.newFixedThreadPool(6,Thread.ofVirtual().factory())) {
            for (int from=0;from<distinct.size();from+=6) {
                if (!active.getAsBoolean()) throw Problem.conflict("CLAIM_LOST");
                var batch=distinct.subList(from,Math.min(from+6,distinct.size()));
                var tasks=batch.stream().<Callable<Boolean>>map(point->()->{
                    String uri=dataset.url()+"/nearest/v1/"+dataset.profile()+"/"+point.osrm()
                        +"?number=1&radiuses=150"+dataset.exclusions();
                    var response=getRoad(uri,32_000,8);
                    if ("NoSegment".equals(response.path("code").asText())) return false;
                    if (!"Ok".equals(response.path("code").asText()) || response.path("waypoints").isEmpty())
                        throw Problem.unavailable("INVALID_OSRM_MATRIX");
                    return true;
                }).toList();
                var results=workers.invokeAll(tasks,Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                for (int i=0;i<batch.size();i++) if (results.get(i).get()) connected.add(batch.get(i));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw Problem.unavailable("OSRM_UNAVAILABLE");
        } catch (CancellationException | ExecutionException error) {
            if (error.getCause() instanceof Problem cause) throw cause;
            throw Problem.unavailable("OSRM_UNAVAILABLE");
        }
        return java.util.stream.IntStream.range(0,points.size()).filter(i->connected.contains(points.get(i))).boxed().toList();
    }

    Optional<Leg> restrictedLeg(Point from,Point to,String profileId,String matrixVersion) {
        if (!matrixVersion.equals(activeVersion(profileId,false))) throw Problem.conflict("PLAN_ROUTING_CHANGED");
        var dataset=dataset(profileId);
        String uri=dataset.url()+"/route/v1/"+dataset.profile()+"/"+coords(List.of(from,to))
            +"?alternatives=3&overview=full&steps=false&geometries=geojson&radiuses="+radii(2)+dataset.exclusions();
        var request=HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(8)).GET().build();
        var result=exchange(request,6_000_000,"OSRM_UNAVAILABLE",true);
        if (Set.of("NoRoute","NoSegment").contains(result.path("code").asText())) return Optional.empty();
        if (!"Ok".equals(result.path("code").asText()) || !result.path("routes").isArray() || result.path("routes").isEmpty())
            throw Problem.unavailable("INVALID_OSRM_GEOMETRY");
        for (JsonNode route:result.path("routes")) {
            JsonNode geometry=route.path("geometry");
            var line=RoutingAreas.roadLine(geometry);
            if (areas.outside(line) || areas.intersectsExclusion(line)) continue;
            return Optional.of(new Leg(roadValue(route.path("duration")),roadValue(route.path("distance")),geometry.path("coordinates")));
        }
        return Optional.empty();
    }

    private static int roadValue(JsonNode value) {
        double number=value.asDouble(-1);
        if (!value.isNumber() || !Double.isFinite(number) || number<0 || number>Integer.MAX_VALUE)
            throw Problem.unavailable("INVALID_OSRM_MATRIX");
        return (int)Math.ceil(number);
    }

    JsonNode geometry(List<Point> itinerary,String profileId,String matrixVersion) {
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
        if (!matrixVersion.equals(activeVersion(profileId,false))) throw Problem.conflict("PLAN_ROUTING_CHANGED");
        var dataset=dataset(profileId);
        JsonNode geometry=road(dataset.url()+"/route/v1/"+dataset.profile()+"/"+coords(itinerary)
            +"?overview=full&steps=false&geometries=geojson&continue_straight=false&radiuses="+radii(itinerary.size())+dataset.exclusions())
            .path("routes").path(0).path("geometry");
        var line=RoutingAreas.roadLine(geometry);
        if (areas.outside(line)) throw Problem.bad("ROUTE_OUTSIDE_SERVICE_AREA");
        if (areas.intersectsExclusion(line)) throw Problem.bad("ROUTE_INTERSECTS_EXCLUSION");
        return geometry;
    }

    void requirePoint(Point point,boolean demo) {
        if (DEMO_MATRIX_VERSION.equals(activeVersion(demo)) || !areas.configured()) return;
        var geometry=RoutingAreas.point(point);
        if (areas.outside(geometry) || areas.intersectsExclusion(geometry)) throw Problem.bad("OUT_OF_SERVICE_AREA");
    }

    JsonNode candidates(UUID tenant,JsonNode components) {
        if (geocoder.isBlank()) throw Problem.bad("GEOCODER_NOT_CONFIGURED");
        URI primary=geocoderEndpoint(geocoder);
        URI secondary=secondaryGeocoder.isBlank()?primary:geocoderEndpoint(secondaryGeocoder);
        boolean hasSecondary=!secondary.equals(primary);
        var address=MoldovanAddress.from(components);
        if (address.street().isBlank() || address.locality().isBlank()) throw Problem.bad("STRUCTURED_ADDRESS_REQUIRED");
        String search="/search?format=jsonv2&limit=6&countrycodes=md&addressdetails=1&street="
            +encode((address.house()+" "+address.street()).strip())+"&city="+encode(address.locality())
            +(address.district().isBlank()?"":"&county="+encode(address.district()));
        String key=Db.sha("address-v5|"+address.localityType()+"|"+address.streetType()+areas.versionSuffix()+"|"
            +primary+search+(hasSecondary?"|secondary="+secondary:""));
        var cached=db.optional("select candidates from geocoding_cache where tenant_id=? and id=? and expires_at>now()",tenant,key);
        if (cached.isPresent()) return db.read(cached.get().get("candidates"));
        var ranked=new LinkedHashMap<Point,GeocodeCandidate>();
        Problem primaryFailure=null;
        try {
            geocode(tenant,primary+search,address,ranked);
        } catch (Problem error) {
            if (!hasSecondary || error.status!=503 || Thread.currentThread().isInterrupted()) throw error;
            primaryFailure=error;
        }
        boolean complete=primaryFailure==null;
        if (hasSecondary && ranked.values().stream().noneMatch(GeocodeCandidate::confirmed)) {
            try {
                geocode(tenant,secondary+search,address,ranked);
            } catch (Problem error) {
                if (ranked.isEmpty() || Thread.currentThread().isInterrupted()) throw error;
                complete=false;
            }
        }
        if (ranked.isEmpty() && primaryFailure!=null) throw primaryFailure;
        var result=db.json.createArrayNode();
        ranked.values().stream().sorted(GEOCODE_ORDER)
            .limit(6).map(GeocodeCandidate::value).forEach(result::add);
        if (complete) db.run("""
            insert into geocoding_cache(tenant_id,id,candidates,expires_at) values(?,?,cast(? as jsonb),now()+interval '7 days')
            on conflict(tenant_id,id) do update set candidates=excluded.candidates,expires_at=excluded.expires_at
            """,tenant,key,db.write(result));
        return result;
    }

    private static URI geocoderEndpoint(String endpoint) {
        URI provider;
        try { provider=URI.create(endpoint); }
        catch (IllegalArgumentException invalid) { throw Problem.bad("GEOCODER_NOT_ALLOWED"); }
        if (provider.getHost()==null || provider.getUserInfo()!=null || provider.getRawQuery()!=null || provider.getRawFragment()!=null
            || !("https".equalsIgnoreCase(provider.getScheme()) || "http".equalsIgnoreCase(provider.getScheme()))
            || "nominatim.openstreetmap.org".equalsIgnoreCase(provider.getHost().replaceFirst("\\.$","")))
            throw Problem.bad("GEOCODER_NOT_ALLOWED");
        return provider;
    }

    private record GeocodeCandidate(boolean locality,MoldovanAddress.DistrictMatch district,
                                    MoldovanAddress.StreetMatch street,boolean house,ObjectNode value) {
        boolean confirmed() {
            return locality && district!=MoldovanAddress.DistrictMatch.CONFLICT
                && street==MoldovanAddress.StreetMatch.CONFIRMED && house;
        }
    }

    private static final Comparator<GeocodeCandidate> GEOCODE_ORDER=
        Comparator.comparing((GeocodeCandidate candidate)->candidate.district()==MoldovanAddress.DistrictMatch.CONFLICT)
            .thenComparing(candidate->!candidate.locality()).thenComparing(GeocodeCandidate::street)
            .thenComparing(candidate->!candidate.house()).thenComparing(GeocodeCandidate::district);

    private void geocode(UUID tenant,String uri,MoldovanAddress address,Map<Point,GeocodeCandidate> ranked) {
        budget.consume(tenant,TechnicalBudget.Resource.GEOCODER_REQUESTS,1);
        JsonNode found=get(uri,1_000_000,12,"GEOCODER_UNAVAILABLE");
        if (!found.isArray()) throw Problem.unavailable("INVALID_GEOCODER_RESULT");
        for (JsonNode candidate:found) {
            try {
                JsonNode details=candidate.path("address");
                String country=details.path("country_code").asText("");
                if (!country.isBlank() && !"md".equalsIgnoreCase(country)) continue;
                Point point=new Point(Double.parseDouble(candidate.path("lat").asText()),Double.parseDouble(candidate.path("lon").asText()));
                requirePoint(point,false);
                String name=candidate.path("display_name").asText("");
                if (name.isBlank() || name.length()>500) continue;
                var localityMatch=address.matchLocality(details);
                if (localityMatch==MoldovanAddress.LocalityMatch.CONFLICT) continue;
                boolean confirmedLocality=localityMatch==MoldovanAddress.LocalityMatch.CONFIRMED;
                var districtMatch=address.matchDistrict(details);
                var streetMatch=address.matchStreet(details);
                boolean houseMatch=address.matchesHouse(details.path("house_number").asText(""));
                var suggestion=new GeocodeCandidate(confirmedLocality,districtMatch,streetMatch,houseMatch,db.json.createObjectNode()
                    .put("lat",point.lat()).put("lon",point.lon()).put("label",name));
                suggestion.value().put("precision",suggestion.confirmed()?"house_number_match":"review_required");
                var existing=ranked.get(point);
                if (existing==null || GEOCODE_ORDER.compare(suggestion,existing)<0) ranked.put(point,suggestion);
            } catch (IllegalArgumentException | Problem ignored) { }
        }
    }

    JsonNode solve(JsonNode problem) {
        if (token.length()<16) throw Problem.bad("OPTIMIZER_NOT_CONFIGURED");
        HttpRequest request=HttpRequest.newBuilder(URI.create(optimizer+"/solve"))
            .timeout(Duration.ofSeconds(72)).header("Content-Type","application/json")
            .header("Authorization","Bearer "+token).POST(HttpRequest.BodyPublishers.ofString(db.write(problem))).build();
        return exchange(request,2_000_000,"OPTIMIZER_UNAVAILABLE");
    }

    CompletableFuture<Boolean> optimizerReachable() {
        try {
            var request=HttpRequest.newBuilder(URI.create(optimizer+"/health"))
                .timeout(Duration.ofSeconds(2)).GET().build();
            return http.sendAsync(request,HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(response->{
                    try (var body=response.body()) {
                        return response.statusCode()==200;
                    } catch (IOException error) {
                        return false;
                    }
                }).exceptionally(error->false);
        } catch (IllegalArgumentException error) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private JsonNode road(String uri) {
        JsonNode body=get(uri,6_000_000,16,"OSRM_UNAVAILABLE");
        if (!"Ok".equals(body.path("code").asText())) throw Problem.unavailable("OSRM_MATRIX_UNAVAILABLE");
        return body;
    }
    private JsonNode getRoad(String uri,int limit,int seconds) {
        return exchange(HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(seconds)).GET().build(),
            limit,"OSRM_UNAVAILABLE",true);
    }
    private JsonNode get(String uri,int limit,int seconds,String error) {
        return exchange(HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(seconds))
            .header("User-Agent","RouteBridge/0.1").GET().build(),limit,error);
    }
    private JsonNode exchange(HttpRequest request,int limit,String error) {
        return exchange(request,limit,error,false);
    }
    private JsonNode exchange(HttpRequest request,int limit,String error,boolean allowNoLink) {
        try {
            var response=http.send(request,BoundedBody.handler(limit));
            if (response.statusCode()==200) {
                var body=db.json.readTree(response.body());
                if (body==null || body.isMissingNode()) throw Problem.unavailable(error);
                return body;
            }
            if (response.statusCode()==503 && "OPTIMIZER_UNAVAILABLE".equals(error)) {
                var body=db.json.readTree(response.body());
                if (body!=null && "OPTIMIZER_BUSY".equals(body.path("code").asText()))
                    throw Problem.unavailable("OPTIMIZER_BUSY");
            }
            if (allowNoLink && response.statusCode()==400) {
                var body=db.json.readTree(response.body());
                if (body!=null && Set.of("NoRoute","NoSegment","NoTable").contains(body.path("code").asText())) return body;
            }
            throw Problem.unavailable(error);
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
