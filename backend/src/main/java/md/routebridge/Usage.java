package md.routebridge;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;

@RestController
final class Usage {
    private final Db db;
    private final Identity identity;
    Usage(Db db,Identity identity) { this.db=db;this.identity=identity; }

    @GetMapping("/v1/usage")
    Map<String,Object> get(Principal p,HttpServletRequest req,@RequestParam(required=false) String month) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","FINANCE");
        YearMonth period;
        try { period=month==null?YearMonth.now(actor.zone()):YearMonth.parse(month); }
        catch (DateTimeParseException error) { throw Problem.bad("INVALID_MONTH"); }
        var result=limits(db,actor.tenant());
        result.put("month",period.toString());
        result.put("vehicles_used",vehicles(db,actor.tenant()));
        result.put("deliveries_used",publishedDeliveries(db,actor.tenant(),period).size());
        return result;
    }

    static long vehicles(Db db,UUID tenant) {
        return ((Number)db.one("select count(*) n from vehicles where tenant_id=? and active",tenant).get("n")).longValue();
    }

    static void requireVehicleSlot(Db db,UUID tenant) {
        Object limit=activeLimits(db,tenant).get("active_vehicles");
        if (limit instanceof Number max) {
            long used=vehicles(db,tenant);
            if (used>=max.longValue()) throw exceeded("ACTIVE_VEHICLE_LIMIT",used,max);
        }
    }

    static void requirePlanningSlot(Db db,UUID tenant,LocalDate date,Collection<UUID> candidate) {
        var current=activeLimits(db,tenant);
        if (current.get("active_vehicles") instanceof Number max) {
            long used=vehicles(db,tenant);
            if (used>max.longValue()) throw exceeded("ACTIVE_VEHICLE_LIMIT",used,max);
        }
        Object limit=current.get("monthly_deliveries");
        if (!(limit instanceof Number max)) return;
        var used=publishedDeliveries(db,tenant,YearMonth.from(date));
        int published=used.size();
        used.addAll(candidate);
        if (used.size()>max.longValue()) throw exceeded("MONTHLY_DELIVERY_LIMIT",published,max);
    }

    private static Problem exceeded(String code,long used,Number limit) {
        return new Problem(409,code,Map.of("used",used,"limit",limit.longValue()));
    }

    private static Set<UUID> publishedDeliveries(Db db,UUID tenant,YearMonth month) {
        var used=new HashSet<UUID>();
        db.rows("""
            select distinct s.delivery_id from route_stops s join route_versions r on (r.tenant_id,r.id)=(s.tenant_id,s.route_id)
            where s.tenant_id=? and r.route_date>=? and r.route_date<?
            """,tenant,month.atDay(1),month.plusMonths(1).atDay(1)).forEach(row->used.add((UUID)row.get("delivery_id")));
        return used;
    }

    private static Map<String,Object> limits(Db db,UUID tenant) {
        var today=LocalDate.now(ZoneId.of(db.one("select timezone from tenants where id=?",tenant).get("timezone").toString()));
        return new LinkedHashMap<>(db.one("""
            with context as (select cast(? as uuid) tenant_id, cast(? as date) today),
            periods as (
                select s.*, case when today between starts_on and expires_on then 'ACTIVE'
                    when today < starts_on then 'SCHEDULED' else 'EXPIRED' end status
                from subscriptions s join context c using (tenant_id) where s.voided_at is null
                order by case when today between starts_on and expires_on then 0 when today < starts_on then 1 else 2 end,
                    case when today < starts_on then starts_on end, expires_on desc
                limit 1
            ), managed as (
                select exists(select 1 from subscriptions s join context c using (tenant_id)) value
            )
            select coalesce(p.status,case when m.value then 'INACTIVE' else 'PILOT' end) subscription_status,
                case when m.value then p.plan_name else coalesce(l.plan_name,'Pilot') end plan_name,
                p.invoice_reference,to_char(p.starts_on,'YYYY-MM-DD') starts_on,to_char(p.expires_on,'YYYY-MM-DD') expires_on,
                case when m.value then p.monthly_deliveries else l.monthly_deliveries end monthly_deliveries,
                case when m.value then p.active_vehicles else l.active_vehicles end active_vehicles
            from context c cross join managed m left join periods p on true
              left join tenant_limits l on l.tenant_id=c.tenant_id
            """,tenant,today));
    }

    private static Map<String,Object> activeLimits(Db db,UUID tenant) {
        var current=limits(db,tenant);
        if (!Set.of("PILOT","ACTIVE").contains(current.get("subscription_status")))
            throw Problem.conflict("SUBSCRIPTION_NOT_ACTIVE");
        return current;
    }
}
