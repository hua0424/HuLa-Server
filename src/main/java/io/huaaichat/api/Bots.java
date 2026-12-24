package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Objects;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class Bots {
    private final JdbcTemplate db;
    private final HumanSession humans;
    private final AvatarController avatars;
    private final Hosts hosts;

    Bots(JdbcTemplate db, HumanSession humans, AvatarController avatars, Hosts hosts) {
        this.db = db;
        this.humans = humans;
        this.avatars = avatars;
        this.hosts = hosts;
    }

    @PostMapping("/api/v2/bots")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> create(@RequestBody JsonNode input, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        String botId = id("bot_");
        String host = identifier(input, "hostId");
        if (!hosts.online(hosts.owned(host, owner, true))) throw problem(503, "HOST_OFFLINE");
        String name = Hosts.name(input, true);
        String avatar = avatars.avatarUrl(input);
        String persona = option(input, "persona", 16000);
        db.update("""
                INSERT INTO account(id,username,display_name,avatar_url,account_type,status,created_at,updated_at)
                VALUES (?,?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, botId, name, avatar);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,avatar_url,persona,framework_id,model_id,
                  reasoning_effort,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, host, owner, name, avatar, persona, framework(input),
                nonBlankOption(input, "modelId", 128), nonBlankOption(input, "reasoningEffort", 32));
        return fields("bot", project(row(botId, false)));
    }

    private static String option(JsonNode input, String key, int size) {
        return input.hasNonNull(key) ? text(input, key, size, true) : null;
    }

    private static String framework(JsonNode input) {
        return input.hasNonNull("frameworkId") ? identifier(input, "frameworkId") : null;
    }

    private static String nonBlankOption(JsonNode input, String key, int size) {
        String value = option(input, key, size);
        if (value != null && value.isBlank()) throw problem(400, "INVALID_ARGUMENT");
        return value;
    }

    @GetMapping("/api/v2/bots")
    Map<String, Object> list(@RequestParam(required = false) String hostId, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        String filter = hostId == null || hostId.isEmpty() ? null : identifier(hostId);
        return fields("items", db.queryForList("""
                SELECT * FROM bot WHERE owner_id=? AND deleted_at IS NULL AND (? IS NULL OR host_id=?) ORDER BY bot_id
                """, owner, filter, filter).stream().map(Bots::project).toList());
    }

    @PatchMapping("/api/v2/bots/{botId}")
    @Transactional
    Map<String, Object> patch(@PathVariable String botId, @RequestBody JsonNode input, HttpServletRequest request) {
        var row = owned(botId, humans.require(request).userId(), true);
        String name = input.has("displayName") ? Hosts.name(input, true) : (String) row.get("display_name");
        String avatar = input.has("avatarUrl") ? avatars.avatarUrl(input) : (String) row.get("avatar_url");
        String persona = input.has("persona") ? option(input, "persona", 16000) : (String) row.get("persona");
        String framework = input.has("frameworkId") ? framework(input) : (String) row.get("framework_id");
        boolean reset = !Objects.equals(framework, row.get("framework_id"));
        String model = reset || input.has("modelId") ? nonBlankOption(input, "modelId", 128) : (String) row.get("model_id");
        String effort = reset && !input.has("modelId") ? null
                : reset || input.has("reasoningEffort") ? nonBlankOption(input, "reasoningEffort", 32) : (String) row.get("reasoning_effort");
        boolean enabled = Hosts.enabled(input, Hosts.enabled(row));
        if (reset || enabled != Hosts.enabled(row) || !Objects.equals(model, row.get("model_id"))
                || !Objects.equals(effort, row.get("reasoning_effort")) || !Objects.equals(name, row.get("display_name"))
                || !Objects.equals(avatar, row.get("avatar_url")) || !Objects.equals(persona, row.get("persona"))) {
            db.update("""
                    UPDATE bot SET display_name=?,avatar_url=?,persona=?,enabled=?,framework_id=?,model_id=?,
                      reasoning_effort=?,context_generation=context_generation+?,config_version=config_version+1,
                      updated_at=UTC_TIMESTAMP(3) WHERE bot_id=?
                    """, name, avatar, persona, enabled, framework, model, effort, reset ? 1 : 0, botId);
            db.update("""
                    UPDATE account SET display_name=?,avatar_url=?,status=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, name, avatar, enabled ? "ACTIVE" : "DISABLED", botId);
        }
        return fields("bot", project(row(botId, false)));
    }

    @DeleteMapping("/api/v2/bots/{botId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void delete(@PathVariable String botId, HttpServletRequest request) {
        owned(botId, humans.require(request).userId(), true);
        db.update("""
                UPDATE bot SET enabled=0,deleted_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE bot_id=?
                """, botId);
        db.update("UPDATE account SET status='DISABLED',updated_at=UTC_TIMESTAMP(3) WHERE id=?", botId);
    }

    Map<String, Object> owned(String botId, String owner, boolean lock) {
        var row = row(identifier(botId), lock);
        if (!owner.equals(row.get("owner_id")) || row.get("deleted_at") != null) throw problem(404, "USER_NOT_FOUND");
        return row;
    }

    Map<String, Object> row(String botId, boolean lock) {
        return db.queryForList("SELECT * FROM bot WHERE bot_id=?" + (lock ? " FOR UPDATE" : ""), botId)
                .stream().findFirst().orElseGet(Map::of);
    }

    static Map<String, Object> project(Map<String, Object> row) {
        return fields("botId", row.get("bot_id"), "hostId", row.get("host_id"), "displayName", row.get("display_name"),
                "avatarUrl", row.get("avatar_url"), "persona", row.get("persona"), "enabled", Hosts.enabled(row),
                "frameworkId", row.get("framework_id"), "modelId", row.get("model_id"),
                "reasoningEffort", row.get("reasoning_effort"), "contextGeneration", row.get("context_generation").toString(),
                "configVersion", row.get("config_version").toString());
    }
}
