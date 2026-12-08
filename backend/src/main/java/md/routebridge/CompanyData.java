package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@RestController
@RequestMapping("/v1/company/data")
final class CompanyData {
    private static final int EXPORT_MAX_BYTES=16*1024*1024;
    private final Identity identity;
    private final Db db;
    private final ImportRetention retention;
    private final ProofRetention proofs;

    CompanyData(Identity identity,Db db,ImportRetention retention,ProofRetention proofs) {
        this.identity=identity;this.db=db;this.retention=retention;this.proofs=proofs;
    }

    @GetMapping("/import-retention") Map<String,Object> policy(Principal principal,HttpServletRequest request,
        @RequestParam(required=false) Integer days) {
        var actor=owner(principal,request);
        if (days!=null && (days<7||days>365)) throw Problem.bad("INVALID_DAYS");
        return retention.status(actor.tenant(),days);
    }

    @PutMapping("/import-retention") Map<String,Object> save(Principal principal,HttpServletRequest request,
        @RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        return retention.save(owner(principal,request),version,body);
    }

    @PostMapping("/import-retention/purge") Map<String,Integer> purge(Principal principal,HttpServletRequest request,
        @RequestHeader("If-Match") String version) {
        var actor=owner(principal,request);
        return Map.of("purged",retention.purge(actor.tenant(),actor.user(),version));
    }

    @GetMapping("/proof-retention") Map<String,Object> proofPolicy(Principal principal,HttpServletRequest request,
        @RequestParam(required=false) Integer days) {
        var actor=owner(principal,request);
        if (days!=null && (days<7||days>3650)) throw Problem.bad("INVALID_PROOF_RETENTION_DAYS");
        return db.snapshot(()->proofs.status(actor.tenant(),days));
    }

    @PutMapping("/proof-retention") Map<String,Object> saveProofPolicy(Principal principal,HttpServletRequest request,
        @RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        return proofs.save(owner(principal,request),version,body);
    }

    @PostMapping("/proof-retention/purge") Map<String,Integer> queueProofs(Principal principal,HttpServletRequest request,
        @RequestHeader("If-Match") String version) {
        var actor=owner(principal,request);
        return Map.of("queued",proofs.queueExpired(actor.tenant(),actor.user(),version));
    }

    @PostMapping("/export") ResponseEntity<byte[]> export(Principal principal,HttpServletRequest request,@RequestBody JsonNode body) {
        var actor=owner(principal,request);
        var start=Problem.date(Problem.text(body,"from",10));
        var end=Problem.date(Problem.text(body,"through",10));
        if (start.isAfter(end)||ChronoUnit.DAYS.between(start,end)>30) throw Problem.bad("INVALID_EXPORT_PERIOD");
        var archive=db.one(EXPORT,start,end,actor.tenant());
        if (archive.get("bundle")==null) throw Problem.bad("COMPANY_EXPORT_TOO_LARGE");
        byte[] bytes=archive.get("bundle").toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length>EXPORT_MAX_BYTES) throw Problem.bad("COMPANY_EXPORT_TOO_LARGE");
        db.audit(actor.tenant(),actor.user(),"COMPANY_DATA_EXPORTED",actor.tenant(),
            Map.of("from",start.toString(),"through",end.toString(),"records",archive.get("total")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                .filename("routebridge-"+start+"-"+end+".json").build().toString())
            .body(bytes);
    }

    private Identity.Actor owner(Principal principal,HttpServletRequest request) {
        var actor=identity.current(principal,request);
        actor.require("OWNER");
        return actor;
    }

