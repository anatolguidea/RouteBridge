package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Component
final class Planning {
    private static final int MAX_STOPS=200, MAX_SHIFTS=10;
    private static final String ELIGIBLE_DELIVERIES="""
        from deliveries d join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
          join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
        where d.tenant_id=? and d.delivery_date=? and d.eligibility_state='ready' and d.source_primary_id is null
          and d.execution_state='pending' and a.state in ('confirmed_pin','building_match') and a.point is not null
          and ((cast(? as uuid) is null and not exists (
            select 1 from route_stops s where s.tenant_id=d.tenant_id and s.delivery_id=d.id and s.active
          )) or exists (
            select 1 from route_stops s where s.tenant_id=d.tenant_id and s.delivery_id=d.id and s.active and s.route_id=?
          ))
        """;
    private final Db db;
    private final Jobs jobs;
    private final Roads roads;
    private final OpsMetrics metrics;
    private final CompanySettings settings;
    private final SourceHealth sources;
    private final TechnicalBudget budget;
    private final PlanningTime planningTime;
    Planning(Db db,Jobs jobs,Roads roads,OpsMetrics metrics,CompanySettings settings,SourceHealth sources,
        TechnicalBudget budget,PlanningTime planningTime) {
        this.db=db;this.jobs=jobs;this.roads=roads;this.metrics=metrics;this.settings=settings;this.sources=sources;
        this.budget=budget;this.planningTime=planningTime;
    }

    private List<Map<String,Object>> eligible(UUID tenant,LocalDate day,UUID replaces,int limit) {
        return db.rows("""
            select d.id,d.version,d.weight_grams,d.volume_cm3,d.window_start,d.window_end,d.window_rule,
                   d.service_seconds,d.required,d.tags,ST_Y(a.point) lat,ST_X(a.point) lon,o.external_id,a.raw_text,
                   count(*) over () total
            """+ELIGIBLE_DELIVERIES+"order by d.id limit ?",tenant,day,replaces,replaces,limit);
    }

    private List<Map<String,Object>> availableShifts(UUID tenant,LocalDate day,UUID replaces,UUID fixedShift,int limit) {
        return db.rows("""
            select s.id,s.version,s.start_time,s.end_time,s.break_start,s.break_seconds,
              v.id vehicle_id,v.version vehicle_version,v.capacity_grams,v.capacity_cm3,v.fixed_cost_minor,
              v.cost_per_km_minor,v.cost_per_min_minor,v.tags vehicle_tags,v.name vehicle_name,
              d.id driver_id,d.version driver_version,d.tags driver_tags,d.name driver_name,count(*) over () total
            from shifts s join vehicles v on (v.tenant_id,v.id)=(s.tenant_id,s.vehicle_id)
                  join drivers d on (d.tenant_id,d.id)=(s.tenant_id,s.driver_id)
                  join memberships m on m.tenant_id=d.tenant_id and m.user_id=d.user_id
                  join users u on u.id=d.user_id
            where s.tenant_id=? and s.shift_date=? and s.active and v.active and d.active and m.active and u.active and m.role='DRIVER'
              and (cast(? as uuid) is null or s.id=?)
                  and not exists(select 1 from route_versions r where r.tenant_id=s.tenant_id and r.state<>'withdrawn'
                 and r.id is distinct from cast(? as uuid)
                     and r.route_date=s.shift_date and (r.driver_id=s.driver_id or r.vehicle_id=s.vehicle_id))
            order by s.id limit ?
            """,tenant,day,fixedShift,fixedShift,replaces,limit);
    }

    private record Revision(UUID route, int version, UUID shift, UUID depot, List<Map<String,Object>> stops) {
        List<Map<String,Object>> withState(String state) {
            return stops.stream().filter(stop->state.equals(stop.get("state"))).toList();
        }
    }

    private Revision revision(UUID tenant,LocalDate day,UUID route,int expectedVersion) {
        var row=db.one("""
            select r.version,r.state,r.loaded_at,r.shift_id,(p.snapshot->'depot'->>'id')::uuid depot_id
            from route_versions r join planning_jobs p on (p.tenant_id,p.id)=(r.tenant_id,r.plan_id)
            where r.tenant_id=? and r.id=? and r.route_date=?
            """,tenant,route,day);
        if (row.get("loaded_at")!=null) throw Problem.conflict("ROUTE_ALREADY_LOADED");
        if (!"revision_required".equals(row.get("state")) || ((Number)row.get("version")).intValue()!=expectedVersion)
            throw Problem.conflict("ROUTE_REVISION_CHANGED");
        var stops=revisionStops(tenant,day,route);
        return new Revision(route,expectedVersion,(UUID)row.get("shift_id"),(UUID)row.get("depot_id"),stops);
    }

