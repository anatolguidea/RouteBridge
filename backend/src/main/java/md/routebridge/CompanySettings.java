package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Component
final class CompanySettings {
    private static final List<String> TIMEZONES = ZoneId.getAvailableZoneIds().stream()
        .filter(zone -> zone.contains("/") || zone.equals("UTC")).sorted().toList();
    private static final Set<String> SUPPORTED_TIMEZONES = Set.copyOf(TIMEZONES);
    private final Db db;

    record Values(String timezone, String language, boolean optionalOmissions, boolean requireCurrentCrm,
                  String evidencePolicy, String pickupEvidencePolicy, int version, int planningVersion) {
        Map<String, ?> response() {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("timezone", timezone);
            response.put("language", language);
            response.put("allow_optional_omissions", optionalOmissions);
            response.put("require_current_crm", requireCurrentCrm);
            response.put("evidence_policy", evidencePolicy);
            response.put("pickup_evidence_policy", pickupEvidencePolicy);
            response.put("version", version);
            response.put("planning_version", planningVersion);
            return response;
        }

        String evidencePolicyFor(String activity) {
            return "pickup".equals(activity) && pickupEvidencePolicy != null ? pickupEvidencePolicy : evidencePolicy;
        }

        boolean differsFromPlan(JsonNode snapshot) {
            return snapshot.path("planning_version").asInt(1) != planningVersion
                || (snapshot.hasNonNull("timezone") && !timezone.equals(snapshot.path("timezone").asText()));
        }
    }

    CompanySettings(Db db) {
        this.db = db;
    }

    Values current(UUID tenant) {
        var row = db.one("""
            select timezone,language,allow_optional_omissions,require_current_crm,evidence_policy,pickup_evidence_policy,
              settings_version,planning_version
            from tenants where id=?
            """, tenant);
        return new Values(row.get("timezone").toString(), row.get("language").toString(),
            (Boolean)row.get("allow_optional_omissions"), (Boolean)row.get("require_current_crm"),
            (String)row.get("evidence_policy"), (String)row.get("pickup_evidence_policy"),
            ((Number)row.get("settings_version")).intValue(), ((Number)row.get("planning_version")).intValue());
    }

    Map<String, ?> configuration(UUID tenant) {
        return Map.of("settings", current(tenant).response(), "timezones", TIMEZONES);
    }

    Values update(Identity.Actor actor, String version, JsonNode body) {
        String timezone = Problem.text(body, "timezone", 100);
        if (!SUPPORTED_TIMEZONES.contains(timezone)) throw Problem.bad("INVALID_COMPANY_TIMEZONE");
        String language = Problem.text(body, "language", 2);
        if (!Set.of("ro", "ru").contains(language)) throw Problem.bad("INVALID_COMPANY_LANGUAGE");
        if (!body.path("allow_optional_omissions").isBoolean() || !body.path("require_current_crm").isBoolean())
            throw Problem.bad("INVALID_COMPANY_POLICY");
        boolean omissions = body.path("allow_optional_omissions").booleanValue();
        boolean crm = body.path("require_current_crm").booleanValue();
        return db.locked(actor.tenant(), () -> {
            var before = current(actor.tenant());
            Operations.checkVersion(before.version(), version);
            String evidence = body.has("evidence_policy")
                ? readEvidencePolicy(body, "evidence_policy") : before.evidencePolicy();
            String pickupEvidence = before.pickupEvidencePolicy();
            if (body.has("pickup_evidence_policy")) {
                pickupEvidence = body.get("pickup_evidence_policy").isNull()
                    ? null : readEvidencePolicy(body, "pickup_evidence_policy");
            }
            boolean recalculate = !before.timezone().equals(timezone) || before.optionalOmissions() != omissions;
            if (!recalculate && before.language().equals(language) && before.requireCurrentCrm() == crm
                && before.evidencePolicy().equals(evidence) && Objects.equals(before.pickupEvidencePolicy(), pickupEvidence)) return before;

            int planningVersion = before.planningVersion() + (recalculate ? 1 : 0);
            db.run("""
                update tenants set timezone=?,language=?,allow_optional_omissions=?,require_current_crm=?,evidence_policy=?,pickup_evidence_policy=?,
                  settings_version=settings_version+1,planning_version=? where id=?
                """, timezone, language, omissions, crm, evidence, pickupEvidence, planningVersion, actor.tenant());
            var after = new Values(timezone, language, omissions, crm, evidence, pickupEvidence, before.version()+1, planningVersion);
            db.audit(actor.tenant(), actor.user(), "COMPANY_SETTINGS_CHANGED", actor.tenant(),
                Map.of("previous", before.response(), "current", after.response()));
            return after;
        });
    }

    private static String readEvidencePolicy(JsonNode body, String field) {
        String policy = Problem.text(body, field, 24);
        if (!DeliveryConfirmation.POLICIES.contains(policy)) throw Problem.bad("INVALID_EVIDENCE_POLICY");
        return policy;
    }
}

@RestController
@RequestMapping("/v1/company/settings")
final class CompanySettingsApi {
    private final Identity identity;
    private final CompanySettings settings;

    CompanySettingsApi(Identity identity, CompanySettings settings) {
        this.identity = identity;
        this.settings = settings;
    }

    @GetMapping
    Map<String, ?> get(Principal principal, HttpServletRequest request) {
        var actor = identity.current(principal, request);
        actor.require("OWNER", "ADMIN");
        return settings.configuration(actor.tenant());
    }

    @PutMapping
    Map<String, ?> update(Principal principal, HttpServletRequest request, @RequestHeader("If-Match") String version,
                          @RequestBody JsonNode body) {
        var actor = identity.current(principal, request);
        actor.require("OWNER", "ADMIN");
        return settings.update(actor, version, body).response();
    }
}
