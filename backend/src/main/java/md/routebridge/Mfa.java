package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Component
final class Mfa {
    static final String REQUIRED = "MFA_REQUIRED";
    private static final String PASSWORD_PROOF = Mfa.class.getName() + ".password";
    private static final String FACTOR_PROOF = Mfa.class.getName() + ".factor";
    private static final String SETUP = Mfa.class.getName() + ".setup";
    private static final Duration PASSWORD_AGE = Duration.ofMinutes(5);
    private static final Duration FACTOR_AGE = Duration.ofHours(12);

    private record Account(boolean active, boolean required, UUID factor, boolean enrolled) {}
    private record Password(UUID user, Instant expires) implements java.io.Serializable {}
    private record Factor(UUID user, UUID id, Instant expires) implements java.io.Serializable {}
    private record Setup(UUID user, UUID factor, String encrypted) implements java.io.Serializable {}
    private record Check(UUID factor, Problem error) {
        static Check failed(Problem error) { return new Check(null, error); }
    }

    private final Db db;
    private final boolean requireAdmins;
    private final CredentialCipher cipher;
    private final AuthenticationTrustResolverImpl trust = new AuthenticationTrustResolverImpl();

    Mfa(Db db, @Value("${routebridge.require-admin-mfa}") boolean requireAdmins,
        @Value("${routebridge.mfa-key}") String key) {
        this.db = db;
        this.requireAdmins = requireAdmins;
        this.cipher = new CredentialCipher(key);
        if ((requireAdmins || !key.isBlank()) && !cipher.configured()) {
            throw new IllegalArgumentException("RB_MFA_KEY must be a 32-byte Base64 key");
        }
    }

    void passwordAccepted(HttpServletRequest request, Authentication authentication) {
        var session = request.getSession();
        session.removeAttribute(SETUP);
        session.removeAttribute(FACTOR_PROOF);
        session.removeAttribute("tenant");
        session.setAttribute(PASSWORD_PROOF, new Password(UUID.fromString(authentication.getName()),
            Instant.now().plus(PASSWORD_AGE)));
    }

    boolean permits(HttpServletRequest request, Authentication authentication) {
        if (!trust.isAuthenticated(authentication)) return false;
        UUID user = UUID.fromString(authentication.getName());
        Account account = account(user);
        if (!account.active()) return false;
        if (!account.required() || verified(request, user, account)) return true;
        request.setAttribute(REQUIRED, Boolean.TRUE);
        return false;
    }

    String status(HttpServletRequest request, UUID user) {
        Account account = account(user);
        if (!account.active()) throw Problem.denied();
        if (!account.required() || verified(request, user, account)) return "READY";
        if (!passwordFresh(request, user)) return "PASSWORD_REQUIRED";
        return account.enrolled() ? "VERIFY" : "ENROLL";
    }

    AuthenticatorCodes.Provision setup(HttpServletRequest request, UUID user, String ticket) {
        requirePassword(request, user);
        requireKey();
        if (!ticket.matches("[A-Za-z0-9_-]{43}")) throw Problem.bad("INVALID_MFA_TICKET");
        var account = db.optional("""
            select f.factor_id,u.email from account_mfa f join users u on u.id=f.user_id
            where f.user_id=? and u.active and f.secret_cipher is null
              and f.ticket_expires_at>now() and f.ticket_hash=?
            """, user, Db.sha(ticket)).orElseThrow(() -> Problem.bad("INVALID_MFA_TICKET"));
        UUID factor = (UUID)account.get("factor_id");
        Setup existing = setupFor(request, user, factor);
        byte[] secret = existing != null ? cipher.open(context(user, factor), existing.encrypted()) : AuthenticatorCodes.newSecret();
        var provision = AuthenticatorCodes.provision(secret, account.get("email").toString());
        request.getSession().setAttribute(SETUP, new Setup(user, factor, cipher.seal(context(user, factor), secret)));
        return provision;
    }

    void verify(HttpServletRequest request, UUID user, String code) {
        requirePassword(request, user);
        requireKey();
        if (!code.matches("[0-9]{6}")) throw Problem.bad("INVALID_MFA_CODE");
        Check check = db.tx(() -> accept(request, user, code));
        if (check.error() != null) throw check.error();

        request.changeSessionId();
        var session = request.getSession();
        session.removeAttribute(SETUP);
        session.removeAttribute(PASSWORD_PROOF);
        session.setAttribute(FACTOR_PROOF, new Factor(user, check.factor(), Instant.now().plus(FACTOR_AGE)));
    }