    private List<Map<String,Object>> revisionStops(UUID tenant,LocalDate day,UUID route) {
        return db.rows("""
            select d.id,d.version,o.external_id,a.raw_text,
              case when d.eligibility_state in ('cancelled','excluded') then d.eligibility_state
                   when d.delivery_date<>? then 'moved'
                   when d.eligibility_state='ready' and d.execution_state='pending'
                     and a.state in ('confirmed_pin','building_match') and a.point is not null then 'ready'
                   else 'blocked' end state
            from route_stops s join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
              join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
            where s.tenant_id=? and s.route_id=? and s.active order by s.position
            """,day,tenant,route);
    }

    Map<String,?> inputs(UUID tenant,LocalDate day,UUID replaces,Integer version) {
        if ((replaces==null)!=(version==null) || (version!=null && version<1)) throw Problem.bad("INVALID_ROUTE_REVISION");
        return db.snapshot(()->{
            var revision=replaces==null?null:revision(tenant,day,replaces,version);
            var depots=db.rows("""
                select id,name,ST_Y(point) lat,ST_X(point) lon from depots where tenant_id=? and active
                  and (cast(? as uuid) is null or id=?) order by name,id
                """,tenant,revision==null?null:revision.depot,revision==null?null:revision.depot);
            var deliveries=eligible(tenant,day,replaces,MAX_STOPS);
            var shifts=availableShifts(tenant,day,replaces,revision==null?null:revision.shift,MAX_SHIFTS);
            var result=new LinkedHashMap<>(Map.of(
                "depots",depots,"max_stops",MAX_STOPS,"max_shifts",MAX_SHIFTS,
                "stop_count",deliveries.isEmpty()?0:deliveries.getFirst().get("total"),
                "shift_count",shifts.isEmpty()?0:shifts.getFirst().get("total"),
                "stops",deliveries.stream().map(row->Map.of("id",row.get("id"),"external_id",row.get("external_id"),
                    "raw_text",row.get("raw_text"),"lat",row.get("lat"),"lon",row.get("lon"),"required",row.get("required"))).toList(),
                "shifts",shifts.stream().map(row->Map.of("id",row.get("id"),"vehicle_name",row.get("vehicle_name"),
                    "driver_name",row.get("driver_name"))).toList()));
            result.put("planning_time",planningTime.active(tenant,day,replaces).orElse(null));
            result.put("allow_optional_omissions",settings.current(tenant).optionalOmissions());
            if (revision!=null) result.put("replacement",Map.of(
                "route_id",replaces,"route_version",version,"changes",revision.stops.stream()
                    .filter(stop->!"ready".equals(stop.get("state"))).toList()));
            return result;
        });
    }

