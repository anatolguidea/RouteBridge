package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/v1")
final class Execution {
    private final Db db;
    private final Identity identity;
    private final Crm crm;
    Execution(Db db,Identity identity,Crm crm) { this.db=db;this.identity=identity;this.crm=crm; }

    record Attempt(UUID id,UUID delivery,UUID stop,UUID event,Instant occurred,String outcome,String reason) {}
    record Collected(long amount,String currency,UUID actor,String method) {}
    private static final Set<String> PAYMENT_METHODS=Set.of("CASH","CARD","TRANSFER");

    static String reportedPaymentMethod(JsonNode body) {
        String method=body.path("payment_method").asText();
        return PAYMENT_METHODS.contains(method)?method:null;
    }

    static String paymentMethod(JsonNode body) {
        String method=reportedPaymentMethod(body);
        if (method==null && body.hasNonNull("payment_method")) throw Problem.bad("INVALID_PAYMENT_METHOD");
        return method;
    }

    @GetMapping("/driver/routes") Map<String,?> driverRoutes(Principal p,HttpServletRequest req,
        @RequestParam(required=false) String date) {
        var a=identity.current(p,req);
        a.require("DRIVER");
        LocalDate day=date==null?LocalDate.now(a.zone()):Problem.date(date);
        return db.snapshot(()->Map.of("items",routes(a.tenant(),day,a.user()),"date",day.toString()));
    }

    @GetMapping("/dispatch/routes") Map<String,?> dispatched(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=operator(p,req);
        var day=Problem.date(date);
        return db.snapshot(()->Map.of("items",routes(a.tenant(),day,null)));
    }

