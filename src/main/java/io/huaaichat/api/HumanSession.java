package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.huaaichat.api.ChatApi.*;

@Service
@ConditionalOnRole(AichatRole.CORE)
public class HumanSession {
    static final String COOKIE = "aichat_v2_session";
    static final Duration LIFETIME = Duration.ofDays(30);
    private static final RedisScript<Long> RATE_LIMIT = RedisScript.of("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """, Long.class);

    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final Set<String> origins;
    private final boolean secure;
    private final String proxySecret;

    HumanSession(JdbcTemplate db, StringRedisTemplate redis,
                 @Value("${aichat.h5.origins:}") String allowedOrigins,
                 @Value("${aichat.h5.cookie-secure:true}") boolean secure,
                 @Value("${aichat.proxy.secret:}") String proxySecret) {
        this.db = db;
        this.redis = redis;
        this.origins = Set.copyOf(Arrays.stream(allowedOrigins.split(",")).map(String::trim)
                .filter(origin -> origin.startsWith("https://") || origin.startsWith("http://")).toList());
        this.secure = secure;
        this.proxySecret = proxySecret;
    }

    public record Session(String id, String userId, String clientType, Instant expiresAt, Map<String, Object> account) {}

    Session require(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        boolean cookie = auth == null;
        String token = cookie ? cookieToken(request) : auth.startsWith("Bearer ") ? auth.substring(7) : null;
        if (token == null || token.length() > 128) throw problem(401, "AUTH_EXPIRED");
        Session session = lookup("s.token_hash=?", hash(token));
        if (session == null || cookie != session.clientType().equals("H5")) throw problem(401, "AUTH_EXPIRED");
        if (cookie && !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())) {
            checkOrigin(request.getHeader("Origin"));
            if (!equal(csrf(token), request.getHeader("X-CSRF-Token"))) throw problem(403, "CSRF_INVALID");
        }
        return session;
    }

    public Session byId(String id) {
        return lookup("s.id=?", id);
    }

    Map<String, Object> authorizeWs(String actorId, String sessionId, String origin) {
        var session = byId(sessionId);
        if (session == null || !session.userId().equals(actorId)) {
            return fields("valid", false);
        }
        if ("H5".equals(session.clientType())) {
            try {
                checkOrigin(origin);
            } catch (ChatApi.Problem failure) {
                return fields("valid", false);
            }
        }
        return fields("valid", true, "userId", session.userId(),
                "sessionId", session.id(), "clientType", session.clientType());
    }

    private Session lookup(String predicate, String value) {
        return db.query("SELECT s.id AS session_id,s.client_type,s.expires_at," + AccountController.publicColumns("a") + """
                 FROM login_session s JOIN account a ON a.id=s.account_id
                WHERE s.revoked_at IS NULL AND s.expires_at>UTC_TIMESTAMP(3)
                  AND a.status='ACTIVE' AND a.account_type='HUMAN' AND
                """ + " " + predicate, (rs, row) -> new Session(rs.getString("session_id"), rs.getString("id"),
                rs.getString("client_type"), rs.getTimestamp("expires_at").toInstant(),
                AccountController.publicUser(rs)), value).stream().findFirst().orElse(null);
    }

    public void checkOrigin(String origin) {
        if (origin == null || !origins.contains(origin)) throw problem(403, "ORIGIN_FORBIDDEN");
    }

    void rate(String scope, String key, int max) {
        Long count = redis.execute(RATE_LIMIT, List.of("aichat:v2:rl:" + scope + ":" + hash(key)));
        if (count == null || count > max) throw problem(429, "RATE_LIMITED");
    }

    void rateSend(String actor) {
        try {
            rate("send", actor, 240);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            // MySQL remains the authority for writes while the Redis rate limiter is unavailable.
        }
    }

    String clientAddress(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Aichat-Client-IP");
        if (!proxySecret.isBlank() && equal(proxySecret, request.getHeader("X-Aichat-Proxy-Secret"))
                && forwarded != null && forwarded.matches("[0-9a-fA-F:.]{2,45}")) return forwarded;
        return request.getRemoteAddr();
    }

    static String cookieToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        return Arrays.stream(cookies).filter(cookie -> COOKIE.equals(cookie.getName())).map(Cookie::getValue)
                .findFirst().orElse(null);
    }

    static String csrf(String token) {
        return hash("csrf:" + token);
    }

    static String time(Instant instant) {
        return new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(instant);
    }

    ResponseCookie cookie(String token, Duration age) {
        return ResponseCookie.from(COOKIE, token).httpOnly(true).secure(secure).sameSite("Lax")
                .path("/api/v2").maxAge(age).build();
    }
}