    UUID create(Identity.Actor actor,String key,JsonNode request) {
        Jobs.requireKey(key);
        return db.locked(actor.tenant(),()->{
            var created=jobs.create(actor.tenant(),"PLAN",key,db.hash(request),db.json.createObjectNode());
            if (!created.fresh()) return created.id();
            LocalDate day=Problem.date(Problem.text(request,"date",10));
            var policy=settings.current(actor.tenant());
            ZoneId zone=ZoneId.of(policy.timezone());
            UUID depotId=Problem.id(request,"depot_id");
            var target=request.path("replacement");
            var revision=target.isMissingNode()?null:revision(actor.tenant(),day,Problem.id(target,"route_id"),
                (int)Problem.integer(target,"route_version",1,Integer.MAX_VALUE));
            UUID replaces=revision==null?null:revision.route;
            if (revision!=null && !depotId.equals(revision.depot)) throw Problem.bad("INVALID_ROUTE_REVISION");
            if (revision!=null && !revision.withState("blocked").isEmpty())
                throw new Problem(409,"ROUTE_REVISION_ADDRESSES_PENDING",Map.of("stops",revision.withState("blocked")));
            var depot=db.one("""
                select id,name,version,loading_seconds,ST_Y(point) lat,ST_X(point) lon from depots
                  where tenant_id=? and id=? and active
                """,actor.tenant(),depotId);
            var shifts=availableShifts(actor.tenant(),day,replaces,revision==null?null:revision.shift,MAX_SHIFTS+1);
            Instant selectionCutoff=Db.instant(db.one("select clock_timestamp() cutoff").get("cutoff"));
            var deliveries=eligible(actor.tenant(),day,replaces,MAX_STOPS+1);
            if (deliveries.isEmpty() || deliveries.size()>MAX_STOPS) throw Problem.bad(deliveries.isEmpty()?"NO_ELIGIBLE_DELIVERIES":"STOP_LIMIT_200");
            if (shifts.isEmpty() || shifts.size()>MAX_SHIFTS) throw Problem.bad(shifts.isEmpty()?"NO_AVAILABLE_SHIFTS":"VEHICLE_LIMIT_10");
            var snapshot=db.json.createObjectNode().put("snapshot_id",created.id().toString()).put("ruleset_version","p0.1")
                .put("date",day.toString()).put("demo",actor.demo()).put("timezone",policy.timezone())
                .put("planning_version",policy.planningVersion()).put("allow_optional_omissions",policy.optionalOmissions());
            snapshot.putObject("selection").put("date",day.toString()).put("depot_id",depotId.toString())
                .put("filter",revision==null?"READY_UNALLOCATED":"ROUTE_REVISION").put("cutoff_at",selectionCutoff.toString());
            if (revision!=null) snapshot.putObject("replacement").put("route_id",replaces.toString())
                .put("route_version",revision.version).put("manifest_hash",db.hash(db.tree(revision.stops)));
            int budget=request.has("search_budget_seconds")?(int)Problem.integer(request,"search_budget_seconds",1,60):30;
            snapshot.put("search_budget_seconds",budget);
            Instant horizon=day.atStartOfDay(zone).toInstant();
            snapshot.put("horizon_start_utc",horizon.toString());
            var review=db.json.createObjectNode().put("depot_name",depot.remove("name").toString());
            var shiftLabels=review.putObject("shifts");
            var stopLabels=review.putObject("stops");
            snapshot.set("depot",db.tree(depot));
            var vehicles=snapshot.putArray("vehicles");
            for (var row:shifts) {
                var vehicle=db.json.createObjectNode().put("id",row.get("id").toString())
                    .put("shift_version",((Number)row.get("version")).intValue())
                    .put("start",seconds(day,row.get("start_time"),zone,horizon))
                    .put("end",seconds(day,row.get("end_time"),zone,horizon))
                    .put("break_start",row.get("break_start")==null?0:seconds(day,row.get("break_start"),zone,horizon))
                    .put("loading_seconds",((Number)depot.get("loading_seconds")).intValue());
                for (String field:List.of("vehicle_id","vehicle_version","driver_id","driver_version","capacity_grams","capacity_cm3",
                    "fixed_cost_minor","cost_per_km_minor","cost_per_min_minor","break_seconds")) vehicle.set(field,db.tree(row.get(field)));
                vehicles.add(vehicle);
                shiftLabels.putObject(row.get("id").toString()).put("vehicle_name",row.get("vehicle_name").toString())
                    .put("driver_name",row.get("driver_name").toString());
            }
            var stops=snapshot.putArray("stops");
            JsonNode locks=request.path("locks");
            if (!locks.isMissingNode() && !locks.isObject()) throw Problem.bad("INVALID_LOCKS");
            var appliedLocks=new HashSet<String>();
            int i=0;
            for (var delivery:deliveries) {
                String id=delivery.get("id").toString();
                stopLabels.putObject(id).put("external_id",delivery.get("external_id").toString())
                    .put("raw_text",delivery.get("raw_text").toString()).put("window_rule",delivery.get("window_rule").toString());
                int service=((Number)delivery.get("service_seconds")).intValue();
                int latest=seconds(day,delivery.get("window_end"),zone,horizon)
                    - ("service_end".equals(delivery.get("window_rule"))?service:0);
                var stop=stops.addObject().put("id",id).put("node",++i)
                    .put("earliest",seconds(day,delivery.get("window_start"),zone,horizon))
                    .put("latest",latest).put("service_seconds",service)
                    .put("required",!policy.optionalOmissions() || (Boolean)delivery.get("required"))
                    .put("skip_penalty_scaled",30_000_000)
                    .put("version",((Number)delivery.get("version")).intValue());
                stop.set("lat",db.tree(delivery.get("lat")));stop.set("lon",db.tree(delivery.get("lon")));
                stop.set("grams",db.tree(delivery.get("weight_grams")));stop.set("volume_cm3",db.tree(delivery.get("volume_cm3")));
                JsonNode tags=db.read(delivery.get("tags"));
                var allowed=stop.putArray("allowed");
                String locked=locks.path(id).asText("");
                if (!locked.isEmpty()) {
                    if (shifts.stream().noneMatch(row->row.get("id").toString().equals(locked))) throw Problem.bad("UNKNOWN_SHIFT_LOCK");
                    appliedLocks.add(id);
                }
                for (var row:shifts) {
                    String shift=row.get("id").toString();
                    if (!locked.isEmpty() && !locked.equals(shift)) continue;
                    if (delivery.get("weight_grams")==null || ((Number)delivery.get("weight_grams")).longValue()
                        >((Number)row.get("capacity_grams")).longValue()) continue;
                    if (row.get("capacity_cm3")!=null && (delivery.get("volume_cm3")==null
                        || ((Number)delivery.get("volume_cm3")).longValue()>((Number)row.get("capacity_cm3")).longValue())) continue;
                    var skills=new HashSet<String>();
                    db.read(row.get("driver_tags")).forEach(tag->skills.add(tag.asText()));
                    db.read(row.get("vehicle_tags")).forEach(tag->skills.add(tag.asText()));
                    if (java.util.stream.StreamSupport.stream(tags.spliterator(),false).allMatch(tag->skills.contains(tag.asText()))) allowed.add(shift);
                }
            }
            if (locks.isObject() && locks.size()!=appliedLocks.size()) throw Problem.bad("UNKNOWN_DELIVERY_LOCK");
            if (request.has("manual_routes")) {
                var edits=request.get("manual_routes");
                DraftRoutes.validateSelection(snapshot,edits);
                snapshot.set("manual_routes",edits);
            }
            this.budget.consume(actor.tenant(),TechnicalBudget.Resource.PLANNING_REQUESTS,1);
            String hash=db.hash(snapshot);
            snapshot.put("input_hash",hash);
            snapshot.set("review",review);
            var timeSession=planningTime.active(actor.tenant(),day,replaces).map(row->row.get("id")).orElse(null);
            db.run("""
                insert into planning_jobs(tenant_id,id,plan_date,depot_id,input_hash,snapshot,planning_time_session_id)
                values(?,?,?,?,?,cast(? as jsonb),?)
                """,actor.tenant(),created.id(),day,depotId,hash,db.write(snapshot),timeSession);
            db.audit(actor.tenant(),actor.user(),"PLAN_REQUESTED",created.id(),Map.of("deliveries",stops.size()));
            return created.id();
        });
    }

