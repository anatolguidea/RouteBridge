package md.routebridge;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
final class SourceHealth {
    private static final String ACTIVE_SOURCES = """
        select c.tenant_id,c.id,c.name,c.provider,c.last_success_at,
          case
            when c.status in ('REAUTH_REQUIRED','PERMISSION_LOST','SUBSCRIPTION_EXPIRED') then c.status
            when c.last_success_at is null or m.created_at > c.last_success_at
                 or c.checked_at > c.last_success_at then 'AWAITING_SYNC'
            when c.last_success_at <= statement_timestamp() - (? * interval '1 minute') then 'STALE'
            when c.status='DEGRADED' then c.status
            else 'CURRENT'
          end state
        from connections c
        join lateral (
          select created_at from mapping_versions m
          where m.tenant_id=c.tenant_id and m.connection_id=c.id
          order by version desc limit 1
        ) m on true
        where c.provider in ('BITRIX24','AMOCRM','KOMMO') and c.status<>'DISABLED'
        """;

    private final Db db;
    private final int staleMinutes;

    SourceHealth(Db db, @Value("${routebridge.poll-minutes}") int pollMinutes,
                 @Value("${routebridge.crm-stale-minutes}") int configuredStaleMinutes) {
        this.db = db;
        this.staleMinutes = Math.max(Math.clamp(configuredStaleMinutes, 1, 2880),
            2 * Math.clamp(pollMinutes, 1, 1440));
    }

    List<Map<String, Object>> forTenant(UUID tenant) {
        return db.rows("""
            select id,name,provider,last_success_at,state from (
            """ + ACTIVE_SOURCES + """
            and c.tenant_id=?
            ) s order by name,id
            """, staleMinutes, tenant);
    }

    List<Map<String, Object>> countsByState() {
        return db.rows("""
            select state,count(*) total from (
            """ + ACTIVE_SOURCES + """
            ) s group by state
            """, staleMinutes);
    }

    static boolean outOfDate(List<Map<String, Object>> sources) {
        return sources.stream().anyMatch(source -> !"CURRENT".equals(source.get("state")));
    }

    int staleMinutes() {
        return staleMinutes;
    }
}

@RestController
final class SourceHealthApi {
    private final Identity identity;
    private final SourceHealth sources;
    private final CompanySettings settings;

    SourceHealthApi(Identity identity, SourceHealth sources, CompanySettings settings) {
        this.identity = identity;
        this.sources = sources;
        this.settings = settings;
    }

    @GetMapping("/v1/source-freshness")
    Map<String, ?> freshness(Principal principal, HttpServletRequest request) {
        var actor = identity.current(principal, request);
        actor.require("OWNER", "ADMIN", "DISPATCHER");
        boolean required = settings.current(actor.tenant()).requireCurrentCrm();
        var report = sources.forTenant(actor.tenant());
        return Map.of("stale_after_minutes", sources.staleMinutes(), "items", report, "require_current_crm", required,
            "publication_blocked", required && SourceHealth.outOfDate(report));
    }
}
