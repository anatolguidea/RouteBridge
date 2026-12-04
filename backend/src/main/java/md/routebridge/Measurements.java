package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
final class Measurements {
    private final Db db;
    private final Identity identity;
    Measurements(Db db,Identity identity) { this.db=db;this.identity=identity; }

    @PutMapping("/v1/dispatch/routes/{id}/measurement")
    Map<String,Object> record(Principal p,HttpServletRequest req,@PathVariable UUID id,
        @RequestHeader("If-Match") String version,@RequestBody JsonNode body) {
        var actor=identity.current(p,req);actor.require("OWNER","ADMIN","DISPATCHER");
        String source=Problem.text(body,"source",24);
        if (!Set.of("ODOMETER","TELEMATICS","MANUAL_LOG").contains(source)) throw Problem.bad("INVALID_MEASUREMENT_SOURCE");
        long distance=Problem.integer(body,"distance_meters",0,10_000_000L);
        long duration=Problem.integer(body,"duration_seconds",0,172_800);
        Long cost=Imports.number(body,"cost_minor",100_000_000_000L);
        String reference=Problem.text(body,"reference",300);
        return db.locked(actor.tenant(),()->{
            db.one("select id from route_versions where id=? and tenant_id=? and state='completed'",id,actor.tenant());
            var previous=db.optional("select version,distance_meters,duration_seconds,cost_minor,source,reference from route_measurements where tenant_id=? and route_id=?",
                actor.tenant(),id);
            int current=previous.map(row->((Number)row.get("version")).intValue()).orElse(0);
            Operations.checkVersion(current,version);
            db.run("""
                insert into route_measurements(tenant_id,route_id,actor_id,distance_meters,duration_seconds,cost_minor,source,reference)
                values(?,?,?,?,?,?,?,?)
                on conflict(tenant_id,route_id) do update set version=route_measurements.version+1,actor_id=excluded.actor_id,
                  distance_meters=excluded.distance_meters,duration_seconds=excluded.duration_seconds,
                  cost_minor=excluded.cost_minor,source=excluded.source,reference=excluded.reference,updated_at=now()
                """,actor.tenant(),id,actor.user(),distance,duration,cost,source,reference);
            db.audit(actor.tenant(),actor.user(),"ROUTE_MEASUREMENT",id,Map.of("version",current+1,"source",source));
            return Map.of("id",id,"version",current+1);
        });
    }
}