    private static int seconds(LocalDate day,Object time,ZoneId zone,Instant start) {
        return Math.toIntExact(Duration.between(start,Problem.at(day,LocalTime.parse(time.toString()),zone)).toSeconds());
    }

    void process(Jobs.Work work) {
        if (!jobs.heartbeat(work)) return;
        var row=db.one("select snapshot from planning_jobs where tenant_id=? and id=?",work.tenant(),work.id());
        ObjectNode input=(ObjectNode)db.read(row.get("snapshot"));
        boolean demo=input.path("demo").asBoolean();
        List<Roads.Point> points=new ArrayList<>();
        points.add(point(input.path("depot")));
        input.path("stops").forEach(stop->points.add(point(stop)));
        points.forEach(pin->roads.requirePoint(pin,demo));
        if (!jobs.planPhase(work,Jobs.PlanPhase.MATRIX)) return;
        long matrixStart=System.nanoTime();
        ObjectNode matrix=roads.matrix(work.tenant(),points,demo,()->jobs.heartbeat(work));
        long matrixMs=(System.nanoTime()-matrixStart)/1_000_000;
        metrics.planningTime("matrix",matrixMs);
        ObjectNode solverInput=input.deepCopy();
        solverInput.remove(List.of("depot","date","demo","timezone","planning_version","allow_optional_omissions","review","replacement","selection","manual_routes"));
        for (JsonNode stop:solverInput.path("stops")) ((ObjectNode)stop).remove(List.of("lat","lon"));
        solverInput.setAll(matrix);
        if (!jobs.planPhase(work,Jobs.PlanPhase.SOLVER)) return;
        boolean manual=input.has("manual_routes");
        ObjectNode solution=manual?DraftRoutes.build(db,solverInput,input.path("manual_routes")):(ObjectNode)roads.solve(solverInput);
        if (!jobs.planPhase(work,Jobs.PlanPhase.VALIDATION)) return;
        if (solution.has("solver_ms")) metrics.planningTime("solver",solution.path("solver_ms").asLong());
        if (feasible(solution)) {
            PlanValidator.verify(solverInput,solution);
            if (!manual && !solution.path("routes").isEmpty()) solution=compactIfCheaper(solverInput,solution);
            if (solution.path("routes").isEmpty()) solution.put("status","NO_ROUTES");
            var nodes=PlanValidator.byId(input.path("stops"));
            for (JsonNode route:solution.path("routes")) {
                if (!jobs.heartbeat(work)) return;
                addGeometry((ObjectNode)route,input.path("depot"),nodes,matrix.path("matrix_version").asText());
            }
        }
        solution.put("matrix_ms",matrixMs);
        metrics.planningResult(solution.path("status").asText());
        String finalSolution=db.write(solution);
        jobs.finish(work,solution,id->db.run("""
            update planning_jobs set matrix=cast(? as jsonb),solution=cast(? as jsonb) where tenant_id=? and id=?
            """,db.write(matrix),finalSolution,work.tenant(),id));
    }

