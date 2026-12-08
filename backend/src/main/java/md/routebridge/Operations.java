package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/v1")
final class Operations {
    private final Db db;
    private final Identity identity;
    private final Roads roads;
    private final Imports imports;
    private final PasswordEncoder passwords;
    Operations(Db db,Identity identity,Roads roads,Imports imports,PasswordEncoder passwords) {
        this.db=db;this.identity=identity;this.roads=roads;this.imports=imports;this.passwords=passwords;
    }

    private Identity.Actor operator(Principal p,HttpServletRequest req) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN","DISPATCHER");return actor;
    }

    @GetMapping("/deliveries") Map<String,?> deliveries(Principal p,HttpServletRequest req,
        @RequestParam String date,@RequestParam(required=false) String cursor,@RequestParam(required=false) String status,
        @RequestParam(name="execution_state",required=false) String execution,
        @RequestParam(name="source_id",required=false) UUID source,
        @RequestParam(required=false) String stage,
        @RequestParam(required=false) String size,
        @RequestParam(required=false) String bulk,
        @RequestParam(name="size_threshold_grams",defaultValue="30000") long sizeThreshold,
        @RequestParam(defaultValue="100") int limit) {
        var a=operator(p,req);
        LocalDate day=Problem.date(date);
        UUID after=cursor==null?new UUID(0,0):decodeCursor(cursor,day);
        if (limit<1 || limit>200) throw Problem.bad("INVALID_PAGE_SIZE");
        if (status!=null && !Set.of("ready","blocked","cancelled","excluded").contains(status)) throw Problem.bad("INVALID_FILTER");
        if (execution!=null && !Set.of("pending","in_progress","delivered","picked_up","failed","rescheduled").contains(execution))
            throw Problem.bad("INVALID_FILTER");
        if (size!=null && !Set.of("small","large","unknown").contains(size) || sizeThreshold<1 || sizeThreshold>10_000_000)
            throw Problem.bad("INVALID_FILTER");
        if (stage!=null && !Set.of("ready","blocked","excluded","cancelled","allocated","accepted","loaded",
            "en_route","at_stop","awaiting_pickup","pickup_ready","picked_up","delivered","failed","rescheduled").contains(stage)) throw Problem.bad("INVALID_FILTER");
        if (bulk!=null && !Set.of("oversized","standard","unknown").contains(bulk)) throw Problem.bad("INVALID_FILTER");
        var rows=db.rows("""
            select d.id,d.version,o.external_id,d.delivery_key,d.delivery_date,d.source_primary_id,
              case when d.source_primary_id is null then d.eligibility_state else 'excluded' end eligibility_state,case when op.stage in ('loaded','en_route','at_stop') then 'in_progress' else d.execution_state end execution_state,
              op.stage,op.custody,d.source_status,d.contact_name,d.phone,d.weight_grams,d.volume_cm3,d.cod_minor,d.currency,d.window_start,
              d.window_end,d.issues,d.exception,d.required,d.updated_at,a.raw_text,a.state address_state,
              a.components,ST_Y(a.point) lat,ST_X(a.point) lon,c.name source,g.bulk_class,
              exists(select 1 from route_stops s where s.tenant_id=d.tenant_id and s.delivery_id=d.id and s.active) allocated
            from deliveries d join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
              join delivery_operation op on (op.tenant_id,op.id)=(d.tenant_id,d.id)
              join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              join connections c on (c.tenant_id,c.id)=(o.tenant_id,o.connection_id)
              cross join lateral (select case
                when d.commercial->>'package_category'='oversized' or d.volume_cm3>=100000
                  or greatest((d.commercial#>>'{dimensions_mm,length}')::int,(d.commercial#>>'{dimensions_mm,width}')::int,
                              (d.commercial#>>'{dimensions_mm,height}')::int)>=1200 then 'oversized'
                when d.commercial->>'package_category'='standard'
                  or (d.volume_cm3 is not null and d.commercial->'dimensions_mm' is not null) then 'standard'
                else 'unknown' end bulk_class) g
            where d.tenant_id=? and d.delivery_date=? and d.id>? and (cast(? as text) is null or
              (case when d.source_primary_id is null then d.eligibility_state else 'excluded' end)=?)
              and (cast(? as text) is null or (case when op.stage in ('loaded','en_route','at_stop') then 'in_progress'
                    else d.execution_state end)=?) and (cast(? as uuid) is null or c.id=?)
              and (cast(? as text) is null or op.stage=?)
              and case cast(? as text) when 'small' then d.weight_grams<=? when 'large' then d.weight_grams>?
                    when 'unknown' then d.weight_grams is null else true end
              and (cast(? as text) is null or g.bulk_class=?)
            order by d.id limit ?
            """,a.tenant(),day,after,status,status,execution,execution,source,source,stage,stage,size,sizeThreshold,sizeThreshold,bulk,bulk,limit+1);
        boolean more=rows.size()>limit;
        var visible=rows.subList(0,Math.min(limit,rows.size()));
        visible.forEach(row->{row.put("issues",db.read(row.get("issues")));row.put("components",db.read(row.get("components")));});
        var result=new LinkedHashMap<String,Object>();
        result.put("items",visible);
        result.put("next_cursor",more?encodeCursor(day,visible.getLast().get("id")):null);
        return result;
    }

    @GetMapping("/deliveries/{id}/address-candidates") JsonNode candidates(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var a=operator(p,req);
        var row=db.one("""
            select a.id,a.raw_text,a.components,o.external_id from addresses a join deliveries d on (d.tenant_id,d.address_id)=(a.tenant_id,a.id)
              join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              where d.tenant_id=? and d.id=?
            """,a.tenant(),id);
        String external=row.get("external_id").toString();
        if(a.demo() && external.matches("RB-10(?:4[1-9]|5[0-9])(?:-[0-9]{8})?")) {
            int number=Integer.parseInt(external.substring(3,7))-1040;
            var point=Roads.DEMO_POINTS.get(number);
            return db.tree(List.of(Map.of("lat",point.lat(),"lon",point.lon(),"label",row.get("raw_text"),"precision","synthetic_demo")));
        }
        var components=db.read(row.get("components"));
        String locality=components.path("locality").asText("");
        String street=components.path("street").asText("");
        String house=components.path("house_number").asText("");
        if (!locality.isBlank() && !street.isBlank() && !house.isBlank()) {
            var pins=db.rows("""
                select distinct ST_Y(point) lat,ST_X(point) lon
                from addresses where tenant_id=? and id<>? and state='confirmed_pin' and point is not null
                  and components->>'locality'=? and components->>'street'=? and components->>'house_number'=?
                  and components=cast(? as jsonb) and raw_text=?
                limit 2
                """,a.tenant(),row.get("id"),locality,street,house,db.write(components),row.get("raw_text"));
            if (pins.size()==1) {
                var pin=pins.getFirst();
                try {
                    roads.requirePoint(new Roads.Point(((Number)pin.get("lat")).doubleValue(),
                        ((Number)pin.get("lon")).doubleValue()),a.demo());
                    return db.tree(List.of(Map.of("lat",pin.get("lat"),"lon",pin.get("lon"),
                        "label",row.get("raw_text"),"precision","previously_confirmed")));
                } catch (Problem ignored) { /* Recheck with the current geocoder and service area. */ }
            }
        }
        return roads.candidates(a.tenant(),components);
    }

    @PostMapping("/deliveries/{id}/address-confirmations") Map<String,Object> confirm(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=operator(p,req);
        var pin=new Roads.Point(body.path("lat").asDouble(Double.NaN),body.path("lon").asDouble(Double.NaN));
        roads.requirePoint(pin,a.demo());
        return db.locked(a.tenant(),()->confirmPin(a,id,version,pin));
    }

    @PostMapping("/deliveries/address-confirmations") Map<String,?> confirmBatch(Principal p,HttpServletRequest req,
        @RequestBody JsonNode body) {
        var actor=operator(p,req);
        var items=body.path("items");
        if (!items.isArray() || items.isEmpty() || items.size()>20) throw Problem.bad("INVALID_ADDRESS_BATCH");
        record Pin(UUID delivery,String version,Roads.Point point) {}
        var pins=new ArrayList<Pin>();
        var ids=new HashSet<UUID>();
        for (var item:items) {
            UUID delivery=Problem.id(item,"delivery_id");
            if (!ids.add(delivery)) throw Problem.bad("DUPLICATE_BATCH_DELIVERY");
            var point=new Roads.Point(item.path("lat").asDouble(Double.NaN),item.path("lon").asDouble(Double.NaN));
            roads.requirePoint(point,actor.demo());
            pins.add(new Pin(delivery,Long.toString(Problem.integer(item,"version",1,Integer.MAX_VALUE)),point));
        }
        return db.locked(actor.tenant(),()->{
            var confirmed=new ArrayList<Map<String,Object>>();
            for (var pin:pins) {
                try {
                    confirmed.add(confirmPin(actor,pin.delivery,pin.version,pin.point));
                } catch (Problem error) {
                    var details=new HashMap<String,Object>(error.details);
                    if (error.status!=404) details.put("delivery_id",pin.delivery);
                    throw new Problem(error.status,error.getMessage(),details);
                }
            }
            return Map.of("items",confirmed);
        });
    }

    private Map<String,Object> confirmPin(Identity.Actor actor,UUID id,String version,Roads.Point pin) {
        UUID tenant=actor.tenant();
        var delivery=db.one("select address_id,version,issues,eligibility_state,source_record_id,source_primary_id from deliveries where tenant_id=? and id=?",tenant,id);
        checkVersion(delivery.get("version"),version);
        if (delivery.get("source_primary_id")!=null) throw Problem.conflict("SOURCE_USE_AUTHORITY");
        var issues=new ArrayList<String>();
        db.read(delivery.get("issues")).forEach(issue->{
            if (!Set.of("ADDRESS_UNVERIFIED","ADDRESS_CHANGED").contains(issue.asText())) issues.add(issue.asText());
        });
        String state=delivery.get("eligibility_state").toString();
        if (state.equals("blocked") && issues.isEmpty()) state="ready";
        db.run("""
            update addresses set prior_point=case when point is not null and not ST_Equals(point,new_pin)
                   then point else prior_point end,point=new_pin,state='confirmed_pin',confirmed_by=?,confirmed_at=now()
              from (select ST_SetSRID(ST_MakePoint(?,?),4326) new_pin) position
              where tenant_id=? and id=?
            """,actor.user(),pin.lon(),pin.lat(),tenant,delivery.get("address_id"));
        db.run("""
            update deliveries set eligibility_state=?,issues=cast(? as jsonb),version=version+1,updated_at=now()
              where tenant_id=? and id=?
            """,state,db.write(issues),tenant,id);
        db.run("update source_records set classification=? where tenant_id=? and id=?",state,tenant,delivery.get("source_record_id"));
        imports.exception(tenant,id,"PIN_REVISED");
        int next=((Number)delivery.get("version")).intValue()+1;
        db.audit(tenant,actor.user(),"ADDRESS_CONFIRMED",id,Map.of("version",next));
        return Map.of("id",id,"eligibility_state",state,"version",next);
    }

    @GetMapping("/fleet") Map<String,?> fleet(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=operator(p,req);
        UUID t=a.tenant();
        var vehicles=db.rows("select * from vehicles where tenant_id=? order by name",t);
        var drivers=db.rows("""
            select d.id,d.name,d.active,d.version,d.tags,(m.active and u.active and m.role='DRIVER') access_active
            from drivers d join memberships m on (m.tenant_id,m.user_id)=(d.tenant_id,d.user_id)
            join users u on u.id=d.user_id
            where d.tenant_id=? order by d.name
            """,t);
        for (var list:List.of(vehicles,drivers)) list.forEach(row->row.put("tags",db.read(row.get("tags"))));
        return Map.of("vehicles",vehicles,"drivers",drivers,"routing_profiles",roads.profileOptions(),
            "depots",db.rows("""
                select id,name,address,loading_seconds,active,version,ST_Y(point) lat,ST_X(point) lon
                from depots where tenant_id=? order by name
                """,t),
            "shifts",db.rows("""
                select s.*,d.name driver_name,v.name vehicle_name,v.plate,
                       (m.active and u.active and m.role='DRIVER') driver_access
                from shifts s
                join drivers d on (d.tenant_id,d.id)=(s.tenant_id,s.driver_id)
                join memberships m on (m.tenant_id,m.user_id)=(d.tenant_id,d.user_id)
                join users u on u.id=d.user_id
                join vehicles v on (v.tenant_id,v.id)=(s.tenant_id,s.vehicle_id)
                where s.tenant_id=? and s.shift_date=? order by s.start_time,v.name
                """,t,Problem.date(date)));
    }

    @PostMapping("/fleet/{resource}") Map<String,Object> createFleet(Principal p,HttpServletRequest req,
        @PathVariable String resource,@RequestBody JsonNode body) {
        var a=operator(p,req);
        UUID id=UUID.randomUUID();
        UUID t=a.tenant();
        db.locked(t,()->{
            switch (resource) {
                case "depots" -> {
                    var point=new Roads.Point(body.path("lat").asDouble(Double.NaN),body.path("lon").asDouble(Double.NaN));
                    roads.requirePoint(point,a.demo());
                    db.run("""
                        insert into depots(tenant_id,id,name,address,point,loading_seconds)
                        values(?,?,?,?,ST_SetSRID(ST_MakePoint(?,?),4326),?)
                        """,t,id,Problem.text(body,"name",100),Problem.text(body,"address",300),point.lon(),point.lat(),
                        Problem.integer(body,"loading_seconds",0,14400));
                }
                case "vehicles" -> {
                    Usage.requireVehicleSlot(db,t);
                    db.run("""
                    insert into vehicles(tenant_id,id,name,plate,capacity_grams,capacity_cm3,fixed_cost_minor,cost_per_km_minor,cost_per_min_minor,tags,routing_profile)
                    values(?,?,?,?,?,?,?,?,?,cast(? as jsonb),?)
                    """,t,id,Problem.text(body,"name",100),Problem.text(body,"plate",24).toUpperCase(Locale.ROOT),
                    Problem.integer(body,"capacity_grams",1,2_000_000_000L),Imports.number(body,"capacity_cm3",2_000_000_000L),
                    Problem.integer(body,"fixed_cost_minor",0,1_000_000),Problem.integer(body,"cost_per_km_minor",0,1_000_000),
                    Problem.integer(body,"cost_per_min_minor",0,1_000_000),tags(body),roads.requestedProfile(body));
                }
                case "shifts" -> {
                    LocalDate day=Problem.date(Problem.text(body,"shift_date",10));
                    UUID driver=Problem.id(body,"driver_id"),vehicle=Problem.id(body,"vehicle_id");
                    if (db.optional("""
                        select d.id from drivers d join memberships m on (m.tenant_id,m.user_id)=(d.tenant_id,d.user_id)
                        join users u on u.id=d.user_id where d.tenant_id=? and d.id=?
                        and d.active and m.active and u.active and m.role='DRIVER'
                        """,t,driver).isEmpty()) throw Problem.conflict("DRIVER_ACCESS_UNAVAILABLE");
                    db.one("select id from vehicles where tenant_id=? and id=? and active",t,vehicle);
                    LocalTime start=Problem.time(Problem.text(body,"start_time",8)),end=Problem.time(Problem.text(body,"end_time",8));
                    var rest=Problem.nullable(body,"break_start",8);
                    int length=body.has("break_seconds")?(int)Problem.integer(body,"break_seconds",0,14400):0;
                    var from=Problem.at(day,start,a.zone());var until=Problem.at(day,end,a.zone());
                    if (!from.isBefore(until) || (length>0)!=(rest!=null)) throw Problem.bad("INVALID_SHIFT");
                    LocalTime breakTime=rest==null?null:Problem.time(rest);
                    if (breakTime!=null) {
                        Instant at=Problem.at(day,breakTime,a.zone());
                        if (at.isBefore(from) || at.plusSeconds(length).isAfter(until)) throw Problem.bad("INVALID_BREAK");
                    }
                    requireRound(t,id,day,driver,vehicle,start,end);
                    db.run("""
                        insert into shifts(tenant_id,id,shift_date,driver_id,vehicle_id,start_time,end_time,break_start,break_seconds,round_label)
                        values(?,?,?,?,?,?,?,?,?,?)
                        """,t,id,day,driver,vehicle,start,end,breakTime,length,Problem.nullable(body,"round_label",80));
                }
                default -> throw Problem.missing("UNKNOWN_FLEET_RESOURCE");
            }
            db.audit(t,a.user(),"FLEET_CREATED",id,Map.of("resource",resource));
            return null;
        });
        return Map.of("id",id);
    }

    private static LocalTime toTime(Object value) {
        return value instanceof java.sql.Time time?time.toLocalTime():LocalTime.parse(value.toString());
    }

    @PatchMapping("/fleet/vehicles/{id}/routing-profile") Map<String,Object> changeRoutingProfile(Principal p,HttpServletRequest req,
        @PathVariable UUID id,@RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=operator(p,req);
        if (!body.has("routing_profile")) throw Problem.bad("UNKNOWN_ROUTING_PROFILE");
        return db.locked(a.tenant(),()->{
            var row=db.one("select version,routing_profile from vehicles where tenant_id=? and id=?",a.tenant(),id);
            checkVersion(row.get("version"),version);
            String profile=roads.requestedProfile(body);
            int previous=((Number)row.get("version")).intValue();
            if (profile.equals(row.get("routing_profile"))) return Map.of("id",id,"routing_profile",profile,"version",previous);
            if (db.optional("""
                select id from route_versions where tenant_id=? and vehicle_id=? and state in ('published','revision_required') limit 1
                """,a.tenant(),id).isPresent()) throw Problem.conflict("FLEET_ASSIGNED_TO_ROUTE");
            db.run("update vehicles set routing_profile=?,version=version+1 where tenant_id=? and id=?",profile,a.tenant(),id);
            db.audit(a.tenant(),a.user(),"FLEET_ROUTING_PROFILE_CHANGED",id,Map.of("from",row.get("routing_profile"),"to",profile));
            return Map.of("id",id,"routing_profile",profile,"version",previous+1);
        });
    }

    private void requireRound(UUID tenant,UUID round,LocalDate day,UUID driver,UUID vehicle,LocalTime start,LocalTime end) {
        if (db.optional("""
            select id from shifts where tenant_id=? and shift_date=? and id<>? and active
              and (driver_id=? or vehicle_id=?) and start_time<? and end_time>? limit 1
            """,tenant,day,round,driver,vehicle,end,start).isPresent()) throw Problem.conflict("ROUND_OVERLAP");
        if (db.optional("""
            select r.id from route_versions r join shifts s on (s.tenant_id,s.id)=(r.tenant_id,r.shift_id)
            where r.tenant_id=? and r.route_date=? and r.shift_id<>? and r.state<>'withdrawn'
              and (r.driver_id=? or r.vehicle_id=?) and s.start_time<? and s.end_time>? limit 1
            """,tenant,day,round,driver,vehicle,end,start).isPresent()) throw Problem.conflict("ROUND_OVERLAP");
    }

    @PatchMapping("/fleet/{resource}/{id}/availability") Map<String,Object> availability(Principal p,HttpServletRequest req,
        @PathVariable String resource,@PathVariable UUID id,@RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var a=operator(p,req);
        String table=switch(resource) {
            case "vehicles","drivers","depots","shifts" -> resource;
            default -> throw Problem.missing("UNKNOWN_FLEET_RESOURCE");
        };
        if (!body.path("active").isBoolean()) throw Problem.bad("INVALID_ACTIVE");
        boolean active=body.path("active").asBoolean();
        return db.locked(a.tenant(),()->{
            var row=db.one("select version,active from "+table+" where tenant_id=? and id=?",a.tenant(),id);
            checkVersion(row.get("version"),version);
            if (active && !Boolean.TRUE.equals(row.get("active")) && table.equals("vehicles")) Usage.requireVehicleSlot(db,a.tenant());
            if (active && !Boolean.TRUE.equals(row.get("active")) && table.equals("shifts")) {
                var round=db.one("""
                    select shift_date,driver_id,vehicle_id,start_time,end_time from shifts where tenant_id=? and id=?
                    """,a.tenant(),id);
                requireRound(a.tenant(),id,LocalDate.parse(round.get("shift_date").toString()),
                    (UUID)round.get("driver_id"),(UUID)round.get("vehicle_id"),toTime(round.get("start_time")),toTime(round.get("end_time")));
            }
            if (!active && !table.equals("depots")) {
                String column=switch(table) { case "shifts"->"shift_id";case "drivers"->"driver_id";default->"vehicle_id";};
                if (db.optional("select id from route_versions where tenant_id=? and "+column+
                    "=? and state in ('published','revision_required') limit 1",a.tenant(),id).isPresent())
                    throw Problem.conflict("FLEET_ASSIGNED_TO_ROUTE");
            }
            db.run("update "+table+" set active=?,version=version+1 where tenant_id=? and id=?",active,a.tenant(),id);
            db.audit(a.tenant(),a.user(),"FLEET_AVAILABILITY_CHANGED",id,Map.of("active",active,"resource",resource));
            return Map.of("id",id,"active",active,"version",((Number)row.get("version")).intValue()+1);
        });
    }

    @GetMapping("/members") Map<String,?> members(Principal p,HttpServletRequest req) {
        var a=identity.current(p,req);a.require("OWNER","ADMIN");
        return Map.of("items",db.rows("""
            select u.id,u.email,u.name,m.role,m.active,m.version from memberships m join users u on u.id=m.user_id
            where m.tenant_id=? order by u.name
            """,a.tenant()));
    }

    @PostMapping("/members") Map<String,Object> member(Principal p,HttpServletRequest req,@RequestBody JsonNode body) {
        var a=identity.current(p,req);a.require("OWNER");
        String role=Team.role(body);
        String email=Team.email(body);
        String password=Problem.text(body,"password",72);
        if (password.length()<12 || password.getBytes(StandardCharsets.UTF_8).length>72) throw Problem.bad("INVALID_PASSWORD_LENGTH");
        String name=Problem.text(body,"name",100),hash=passwords.encode(password),tags=tags(body);
        UUID user=UUID.randomUUID();
        db.locked(a.tenant(),()->{
            try {
                db.run("insert into users(id,email,name,password_hash) values(?,?,?,?)",user,email,name,hash);
            } catch (DuplicateKeyException error) { throw Problem.conflict("EMAIL_ALREADY_REGISTERED"); }
            db.run("insert into memberships(tenant_id,user_id,role) values(?,?,?)",a.tenant(),user,role);
            if (role.equals("DRIVER")) Team.addDriver(db,a.tenant(),user,name,tags);
            db.audit(a.tenant(),a.user(),"MEMBER_CREATED",user,Map.of("role",role));
            return null;
        });
        return Map.of("id",user,"role",role);
    }

    private String tags(JsonNode body) {
        JsonNode list=body.path("tags");
        if (list.isMissingNode()) return "[]";
        if (!list.isArray() || list.size()>20) throw Problem.bad("INVALID_TAGS");
        for (JsonNode node:list) if (!node.asText("").matches("[a-z0-9_-]{1,50}")) throw Problem.bad("INVALID_TAGS");
        return db.write(list);
    }
    static void checkVersion(Object current,String request) {
        if (!("\""+current+"\"").equals(request) && !current.toString().equals(request))
            throw new Problem(412,"VERSION_MISMATCH",Map.of("current_version",current));
    }
    private String encodeCursor(LocalDate day,Object id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((day+"/"+id).getBytes(StandardCharsets.UTF_8));
    }
    private UUID decodeCursor(String token,LocalDate day) {
        try {
            String value=new String(Base64.getUrlDecoder().decode(token),StandardCharsets.UTF_8);
            if (!value.startsWith(day+"/")) throw Problem.bad("INVALID_CURSOR");
            return UUID.fromString(value.substring(11));
        } catch (IllegalArgumentException error) { throw Problem.bad("INVALID_CURSOR"); }
    }
}
