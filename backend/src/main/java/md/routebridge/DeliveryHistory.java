package md.routebridge;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/v1/deliveries")
final class DeliveryHistory {
    private final Db db;
    private final Identity identity;

    DeliveryHistory(Db db,Identity identity) {
        this.db=db;
        this.identity=identity;
    }

    @GetMapping("/{id}/history") ResponseEntity<Map<String,?>> get(Principal principal,HttpServletRequest request,
        @PathVariable UUID id,@RequestParam(required=false) String cursor) {
        var actor=identity.current(principal,request);
        actor.require("OWNER","ADMIN","DISPATCHER");
        Cursor before=decode(id,cursor);
        Map<String,?> response=db.snapshot(()->history(actor.tenant(),id,before));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    private Map<String,?> history(UUID tenant,UUID id,Cursor before) {
        var result=db.one("""
            select s.source_revision::text current_source_revision,c.name source,o.external_id
            from deliveries d join source_records s on (s.tenant_id,s.id)=(d.tenant_id,d.source_record_id)
              join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
              join connections c on (c.tenant_id,c.id)=(o.tenant_id,o.connection_id)
            where d.tenant_id=? and d.id=?
            """,tenant,id);
        var rows=db.rows("""
            with stops as (
              select s.tenant_id,s.id,s.route_id from route_stops s where s.tenant_id=? and s.delivery_id=?
            ), activity as (
              select l.id event_id,l.action kind,l.created_at registered_at,null::timestamptz occurred_at,u.name actor,
                jsonb_build_object('source_revision',l.details->>'source_revision','eligibility_state',l.details->>'eligibility_state',
                  'date',l.details->>'date','version',l.details->>'version','other_delivery_id',l.details->>'other_delivery_id',
                  'primary_delivery_id',l.details->>'primary_delivery_id') details
              from audit_log l left join users u on u.id=l.actor_id
              where l.tenant_id=? and l.target_id=? and l.action in
                ('DELIVERY_IMPORTED','DELIVERY_SOURCE_UPDATED','DELIVERY_SOURCE_ADDRESS_CHANGED','DELIVERY_SOURCE_CANCELLED',
                 'DELIVERY_SOURCE_FILTERED','ADDRESS_CONFIRMED','DELIVERY_RESCHEDULED','DELIVERY_SOURCE_LINKED',
                 'DELIVERY_SOURCE_UNLINKED','DELIVERY_SOURCE_DISTINCT','DELIVERY_SOURCE_REOPENED')
              union all
              select a.id,'DELIVERY_ATTEMPT',coalesce(c.applied_at,e.received_at),a.occurred_at,u.name,
                jsonb_build_object('outcome',a.outcome,'reason',a.reason,'reconciled_by',reviewer.name,'reconciliation_note',c.note,
                  'punctuality_status',t.status,'punctuality_observed_at',t.observed_at,'window_rule',t.window_rule_snapshot)
              from delivery_attempts a join execution_events e on (e.tenant_id,e.event_id)=(a.tenant_id,a.event_id)
                join users u on u.id=e.user_id
                left join reconciliation_applications c on (c.tenant_id,c.event_id)=(a.tenant_id,a.event_id)
                left join users reviewer on reviewer.id=c.actor_id
                left join delivery_punctuality t on (t.tenant_id,t.attempt_id)=(a.tenant_id,a.id)
              where a.tenant_id=? and a.delivery_id=?
              union all
              select s.id,'DELIVERY_ROUTE_PUBLISHED',r.published_at,null,null,
                jsonb_build_object('date',r.route_date,'version',r.version,'vehicle',v.name)
              from stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                join vehicles v on (v.tenant_id,v.id)=(r.tenant_id,r.vehicle_id)
              union all
              select s.id,'DELIVERY_LOADED',r.loaded_at,null,u.name,jsonb_build_object('vehicle',v.name,'version',r.version)
              from stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
                join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
                join users u on u.id=d.user_id
                join vehicles v on (v.tenant_id,v.id)=(r.tenant_id,r.vehicle_id)
              where r.loaded_at is not null
              union all
              select e.event_id,'DELIVERY_SERVICE_STARTED',e.received_at,x.started_at,u.name,'{}'::jsonb
              from stops s join route_stop_service_starts x on (x.tenant_id,x.stop_id)=(s.tenant_id,s.id)
                join execution_events e on (e.tenant_id,e.event_id)=(x.tenant_id,x.event_id)
                join users u on u.id=e.user_id
              union all
              select l.id,l.action,l.created_at,null,u.name,jsonb_build_object('reason',l.details->>'reason')
              from stops s join audit_log l on l.tenant_id=s.tenant_id and l.target_id=s.id and l.action='STOP_RETURNED'
                left join users u on u.id=l.actor_id
              union all
              select l.id,l.action,l.created_at,null,u.name,'{}'::jsonb
              from stops s join audit_log l on l.tenant_id=s.tenant_id and l.target_id=s.route_id and l.action='ROUTE_WITHDRAWN'
                left join users u on u.id=l.actor_id
            )
            select event_id,kind,registered_at,occurred_at,actor,details from activity
            where cast(? as timestamptz) is null or (registered_at,event_id,kind)<(cast(? as timestamptz),cast(? as uuid),cast(? as text))
            order by registered_at desc,event_id desc,kind desc limit 41
            """,tenant,id,tenant,id,tenant,id,before.time,before.time,before.event,before.kind);
        boolean more=rows.size()>40;
        var visible=more?rows.subList(0,40):rows;
        visible.forEach(row->row.put("details",db.read(row.get("details"))));
        result.put("items",visible);
        result.put("next_cursor",more?encode(id,visible.getLast()):null);
        return result;
    }

    private record Cursor(Timestamp time,UUID event,String kind) {}

    private static Cursor decode(UUID delivery,String token) {
        if (token==null) return new Cursor(null,null,null);
        try {
            if (token.length()>220) throw Problem.bad("INVALID_CURSOR");
            String value=new String(Base64.getUrlDecoder().decode(token),StandardCharsets.UTF_8);
            String[] parts=value.split("/",-1);
            if (parts.length!=4 || !delivery.toString().equals(parts[0]) || !parts[3].matches("[A-Z_]{1,48}"))
                throw Problem.bad("INVALID_CURSOR");
            return new Cursor(Timestamp.from(Instant.parse(parts[1])),UUID.fromString(parts[2]),parts[3]);
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw Problem.bad("INVALID_CURSOR");
        }
    }

    private static String encode(UUID delivery,Map<String,Object> row) {
        String value=delivery+"/"+Db.instant(row.get("registered_at"))+"/"+row.get("event_id")+"/"+row.get("kind");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