    private ObjectNode compactIfCheaper(JsonNode problem,ObjectNode original) {
        var edits=db.json.createArrayNode();
        for (var route:original.path("routes")) {
            var ids=edits.addObject().put("vehicle",route.path("vehicle").asText()).putArray("stop_ids");
            route.path("stops").forEach(stop->ids.add(stop.path("id").asText()));
        }
        try {
            var candidate=DraftRoutes.build(db,problem,edits);
            long saved=original.path("objective_scaled").asLong()-candidate.path("objective_scaled").asLong();
            if (saved<=0) return original;
            PlanValidator.verify(problem,candidate);
            return candidate.put("status",original.path("status").asText()).put("solver_version",original.path("solver_version").asText())
                .put("solver_ms",original.path("solver_ms").asLong()).put("schedule_savings_scaled",saved);
        } catch (Problem constraint) {
            return original;
        }
    }

    void addGeometry(ObjectNode route,JsonNode depot,Map<String,JsonNode> stops,String matrixVersion) {
        var points=new ArrayList<Roads.Point>();
        points.add(point(depot));
        route.path("stops").forEach(visit->points.add(point(stops.get(visit.path("id").asText()))));
        points.add(points.getFirst());
        route.set("geometry",roads.geometry(points,matrixVersion));
    }

    static boolean feasible(JsonNode solution) {
        return Set.of("FEASIBLE","FEASIBLE_TIME_LIMIT").contains(solution.path("status").asText());
    }
    private static Roads.Point point(JsonNode row) { return new Roads.Point(row.path("lat").asDouble(),row.path("lon").asDouble()); }

    Map<String,Object> details(UUID tenant,UUID id) {
        return db.snapshot(()->{
            var status=jobs.status(tenant,id,"PLAN");
            var row=db.one("""
                select snapshot,published_at,plan_date,draft_revision,planning_time_session_id
                from planning_jobs where tenant_id=? and id=?
                """,tenant,id);
            var snapshot=db.read(row.get("snapshot"));
            status.put("snapshot",snapshot);
            status.put("published_at",row.get("published_at"));
            status.put("plan_date",row.get("plan_date"));
            status.put("draft_revision",row.get("draft_revision"));
            status.put("planning_time_session_id",row.get("planning_time_session_id"));
            if ("DONE".equals(status.get("state")) && row.get("published_at")==null) {
                var changes=new LinkedHashMap<>(compare(tenant,snapshot,settings.current(tenant)));
                changes.put("routing_changed",routingChanged(snapshot,(JsonNode)status.get("result")));
                status.put("changes",changes);
            }
            return status;
        });
    }

    boolean routingChanged(JsonNode snapshot,JsonNode solution) {
        return solution!=null && feasible(solution) &&
            !solution.path("matrix_version").asText().equals(roads.activeVersion(snapshot.path("demo").asBoolean()));
    }

    void requireCurrentSettings(UUID tenant,JsonNode snapshot) {
        if (settings.current(tenant).differsFromPlan(snapshot))
            throw new Problem(409,"PLAN_STALE",Map.of("settings_changed",true));
    }

