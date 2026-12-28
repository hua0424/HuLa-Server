package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class Hosts {
    private final JdbcTemplate db;
    private final HumanSession humans;
    private final RealtimeRouter routes;
    private final ApplicationEventPublisher events;
    private final Outbox outbox;
    private final SystemConfigStore configStore;

    Hosts(JdbcTemplate db, HumanSession humans, RealtimeRouter routes,
          ApplicationEventPublisher events, Outbox outbox) {
        this(db, humans, routes, events, outbox, null);
    }

    @Autowired
    Hosts(JdbcTemplate db, HumanSession humans, RealtimeRouter routes,
          ApplicationEventPublisher events, Outbox outbox, SystemConfigStore configStore) {
        this.db = db;
        this.humans = humans;
        this.routes = routes;
        this.events = events;
        this.outbox = outbox;
        this.configStore = configStore;
    }

    @PostMapping("/api/v2/hosts")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> create(@RequestBody JsonNode input, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        String hostId = id("h_");
        String secret = id("hs_") + id("");
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,created_at,updated_at)
                VALUES (?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, hostId, owner, name(input, true), hash(secret));
        return fields("host", project(row(hostId, false)), "hostSecret", secret);
    }

    @GetMapping("/api/v2/hosts")
    Map<String, Object> list(HttpServletRequest request) {
        return fields("items", db.queryForList("""
                SELECT * FROM bot_host WHERE owner_id=? AND deleted_at IS NULL ORDER BY host_id
                """, humans.require(request).userId()).stream().map(this::project).toList());
    }

    @PatchMapping("/api/v2/hosts/{hostId}")
    @Transactional
    Map<String, Object> patch(@PathVariable String hostId, @RequestBody JsonNode input, HttpServletRequest request) {
        var row = owned(hostId, humans.require(request).userId(), true);
        String name = input.has("displayName") ? name(input, true) : (String) row.get("display_name");
        boolean active = enabled(input, enabled(row));
        db.update("UPDATE bot_host SET display_name=?,enabled=?,updated_at=UTC_TIMESTAMP(3) WHERE host_id=?", name, active, hostId);
        if (!active && enabled(row)) revoke(hostId);
        return fields("host", project(row(hostId, false)));
    }

    @DeleteMapping("/api/v2/hosts/{hostId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void delete(@PathVariable String hostId, HttpServletRequest request) {
        owned(hostId, humans.require(request).userId(), true);
        db.update("UPDATE bot_host SET enabled=0,deleted_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3) WHERE host_id=?", hostId);
        for (String bot : db.queryForList("SELECT bot_id FROM bot WHERE host_id=? AND deleted_at IS NULL ORDER BY bot_id FOR UPDATE",
                String.class, hostId)) {
            db.update("UPDATE bot SET enabled=0,deleted_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3) WHERE bot_id=?", bot);
            db.update("UPDATE account SET status='DISABLED',updated_at=UTC_TIMESTAMP(3) WHERE id=?", bot);
        }
        revoke(hostId);
    }

    @PostMapping("/api/v2/hosts/{hostId}/secret/rotate")
    @Transactional
    Map<String, Object> rotate(@PathVariable String hostId, HttpServletRequest request) {
        owned(hostId, humans.require(request).userId(), true);
        String secret = id("hs_") + id("");
        db.update("""
                UPDATE bot_host SET secret_hash=?,secret_version=secret_version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE host_id=?
                """, hash(secret), hostId);
        revoke(hostId);
        return fields("hostId", hostId, "secretVersion", row(hostId, false).get("secret_version"), "hostSecret", secret);
    }

    @PostMapping("/api/v2/host/session")
    @Transactional
    Map<String, Object> login(@RequestBody JsonNode input, HttpServletRequest request) {
        humans.rate("host-login", humans.clientAddress(request), 120);
        String hostId = identifier(input, "hostId");
        String secret = text(input, "hostSecret", 128, true);
        var row = row(hostId, true);
        if (!enabled(row) || !equal((String) row.get("secret_hash"), hash(secret))) throw problem(401, "AUTH_EXPIRED");
        String token = id("") + id("");
        Instant expires = Instant.now().plusSeconds(86400);
        db.update("""
                INSERT INTO login_session(id,account_id,token_hash,client_type,expires_at,created_at,last_seen_at)
                VALUES (?,?,?,'HOST',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id("s_"), hostId, hash(token), java.sql.Timestamp.from(expires));
        int replyInlineMaxBytes = configStore != null
                ? configStore.replyInlineMaxBytes()
                : SystemConfigStore.DEFAULT_REPLY_INLINE_MAX_BYTES;
        return fields("hostId", hostId, "accessToken", token, "expiresAt", HumanSession.time(expires),
                "capabilities", fields("replyInlineMaxBytes", replyInlineMaxBytes));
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
                SELECT s.id,s.account_id FROM login_session s JOIN bot_host i ON i.host_id=s.account_id
                WHERE s.revoked_at IS NULL AND s.expires_at>UTC_TIMESTAMP(3) AND s.client_type='HOST'
                  AND i.enabled=1 AND i.deleted_at IS NULL AND
                """ + " " + column + "=?", (rs, index) -> new Session(rs.getString(1), rs.getString(2)), value)
                .stream().findFirst().orElse(null);
    }

    Map<String, Object> owned(String hostId, String owner, boolean lock) {
        var row = row(identifier(hostId), lock);
        if (!owner.equals(row.get("owner_id")) || row.get("deleted_at") != null) throw problem(404, "USER_NOT_FOUND");
        return row;
    }

    Map<String, Object> route(String hostId, boolean lock) {
        return db.queryForList("""
                SELECT enabled,deleted_at,active_connection_epoch,route_version FROM bot_host WHERE host_id=?
                """ + (lock ? " FOR UPDATE" : ""), hostId).stream().findFirst().orElseGet(Map::of);
    }

    Map<String, Object> routeForShare(String hostId) {
        return db.queryForList("""
                SELECT enabled,deleted_at,active_connection_epoch,route_version FROM bot_host WHERE host_id=? LOCK IN SHARE MODE
                """, hostId).stream().findFirst().orElseGet(Map::of);
    }

    static boolean isActiveConnection(Map<String, Object> hostRow, String connectionEpoch) {
        return hostRow != null && enabled(hostRow)
                && connectionEpoch != null && connectionEpoch.equals(hostRow.get("active_connection_epoch"));
    }

    static void lockHostsForShare(JdbcTemplate db, Collection<String> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) return;
        for (String hostId : new TreeSet<>(hostIds)) {
            db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", hostId);
        }
    }

    String requireActiveEpoch(String hostId) {
        return requireActiveEpoch(route(hostId, false));
    }

    String requireActiveEpoch(Map<String, Object> hostRow) {
        String activeEpoch = (String) hostRow.get("active_connection_epoch");
        if (!enabled(hostRow) || activeEpoch == null || activeEpoch.isBlank()) {
            throw problem(503, "HOST_OFFLINE");
        }
        return activeEpoch;
    }

    @Transactional
    Map<String, Object> authorizeConnection(String hostId, String sessionId, String connectionEpoch) {
        route(hostId, true);
        var session = byId(sessionId);
        if (session == null || !hostId.equals(session.actor())) {
            return fields("valid", false);
        }
        JsonNode prior = routes.hostRoute(hostId);
        db.update("""
                UPDATE bot_host SET active_connection_epoch=?,last_seen_at=UTC_TIMESTAMP(3),route_version=route_version+1
                WHERE host_id=?
                """, connectionEpoch, hostId);
        String routeVersion = route(hostId, false).get("route_version").toString();
        return fields("valid", true, "routeVersion", routeVersion, "prior", prior);
    }

    Map<String, Object> row(String hostId, boolean lock) {
        return db.queryForList("SELECT * FROM bot_host WHERE host_id=?" + (lock ? " FOR UPDATE" : ""), hostId)
                .stream().findFirst().orElseGet(Map::of);
    }

    static boolean enabled(Map<String, Object> row) {
        Object value = row.get("enabled");
        return row.get("deleted_at") == null && (Boolean.TRUE.equals(value) || value instanceof Number n && n.intValue() == 1);
    }

    private void revoke(String hostId) {
        var sessions = db.queryForList("""
                SELECT id FROM login_session WHERE account_id=? AND client_type='HOST' AND revoked_at IS NULL
                """, String.class, hostId);
        db.update("""
                UPDATE login_session SET revoked_at=UTC_TIMESTAMP(3)
                WHERE account_id=? AND client_type='HOST' AND revoked_at IS NULL
                """, hostId);
        db.update("""
                UPDATE bot_host SET active_connection_epoch=NULL,route_version=route_version+1 WHERE host_id=?
                """, hostId);
        sessions.forEach(session -> events.publishEvent(new AccountController.SessionRevoked(hostId, session)));
    }

    boolean online(Map<String, Object> row) {
        if (!enabled(row) || row.get("active_connection_epoch") == null) return false;
        try {
            var route = routes.hostRoute((String) row.get("host_id"));
            return route != null && row.get("active_connection_epoch").equals(route.path("connectionEpoch").textValue());
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return false;
        }
    }

    private Map<String, Object> project(Map<String, Object> row) {
        var id = row.get("host_id");
        return fields("hostId", id, "displayName", row.get("display_name"), "enabled", enabled(row),
                "online", online(row), "osPlatform", row.get("os_platform"), "osArch", row.get("os_arch"),
                "frameworks", outbox.parse(Objects.toString(row.get("frameworks_json"), "[]")),
                "catalogVersion", row.get("catalog_version").toString(),
                "botCount", db.queryForObject("SELECT COUNT(*) FROM bot WHERE host_id=? AND deleted_at IS NULL", Integer.class, id));
    }

    static String name(JsonNode input, boolean required) {
        String name = text(input, "displayName", 100, required);
        if (name != null && name.isBlank()) throw problem(400, "INVALID_ARGUMENT");
        return name;
    }

    static boolean enabled(JsonNode input, boolean fallback) {
        if (!input.has("enabled")) return fallback;
        if (!input.path("enabled").isBoolean()) throw problem(400, "INVALID_ARGUMENT");
        return input.path("enabled").booleanValue();
    }

    @Transactional
    Map<String, Object> report(String host, String epoch, JsonNode data) {
        var current = row(host, true);
        if (!enabled(current) || !epoch.equals(current.get("active_connection_epoch"))) throw problem(503, "HOST_OFFLINE");
        var frameworks = data.path("frameworks");
        if (!host.equals(identifier(data, "hostId")) || !frameworks.isArray()) throw problem(400, "INVALID_ARGUMENT");
        for (var framework : frameworks) {
            if (!java.util.Set.of("logged_in", "logged_out", "unknown").contains(framework.path("authStatus").asText())
                    || !framework.path("installed").isBoolean() || !framework.path("supportsEffort").isBoolean()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            identifier(framework, "id");
            text(framework, "displayName", 100, true);
        }
        String platform = text(data, "osPlatform", 32, true);
        String arch = text(data, "osArch", 32, true);
        db.update("""
                UPDATE bot_host SET os_platform=?,os_arch=?,frameworks_json=?,models_cache_json=NULL,
                  catalog_version=catalog_version+1,updated_at=UTC_TIMESTAMP(3) WHERE host_id=?
                """, platform, arch, outbox.encode(frameworks), host);
        return fields("hostId", host, "osPlatform", platform, "osArch", arch, "frameworks", frameworks,
                "catalogVersion", row(host, false).get("catalog_version").toString(), "scannedAt", HumanSession.time(Instant.now()));
    }

    @Transactional
    void cache(String host, String epoch, Object version, String framework, Map<String, Object> item) {
        var current = row(host, true);
        if (!enabled(current) || !epoch.equals(current.get("active_connection_epoch"))) throw problem(503, "HOST_OFFLINE");
        if (!version.equals(current.get("catalog_version"))) return;
        var cache = (com.fasterxml.jackson.databind.node.ObjectNode) outbox.parse(Objects.toString(current.get("models_cache_json"), "{}"));
        cache.set(framework, outbox.parse(outbox.encode(item)));
        db.update("UPDATE bot_host SET models_cache_json=? WHERE host_id=?", outbox.encode(cache), host);
    }
}
