package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

import static io.huaaichat.v2.api.ChatApi.*;

@RestController
class AiclawInstances {
    private final JdbcTemplate db;
    private final HumanSession humans;
    private final AvatarController avatars;
    private final ApplicationEventPublisher events;
    private final Outbox outbox;

    AiclawInstances(JdbcTemplate db, HumanSession humans, AvatarController avatars,
                    ApplicationEventPublisher events, Outbox outbox) {
        this.db = db;
        this.humans = humans;
        this.avatars = avatars;
        this.events = events;
        this.outbox = outbox;
    }

    @PostMapping("/api/v2/aiclaw/instances")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> create(@RequestBody JsonNode input, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        String actor = id("ac_");
        String secret = id("") + id("");
        String name = name(input, true);
        String avatar = avatars.avatarUrl(input);
        String persona = text(input, "persona", 16000, false);
        boolean enabled = enabled(input, true);
        db.update("""
                INSERT INTO account(id,username,display_name,avatar_url,account_type,status,created_at,updated_at)
                VALUES (?,?,?,?,'AICLAW',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, actor, actor, name, avatar, enabled ? "ACTIVE" : "DISABLED");
        db.update("""
                INSERT INTO aiclaw_instance(aiclaw_id,owner_id,display_name,avatar_url,persona,secret_hash,enabled,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, actor, owner, name, avatar, persona, hash(secret), enabled);
        var response = project(row(actor, false), true);
        response.put("instanceSecret", secret);
        return response;
    }

    @GetMapping("/api/v2/aiclaw/instances")
    Map<String, Object> list(HttpServletRequest request) {
        String owner = humans.require(request).userId();
        return fields("items", db.queryForList("""
                SELECT * FROM aiclaw_instance WHERE owner_id=? AND deleted_at IS NULL ORDER BY aiclaw_id
                """, owner).stream().map(row -> project(row, true)).toList());
    }

    @GetMapping("/api/v2/aiclaw/instances/{actor}")
    Map<String, Object> get(@PathVariable String actor, HttpServletRequest request) {
        return project(owned(actor, humans.require(request).userId(), false), true);
    }

    @PatchMapping("/api/v2/aiclaw/instances/{actor}")
    @Transactional
    Map<String, Object> patch(@PathVariable String actor, @RequestBody JsonNode input, HttpServletRequest request) {
        var row = owned(actor, humans.require(request).userId(), true);
        String name = input.has("displayName") ? name(input, true) : (String) row.get("display_name");
        String avatar = input.has("avatarUrl") ? avatars.avatarUrl(input) : (String) row.get("avatar_url");
        String persona = input.has("persona") ? text(input, "persona", 16000, true) : (String) row.get("persona");
        boolean wasEnabled = enabled(row);
        boolean enabled = enabled(input, wasEnabled);
        boolean changed = !Objects.equals(name, row.get("display_name"))
                || !Objects.equals(avatar, row.get("avatar_url")) || !Objects.equals(persona, row.get("persona"));
        if (changed || wasEnabled != enabled) {
            db.update("""
                    UPDATE aiclaw_instance SET display_name=?,avatar_url=?,persona=?,enabled=?,
                      config_version=config_version+?,updated_at=UTC_TIMESTAMP(3) WHERE aiclaw_id=?
                    """, name, avatar, persona, enabled, changed ? 1 : 0, actor);
            db.update("""
                    UPDATE account SET display_name=?,avatar_url=?,status=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, name, avatar, enabled ? "ACTIVE" : "DISABLED", actor);
            if (!enabled && wasEnabled) revoke(actor);
        }
        var response = project(row(actor, false), true);
        if (changed) outbox.append("aiclaw.config.updated", actor,
                fields("aiclawId", actor, "configVersion", response.get("configVersion")));
        return response;
    }

    @DeleteMapping("/api/v2/aiclaw/instances/{actor}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void delete(@PathVariable String actor, HttpServletRequest request) {
        owned(actor, humans.require(request).userId(), true);
        db.update("""
                UPDATE aiclaw_instance SET enabled=0,deleted_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE aiclaw_id=?
                """, actor);
        db.update("UPDATE account SET status='DISABLED',updated_at=UTC_TIMESTAMP(3) WHERE id=?", actor);
        revoke(actor);
    }

    @PostMapping("/api/v2/aiclaw/instances/{actor}/rotate-secret")
    @Transactional
    Map<String, Object> rotate(@PathVariable String actor, HttpServletRequest request) {
        owned(actor, humans.require(request).userId(), true);
        String secret = id("") + id("");
        db.update("""
                UPDATE aiclaw_instance SET secret_hash=?,secret_version=secret_version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE aiclaw_id=?
                """, hash(secret), actor);
        revoke(actor);
        return fields("aiclawId", actor, "instanceSecret", secret);
    }

    @PostMapping("/api/v2/plugin/session")
    @Transactional
    Map<String, Object> login(@RequestBody JsonNode input, HttpServletRequest request) {
        humans.rate("plugin-login", humans.clientAddress(request), 120);
        String actor = identifier(input, "aiclawId");
        String secret = text(input, "instanceSecret", 128, true);
        String hint = text(input, "runtimeHint", 64, false);
        var row = row(actor, true);
        if (!enabled(row) || !equal((String) row.get("secret_hash"), hash(secret))) throw problem(401, "AUTH_EXPIRED");
        String token = id("") + id("");
        Instant expires = Instant.now().plusSeconds(86400);
        db.update("""
                INSERT INTO login_session(id,account_id,token_hash,client_type,expires_at,created_at,last_seen_at)
                VALUES (?,?,?,'PLUGIN',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id("s_"), actor, hash(token), java.sql.Timestamp.from(expires));
        if (hint != null) db.update("UPDATE aiclaw_instance SET runtime_hint=? WHERE aiclaw_id=?", hint, actor);
        return fields("aiclawId", actor, "accessToken", token, "expiresAt", HumanSession.time(expires),
                "capabilities", fields("maxTextBytes", 262144));
    }

    @GetMapping("/api/v2/plugin/profile")
    Map<String, Object> profile(HttpServletRequest request) {
        var row = row(require(request).actor(), false);
        if (!enabled(row)) throw problem(401, "AUTH_EXPIRED");
        return project(row, false);
    }

    record Session(String id, String actor) {}

    Session require(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() > 135) throw problem(401, "AUTH_EXPIRED");
        var session = session("s.token_hash", hash(auth.substring(7)));
        if (session == null) throw problem(401, "AUTH_EXPIRED");
        return session;
    }

    Session byId(String id) {
        return session("s.id", id);
    }

    private Session session(String column, String value) {
        return db.query("""
                SELECT s.id,s.account_id FROM login_session s JOIN aiclaw_instance i ON i.aiclaw_id=s.account_id
                JOIN account a ON a.id=s.account_id
                WHERE s.revoked_at IS NULL AND s.expires_at>UTC_TIMESTAMP(3) AND s.client_type='PLUGIN'
                  AND i.enabled=1 AND i.deleted_at IS NULL AND a.status='ACTIVE' AND
                """ + " " + column + "=?", (rs, index) -> new Session(rs.getString(1), rs.getString(2)), value)
                .stream().findFirst().orElse(null);
    }

    Map<String, Object> owned(String actor, String owner, boolean lock) {
        var row = row(identifier(actor), lock);
        if (!owner.equals(row.get("owner_id")) || row.get("deleted_at") != null) throw problem(404, "USER_NOT_FOUND");
        return row;
    }

    Map<String, Object> row(String actor, boolean lock) {
        return db.queryForList("SELECT * FROM aiclaw_instance WHERE aiclaw_id=?" + (lock ? " FOR UPDATE" : ""), actor)
                .stream().findFirst().orElseGet(Map::of);
    }

    static boolean enabled(Map<String, Object> row) {
        Object value = row.get("enabled");
        return row.get("deleted_at") == null && (Boolean.TRUE.equals(value) || value instanceof Number n && n.intValue() == 1);
    }

    private void revoke(String actor) {
        var sessions = db.queryForList("""
                SELECT id FROM login_session WHERE account_id=? AND client_type='PLUGIN' AND revoked_at IS NULL
                """, String.class, actor);
        db.update("""
                UPDATE login_session SET revoked_at=UTC_TIMESTAMP(3)
                WHERE account_id=? AND client_type='PLUGIN' AND revoked_at IS NULL
                """, actor);
        db.update("""
                UPDATE aiclaw_instance SET active_connection_epoch=NULL,route_version=route_version+1 WHERE aiclaw_id=?
                """, actor);
        sessions.forEach(session -> events.publishEvent(new AccountController.SessionRevoked(actor, session)));
    }

    private static Map<String, Object> project(Map<String, Object> row, boolean owner) {
        var response = fields("aiclawId", row.get("aiclaw_id"), "displayName", row.get("display_name"),
                "avatarUrl", row.get("avatar_url"), "persona", row.get("persona"),
                "configVersion", row.get("config_version").toString());
        if (owner) response.put("enabled", enabled(row));
        return response;
    }

    private static String name(JsonNode input, boolean required) {
        String name = text(input, "displayName", 100, required);
        if (name != null && name.isBlank()) throw problem(400, "INVALID_ARGUMENT");
        return name;
    }

    private static boolean enabled(JsonNode input, boolean fallback) {
        if (!input.has("enabled")) return fallback;
        if (!input.path("enabled").isBoolean()) throw problem(400, "INVALID_ARGUMENT");
        return input.path("enabled").booleanValue();
    }
}