    private Map<String,Object> compare(UUID tenant,JsonNode snapshot,CompanySettings.Values policy) {
        LocalDate date=LocalDate.parse(snapshot.path("date").asText());
        var revision=snapshot.path("replacement");
        UUID replaces=revision.isObject()?Problem.id(revision,"route_id"):null;
        boolean routeChanged=replaces!=null && (db.optional("""
            select id from route_versions where tenant_id=? and id=? and route_date=? and version=?
              and state='revision_required' and loaded_at is null
            """,tenant,replaces,date,revision.path("route_version").asInt()).isEmpty()
            || !revision.path("manifest_hash").asText().equals(db.hash(db.tree(revisionStops(tenant,date,replaces)))));
        var live=new TreeMap<String,Integer>();
        for (var row:db.rows("select d.id,d.version "+ELIGIBLE_DELIVERIES,tenant,date,replaces,replaces))
            live.put(row.get("id").toString(),((Number)row.get("version")).intValue());
        var stale=new ArrayList<String>();
        for (JsonNode stop:snapshot.path("stops")) {
            if (!Objects.equals(stop.path("version").asInt(),live.remove(stop.path("id").asText())))
                stale.add(stop.path("id").asText());
        }
        var depot=snapshot.path("depot");
        boolean fleetChanged=db.optional("select id from depots where tenant_id=? and id=? and version=? and active",
            tenant,Problem.id(depot,"id"),depot.path("version").asInt()).isEmpty();
        for (JsonNode vehicle:snapshot.path("vehicles")) {
            if (db.optional("""
                select s.id from shifts s join vehicles v on (v.tenant_id,v.id)=(s.tenant_id,s.vehicle_id)
                join drivers d on (d.tenant_id,d.id)=(s.tenant_id,s.driver_id)
                join memberships m on m.tenant_id=d.tenant_id and m.user_id=d.user_id
                join users u on u.id=d.user_id
                where s.tenant_id=? and s.id=? and s.version=? and d.version=? and v.version=?
                  and s.active and d.active and v.active and m.active and u.active and m.role='DRIVER'
                  and not exists(select 1 from route_versions r where r.tenant_id=s.tenant_id and r.state<>'withdrawn'
                     and r.id is distinct from cast(? as uuid)
                     and r.route_date=s.shift_date and (r.driver_id=s.driver_id or r.vehicle_id=s.vehicle_id))
                """,tenant,Problem.id(vehicle,"id"),vehicle.path("shift_version").asInt(),
                vehicle.path("driver_version").asInt(),vehicle.path("vehicle_version").asInt(),replaces).isEmpty()) fleetChanged=true;
        }
        var backlog=List.copyOf(live.keySet());
        String backlogHash=db.hash(db.tree(Map.of("snapshot_id",snapshot.path("snapshot_id").asText(),"deliveries",backlog)));
        return Map.of("changed_deliveries",stale,"new_deliveries",backlog,"backlog_hash",backlogHash,"fleet_changed",fleetChanged,
            "settings_changed",policy.differsFromPlan(snapshot),"route_changed",routeChanged);
    }

