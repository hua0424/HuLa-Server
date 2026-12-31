package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
public class AccountController {
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final AvatarController avatars;
    private final ApplicationEventPublisher events;
    private final boolean registrationEnabled;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String unusedPasswordHash = passwords.encode(id(""));

    AccountController(JdbcTemplate db, HumanSession sessions, ApplicationEventPublisher events, AvatarController avatars,
                      @Value("${aichat.registration-enabled:true}") boolean registrationEnabled) {
        this.db = db;
        this.sessions = sessions;
        this.events = events;
        this.avatars = avatars;
        this.registrationEnabled = registrationEnabled;
    }

    @PostMapping("/auth/register")
    ResponseEntity<?> register(@RequestBody JsonNode body, HttpServletRequest request) {
        String clientType = text(body, "clientType", 16, false);
        if (clientType != null && !List.of("H5", "ANDROID", "IOS", "WINDOWS").contains(clientType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String origin = request.getHeader("Origin");
        boolean nativeOrigin = "tauri://localhost".equals(origin)
                || "http://tauri.localhost".equals(origin) || "https://tauri.localhost".equals(origin);
        if ("H5".equals(clientType) || (!nativeOrigin
                && (origin != null || request.getHeader("Sec-Fetch-Site") != null))) {
            sessions.checkOrigin(origin);
        }
        if (!registrationEnabled) throw problem(403, "REGISTRATION_DISABLED");
        sessions.rate("register", sessions.clientAddress(request), 20);
        String username = username(body);
        if (username.startsWith("h_") || username.startsWith("bot_") || username.startsWith("u_")) throw problem(400, "INVALID_ARGUMENT");
        String displayName = text(body, "displayName", 100, true);
        if (displayName.isBlank()) throw problem(400, "INVALID_ARGUMENT");
        String userId = id("u_");
        try {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,password_hash,created_at,updated_at)
                    VALUES (?,?,?,'HUMAN',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, userId, username, displayName, passwords.encode(password(body, "password")));
        } catch (DuplicateKeyException failure) {
            throw problem(409, "USERNAME_TAKEN");
        }
        return ResponseEntity.status(201).body(Map.of("account", account(userId)));
    }

    @PostMapping("/auth/login")
    ResponseEntity<?> login(@RequestBody JsonNode body, HttpServletRequest request) {
        String clientType = text(body, "clientType", 16, true);
        if (!List.of("H5", "ANDROID", "IOS", "WINDOWS").contains(clientType)) throw problem(400, "INVALID_ARGUMENT");
        boolean h5 = clientType.equals("H5");
        if (h5) sessions.checkOrigin(request.getHeader("Origin"));
        String username = username(body);
        sessions.rate("login", sessions.clientAddress(request), 40);
        sessions.rate("login-account", username, 15);
        String password = password(body, "password");
        var credentials = db.query("""
                SELECT id,password_hash FROM account
                WHERE username=? AND account_type='HUMAN' AND status='ACTIVE'
                """, (rs, row) -> new Credentials(rs.getString(1), rs.getString(2)), username)
                .stream().findFirst().orElse(null);
        if (!passwords.matches(password, credentials == null ? unusedPasswordHash : credentials.hash())
                || credentials == null) throw problem(401, "INVALID_CREDENTIALS");

        String token = id("") + id("");
        String sessionId = id("s_");
        Instant expires = Instant.now().plus(HumanSession.LIFETIME).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        int inserted = db.update("""
                INSERT INTO login_session(id,account_id,token_hash,client_type,device_label,expires_at,created_at,last_seen_at)
                SELECT ?,id,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3) FROM account
                WHERE id=? AND password_hash=? AND status='ACTIVE'
                """, sessionId, hash(token), clientType, text(body, "deviceLabel", 128, false), Timestamp.from(expires),
                credentials.id(), credentials.hash());
        if (inserted == 0) throw problem(401, "INVALID_CREDENTIALS");
        Map<String, Object> result = fields("account", account(credentials.id()), "sessionId", sessionId,
                "expiresAt", HumanSession.time(expires));
        var response = ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (h5) {
            result.put("csrfToken", HumanSession.csrf(token));
            response.header(HttpHeaders.SET_COOKIE, sessions.cookie(token, HumanSession.LIFETIME).toString());
        } else {
            result.put("accessToken", token);
        }
        return response.body(result);
    }

    @GetMapping("/auth/session")
    ResponseEntity<?> session(HttpServletRequest request) {
        var session = sessions.require(request);
        var result = fields("account", session.account(), "sessionId", session.id(),
                "expiresAt", HumanSession.time(session.expiresAt()));
        if (session.clientType().equals("H5")) {
            result.put("csrfToken", HumanSession.csrf(HumanSession.cookieToken(request)));
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(result);
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(HttpServletRequest request) {
        var session = sessions.require(request);
        db.update("UPDATE login_session SET revoked_at=UTC_TIMESTAMP(3) WHERE id=? AND revoked_at IS NULL", session.id());
        events.publishEvent(new SessionRevoked(session.userId(), session.id()));
        var response = ResponseEntity.noContent();
        if (session.clientType().equals("H5")) {
            response.header(HttpHeaders.SET_COOKIE, sessions.cookie("", Duration.ZERO).toString());
        }
        return response.build();
    }

    @PatchMapping("/me/profile")
    Map<String, ?> profile(@RequestBody JsonNode body, HttpServletRequest request) {
        var session = sessions.require(request);
        String name = text(body, "displayName", 100, false);
        String avatar = avatars.avatarUrl(body);
        boolean hasDescription = body.has("description");
        String desc = hasDescription ? description(body) : null;
        if ((name == null && !body.has("avatarUrl") && !hasDescription) || (name != null && name.isBlank())) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        db.update("""
                UPDATE account SET display_name=COALESCE(?,display_name),avatar_url=IF(?,?,avatar_url),
                  description=IF(?,?,description),updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, name, body.has("avatarUrl"), avatar, hasDescription, desc, session.userId());
        return Map.of("account", account(session.userId()));
    }

    @PutMapping("/me/password")
    @Transactional
    ResponseEntity<Void> password(@RequestBody JsonNode body, HttpServletRequest request) {
        var session = sessions.require(request);
        sessions.rate("password", session.userId(), 10);
        String previous = db.queryForObject("SELECT password_hash FROM account WHERE id=?", String.class, session.userId());
        if (previous == null || !passwords.matches(password(body, "oldPassword"), previous)) {
            throw problem(400, "INVALID_CREDENTIALS");
        }
        if (db.update("UPDATE account SET password_hash=?,updated_at=UTC_TIMESTAMP(3) WHERE id=? AND password_hash=?",
                passwords.encode(password(body, "newPassword")), session.userId(), previous) == 0) {
            throw problem(409, "PASSWORD_CHANGED");
        }
        var revoked = db.queryForList("""
                SELECT id FROM login_session WHERE account_id=? AND revoked_at IS NULL FOR UPDATE
                """, String.class, session.userId());
        db.update("UPDATE login_session SET revoked_at=UTC_TIMESTAMP(3) WHERE account_id=? AND revoked_at IS NULL",
                session.userId());
        revoked.forEach(id -> events.publishEvent(new SessionRevoked(session.userId(), id)));
        var response = ResponseEntity.noContent();
        if (session.clientType().equals("H5")) {
            response.header(HttpHeaders.SET_COOKIE, sessions.cookie("", Duration.ZERO).toString());
        }
        return response.build();
    }

    @GetMapping("/users/search")
    Map<String, ?> search(@RequestParam String q, @RequestParam(defaultValue = "") String cursor,
                          @RequestParam(defaultValue = "20") int limit, HttpServletRequest request) {
        var session = sessions.require(request);
        sessions.rate("search", session.userId(), 120);
        return searchUsers(session.userId(), q, cursor, limit);
    }

    Map<String, Object> searchUsers(String actorId, String q, String cursor, int limit) {
        limit(limit, 100);
        if (q == null || q.isBlank() || q.length() > 100) throw problem(400, "INVALID_ARGUMENT");
        String safeCursor = cursor == null || cursor.isEmpty() ? "" : identifier(cursor);
        String pattern = "%" + q.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var rows = db.queryForList("SELECT " + publicColumns("a") + """
                 FROM account a LEFT JOIN bot b ON b.bot_id=a.id
                WHERE a.status='ACTIVE' AND a.id>? AND a.id<>?
                  AND (a.account_type='HUMAN'
                       OR (b.bot_id IS NOT NULL AND b.enabled=1 AND b.deleted_at IS NULL
                           AND (b.owner_id=? OR b.share_policy<>'PRIVATE')))
                  AND (a.id=CAST(? AS BINARY) OR a.display_name LIKE ? ESCAPE '!'
                       OR (a.account_type='HUMAN' AND a.username LIKE ? ESCAPE '!'))
                ORDER BY a.id LIMIT ?
                """, safeCursor, actorId, actorId,
                q, pattern, pattern, limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        return fields("items", page.stream().map(AccountController::publicUser).toList(),
                "nextCursor", rows.size() > limit ? page.getLast().get("id") : null);
    }

    @PostMapping("/users/batch")
    Map<String, ?> batch(@RequestBody JsonNode body, HttpServletRequest request) {
        sessions.require(request);
        JsonNode values = body.path("userIds");
        if (!values.isArray() || values.size() > 100) throw problem(400, "INVALID_ARGUMENT");
        var ids = new LinkedHashSet<String>();
        for (JsonNode value : values) ids.add(identifier(value.textValue()));
        var users = fields();
        if (!ids.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            db.queryForList("SELECT " + publicColumns(null) + " FROM account WHERE status='ACTIVE' AND id IN (" + placeholders + ")",
                    ids.toArray()).forEach(row -> users.put((String) row.get("id"), publicUser(row)));
        }
        return Map.of("users", users);
    }

    private Map<String, Object> account(String id) {
        return publicUser(db.queryForMap("SELECT " + publicColumns(null) + " FROM account WHERE id=?", id));
    }

    static String publicColumns(String alias) {
        String prefix = alias == null || alias.isEmpty() ? "" : alias + ".";
        return prefix + "id," + prefix + "username," + prefix + "display_name," + prefix + "avatar_url,"
                + prefix + "description," + prefix + "account_type";
    }

    static Map<String, Object> publicUser(Map<String, Object> account) {
        return fields("id", account.get("id"), "username", account.get("username"),
                "displayName", account.get("display_name"), "avatarUrl", account.get("avatar_url"),
                "description", account.get("description"), "accountType", account.get("account_type"));
    }

    static Map<String, Object> publicUser(java.sql.ResultSet rs) throws java.sql.SQLException {
        return fields("id", rs.getString("id"), "username", rs.getString("username"),
                "displayName", rs.getString("display_name"), "avatarUrl", rs.getString("avatar_url"),
                "description", rs.getString("description"), "accountType", rs.getString("account_type"));
    }

    static String description(JsonNode body) {
        JsonNode node = body.path("description");
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isTextual()) throw problem(400, "INVALID_ARGUMENT");
        String trimmed = node.textValue().trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.codePointCount(0, trimmed.length()) > 256) throw problem(400, "INVALID_ARGUMENT");
        return trimmed;
    }

    private static String username(JsonNode body) {
        String username = text(body, "username", 64, true).trim().toLowerCase(Locale.ROOT);
        if (!username.matches("[a-z0-9_.-]{1,64}")) throw problem(400, "INVALID_ARGUMENT");
        return username;
    }

    private static String password(JsonNode body, String field) {
        String result = text(body, field, 72, true);
        if (result.isEmpty() || result.getBytes(StandardCharsets.UTF_8).length > 72 || result.contains("\u0000")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return result;
    }

    private record Credentials(String id, String hash) {}
    public record SessionRevoked(String userId, String sessionId) {}
}
