package md.routebridge;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

@Component
final class TechnicalBudget {
    enum Resource {
        IMPORT_ROWS(3600), FILE_PREVIEWS(3600), GEOCODER_REQUESTS(60), PLANNING_REQUESTS(600);

        final int seconds;
        Resource(int seconds) { this.seconds=seconds; }
    }

    private final Db db;
    private final Map<Resource,Integer> limits;

    TechnicalBudget(Db db,@Value("${RB_IMPORT_ROWS_PER_HOUR:30000}") int imports,
                     @Value("${RB_FILE_PREVIEWS_PER_HOUR:60}") int previews,
                     @Value("${RB_GEOCODER_REQUESTS_PER_MINUTE:60}") int geo,
                     @Value("${RB_PLANNING_REQUESTS_PER_10_MINUTES:30}") int planning) {
        this.db=db;
        limits=Map.of(Resource.IMPORT_ROWS,imports,Resource.FILE_PREVIEWS,previews,
            Resource.GEOCODER_REQUESTS,geo,Resource.PLANNING_REQUESTS,planning);
        if (limits.values().stream().anyMatch(value->value<1)) throw new IllegalArgumentException("Technical quotas must be positive");
    }

    void consume(UUID tenant,Resource resource,int amount) {
        int limit=limits.get(resource);
        if (amount<=limit && db.run("""
            insert into technical_usage as usage(tenant_id,resource,window_start,used)
            values(?,?,date_bin(cast(? as int)*interval '1 second',statement_timestamp(),timestamptz '1970-01-01 00:00:00+00'),?)
            on conflict(tenant_id,resource) do update
            set window_start=greatest(usage.window_start,excluded.window_start),
                used=case when usage.window_start<excluded.window_start then excluded.used else usage.used+excluded.used end
            where usage.window_start<excluded.window_start or usage.used+excluded.used<=?
            """,tenant,resource.name(),resource.seconds,amount,limit)==1) return;

        var state=current(tenant,resource);
        int retry=amount<=limit && state.used()+amount<=limit?1:state.retryAfter();
        throw new Problem(429,"TECHNICAL_LIMIT_REACHED",Map.of("resource",resource.name(),"used",state.used(),
            "limit",limit,"requested",amount,"reset_at",state.resetAt(),"retry_after",retry));
    }

    private record State(long used,String resetAt,int retryAfter) {}

    private State current(UUID tenant,Resource resource) {
        var row=db.one("""
            with clock as (select cast(? as int)*interval '1 second' step,statement_timestamp() as instant),
            bucket as (select date_bin(step,instant,timestamptz '1970-01-01 00:00:00+00') window_start,step,instant from clock)
            select coalesce(u.used,0) used,b.window_start+b.step reset_at,
                greatest(1,ceil(extract(epoch from b.window_start+b.step-b.instant)))::int retry_after
            from bucket b left join technical_usage u on u.tenant_id=? and u.resource=? and u.window_start=b.window_start
            """,resource.seconds,tenant,resource.name());
        return new State(((Number)row.get("used")).longValue(),Db.instant(row.get("reset_at")).toString(),
            ((Number)row.get("retry_after")).intValue());
    }

    Map<String,?> report(UUID tenant) {
        return Map.of("items",Arrays.stream(Resource.values()).map(resource->{
            var state=current(tenant,resource);
            return Map.of("resource",resource.name(),"used",state.used(),"limit",limits.get(resource),
                "reset_at",state.resetAt());
        }).toList());
    }
}

@RestController
final class TechnicalUsageApi {
    private final Identity identity;
    private final TechnicalBudget budget;

    TechnicalUsageApi(Identity identity,TechnicalBudget budget) { this.identity=identity;this.budget=budget; }

    @GetMapping("/v1/technical-usage") Map<String,?> usage(Principal principal,HttpServletRequest request) {
        var actor=identity.current(principal,request);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return budget.report(actor.tenant());
    }
}
