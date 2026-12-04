package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

@RestController
@RequestMapping("/v1")
final class Reports {
    private static final List<String> PILOT_COLUMNS=List.of(
        "date","days","published_days","used_days","published_plans","planned_routes","loaded_routes","planned_stops",
        "estimated_routes","planned_meters","planned_meters_per_stop","attempts","successful_attempts","success_ratio",
        "distance_routes","measured_meters","distance_delivered","measured_meters_per_delivery",
        "cost_routes","measured_cost_minor","cost_delivered","cost_minor_per_delivery");
    private static final String LEDGER_MOVEMENTS="""
        select count(*) ledger_revision,
               coalesce(sum(e.amount_minor) filter(where e.type='CORRECTION'),0)::bigint corrections,
               coalesce(sum(e.amount_minor) filter(where e.type='HANDED_OVER'),0)::bigint handed_over_minor
        from cash_transactions e
        """;
    private final Db db;
    private final Identity identity;
    Reports(Db db,Identity identity) { this.db=db;this.identity=identity; }

    @GetMapping("/overview") Map<String,?> overview(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=identity.current(p,req);
        a.require("OWNER","ADMIN","DISPATCHER","FINANCE");
        var day=Problem.date(date);
        var count=db.one("""
            select count(*) total,count(*) filter(where eligibility_state='ready' and execution_state='pending'
                     and not exists(select 1 from route_stops s where s.tenant_id=d.tenant_id and s.delivery_id=d.id and s.active)) ready,
                   count(*) filter(where eligibility_state='blocked') blocked,
                   count(*) filter(where execution_state='delivered') delivered,
                   count(*) filter(where execution_state in ('failed','rescheduled')) failed
            from deliveries d where tenant_id=? and delivery_date=?
            """,a.tenant(),day);
        var routes=db.one("""
            select count(*) routes,count(*) filter(where accepted_at is not null) accepted,
                   count(*) filter(where downloaded_at is not null) downloaded,
                   coalesce(sum((estimate->>'distance_meters')::bigint),0) distance_meters
            from route_versions where tenant_id=? and route_date=? and state<>'withdrawn'
            """,a.tenant(),day);
        var pending=db.one("""
            select count(*) pending from outbox where tenant_id=? and state='PENDING'
            """,a.tenant());
        return Map.of("deliveries",count,"routes",routes,"sync",pending);
    }

    @GetMapping("/reports/delivery-costs") Map<String,?> report(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=reporter(p,req);
        return report(a.tenant(),Problem.date(date));
    }