    Map<String,Object> publish(Identity.Actor actor,UUID id,String key,JsonNode request) {
        Jobs.requireKey(key);
        String hash=db.hash(request);
        Object outcome=db.locked(actor.tenant(),()->{
            var tenant=actor.tenant();
            var plan=db.one("""
                select p.*,j.state from planning_jobs p join jobs j on (j.tenant_id,j.id)=(p.tenant_id,p.id)
                 where p.tenant_id=? and p.id=? for update of p
                """,tenant,id);
            if (plan.get("published_at")!=null) {
                if (!key.equals(plan.get("publication_key")) || !hash.equals(plan.get("publication_hash")))
                    throw Problem.conflict("PLAN_ALREADY_PUBLISHED");
                return published(tenant,id);
            }
            if (!"DONE".equals(plan.get("state"))) throw Problem.conflict("PLAN_NOT_PUBLISHABLE");
            if (request.path("draft_revision").asInt(1)!=((Number)plan.get("draft_revision")).intValue()) throw Problem.conflict("DRAFT_CHANGED");
            ObjectNode snapshot=(ObjectNode)db.read(plan.get("snapshot"));
            ObjectNode solution=(ObjectNode)db.read(plan.get("solution"));
            if (!feasible(solution)) throw Problem.conflict("PLAN_NOT_FEASIBLE");
            if (routingChanged(snapshot,solution)) throw Problem.conflict("PLAN_ROUTING_CHANGED");
            var policy=settings.current(tenant);
            var changes=compare(tenant,snapshot,policy);
            if ((Boolean)changes.get("settings_changed") || (Boolean)changes.get("fleet_changed")
                || (Boolean)changes.get("route_changed")
                || !((List<?>)changes.get("changed_deliveries")).isEmpty()) {
                db.run("update jobs set state='STALE',error_code='PLAN_STALE',updated_at=now() where tenant_id=? and id=?",tenant,id);
                return new Problem(409,"PLAN_STALE",changes);
            }
            if (policy.requireCurrentCrm() && SourceHealth.outOfDate(sources.forTenant(tenant)))
                throw Problem.conflict("CRM_PUBLICATION_BLOCKED");
            boolean hasBacklog=!((List<?>)changes.get("new_deliveries")).isEmpty();
            if (hasBacklog && !request.path("leave_new_in_backlog").asBoolean())
                throw new Problem(409,"NEW_DELIVERIES_IN_BACKLOG",changes);
            if ((hasBacklog || request.hasNonNull("backlog_hash"))
                && !changes.get("backlog_hash").equals(request.path("backlog_hash").asText()))
                throw new Problem(409,"PLAN_BACKLOG_CHANGED",changes);
            if (!solution.path("unassigned").isEmpty() && !request.path("approve_optional_omissions").asBoolean())
                throw Problem.conflict("APPROVE_OPTIONAL_OMISSIONS");
            var revision=snapshot.path("replacement");
            if (revision.isObject() && !request.path("confirm_unloaded").equals(com.fasterxml.jackson.databind.node.BooleanNode.TRUE))
                throw Problem.conflict("CONFIRM_REVISION_UNLOADED");
            ObjectNode problem=snapshot.deepCopy();
            problem.setAll((ObjectNode)db.read(plan.get("matrix")));
            PlanValidator.verify(problem,solution);
            var publishedDeliveries=new ArrayList<UUID>();
            for (JsonNode route:solution.path("routes"))
                route.path("stops").forEach(stop->publishedDeliveries.add(Problem.id(stop,"id")));
            Usage.requirePlanningSlot(db,tenant,LocalDate.parse(plan.get("plan_date").toString()),publishedDeliveries);
            if (revision.isObject()) releaseForRevision(tenant,actor.user(),id,revision);
            Map<String,JsonNode> vehicles=PlanValidator.byId(snapshot.path("vehicles"));
            Map<String,JsonNode> stops=PlanValidator.byId(snapshot.path("stops"));
            Instant origin=Instant.parse(snapshot.path("horizon_start_utc").asText());
            for (JsonNode route:solution.path("routes")) {
                var vehicle=vehicles.get(route.path("vehicle").asText());
                UUID routeId=UUID.randomUUID();
                var geometry=route.path("geometry");
                if (!"LineString".equals(geometry.path("type").asText())) throw Problem.conflict("MISSING_ROUTE_GEOMETRY");
                UUID vehicleId=Problem.id(vehicle,"vehicle_id");
                String seriesRef=tenant+":"+plan.get("plan_date")+":"+vehicleId;
                var series=(UUID)db.one("select md5(?)::uuid id",seriesRef).get("id");
                int version=((Number)db.one("select coalesce(max(version),0) next from route_versions where tenant_id=? and series_id=?",
                    tenant,series).get("next")).intValue()+1;
                db.run("""
                    insert into route_versions(tenant_id,id,plan_id,shift_id,route_date,vehicle_id,driver_id,geometry,estimate,series_id,version)
                    values(?,?,?,?,?,?,?,cast(? as jsonb),cast(? as jsonb),?,?)
                    """,tenant,routeId,id,Problem.id(vehicle,"id"),plan.get("plan_date"),vehicleId,
                    Problem.id(vehicle,"driver_id"),db.write(geometry),db.write(Map.of(
                        "distance_meters",route.path("distance_meters").asLong(),"duration_seconds",route.path("duration_seconds").asInt(),
                        "cost_scaled",route.path("cost_scaled").asLong(),"cost_scale",3000,"currency","MDL",
                        "matrix_version",solution.path("matrix_version").asText(),"demo",snapshot.path("demo").asBoolean())),series,version);
                long remaining=0;
                for (JsonNode visit:route.path("stops")) remaining+=stops.get(visit.path("id").asText()).path("grams").asLong();
                int position=0;
                for (JsonNode visit:route.path("stops")) {
                    UUID delivery=Problem.id(visit,"id");
                    JsonNode stop=stops.get(delivery.toString());
                    long grams=stop.path("grams").asLong();
                    remaining-=grams;
                    var loc=point(stop);
                    String rule=snapshot.path("review").path("stops").path(delivery.toString()).path("window_rule").asText(null);
                    Timestamp windowStart=rule==null?null:Timestamp.from(origin.plusSeconds(stop.path("earliest").asInt()));
                    Timestamp windowEnd=rule==null?null:Timestamp.from(origin.plusSeconds(stop.path("latest").asInt()
                        +("service_end".equals(rule)?stop.path("service_seconds").asInt():0)));
                    db.run("""
                        insert into route_stops(tenant_id,id,route_id,delivery_id,position,eta,service_end,remaining_grams,
                            planned_grams,point,address_snapshot,window_rule_snapshot,window_start_at,window_end_at)
                        select ?,?,?,?,?,?,?,?,?,ST_SetSRID(ST_MakePoint(?,?),4326),a.raw_text,?,?,? from addresses a
                          join deliveries d on (d.tenant_id,d.address_id)=(a.tenant_id,a.id) where d.tenant_id=? and d.id=?
                        """,tenant,UUID.randomUUID(),routeId,delivery,++position,Timestamp.from(origin.plusSeconds(visit.path("eta").asInt())),
                        Timestamp.from(origin.plusSeconds(visit.path("service_end").asInt())),remaining,grams,loc.lon(),loc.lat(),
                        rule,windowStart,windowEnd,tenant,delivery);
                }
            }
            db.run("""
                update planning_jobs set published_at=clock_timestamp(),publication_key=?,publication_hash=?
                where tenant_id=? and id=?
                """,key,hash,tenant,id);
            planningTime.finish(actor,id,(UUID)plan.get("planning_time_session_id"));
            db.audit(tenant,actor.user(),"PLAN_PUBLISHED",id,changes);
            return published(tenant,id);
        });
        if (outcome instanceof Problem error) throw error;
        @SuppressWarnings("unchecked") var result=(Map<String,Object>)outcome;
        return result;
    }

