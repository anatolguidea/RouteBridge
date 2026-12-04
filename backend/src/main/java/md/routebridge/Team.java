package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/v1")
final class Team {
    private static final Set<String> ROLES = Set.of("ADMIN","DISPATCHER","DRIVER","FINANCE");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String OPEN_INVITATION = """
        select i.tenant_id,i.id,i.email,i.role,i.expires_at,t.name company,
               u.id account_id,coalesce(u.active,false) account_active
        from membership_invitations i join tenants t on t.id=i.tenant_id
        left join users u on u.email=i.email
        where i.token_hash=? and i.revoked_at is null and i.accepted_at is null and i.expires_at>statement_timestamp()
        """;

    private final Db db;
    private final Identity identity;
    private final Mfa mfa;
    private final PasswordEncoder passwords;

    Team(Db db, Identity identity, Mfa mfa, PasswordEncoder passwords) {
        this.db = db;
        this.identity = identity;
        this.mfa = mfa;
        this.passwords = passwords;
    }

    @GetMapping("/members/invitations")
    Map<String, ?> invitations(Principal principal, HttpServletRequest request) {
        var owner = owner(principal, request);
        return Map.of("items", db.rows("""
            select id,email,role,created_at,expires_at,
                   case when accepted_at is not null then 'ACCEPTED'
                        when revoked_at is not null then 'REVOKED'
                        when expires_at<=now() then 'EXPIRED' else 'PENDING' end state
            from membership_invitations where tenant_id=? order by created_at desc,id limit 100
            """, owner.tenant()));
    }

    @PostMapping("/members/invitations")
    Map<String, ?> issue(Principal principal, HttpServletRequest request, @RequestBody JsonNode body) {
        var owner = owner(principal, request);
        String email = email(body), role = role(body);
        return db.locked(owner.tenant(), () -> {
            if (db.optional("""
                select m.user_id from memberships m join users u on u.id=m.user_id
                where m.tenant_id=? and u.email=?
                """, owner.tenant(), email).isPresent()) throw Problem.conflict("ALREADY_A_TEAM_MEMBER");
            int replaced = db.run("""
                update membership_invitations set revoked_at=now()
                where tenant_id=? and email=? and revoked_at is null and accepted_at is null
                """, owner.tenant(), email);
            byte[] random = new byte[32];
            RANDOM.nextBytes(random);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            UUID id = UUID.randomUUID();
            var created = db.one("""
                insert into membership_invitations(tenant_id,id,email,role,token_hash,created_by,expires_at)
                values(?,?,?,?,?,?,now()+interval '48 hours') returning id,expires_at
                """, owner.tenant(), id, email, role, Db.sha(token), owner.user());
            db.audit(owner.tenant(), owner.user(), "TEAM_INVITATION_ISSUED", id,
                Map.of("role", role, "previous_invitation_revoked", replaced>0));
            created.put("token", token);
            return created;
        });
    }