    private Check accept(HttpServletRequest request, UUID user, String code) {
        var factor = db.optional("""
            select f.factor_id,f.secret_cipher,f.last_step,f.failures,
                   coalesce(f.failures_expire_at>now(),false) failure_window,
                   coalesce(f.ticket_expires_at>now(),false) ticket_valid
            from account_mfa f join users u on u.id=f.user_id
            where f.user_id=? and u.active for update of f
            """, user);
        if (factor.isEmpty()) return Check.failed(Problem.conflict("MFA_SETUP_REQUIRED"));
        var row = factor.get();
        if (Boolean.TRUE.equals(row.get("failure_window")) && ((Number)row.get("failures")).intValue() >= 5)
            return Check.failed(new Problem(429, "MFA_RATE_LIMITED", Map.of()));
        UUID id = (UUID)row.get("factor_id");
        String encrypted = (String)row.get("secret_cipher");
        boolean enrolling = encrypted == null;
        if (enrolling) {
            Setup pending = setupFor(request, user, id);
            if (pending == null || !Boolean.TRUE.equals(row.get("ticket_valid")))
                return Check.failed(Problem.conflict("MFA_SETUP_REQUIRED"));
            encrypted = pending.encrypted();
        }
        long lastStep = row.get("last_step") instanceof Number step ? step.longValue() : -1;
        long matched = AuthenticatorCodes.match(cipher.open(context(user, id), encrypted), code, lastStep, Instant.now());
        if (matched < 0) {
            db.run("""
                update account_mfa set failures=case when failures_expire_at>now() then failures+1 else 1 end,
                    failures_expire_at=case when failures_expire_at>now() then failures_expire_at else now()+interval '5 minutes' end
                where user_id=?
                """, user);
            return Check.failed(Problem.bad("INVALID_MFA_CODE"));
        }

        db.run("""
            update account_mfa set secret_cipher=?,last_step=?,ticket_hash=null,ticket_expires_at=null,
                failures=0,failures_expire_at=null where user_id=?
            """, encrypted, matched, user);
        if (enrolling) db.run("""
            insert into audit_log(tenant_id,id,actor_id,action,target_id,details)
            select tenant_id,gen_random_uuid(),user_id,'MFA_ENROLLED',user_id,'{}'::jsonb
            from memberships where user_id=? and active
            """, user);
        return new Check(id, null);
    }

    private Account account(UUID user) {
        var row = db.optional("""
            select u.active,f.factor_id,f.secret_cipher is not null enrolled,
                   exists(select 1 from memberships m where m.user_id=u.id and m.active and m.role in ('OWNER','ADMIN')) admin
            from users u left join account_mfa f on f.user_id=u.id where u.id=?
            """, user).orElse(null);
        if (row == null) return new Account(false, false, null, false);
        UUID factor = (UUID)row.get("factor_id");
        return new Account(Boolean.TRUE.equals(row.get("active")), factor != null || requireAdmins && Boolean.TRUE.equals(row.get("admin")),
            factor, Boolean.TRUE.equals(row.get("enrolled")));
    }

    private static boolean verified(HttpServletRequest request, UUID user, Account account) {
        var session = request.getSession(false);
        return account.enrolled() && session != null && session.getAttribute(FACTOR_PROOF) instanceof Factor proof
            && proof.user().equals(user) && proof.id().equals(account.factor()) && proof.expires().isAfter(Instant.now());
    }

    private static boolean passwordFresh(HttpServletRequest request, UUID user) {
        var session = request.getSession(false);
        return session != null && session.getAttribute(PASSWORD_PROOF) instanceof Password proof
            && proof.user().equals(user) && proof.expires().isAfter(Instant.now());
    }

    private static Setup setupFor(HttpServletRequest request, UUID user, UUID factor) {
        var session = request.getSession(false);
        return session != null && session.getAttribute(SETUP) instanceof Setup value
            && value.user().equals(user) && value.factor().equals(factor) ? value : null;
    }

    private static void requirePassword(HttpServletRequest request, UUID user) {
        if (!passwordFresh(request, user)) throw new Problem(401, "MFA_PASSWORD_REQUIRED", Map.of());
    }

    private void requireKey() {
        if (!cipher.configured()) throw Problem.unavailable("MFA_UNAVAILABLE");
    }

    private static String context(UUID user, UUID factor) {
        return "RouteBridge MFA:" + user + ":" + factor;
    }
}

@RestController
@RequestMapping("/v1/session/mfa")
final class MfaApi {
    private final Mfa mfa;

    MfaApi(Mfa mfa) {
        this.mfa = mfa;
    }

    @GetMapping
    Map<String, String> status(Principal principal, HttpServletRequest request) {
        return Map.of("state", mfa.status(request, UUID.fromString(principal.getName())));
    }

    @PostMapping("/setup")
    AuthenticatorCodes.Provision setup(Principal principal, HttpServletRequest request, @RequestBody JsonNode body) {
        return mfa.setup(request, UUID.fromString(principal.getName()), Problem.text(body, "ticket", 43));
    }

    @PostMapping("/verify")
    ResponseEntity<Void> verify(Principal principal, HttpServletRequest request, @RequestBody JsonNode body) {
        mfa.verify(request, UUID.fromString(principal.getName()), Problem.text(body, "code", 6));
        return ResponseEntity.noContent().build();
    }
}
