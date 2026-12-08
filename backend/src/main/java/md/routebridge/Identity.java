package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

@Configuration
class SecurityConfig {
    @Bean PasswordEncoder encoder() { return new BCryptPasswordEncoder(12); }

    @Bean SessionRepositoryCustomizer<JdbcIndexedSessionRepository> sessionAttributes() {
        return sessions->sessions.setCreateSessionAttributeQuery("""
            insert into %TABLE_NAME%_ATTRIBUTES (SESSION_PRIMARY_ID,ATTRIBUTE_NAME,ATTRIBUTE_BYTES)
            values (?,?,?) on conflict (SESSION_PRIMARY_ID,ATTRIBUTE_NAME) do nothing
            """);
    }

    @Bean UserDetailsService users(Db db,@Value("${routebridge.demo}") boolean demoEnabled) {
        return email -> {
            String normalized=email.strip().toLowerCase(Locale.ROOT);
            if (!demoEnabled && normalized.endsWith("@demo.routebridge.local"))
                throw new UsernameNotFoundException("Invalid credentials");
            var row = db.optional("select id,password_hash,active from users where email=?",normalized)
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
            return User.withUsername(row.get("id").toString()).password(row.get("password_hash").toString())
                .disabled(!(Boolean) row.get("active")).roles("MEMBER").build();
        };
    }

    static boolean bearerImport(HttpServletRequest request) {
        var header = request.getHeader("Authorization");
        return ("POST".equals(request.getMethod()) && "/v1/import-batches".equals(request.getServletPath())
            || "GET".equals(request.getMethod()) && request.getServletPath().startsWith("/v1/import-batches/")
            || request.getServletPath().startsWith("/v1/exchange/"))
            && header != null && header.startsWith("Bearer ");
    }

    @Bean SecurityFilterChain security(HttpSecurity http, Mfa mfa, Db db,
                                       @Value("${server.servlet.session.timeout}") Duration sessionTimeout,
                                       @Value("${routebridge.monitoring-token}") String monitoringToken)
        throws Exception {
        if (!monitoringToken.isBlank() && !monitoringToken.matches("[A-Za-z0-9_-]{32,128}"))
            throw new IllegalArgumentException("RB_MONITORING_TOKEN must be 32 to 128 base64url characters");
        byte[] scrapeAuthorization = ("Bearer " + monitoringToken).getBytes(StandardCharsets.US_ASCII);
        return http
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(EndpointRequest.to("prometheus")).access((authentication, context) -> {
                    String header = context.getRequest().getHeader("Authorization");
                    return new AuthorizationDecision(!monitoringToken.isBlank() && header != null &&
                        MessageDigest.isEqual(scrapeAuthorization, header.getBytes(StandardCharsets.US_ASCII)));
                })
                .requestMatchers("/actuator/health", "/v1/session/csrf", "/callbacks/**").permitAll()
                .requestMatchers(SecurityConfig::bearerImport).permitAll()
                .requestMatchers("/v1/invitations/preview", "/v1/invitations/accept").permitAll()
                .requestMatchers("/v1/session/mfa", "/v1/session/mfa/setup", "/v1/session/mfa/verify").authenticated()
                .anyRequest().access((authentication, context) ->
                    new AuthorizationDecision(mfa.permits(context.getRequest(), authentication.get()))))
            .csrf(csrf -> csrf.csrfTokenRepository(new SessionCsrfTokens())
                .ignoringRequestMatchers("/callbacks/**").ignoringRequestMatchers(SecurityConfig::bearerImport))
            .formLogin(form -> form.loginProcessingUrl("/v1/session/login")
                .successHandler((request, response, auth) -> {
                    mfa.passwordAccepted(request, auth);
                    var session=request.getSession();
                    session.setMaxInactiveInterval(Math.toIntExact(sessionTimeout.toSeconds()));
                    session.setAttribute(Identity.AUTHENTICATED_AT,
                        ((Timestamp)db.one("select clock_timestamp() signed_in_at").get("signed_in_at")).toInstant());
                    response.setStatus(204);
                })
                .failureHandler((request, response, error) -> respond(request, response, 401, "INVALID_CREDENTIALS"))
                .permitAll())
            .logout(logout -> logout.logoutUrl("/v1/session/logout")
                .logoutSuccessHandler((request, response, auth) -> response.setStatus(204)))
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request,response,error) -> respond(request,response,401,"UNAUTHENTICATED"))
                .accessDeniedHandler((request,response,error) -> respond(request,response,403,
                    Boolean.TRUE.equals(request.getAttribute(Mfa.REQUIRED)) ? Mfa.REQUIRED : "FORBIDDEN")))
            .requestCache(cache -> cache.disable())
            .build();
    }

    static void respond(HttpServletRequest request, HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("""
            {"code":"%s","message":"%s","details":{},"request_id":"%s"}
            """.formatted(code, code, request.getAttribute("requestId")));
    }
}

final class SessionCsrfTokens implements CsrfTokenRepository {
    static final String ENDPOINT="/v1/session/csrf";
    private final HttpSessionCsrfTokenRepository tokens=new HttpSessionCsrfTokenRepository();

    @Override public CsrfToken generateToken(HttpServletRequest request) { return tokens.generateToken(request); }

    @Override public CsrfToken loadToken(HttpServletRequest request) { return tokens.loadToken(request); }

    @Override public void saveToken(CsrfToken token,HttpServletRequest request,HttpServletResponse response) {
        if (token!=null && request.getSession(false)==null) {
            if (!"GET".equals(request.getMethod()) || !ENDPOINT.equals(request.getServletPath())) return;
            request.getSession().setMaxInactiveInterval(600);
        }
        tokens.saveToken(token,request,response);
    }
}