    private Map<String,Object> published(UUID tenant,UUID id) {
        return Map.of("plan_id",id,"routes",db.rows("""
            select id,series_id,version,vehicle_id,driver_id,state from route_versions where tenant_id=? and plan_id=? order by id
            """,tenant,id));
    }

    private void releaseForRevision(UUID tenant,UUID actor,UUID plan,JsonNode revision) {
        UUID previous=Problem.id(revision,"route_id");
        int released=db.run("""
            update route_versions set state='withdrawn' where tenant_id=? and id=? and version=?
              and state='revision_required' and loaded_at is null
            """,tenant,previous,revision.path("route_version").asInt());
        if (released!=1) throw Problem.conflict("ROUTE_REVISION_CHANGED");
        db.run("update route_stops set active=false where tenant_id=? and route_id=?",tenant,previous);
        db.audit(tenant,actor,"ROUTE_WITHDRAWN",previous,Map.of("replacement_plan_id",plan));
    }
}

@RestController
@RequestMapping("/v1")
class PlanningApi {
    private final Db db;
    private final Identity identity;
    private final Planning planning;
    PlanningApi(Db db,Identity identity,Planning planning) { this.db=db;this.identity=identity;this.planning=planning; }

    private Identity.Actor actor(Principal p,HttpServletRequest request) {
        var actor=identity.current(p,request);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return actor;
    }
    @GetMapping("/planning-inputs") Map<String,?> inputs(Principal p,HttpServletRequest req,@RequestParam String date,
        @RequestParam(name="replaces_route_id",required=false) UUID replaces,
        @RequestParam(name="replaces_route_version",required=false) Integer version) {
        return planning.inputs(actor(p,req).tenant(),Problem.date(date),replaces,version);
    }

    @PostMapping("/planning-jobs") ResponseEntity<?> plan(Principal p,HttpServletRequest req,
        @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return ImportApi.accepted(planning.create(actor(p,req),key,body),"planning-jobs");
    }

    @GetMapping("/planning-jobs/{id}") Map<String,Object> get(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        return planning.details(actor(p,req).tenant(),id);
    }

    @GetMapping("/planning-jobs") Map<String,?> list(Principal p,HttpServletRequest req,@RequestParam String date,
        @RequestParam(name="replaces_route_id",required=false) UUID replaces) {
        return Map.of("items",db.rows("""
            select j.id,j.state,j.error_code,j.created_at,p.plan_date,p.published_at,p.solution->>'status' outcome,
                p.snapshot->'replacement'->>'route_id' replaces_route_id
            from jobs j join planning_jobs p on (j.tenant_id,j.id)=(p.tenant_id,p.id)
            where j.tenant_id=? and p.plan_date=? and (cast(? as uuid) is null or p.snapshot->'replacement'->>'route_id'=cast(? as text))
            order by j.created_at desc,j.id desc limit 25
            """,actor(p,req).tenant(),Problem.date(date),replaces,replaces));
    }

    @DeleteMapping("/planning-jobs/{id}") ResponseEntity<?> cancel(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=actor(p,req);
        db.locked(actor.tenant(),()->{
            int cancelled=db.run("""
                update jobs set state='CANCELLED',lease_until=null,error_code=null,updated_at=now() where tenant_id=? and id=?
                  and kind='PLAN' and state in ('QUEUED','RUNNING')
                """,actor.tenant(),id);
            if (cancelled==1) {
                db.audit(actor.tenant(),actor.user(),"PLAN_CANCELLED",id,Map.of());
            } else {
                var job=db.one("select state from jobs where tenant_id=? and id=? and kind='PLAN'",actor.tenant(),id);
                if (!"CANCELLED".equals(job.get("state"))) throw Problem.conflict("PLAN_CANNOT_CANCEL");
            }
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/plans/{id}/publish") Map<String,Object> publish(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        return planning.publish(actor(p,req),id,key,body);
    }
}