    @GetMapping("/reports/pilot-indicators")
    ResponseEntity<Map<String,Object>> pilotIndicators(Principal p,HttpServletRequest req,@RequestParam String from,
        @RequestParam String through) {
        var actor=reporter(p,req);
        var rows=pilotRows(actor.tenant(),from,through);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("from",from,"through",through,
            "currency","MDL","totals",rows.getLast(),"days",rows.subList(0,rows.size()-1)));
    }

    @GetMapping(value="/reports/pilot-indicators.csv",produces="text/csv")
    ResponseEntity<String> pilotCsv(Principal p,HttpServletRequest req,@RequestParam String from,@RequestParam String through) {
        var actor=reporter(p,req);
        var rows=pilotRows(actor.tenant(),from,through);
        var csv=new StringBuilder("scope,currency,").append(String.join(",",PILOT_COLUMNS)).append("\r\n");
        for (var row:rows) {
            csv.append(row.get("date")==null?"TOTAL,MDL":"DAY,MDL");
            for (String column:PILOT_COLUMNS) {
                Object value=row.get(column);
                csv.append(',').append(csvValue(value,value instanceof Number));
            }
            csv.append("\r\n");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=routebridge-indicatori.csv")
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8")).body(csv.toString());
    }

    private List<Map<String,Object>> pilotRows(UUID tenant,String from,String through) {
        LocalDate start=Problem.date(from),end=Problem.date(through);
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start,end)>30) throw Problem.bad("INVALID_PILOT_REPORT_PERIOD");
        return db.rows("""
            with scope as (
                select cast(? as uuid) tenant_id,cast(? as date) first_day,cast(? as date) last_day
            ), days as (
                select p.first_day+n date from scope p cross join generate_series(0,p.last_day-p.first_day) n
            ), publications as (
                select j.plan_date,count(*) published_plans
                from scope p join planning_jobs j on j.tenant_id=p.tenant_id
                where j.plan_date between p.first_day and p.last_day and j.published_at is not null
                group by j.plan_date
            ), routes as (
                select r.tenant_id,r.id,r.route_date,r.loaded_at,(r.estimate->>'distance_meters')::bigint planned_meters,
                    m.distance_meters measured_meters,m.cost_minor
                from scope p join route_versions r on r.tenant_id=p.tenant_id
                left join route_measurements m on (m.tenant_id,m.route_id)=(r.tenant_id,r.id) and r.state='completed'
                where r.route_date between p.first_day and p.last_day and r.state<>'withdrawn'
            ), stops as (
                select r.tenant_id,r.id route_id,count(distinct s.id) planned_stops,count(a.id) attempts,
                    count(a.id) filter(where a.outcome='delivered') successful_attempts
                from routes r join route_stops s on (s.tenant_id,s.route_id)=(r.tenant_id,r.id)
                left join delivery_attempts a on (a.tenant_id,a.stop_id)=(s.tenant_id,s.id)
                group by r.tenant_id,r.id
            ), route_days as (
                select r.route_date,count(*) planned_routes,count(r.loaded_at) loaded_routes,
                    sum(s.planned_stops) planned_stops,count(r.planned_meters) estimated_routes,sum(r.planned_meters) planned_meters,
                    sum(s.attempts) attempts,sum(s.successful_attempts) successful_attempts,
                    count(r.measured_meters) distance_routes,sum(r.measured_meters) measured_meters,
                    sum(s.successful_attempts) filter(where r.measured_meters is not null) distance_delivered,
                    count(r.cost_minor) cost_routes,sum(r.cost_minor) measured_cost_minor,
                    sum(s.successful_attempts) filter(where r.cost_minor is not null) cost_delivered
                from routes r left join stops s on (s.tenant_id,s.route_id)=(r.tenant_id,r.id)
                group by r.route_date
            ), summary as (
                select d.date,count(*) days,count(*) filter(where p.published_plans>0) published_days,
                    count(*) filter(where r.loaded_routes>0 and p.published_plans>0) used_days,
                    coalesce(sum(p.published_plans),0) published_plans,
                    coalesce(sum(r.planned_routes),0) planned_routes,coalesce(sum(r.loaded_routes),0) loaded_routes,
                    coalesce(sum(r.planned_stops),0) planned_stops,coalesce(sum(r.estimated_routes),0) estimated_routes,
                    sum(r.planned_meters) planned_meters,coalesce(sum(r.attempts),0) attempts,
                    coalesce(sum(r.successful_attempts),0) successful_attempts,
                    coalesce(sum(r.distance_routes),0) distance_routes,sum(r.measured_meters) measured_meters,
                    coalesce(sum(r.distance_delivered),0) distance_delivered,
                    coalesce(sum(r.cost_routes),0) cost_routes,sum(r.measured_cost_minor) measured_cost_minor,
                    coalesce(sum(r.cost_delivered),0) cost_delivered
                from days d
                left join publications p on p.plan_date=d.date
                left join route_days r on r.route_date=d.date
                group by grouping sets ((d.date),())
            )
            select *,case when estimated_routes=planned_routes then round(planned_meters/nullif(planned_stops,0),3) end planned_meters_per_stop,
                round(successful_attempts/nullif(attempts,0),6) success_ratio,
                round(measured_meters/nullif(distance_delivered,0),3) measured_meters_per_delivery,
                round(measured_cost_minor/nullif(cost_delivered,0),4) cost_minor_per_delivery
            from summary order by date nulls last
            """,tenant,start,end);
    }

    @GetMapping("/reports/planning-time") Map<String,?> planningTime(Principal p,HttpServletRequest req,@RequestParam String date) {
        var actor=reporter(p,req);
        LocalDate day=Problem.date(date);
        var items=db.rows("""
            select p.id plan_id,p.published_at,s.started_at,
              p.snapshot->>'timezone' timezone,coalesce(jsonb_typeof(p.snapshot->'replacement')='object',false) revision,
              (extract(epoch from (p.published_at-s.started_at))*1000)::bigint duration_ms
            from planning_jobs p
            left join planning_time_sessions s on (s.tenant_id,s.published_plan_id)=(p.tenant_id,p.id)
            where p.tenant_id=? and p.plan_date=? and p.published_at is not null
            order by p.published_at,p.id
            """,actor.tenant(),day);
        var durations=items.stream().map(row->row.get("duration_ms")).filter(Objects::nonNull)
            .mapToLong(value->((Number)value).longValue()).summaryStatistics();
        var result=new LinkedHashMap<String,Object>();
        result.put("date",day.toString());result.put("items",items);
        result.put("published_count",items.size());result.put("measured_count",durations.getCount());
        result.put("average_ms",durations.getCount()==0?null:Math.round(durations.getAverage()));
        return result;
    }

    @GetMapping("/reports/punctuality") Map<String,?> punctuality(Principal p,HttpServletRequest req,@RequestParam String date) {
        var actor=reporter(p,req);
        LocalDate day=Problem.date(date);
        return db.one("""
            select count(*) delivered_count,count(*) filter(where status in ('ON_TIME','EARLY','LATE')) measured_count,
                count(*) filter(where status='ON_TIME') on_time_count,count(*) filter(where status='EARLY') early_count,
                count(*) filter(where status='LATE') late_count,count(*) filter(where status='MISSING_START') missing_start_count,
                count(*) filter(where status='MISSING_WINDOW') missing_window_count,
                count(*) filter(where status='UNRELIABLE_TIME') unreliable_time_count
            from delivery_punctuality where tenant_id=? and route_date=?
            """,actor.tenant(),day);
    }

    private Map<String,Object> report(UUID tenant,LocalDate day) {
        var estimate=db.one("""
            select coalesce(sum((estimate->>'distance_meters')::bigint),0) distance_meters,
                   coalesce(sum((estimate->>'duration_seconds')::bigint),0) duration_seconds,
                   coalesce(sum((estimate->>'cost_scaled')::bigint),0) scaled_cost,count(*) routes,
                   min(estimate->>'matrix_version') source
            from route_versions where tenant_id=? and route_date=? and state<>'withdrawn'
            """,tenant,day);
        estimate.put("cost_scale",3000);
        estimate.put("currency","MDL");
        var execution=db.one("""
            select count(a.id) attempts,count(a.id) filter(where a.outcome='delivered') delivered,
              count(a.id) filter(where a.outcome='failed') failed,
              count(a.id) filter(where a.outcome='rescheduled') rescheduled
            from delivery_attempts a join route_stops s on (s.tenant_id,s.id)=(a.tenant_id,a.stop_id)
            join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
            where a.tenant_id=? and r.route_date=?
            """,tenant,day);
        var cash=db.rows("""
            select c.id,c.delivery_id,c.parent_id,c.amount_minor,c.currency,c.type,c.reason,c.created_at,
              o.external_id,u.name actor,coalesce(c.payment_method,parent.payment_method) payment_method,
              case when c.type='COLLECTED' then case when recon.event_id is null then c.amount_minor else recon.due_minor end end due_minor,
              case when c.type='COLLECTED' then case when recon.event_id is null then c.currency else recon.due_currency end end due_currency,
              movement.ledger_revision,c.amount_minor+movement.corrections collected_minor,movement.handed_over_minor,
              checked.id verification_id,checked.ledger_revision verified_revision,checked.verified_at,checked.note verification_note,
              checked.collected_minor verified_collected_minor,checked.handed_over_minor verified_handed_over_minor,reviewer.name verified_by
            from cash_transactions c join deliveries d on (d.tenant_id,d.id)=(c.tenant_id,c.delivery_id)
            join orders o on (o.tenant_id,o.id)=(d.tenant_id,d.order_id)
            join delivery_attempts a on (a.tenant_id,a.id)=(c.tenant_id,c.attempt_id)
            join route_stops s on (s.tenant_id,s.id)=(a.tenant_id,a.stop_id)
            join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
            join users u on u.id=c.actor_id
            left join cash_transactions parent on (parent.tenant_id,parent.id)=(c.tenant_id,c.parent_id)
            left join reconciliation_applications recon on (recon.tenant_id,recon.event_id)=(a.tenant_id,a.event_id)
            left join lateral (
                %s
                where e.tenant_id=c.tenant_id and e.parent_id=c.id and c.type='COLLECTED'
            ) movement on c.type='COLLECTED'
            left join lateral (
                select id,ledger_revision,verified_at,note,collected_minor,handed_over_minor,actor_id
                from cash_verifications v where v.tenant_id=c.tenant_id and v.collected_id=c.id and c.type='COLLECTED'
                order by v.ledger_revision desc limit 1
            ) checked on c.type='COLLECTED'
            left join users reviewer on reviewer.id=checked.actor_id
            where c.tenant_id=? and r.route_date=? order by c.created_at,c.id
            """.formatted(LEDGER_MOVEMENTS),tenant,day);
        var observed=db.one("""
            select count(m.route_id) routes,sum(m.distance_meters) distance_meters,sum(m.duration_seconds) duration_seconds,
              sum(m.cost_minor) cost_minor,count(m.cost_minor) routes_with_cost,
              sum((r.estimate->>'distance_meters')::bigint) matched_estimated_meters
            from route_measurements m join route_versions r on (r.tenant_id,r.id)=(m.tenant_id,m.route_id)
            where r.tenant_id=? and r.route_date=? and r.state='completed'
            """,tenant,day);
        return Map.of("date",day.toString(),"estimated",estimate,"execution",execution,"cash",cash,"observed",observed);
    }

    @GetMapping(value="/reports/cash.csv",produces="text/csv")
    ResponseEntity<String> csv(Principal p,HttpServletRequest req,@RequestParam String date) {
        var a=reporter(p,req);
        var columns=List.of("external_id","type","amount_minor","currency","actor","reason","created_at","payment_method",
            "ledger_revision","collected_minor","handed_over_minor","verified_revision","verified_collected_minor",
            "verified_handed_over_minor","verified_by","verified_at","verification_note");
        StringBuilder csv=new StringBuilder(String.join(",",columns)).append("\r\n");
        @SuppressWarnings("unchecked") var rows=(List<Map<String,Object>>)report(a.tenant(),Problem.date(date)).get("cash");
        for (var row:rows) csv.append(columns.stream().map(column->csvValue(row.get(column),row.get(column) instanceof Number))
            .collect(java.util.stream.Collectors.joining(","))).append("\r\n");
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename=routebridge-cash.csv")
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8")).body(csv.toString());
    }

    @PostMapping("/cash/{id}/entries") Map<String,?> cash(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        var a=reporter(p,req);
        a.require("OWNER","FINANCE");
        Jobs.requireKey(key);
        String kind=Problem.text(body,"type",25);
        if (!Set.of("HANDED_OVER","CORRECTION").contains(kind)) throw Problem.bad("INVALID_CASH_TYPE");
        String reason=Problem.text(body,"reason",300);
        long amount=Problem.integer(body,"amount_minor",kind.equals("HANDED_OVER")?1:-100_000_000_000L,100_000_000_000L);
        if (amount==0) throw Problem.bad("INVALID_AMOUNT_MINOR");
        UUID entry=UUID.nameUUIDFromBytes((a.tenant()+":"+id+":"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return db.locked(a.tenant(),()->{
            var prior=db.optional("select id,type,reason,amount_minor from cash_transactions where tenant_id=? and id=?",a.tenant(),entry);
            if (prior.isPresent()) {
                var old=prior.get();
                if (!kind.equals(old.get("type")) || !reason.equals(old.get("reason")) || amount!=((Number)old.get("amount_minor")).longValue())
                    throw Problem.conflict("IDEMPOTENCY_CONFLICT");
                return Map.of("id",entry);
            }
            var parent=collection(a.tenant(),id);
            if (kind.equals("HANDED_OVER") && Set.of("CARD","TRANSFER").contains(Objects.toString(parent.get("payment_method"),"")))
                throw Problem.conflict("CASH_HANDOVER_REQUIRES_CASH");
            var balances=movements(a.tenant(),id);
            long remaining=number(parent,"amount_minor")+number(balances,"corrections")-number(balances,"handed_over_minor");
            if (kind.equals("HANDED_OVER") && amount>remaining || kind.equals("CORRECTION") && remaining+amount<0)
                throw Problem.conflict("CASH_BALANCE_EXCEEDED");
            db.run("""
                insert into cash_transactions(tenant_id,id,delivery_id,attempt_id,parent_id,actor_id,amount_minor,currency,type,reason)
                values(?,?,?,?,?,?,?,?,?,?)
                """,a.tenant(),entry,parent.get("delivery_id"),parent.get("attempt_id"),id,a.user(),amount,parent.get("currency"),kind,reason);
            db.audit(a.tenant(),a.user(),"CASH_"+kind,entry,Map.of("parent_id",id));
            return Map.of("id",entry);
        });
    }

    @PostMapping("/cash/{id}/verifications") Map<String,?> verifyCash(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode body) {
        var actor=reporter(p,req);
        Jobs.requireKey(key);
        long version=Problem.integer(body,"ledger_revision",0,Integer.MAX_VALUE);
        long collected=Problem.integer(body,"collected_minor",0,Long.MAX_VALUE);
        long handed=Problem.integer(body,"handed_over_minor",0,Long.MAX_VALUE);
        String note=Problem.text(body,"note",300);
        UUID tenant=actor.tenant();
        UUID verification=UUID.nameUUIDFromBytes((tenant+":"+id+":"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return db.locked(tenant,()->{
            var prior=db.optional("""
                select ledger_revision,collected_minor,handed_over_minor,note
                from cash_verifications where tenant_id=? and id=?
                """,tenant,verification);
            if (prior.isPresent()) {
                var saved=prior.get();
                if (version!=number(saved,"ledger_revision") || collected!=number(saved,"collected_minor")
                    || handed!=number(saved,"handed_over_minor") || !note.equals(saved.get("note")))
                    throw Problem.conflict("IDEMPOTENCY_CONFLICT");
                return Map.of("id",verification);
            }
            var parent=collection(tenant,id);
            var balances=movements(tenant,id);
            if (version!=number(balances,"ledger_revision") || collected!=number(parent,"amount_minor")+number(balances,"corrections")
                || handed!=number(balances,"handed_over_minor"))
                throw Problem.conflict("CASH_LEDGER_CHANGED");
            if (db.optional("select id from cash_verifications where tenant_id=? and collected_id=? and ledger_revision=?",
                tenant,id,version).isPresent()) throw Problem.conflict("CASH_ALREADY_VERIFIED");
            db.run("""
                insert into cash_verifications(tenant_id,id,collected_id,ledger_revision,collected_minor,handed_over_minor,actor_id,note)
                values(?,?,?,?,?,?,?,?)
                """,tenant,verification,id,version,collected,handed,actor.user(),note);
            db.audit(tenant,actor.user(),"CASH_VERIFIED",verification,Map.of("collected_id",id,"ledger_revision",version));
            return Map.of("id",verification);
        });
    }

    private Map<String,Object> collection(UUID tenant,UUID id) {
        return db.one("""
            select attempt_id,delivery_id,currency,amount_minor,payment_method
            from cash_transactions where tenant_id=? and id=? and type='COLLECTED'
            """,tenant,id);
    }

    private Map<String,Object> movements(UUID tenant,UUID id) {
        return db.one(LEDGER_MOVEMENTS+" where e.tenant_id=? and e.parent_id=?",tenant,id);
    }

    private static long number(Map<String,Object> row,String field) { return ((Number)row.get(field)).longValue(); }

    private Identity.Actor reporter(Principal p,HttpServletRequest req) {
        var a=identity.current(p,req);
        a.require("OWNER","ADMIN","DISPATCHER","FINANCE");
        return a;
    }
    private String csvValue(Object value,boolean numeric) {
        String text=Objects.toString(value,"");
        if (!numeric && !text.isBlank() && "=+-@\t\r\n".indexOf(text.stripLeading().isEmpty()?' ':text.stripLeading().charAt(0))>=0)
            text="'"+text;
        return "\""+text.replace("\"","\"\"")+"\"";
    }
}