    @DeleteMapping("/members/invitations/{id}")
    ResponseEntity<Void> revoke(Principal principal, HttpServletRequest request, @PathVariable UUID id) {
        var owner = owner(principal, request);
        db.locked(owner.tenant(), () -> {
            var row = db.one("""
                select accepted_at,revoked_at from membership_invitations where tenant_id=? and id=?
                """, owner.tenant(), id);
            if (row.get("accepted_at") != null) throw Problem.conflict("INVITATION_ALREADY_ACCEPTED");
            if (row.get("revoked_at") == null) {
                db.run("update membership_invitations set revoked_at=now() where tenant_id=? and id=?", owner.tenant(), id);
                db.audit(owner.tenant(), owner.user(), "TEAM_INVITATION_REVOKED", id, Map.of());
            }
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/members/{id}")
    Map<String, ?> update(Principal principal, HttpServletRequest request, @PathVariable UUID id,
                          @RequestHeader("If-Match") String version, @RequestBody JsonNode body) {
        var owner = owner(principal, request);
        String role = role(body);
        if (!body.path("active").isBoolean()) throw Problem.bad("INVALID_ACTIVE");
        boolean active = body.path("active").asBoolean();
        return db.locked(owner.tenant(), () -> {
            var row = db.one("""
                select m.version,m.role,m.active,u.name from memberships m join users u on u.id=m.user_id
                where m.tenant_id=? and m.user_id=?
                """, owner.tenant(), id);
            if ("OWNER".equals(row.get("role"))) throw Problem.denied();
            Operations.checkVersion(row.get("version"), version);
            int current = ((Number)row.get("version")).intValue();
            if (role.equals(row.get("role")) && Boolean.valueOf(active).equals(row.get("active")))
                return Map.of("id", id, "role", role, "active", active, "version", current);
            db.run("""
                update memberships set role=?,active=?,version=version+1,access_changed_at=clock_timestamp()
                where tenant_id=? and user_id=?
                """, role, active, owner.tenant(), id);
            if ("DRIVER".equals(row.get("role")) || "DRIVER".equals(role))
                db.run("update drivers set version=version+1 where tenant_id=? and user_id=?", owner.tenant(), id);
            if ("DRIVER".equals(role)) addDriver(db, owner.tenant(), id, row.get("name").toString(), "[]");
            db.audit(owner.tenant(), owner.user(), "TEAM_ACCESS_CHANGED", id,
                Map.of("previous_role", row.get("role"), "role", role, "active", active));
            return Map.of("id", id, "role", role, "active", active, "version", current+1);
        });
    }

    @PostMapping("/invitations/preview")
    Map<String, ?> preview(Principal principal, HttpServletRequest request, @RequestBody JsonNode body) {
        var row = invitation(tokenHash(body));
        String state = state(row, principal, request);
        return Map.of("email", row.get("email"), "company", row.get("company"), "role", row.get("role"),
            "expires_at", row.get("expires_at"), "state", state);
    }

    @PostMapping("/invitations/accept")
    Map<String, ?> accept(Principal principal, HttpServletRequest request, @RequestBody JsonNode body) {
        String hash = tokenHash(body);
        var candidate = invitation(hash);
        UUID tenant = (UUID)candidate.get("tenant_id");
        String passwordHash = "REGISTER".equals(state(candidate, principal, request))
            ? passwords.encode(initialPassword(body)) : null;
        UUID user = db.locked(tenant, () -> {
            var row = invitation(hash);
            String state = state(row, principal, request);
            UUID recipient;
            if ("REGISTER".equals(state) && passwordHash != null) {
                recipient = UUID.randomUUID();
                int added = db.run("""
                    insert into users(id,email,name,password_hash) values(?,?,?,?) on conflict(email) do nothing
                    """, recipient, row.get("email"), Problem.text(body,"name",100), passwordHash);
                if (added == 0) throw Problem.conflict("INVITATION_SIGN_IN_REQUIRED");
            } else if ("JOIN".equals(state)) {
                recipient = (UUID)row.get("account_id");
            } else {
                throw Problem.conflict("INVITATION_SIGN_IN_REQUIRED");
            }
            String role = row.get("role").toString();
            int added = db.run("""
                insert into memberships(tenant_id,user_id,role) values(?,?,?) on conflict do nothing
                """, tenant, recipient, role);
            if (added == 0) throw Problem.conflict("ALREADY_A_TEAM_MEMBER");
            if ("DRIVER".equals(role)) {
                var profile = db.one("select name from users where id=?", recipient);
                addDriver(db, tenant, recipient, profile.get("name").toString(), "[]");
            }
            db.run("""
                update membership_invitations set accepted_at=now(),accepted_by=? where tenant_id=? and id=?
                """, recipient, tenant, row.get("id"));
            db.audit(tenant, recipient, "TEAM_INVITATION_ACCEPTED", recipient, Map.of("role", role));
            return recipient;
        });
        if (principal != null && user.toString().equals(principal.getName()))
            request.getSession().setAttribute("tenant", tenant);
        return Map.of("tenant_id", tenant, "email", candidate.get("email"));
    }

    private Map<String, Object> invitation(String hash) {
        return db.optional(OPEN_INVITATION, hash).orElseThrow(() -> Problem.missing("INVITATION_NOT_AVAILABLE"));
    }

    private String state(Map<String, Object> row, Principal principal, HttpServletRequest request) {
        UUID existing = (UUID)row.get("account_id");
        if (existing == null) return principal == null ? "REGISTER" : "SWITCH_ACCOUNT";
        if (principal == null || !existing.toString().equals(principal.getName()) || !Boolean.TRUE.equals(row.get("account_active")))
            return "SIGN_IN";
        return switch (mfa.status(request, existing)) {
            case "READY" -> "JOIN";
            case "ENROLL" -> "MFA_ENROLL";
            case "VERIFY" -> "MFA_VERIFY";
            default -> "SIGN_IN";
        };
    }

    private Identity.Actor owner(Principal principal, HttpServletRequest request) {
        var actor = identity.current(principal, request);
        actor.require("OWNER");
        return actor;
    }

    private static String tokenHash(JsonNode body) {
        String token = body.path("token").asText("");
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw Problem.missing("INVITATION_NOT_AVAILABLE");
        return Db.sha(token);
    }

    static String role(JsonNode body) {
        String role = Problem.text(body,"role",24);
        if (!ROLES.contains(role)) throw Problem.bad("INVALID_ROLE");
        return role;
    }

    static String email(JsonNode body) {
        String email = Problem.text(body,"email",180).toLowerCase(Locale.ROOT);
        if (!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw Problem.bad("INVALID_EMAIL");
        return email;
    }

    private static String initialPassword(JsonNode body) {
        if (!body.path("password").isTextual()) throw Problem.bad("INVALID_PASSWORD_LENGTH");
        String value = body.path("password").asText();
        if (value.isBlank() || value.length()<12 || value.getBytes(StandardCharsets.UTF_8).length>72)
            throw Problem.bad("INVALID_PASSWORD_LENGTH");
        return value;
    }

    static void addDriver(Db db, UUID tenant, UUID user, String name, String tags) {
        db.run("""
            insert into drivers(tenant_id,id,user_id,name,tags) values(?,?,?,?,cast(? as jsonb))
            on conflict (tenant_id,user_id) do nothing
            """, tenant, UUID.randomUUID(), user, name, tags);
    }
}