@Component
@Order(-110)
class RequestPolicy extends OncePerRequestFilter {
    private final RequestThrottle throttle;
    RequestPolicy(RequestThrottle throttle) { this.throttle=throttle; }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString();
        request.setAttribute("requestId", requestId);
        response.setHeader("X-Request-Id", requestId);
        response.setHeader("Cache-Control", "no-store");
        String path = request.getServletPath();
        var scope=scope(request.getMethod(),path);
        if (scope!=null) {
            int retry;
            try { retry=throttle.retryAfter(scope,request.getRemoteAddr()); }
            catch (DataAccessException unavailable) {
                SecurityConfig.respond(request,response,503,"RATE_LIMIT_UNAVAILABLE");
                return;
            }
            if (retry>0) {
                response.setHeader("Retry-After",Integer.toString(retry));
                SecurityConfig.respond(request, response, 429, "RATE_LIMITED");
                return;
            }
        }
        chain.doFilter(request,response);
    }

    private static RequestThrottle.Scope scope(String method,String path) {
        if ("GET".equals(method) && path.equals(SessionCsrfTokens.ENDPOINT)) return RequestThrottle.Scope.CSRF;
        if (!"POST".equals(method)) return null;
        if (path.equals("/v1/session/login")) return RequestThrottle.Scope.LOGIN;
        if (path.startsWith("/v1/session/mfa/")) return RequestThrottle.Scope.MFA;
        if (path.startsWith("/v1/invitations/")) return RequestThrottle.Scope.INVITE;
        if (path.startsWith("/callbacks/")) return RequestThrottle.Scope.CALLBACK;
        return null;
    }
}

@Component
final class Identity {
    static final String AUTHENTICATED_AT = Identity.class.getName() + ".authenticated";
    record Actor(UUID tenant, UUID user, String role, ZoneId zone, boolean demo) {
        void require(String... roles) {
            if (!Arrays.asList(roles).contains(role)) throw Problem.denied();
        }
        void requireOfflineScope(HttpServletRequest request) {
            String expected=request.getHeader("X-RouteBridge-Scope");
            if (expected!=null && !expected.equals(tenant+":"+user)) throw Problem.conflict("OFFLINE_SCOPE_CHANGED");
        }
    }
    private final Db db;
    private final boolean demoEnabled;
    Identity(Db db,@Value("${routebridge.demo}") boolean demoEnabled) { this.db=db;this.demoEnabled=demoEnabled; }

    private List<Map<String, Object>> memberships(UUID user, HttpServletRequest request) {
        var session = request.getSession(false);
        var at = session != null && session.getAttribute(AUTHENTICATED_AT) instanceof Instant signedIn
            ? signedIn : Instant.EPOCH;
        return db.rows("""
            select t.id, t.name, t.demo, t.timezone, t.language, m.role
            from memberships m join tenants t on t.id=m.tenant_id join users u on u.id=m.user_id
            where m.user_id=? and m.active and u.active and (m.access_changed_at is null or m.access_changed_at<=?)
                and (? or not t.demo)
            order by t.name,t.id
            """, user, Timestamp.from(at),demoEnabled);
    }

    Actor current(Principal principal, HttpServletRequest request) {
        if (principal == null) throw new Problem(401, "UNAUTHENTICATED", Map.of());
        UUID user = UUID.fromString(principal.getName());
        var rows = memberships(user,request);
        if (rows.isEmpty()) throw accessChanged();
        Object selected = request.getSession().getAttribute("tenant");
        var row = selected == null ? rows.getFirst() : rows.stream().filter(r -> r.get("id").equals(selected))
            .findFirst().orElseThrow(Identity::accessChanged);
        var actor=new Actor((UUID) row.get("id"), user, row.get("role").toString(),
            ZoneId.of(row.get("timezone").toString()), (Boolean) row.get("demo"));
        actor.requireOfflineScope(request);
        return actor;
    }

    Map<String, Object> profile(Actor actor, HttpServletRequest request) {
        return Map.of("tenant_id", actor.tenant, "user", db.one("select id,email,name from users where id=?",actor.user),
            "memberships", memberships(actor.user,request), "role", actor.role, "timezone", actor.zone.toString(), "demo", actor.demo);
    }

    void select(Actor actor, HttpServletRequest request, UUID tenant) {
        if (memberships(actor.user,request).stream().noneMatch(r -> tenant.equals(r.get("id")))) throw Problem.denied();
        request.getSession().setAttribute("tenant", tenant);
    }
    private static Problem accessChanged() {
        return new Problem(403,"TEAM_ACCESS_CHANGED",Map.of());
    }
}

@RestController
@RequestMapping("/v1/session")
class SessionApi {
    private final Identity identity;
    SessionApi(Identity identity) { this.identity=identity; }
    @GetMapping("/csrf") Map<String, String> csrf(CsrfToken token) {
        return Map.of("token",token.getToken(),"header",token.getHeaderName());
    }
    @GetMapping Map<String, Object> get(Principal p, HttpServletRequest request) {
        return identity.profile(identity.current(p,request),request);
    }
    @PostMapping("/tenant") ResponseEntity<Void> select(Principal p, HttpServletRequest request, @RequestBody JsonNode body) {
        identity.select(identity.current(p,request),request,Problem.id(body,"tenant_id"));
        return ResponseEntity.noContent().build();
    }
}