    @GetMapping("/dispatch/execution") ResponseEntity<Map<String,?>> execution(Principal p,HttpServletRequest req,
        @RequestParam String date) {
        var a=operator(p,req);
        var day=Problem.date(date);
        Map<String,?> snapshot=db.snapshot(()->{
            var checkedAt=Db.instant(db.one("select statement_timestamp() checked_at").get("checked_at"));
            var items=routes(a.tenant(),day,null);
            return Map.of("checked_at",checkedAt,"items",items,"reconciliation",reconciliation(a.tenant(),day));
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
    }

    private List<Map<String,Object>> routes(UUID tenant,LocalDate date,UUID driverUser) {
        var rows=db.rows("""
            select r.id,r.series_id,r.plan_id,p.draft_revision plan_revision,r.route_date,r.state,r.version,r.published_at,r.downloaded_at,r.accepted_at,
              r.loaded_at,r.completed_at,r.estimate,r.geometry,shift.round_label,shift.start_time round_start,shift.end_time round_end,v.name vehicle_name,v.plate,d.name driver_name,
              (m.active and u.active and m.role='DRIVER') driver_access,
              case when cast(? as uuid) is null then (
                select e.received_at from execution_events e
                where e.tenant_id=r.tenant_id and e.route_id=r.id and (e.result='ACCEPTED' or exists (
                    select 1 from reconciliation_applications c where (c.tenant_id,c.event_id)=(e.tenant_id,e.event_id)))
                order by e.received_at desc limit 1
              ) end last_courier_event_at,
              coalesce(p.snapshot->>'timezone',t.timezone) timezone,
              (p.snapshot->'replacement'->>'route_version')::int replaces_route_version
            from route_versions r join shifts shift on (shift.tenant_id,shift.id)=(r.tenant_id,r.shift_id)
             join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
             join vehicles v on (v.tenant_id,v.id)=(r.tenant_id,r.vehicle_id)
             join memberships m on (m.tenant_id,m.user_id)=(d.tenant_id,d.user_id)
             join users u on u.id=d.user_id
             join planning_jobs p on (p.tenant_id,p.id)=(r.tenant_id,r.plan_id)
             join tenants t on t.id=r.tenant_id
            where r.tenant_id=? and r.route_date=? and r.state<>'withdrawn'
              and (cast(? as uuid) is null or (d.user_id=? and m.active and u.active and m.role='DRIVER'))
            order by shift.start_time,v.name,r.id
            """,driverUser,tenant,date,driverUser,driverUser);
        for (var route:rows) {
            if (driverUser!=null) route.remove("last_courier_event_at");
            route.put("geometry",db.read(route.get("geometry")));
            route.put("estimate",db.read(route.get("estimate")));
            var stops=db.rows("""
                select s.id,s.position,s.eta,s.service_end,s.delivery_id,s.remaining_grams,s.active,s.planned_grams,s.returned_at,
                  s.window_rule_snapshot,s.window_start_at,s.window_end_at,op.started_at service_started_at,
                  op.departed_at,op.stage,op.custody,s.evidence_policy,s.activity_type,s.pickup_stop_id,docs.status documentation_status,docs.exception documentation_exception,
                  ST_Y(s.point) lat,ST_X(s.point) lon,s.commercial_snapshot commercial,
                  case when s.commercial_snapshot is null then d.contact_name else s.commercial_snapshot#>>'{recipient,name}' end contact_name,
                  case when s.commercial_snapshot is null then d.phone else s.commercial_snapshot#>>'{recipient,phone}' end phone,
                  case when s.commercial_snapshot is null then d.instructions else s.commercial_snapshot#>>'{recipient,instructions}' end instructions,
                  d.execution_state,
                  d.eligibility_state,
                  case when jsonb_exists(s.commercial_snapshot,'cod_minor') then (s.commercial_snapshot->>'cod_minor')::bigint else d.cod_minor end cod_minor,
                  case when jsonb_exists(s.commercial_snapshot,'currency') then s.commercial_snapshot->>'currency' else d.currency end currency,s.address_snapshot raw_text, d.exception,
                  e.id attempt_id,e.reason attempt_reason,e.outcome attempt_outcome,c.event_id reconciled_event_id,
                  (select x.reason from route_exceptions x where x.tenant_id=s.tenant_id and x.stop_id=s.id
                    and x.resolved_at is null order by x.created_at desc limit 1) route_issue
                from route_stops s join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
                left join delivery_attempts e on (e.tenant_id,e.stop_id)=(s.tenant_id,s.id)
                left join delivery_documentation docs on (docs.tenant_id,docs.event_id)=(e.tenant_id,e.event_id)
                left join reconciliation_applications c on (c.tenant_id,c.event_id)=(e.tenant_id,e.event_id)
                join route_stop_operation op on (op.tenant_id,op.id)=(s.tenant_id,s.id)
                where s.tenant_id=? and s.route_id=? order by s.position
                """,tenant,route.get("id"));
            stops.forEach(stop->{
                var commercial=db.read(stop.get("commercial"));
                if (driverUser!=null && commercial instanceof com.fasterxml.jackson.databind.node.ObjectNode client) {
                    client.remove(List.of("provenance","commercial_hash","source_url"));
                }
                stop.put("commercial",commercial);
            });
            route.put("stops",stops);
            route.put("cargo",route.get("loaded_at")==null?null:cargo(stops));
            if (driverUser==null) route.put("measurement",db.optional("""
                select version,distance_meters,duration_seconds,cost_minor,source,reference from route_measurements
                where tenant_id=? and route_id=?
                """,tenant,route.get("id")).orElse(null));
        }
        return rows;
    }

    private Map<String,Object> cargo(List<Map<String,Object>> stops) {
        int onboard=0,unknown=0,unverified=0;
        long knownWeight=0;
        for (var stop:stops) {
            if ("pickup".equals(stop.get("activity_type")) || "sender".equals(stop.get("custody"))) continue;
            if (stop.get("returned_at")!=null) {
                stop.put("cargo_status","RETURNED");
            } else if ("delivered".equals(stop.get("attempt_outcome"))) {
                stop.put("cargo_status","DELIVERED");
            } else if (Boolean.TRUE.equals(stop.get("active"))) {
                stop.put("cargo_status","ONBOARD");
                onboard++;
                if (stop.get("planned_grams") instanceof Number grams) knownWeight+=grams.longValue();
                else unknown++;
            } else {
                stop.put("cargo_status","UNVERIFIED_RELEASE");
                unverified++;
            }
        }
        return Map.of("onboard_stops",onboard,"known_weight_grams",knownWeight,"unknown_weight_stops",unknown,
            "unverified_release_stops",unverified);
    }

    @PostMapping("/driver/event-batches") Map<String,?> events(Principal p,HttpServletRequest req,
        @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        Jobs.requireKey(key);
        var a=identity.current(p,req);a.require("DRIVER");
        UUID device=Problem.id(body,"device_id");
        JsonNode items=body.path("events");
        if (!items.isArray() || items.isEmpty() || items.size()>100) throw Problem.bad("INVALID_EVENT_BATCH");
        String fingerprint=db.hash(body);
        db.run("""
            insert into driver_event_batches(tenant_id,user_id,idem_key,request_hash) values(?,?,?,?)
              on conflict do nothing
            """,a.tenant(),a.user(),key,fingerprint);
        var batch=db.one("""
            select request_hash,result from driver_event_batches where tenant_id=? and user_id=? and idem_key=?
            """,a.tenant(),a.user(),key);
        if (!fingerprint.equals(batch.get("request_hash"))) throw Problem.conflict("IDEMPOTENCY_CONFLICT");
        if (batch.get("result")!=null) return Map.of("items",db.read(batch.get("result")));
        var results=new ArrayList<Map<String,Object>>();
        for (JsonNode item:items) {
            try {
                results.add(db.locked(a.tenant(),()->apply(a,device,item)));
            } catch (Problem error) {
                results.add(result(item.path("event_id").asText(),"REJECTED",error.getMessage()));
            }
        }
        db.run("""
            update driver_event_batches set result=cast(? as jsonb)
            where tenant_id=? and user_id=? and idem_key=? and result is null
            """,db.write(results),a.tenant(),a.user(),key);
        return Map.of("items",results);
    }

    private Map<String,Object> apply(Identity.Actor actor,UUID device,JsonNode item) {
        UUID t=actor.tenant(),event=Problem.id(item,"event_id"),route=Problem.id(item,"route_id");
        var r=db.one("""
            select r.version,r.state,r.accepted_at,r.loaded_at,r.downloaded_at from route_versions r
            join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
            join memberships m on (m.tenant_id,m.user_id)=(d.tenant_id,d.user_id)
            join users u on u.id=d.user_id
            where r.tenant_id=? and r.id=? and d.user_id=? and d.active and m.active and u.active and m.role='DRIVER'
            """,t,route,actor.user());
        String hash=db.hash(item);
        var prior=db.optional("select payload_hash,result,reason,user_id,device_id from execution_events where tenant_id=? and event_id=?",t,event);
        if (prior.isPresent()) {
            var old=prior.get();
            if (!actor.user().equals(old.get("user_id")) || !device.equals(old.get("device_id")) || !hash.equals(old.get("payload_hash")))
                throw Problem.conflict("EVENT_ID_CONFLICT");
            return result(event,old.get("result").toString(),(String)old.get("reason"));
        }

        Instant occurred;
        try { occurred=OffsetDateTime.parse(Problem.text(item,"occurred_at",80)).toInstant(); }
        catch (DateTimeException error) { throw Problem.bad("INVALID_EVENT_TIME"); }
        long version=Problem.integer(item,"route_version",1,1_000_000_000L);
        long sequence=Problem.integer(item,"sequence",1,Long.MAX_VALUE);
        String kind=Problem.text(item,"type",30);
        if (!Set.of("DOWNLOADED","ACCEPTED","LOADED","EN_ROUTE","SERVICE_STARTED","DELIVERED","PICKED_UP","FAILED","RESCHEDULED").contains(kind))
            throw Problem.bad("INVALID_EVENT_TYPE");
        if (((Number)r.get("version")).intValue()!=version || Set.of("withdrawn","completed").contains(r.get("state"))) {
            return store(actor,device,event,route,item,hash,"RECONCILE","ROUTE_VERSION_OR_STATE_CHANGED");
        }
        if (kind.equals("DOWNLOADED")) {
            db.run("update route_versions set downloaded_at=coalesce(downloaded_at,now()) where tenant_id=? and id=?",t,route);
            return store(actor,device,event,route,item,hash,"ACCEPTED",null);
        }
        if (kind.equals("ACCEPTED")) {
            if ("revision_required".equals(r.get("state"))) return store(actor,device,event,route,item,hash,"RECONCILE","ROUTE_NEEDS_REVISION");
            db.run("update route_versions set downloaded_at=coalesce(downloaded_at,now()),accepted_at=coalesce(accepted_at,now()) where tenant_id=? and id=?",t,route);
            if (r.get("accepted_at")==null) crm.enqueueRouteStages(t,List.of(route));
            return store(actor,device,event,route,item,hash,"ACCEPTED",null);
        }
        if (kind.equals("LOADED")) {
            if (!"published".equals(r.get("state")) || r.get("accepted_at")==null)
                return store(actor,device,event,route,item,hash,"RECONCILE","ROUTE_NOT_ACCEPTED");
            if (r.get("loaded_at")==null && db.optional("""
                select sibling.id from route_versions present join route_versions sibling
                  on sibling.tenant_id=present.tenant_id and sibling.route_date=present.route_date
                    and (sibling.vehicle_id=present.vehicle_id or sibling.driver_id=present.driver_id)
                where present.tenant_id=? and present.id=? and sibling.id<>present.id
                  and sibling.state in ('published','revision_required') and sibling.loaded_at is not null limit 1
                """,t,route).isPresent()) throw Problem.conflict("PREVIOUS_ROUND_OPEN");
            db.run("update route_versions set loaded_at=coalesce(loaded_at,now()) where tenant_id=? and id=?",t,route);
            if (r.get("loaded_at")==null) crm.enqueueRouteStages(t,List.of(route));
            return store(actor,device,event,route,item,hash,"ACCEPTED",null);
        }

        UUID stop=Problem.id(item,"stop_id"),delivery=Problem.id(item,"delivery_id");
        boolean checkpoint=Set.of("EN_ROUTE","SERVICE_STARTED").contains(kind);
        UUID attempt=checkpoint?null:Problem.id(item,"attempt_id");
        var row=db.one("""
            select s.active,s.activity_type,s.pickup_stop_id,d.cod_minor,d.currency,d.eligibility_state,d.execution_state,
              exists(select 1 from delivery_attempts picked where picked.tenant_id=s.tenant_id and picked.stop_id=s.pickup_stop_id
                and picked.outcome='picked_up') has_pickup,
              exists(select 1 from route_exceptions e where e.tenant_id=s.tenant_id and e.stop_id=s.id and e.resolved_at is null) has_issue
            from route_stops s join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
            where s.tenant_id=? and s.id=? and s.route_id=? and d.id=?
            """,t,stop,route,delivery);
        if (!Boolean.TRUE.equals(row.get("active")) || r.get("loaded_at")==null
            || !row.get("eligibility_state").equals("ready") || Boolean.TRUE.equals(row.get("has_issue")))
            return store(actor,device,event,route,item,hash,"RECONCILE","DELIVERY_OR_ASSIGNMENT_CHANGED");

        String activity=row.get("activity_type").toString();
        if ((kind.equals("DELIVERED") && activity.equals("pickup")) || (kind.equals("PICKED_UP") && !activity.equals("pickup")))
            throw Problem.bad("INVALID_ACTIVITY_OUTCOME");
        if (activity.equals("dropoff") && !Boolean.TRUE.equals(row.get("has_pickup")) && !Set.of("FAILED","RESCHEDULED").contains(kind)) {
            if (kind.equals("DELIVERED") && earlierPickupForReview(actor,route,device,(UUID)row.get("pickup_stop_id"),version,sequence))
                return store(actor,device,event,route,item,hash,"RECONCILE","PICKUP_AWAITING_RECONCILIATION");
            throw Problem.conflict("PICKUP_REQUIRED");
        }
        var previous=db.optional("select id from delivery_attempts where tenant_id=? and (stop_id=? or id=?) limit 1",t,stop,attempt);
        if (previous.isPresent() || "delivered".equals(row.get("execution_state")))
            return store(actor,device,event,route,item,hash,"RECONCILE","ATTEMPT_ALREADY_RECORDED");

        if ("EN_ROUTE".equals(kind)) {
            if (db.optional("select 1 from route_stop_service_starts where tenant_id=? and stop_id=?",t,stop).isPresent())
                throw Problem.conflict("SERVICE_ALREADY_STARTED");
            var accepted=store(actor,device,event,route,item,hash,"ACCEPTED",null);
            db.run("""
                insert into route_stop_departures(tenant_id,stop_id,event_id,departed_at)
                values(?,?,?,?) on conflict(tenant_id,stop_id) do nothing
                """,t,stop,event,Timestamp.from(occurred));
            crm.enqueueProjection(t,delivery,false);
            return accepted;
        }
        if ("SERVICE_STARTED".equals(kind)) {
            var accepted=store(actor,device,event,route,item,hash,"ACCEPTED",null);
            db.run("""
                insert into route_stop_service_starts(tenant_id,stop_id,event_id,started_at)
                values(?,?,?,?) on conflict(tenant_id,stop_id) do nothing
                """,t,stop,event,Timestamp.from(occurred));
            crm.enqueueProjection(t,delivery,false);
            return accepted;
        }

        String reason=Set.of("DELIVERED","PICKED_UP").contains(kind)?null:Problem.text(item,"reason",400);
        Long paid=Imports.number(item,"cash_minor",100_000_000_000L);
        String method=paymentMethod(item);
        Long due=row.get("cod_minor")==null?null:((Number)row.get("cod_minor")).longValue();
        boolean paymentRequired="DELIVERED".equals(kind) && due!=null && due>0;
        if (paymentRequired && (!Objects.equals(due,paid) || !row.get("currency").equals(item.path("currency").asText()))
            || !paymentRequired && (paid!=null || method!=null))
            return store(actor,device,event,route,item,hash,"RECONCILE","CASH_AMOUNT_OR_CURRENCY");
        String outcome=kind.toLowerCase(Locale.ROOT);
        var accepted=store(actor,device,event,route,item,hash,"ACCEPTED",null);
        recordAttempt(t,new Attempt(attempt,delivery,stop,event,occurred,outcome,reason),
            paymentRequired?new Collected(paid,row.get("currency").toString(),actor.user(),method):null);
        return accepted;
    }

    private boolean earlierPickupForReview(Identity.Actor actor,UUID route,UUID device,UUID pickupStop,long version,long sequence) {
        return db.optional("""
            select e.event_id
            from execution_events e join route_stops pickup on (pickup.tenant_id,pickup.route_id)=(e.tenant_id,e.route_id)
            where e.tenant_id=? and e.route_id=? and e.user_id=? and e.device_id=? and e.result='RECONCILE'
              and pickup.id=? and pickup.activity_type='pickup' and e.payload->>'type'='PICKED_UP'
              and lower(e.payload->>'stop_id')=pickup.id::text and lower(e.payload->>'delivery_id')=pickup.delivery_id::text
              and e.payload->'route_version'=to_jsonb(cast(? as bigint)) and e.payload->'sequence'<to_jsonb(cast(? as bigint))
            limit 1
            """,actor.tenant(),route,actor.user(),device,pickupStop,version,sequence).isPresent();
    }

    void recordAttempt(UUID tenant,Attempt attempt,Collected cash) {
        var delivery=db.one("""
            update deliveries set execution_state=?,version=version+1,updated_at=now() where tenant_id=? and id=? returning version
            """,attempt.outcome(),tenant,attempt.delivery());
        db.run("""
            insert into delivery_attempts(tenant_id,id,delivery_id,stop_id,event_id,occurred_at,outcome,reason,applied_revision)
            values(?,?,?,?,?,?,?,?,?)
            """,tenant,attempt.id(),attempt.delivery(),attempt.stop(),attempt.event(),Timestamp.from(attempt.occurred()),
            attempt.outcome(),attempt.reason(),delivery.get("version"));
        if (cash!=null) db.run("""
            insert into cash_transactions(tenant_id,id,delivery_id,attempt_id,actor_id,amount_minor,currency,type,payment_method)
            values(?,?,?,?,?,?,?,'COLLECTED',?)
            """,tenant,UUID.randomUUID(),attempt.delivery(),attempt.id(),cash.actor(),cash.amount(),cash.currency(),cash.method());
        crm.enqueueProjection(tenant,attempt.delivery(),true);
    }

    private Map<String,Object> store(Identity.Actor a,UUID device,UUID event,UUID route,JsonNode item,String hash,String state,String reason) {
        String kind=item.path("type").asText();
        DeliveryConfirmation.Declaration declaration=null;
        if (Set.of("DELIVERED","PICKED_UP").contains(kind)) {
            UUID stop=Problem.id(item,"stop_id"),delivery=Problem.id(item,"delivery_id");
            var policy=db.optional("""
                select evidence_policy,commercial_snapshot from route_stops where tenant_id=? and id=? and route_id=? and delivery_id=?
                """,a.tenant(),stop,route,delivery);
            if (policy.isPresent()) {
                declaration=DeliveryConfirmation.declare(db,a.tenant(),item,kind,policy.get().get("evidence_policy").toString());
                DeliveryConfirmation.verifyQuantities(db,item,policy.get());
            }
        } else if (item.has("confirmation")) throw Problem.bad("INVALID_CONFIRMATION");
        db.run("""
            insert into execution_events(tenant_id,event_id,device_id,user_id,route_id,payload,payload_hash,result,reason)
            values(?,?,?,?,?,cast(? as jsonb),?,?,?)
            """,a.tenant(),event,device,a.user(),route,db.write(item),hash,state,reason);
        if (declaration!=null) declaration.save(db,a.tenant(),event);
        return result(event,state,reason);
    }

    private Map<String,Object> result(Object event,String state,String reason) {
        return reason==null?Map.of("event_id",event,"status",state):Map.of("event_id",event,"status",state,"code",reason);
    }

    @GetMapping("/dispatch/reconciliation") Map<String,?> reconciliation(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=operator(p,req);
        return Map.of("items",reconciliation(a.tenant(),Problem.date(date)));
    }

    private List<Map<String,Object>> reconciliation(UUID tenant,LocalDate day) {
        return db.rows("""
            select e.event_id,e.route_id,e.reason,e.received_at,u.name,
              e.payload->>'type' event_type,e.payload->>'delivery_id' delivery_id,
              case when c.event_id is null then w.disposition else 'APPLIED' end disposition,
              coalesce(c.applied_at,w.reviewed_at) reviewed_at,
              (select count(*) from proof_intents p where (p.tenant_id,p.reconciliation_event_id)=(e.tenant_id,e.event_id)
                 and p.sha256 is not null and p.erase_requested_at is null) proof_count
            from execution_events e join users u on u.id=e.user_id
            join route_versions r on (r.tenant_id,r.id)=(e.tenant_id,e.route_id)
            left join reconciliation_reviews w on (w.tenant_id,w.event_id)=(e.tenant_id,e.event_id)
            left join reconciliation_applications c on (c.tenant_id,c.event_id)=(e.tenant_id,e.event_id)
            where e.tenant_id=? and r.route_date=? and e.result='RECONCILE' order by e.received_at desc limit 150
            """,tenant,day);
    }

    @PostMapping("/dispatch/routes/{id}/withdraw") ResponseEntity<?> withdraw(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var a=operator(p,req);
        db.locked(a.tenant(),()->{
            var r=db.one("select loaded_at,state from route_versions where tenant_id=? and id=?",a.tenant(),id);
            if (r.get("loaded_at")!=null || "completed".equals(r.get("state"))) throw Problem.conflict("ROUTE_ALREADY_LOADED");
            if ("withdrawn".equals(r.get("state"))) return null;
            db.run("update route_versions set state='withdrawn',version=version+1 where tenant_id=? and id=?",a.tenant(),id);
            db.run("update route_stops set active=false where tenant_id=? and route_id=?",a.tenant(),id);
            crm.enqueueRouteStages(a.tenant(),List.of(id));
            db.audit(a.tenant(),a.user(),"ROUTE_WITHDRAWN",id,Map.of());
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/dispatch/routes/{id}/close") ResponseEntity<?> close(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var a=operator(p,req);
        db.locked(a.tenant(),()->{
            var route=db.one("select loaded_at,state from route_versions where tenant_id=? and id=?",a.tenant(),id);
            if ("completed".equals(route.get("state"))) return null;
            if (route.get("loaded_at")==null) throw Problem.conflict("ROUTE_HAS_UNRESOLVED_STOPS");
            var pending=db.one("""
                select count(*) onboard_stops from route_stops s where s.tenant_id=? and s.route_id=?
                  and s.active and s.returned_at is null
                  and (s.activity_type<>'dropoff' or exists (
                    select 1 from delivery_attempts a where (a.tenant_id,a.stop_id)=(s.tenant_id,s.pickup_stop_id) and a.outcome='picked_up'
                  ) or not exists (select 1 from delivery_attempts a where (a.tenant_id,a.stop_id)=(s.tenant_id,s.pickup_stop_id)))
                  and not exists (
                    select 1 from delivery_attempts d where (d.tenant_id,d.stop_id)=(s.tenant_id,s.id)
                      and (d.outcome='delivered' or s.activity_type='pickup')
                  )
                """,a.tenant(),id);
            if (((Number)pending.get("onboard_stops")).longValue()>0)
                throw new Problem(409,"ROUTE_CARGO_ONBOARD",pending);
            db.run("update route_versions set state='completed',completed_at=now() where tenant_id=? and id=?",a.tenant(),id);
            db.audit(a.tenant(),a.user(),"ROUTE_CLOSED",id,Map.of());
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/dispatch/routes/{route}/stops/{stop}/return") ResponseEntity<?> returned(Principal p,HttpServletRequest req,
        @PathVariable UUID route,@PathVariable UUID stop,@RequestBody JsonNode body) {
        var a=operator(p,req);
        String reason=Problem.text(body,"reason",400);
        db.locked(a.tenant(),()->{
            var row=db.one("""
                select s.active,s.delivery_id,s.returned_at,r.loaded_at,r.state,d.execution_state,e.outcome,op.custody,s.activity_type
                from route_stops s join route_stop_operation op on (op.tenant_id,op.id)=(s.tenant_id,s.id)
                join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                join deliveries d on (d.tenant_id,d.id)=(s.tenant_id,s.delivery_id)
                left join delivery_attempts e on (e.tenant_id,e.stop_id)=(s.tenant_id,s.id)
                where s.tenant_id=? and s.route_id=? and s.id=?
                """,a.tenant(),route,stop);
            if (row.get("returned_at")!=null) return null;
            if (!Boolean.TRUE.equals(row.get("active")) || row.get("loaded_at")==null || "withdrawn".equals(row.get("state"))
                || "delivered".equals(row.get("execution_state")) || "delivered".equals(row.get("outcome")) || "pickup".equals(row.get("activity_type"))
                || !"courier".equals(row.get("custody")))
                throw Problem.conflict("STOP_CANNOT_RETURN");
            db.run("update route_stops set active=false,returned_at=clock_timestamp() where tenant_id=? and id=?",a.tenant(),stop);
            db.run("""
                update route_exceptions set resolved_at=now(),resolution='RETURNED' where tenant_id=? and stop_id=? and resolved_at is null
                """,a.tenant(),stop);
            db.run("update deliveries set exception='RETURNED',version=version+1,updated_at=now() where tenant_id=? and id=?",
                a.tenant(),row.get("delivery_id"));
            crm.enqueueProjection(a.tenant(),(UUID)row.get("delivery_id"),false);
            db.audit(a.tenant(),a.user(),"STOP_RETURNED",stop,Map.of("reason",reason,"route_id",route));
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/deliveries/{id}/reschedule") Map<String,Object> reschedule(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=operator(p,req);
        LocalDate date=Problem.date(Problem.text(body,"date",10));
        return db.locked(a.tenant(),()->{
            var delivery=db.one("""
                select version,execution_state,eligibility_state,window_start,window_end from deliveries where tenant_id=? and id=?
                """,a.tenant(),id);
            Operations.checkVersion(delivery.get("version"),version);
            Problem.at(date,LocalTime.parse(delivery.get("window_start").toString()),a.zone());
            Problem.at(date,LocalTime.parse(delivery.get("window_end").toString()),a.zone());
            if (!Set.of("failed","rescheduled").contains(delivery.get("execution_state")) || !"ready".equals(delivery.get("eligibility_state")))
                throw Problem.conflict("DELIVERY_CANNOT_RESCHEDULE");
            var active=db.optional("""
                select s.id,r.state,r.loaded_at from route_stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                where s.tenant_id=? and s.delivery_id=? and s.active
                """,a.tenant(),id);
            if (active.isPresent() && active.get().get("loaded_at")!=null) throw Problem.conflict("ROUTE_RETURN_REQUIRED");
            if (active.isPresent() && !"completed".equals(active.get().get("state"))) throw Problem.conflict("ROUTE_MUST_CLOSE_OR_RETURN");
            db.run("update route_stops set active=false where tenant_id=? and delivery_id=? and active",a.tenant(),id);
            db.run("""
                update deliveries set execution_state='pending',delivery_date=?,version=version+1,exception=null,updated_at=now()
                where tenant_id=? and id=?
                """,date,a.tenant(),id);
            crm.enqueueProjection(a.tenant(),id,false);
            db.audit(a.tenant(),a.user(),"DELIVERY_RESCHEDULED",id,Map.of("date",date.toString()));
            return Map.of("id",id,"date",date);
        });
    }

    private Identity.Actor operator(Principal p,HttpServletRequest request) {
        var actor=identity.current(p,request);actor.require("OWNER","ADMIN","DISPATCHER");return actor;
    }
}