    private static final String EXPORT="""
        with scope as (
            select t.id tenant_id,t.name, t.timezone,cast(? as date) start_day,cast(? as date) end_day
            from tenants t where t.id=?
        ), routes as (
            select r.tenant_id,r.id,r.series_id,r.plan_id,r.version,r.route_date,r.state,r.published_at,
                   r.downloaded_at,r.accepted_at,r.loaded_at,r.completed_at,r.estimate,
                   coalesce(p.snapshot->>'timezone',s.timezone) timezone,v.plate,d.name driver_name
            from scope s join route_versions r on r.tenant_id=s.tenant_id
            join planning_jobs p on (p.tenant_id,p.id)=(r.tenant_id,r.plan_id)
            join vehicles v on (v.tenant_id,v.id)=(r.tenant_id,r.vehicle_id)
            join drivers d on (d.tenant_id,d.id)=(r.tenant_id,r.driver_id)
            where r.route_date between s.start_day and s.end_day limit 20001
        ), stops as (
            select s.id,s.route_id,s.delivery_id,s.position,s.active,s.eta,s.service_end,s.address_snapshot,
                   s.window_rule_snapshot,s.window_start_at,s.window_end_at,m.started_at service_started_at,
                   ST_Y(s.point) latitude,ST_X(s.point) longitude
            from routes r join route_stops s on (s.tenant_id,s.route_id)=(r.tenant_id,r.id)
            left join route_stop_service_starts m on (m.tenant_id,m.stop_id)=(s.tenant_id,s.id) limit 20001
        ), delivery_ids as (
            (select d.id from scope s join deliveries d on d.tenant_id=s.tenant_id
             where d.delivery_date between s.start_day and s.end_day limit 20001)
            union select delivery_id from stops
        ), details as (
            select d.id,d.delivery_key,d.delivery_date,d.version,d.source_primary_id,
                   case when d.source_primary_id is null then d.eligibility_state else 'excluded' end eligibility_state,
                   d.execution_state,d.window_start,
                   d.window_end,d.window_rule,d.service_seconds,d.weight_grams,d.volume_cm3,d.cod_minor,d.currency,
                   d.contact_name,d.phone,d.instructions,d.issues,d.exception,a.raw_text address,a.components,
                   ST_Y(a.point) latitude,ST_X(a.point) longitude,a.state address_state,
                   o.external_id,sr.connection_id,c.provider,sr.entity_type,sr.mapping_version,sr.source_updated_at
            from scope s join deliveries d on d.tenant_id=s.tenant_id join delivery_ids picked on picked.id=d.id
            join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
            join addresses a on (a.tenant_id,a.id)=(d.tenant_id,d.address_id)
            join source_records sr on (sr.tenant_id,sr.id)=(d.tenant_id,d.source_record_id)
            join connections c on (c.tenant_id,c.id)=(sr.tenant_id,sr.connection_id) limit 20001
        ), attempts as (
            select a.id,a.delivery_id,a.stop_id,a.occurred_at,a.outcome,a.reason,
                   case when w.event_id is not null then jsonb_build_object('event_id',w.event_id,
                       'applied_at',w.applied_at,'actor_id',w.actor_id,'note',w.note,
                       'due_minor',w.due_minor,'due_currency',w.due_currency,
                       'confirmed_cash_minor',w.confirmed_cash_minor,'confirmed_currency',w.confirmed_currency)
                   end reconciliation,t.status punctuality_status,t.observed_at punctuality_observed_at
            from scope s join delivery_attempts a on a.tenant_id=s.tenant_id
            join stops stop on stop.id=a.stop_id
            left join reconciliation_applications w on (w.tenant_id,w.event_id)=(a.tenant_id,a.event_id)
            left join delivery_punctuality t on (t.tenant_id,t.attempt_id)=(a.tenant_id,a.id) limit 20001
        ), cash as (
            select c.id,c.delivery_id,c.attempt_id,c.parent_id,c.amount_minor,c.currency,c.type,c.reason,c.created_at,
                   coalesce(c.payment_method,parent.payment_method) payment_method
            from scope s join cash_transactions c on c.tenant_id=s.tenant_id
            join attempts a on a.id=c.attempt_id
            left join cash_transactions parent on (parent.tenant_id,parent.id)=(c.tenant_id,c.parent_id) limit 20001
        ), cash_checks as (
            select v.id,v.collected_id,v.ledger_revision,v.collected_minor,v.handed_over_minor,v.actor_id,v.note,v.verified_at
            from scope s join cash_verifications v on v.tenant_id=s.tenant_id
            join cash c on c.id=v.collected_id limit 20001
        ), measurements as (
            select m.route_id,m.version,m.distance_meters,m.duration_seconds,m.cost_minor,m.source,m.reference,m.updated_at
            from routes r join route_measurements m on (m.tenant_id,m.route_id)=(r.tenant_id,r.id) limit 20001
        ), planning_times as (
            select t.id,t.published_plan_id plan_id,t.plan_date,t.replaces_route_id,t.started_by,t.started_at,p.published_at,
              (extract(epoch from (p.published_at-t.started_at))*1000)::bigint duration_ms
            from scope s join planning_time_sessions t on t.tenant_id=s.tenant_id
            join planning_jobs p on (p.tenant_id,p.id)=(t.tenant_id,t.published_plan_id)
            where t.plan_date between s.start_day and s.end_day limit 20001
        ), proofs as (
            select p.id,p.attempt_id,p.reconciliation_event_id,p.loading_route_id,p.loading_stop_id,p.handover_stop_id,p.signer_role,p.kind,p.media_type,p.size_bytes,
                   p.signer_first_name,p.signer_last_name,
                   e.route_id reconciliation_route_id,e.received_at reconciliation_received_at,
                   e.reason reconciliation_reason,e.payload->>'delivery_id' reconciliation_delivery_id
            from scope s join proof_intents p on p.tenant_id=s.tenant_id
            left join attempts a on a.id=p.attempt_id
            left join execution_events e on (e.tenant_id,e.event_id)=(p.tenant_id,p.reconciliation_event_id)
            left join route_stops proof_stop on proof_stop.tenant_id=p.tenant_id and proof_stop.id=coalesce(p.loading_stop_id,p.handover_stop_id)
            left join routes r on r.tenant_id=p.tenant_id and r.id=coalesce(e.route_id,p.loading_route_id,proof_stop.route_id)
            where (a.id is not null or r.id is not null) and p.sha256 is not null and p.erase_requested_at is null limit 20001
        ), totals as (
            select (select count(*) from routes)+(select count(*) from stops)+(select count(*) from details)+
                (select count(*) from attempts)+(select count(*) from cash)+(select count(*) from measurements)+
                (select count(*) from proofs)+(select count(*) from cash_checks)+(select count(*) from planning_times) total
        )
        select total,case when total<=20000 then jsonb_build_object(
            'schema_version','1.0','tenant_id',s.tenant_id,'company',s.name,'timezone',s.timezone,
            'from',s.start_day,'through',s.end_day,'generated_at',statement_timestamp(),
            'deliveries',(select coalesce(jsonb_agg(d order by d.delivery_date,d.id),'[]'::jsonb) from details d),
            'routes',(select coalesce(jsonb_agg(to_jsonb(r)-'tenant_id' order by r.route_date,r.series_id,r.version),'[]'::jsonb) from routes r),
            'stops',(select coalesce(jsonb_agg(o order by o.route_id,o.position),'[]'::jsonb) from stops o),
            'attempts',(select coalesce(jsonb_agg(a order by a.occurred_at,a.id),'[]'::jsonb) from attempts a),
            'cash',(select coalesce(jsonb_agg(c order by c.created_at,c.id),'[]'::jsonb) from cash c),
            'cash_verifications',(select coalesce(jsonb_agg(v order by v.verified_at,v.id),'[]'::jsonb) from cash_checks v),
            'measurements',(select coalesce(jsonb_agg(m order by m.route_id),'[]'::jsonb) from measurements m),
            'planning_times',(select coalesce(jsonb_agg(m order by m.plan_date,m.published_at,m.id),'[]'::jsonb) from planning_times m),
            'proofs',(select coalesce(jsonb_agg(jsonb_strip_nulls(to_jsonb(p)) order by p.attempt_id,p.reconciliation_event_id,p.id),'[]'::jsonb) from proofs p)
        )::text end bundle from totals cross join scope s
        """;
}
