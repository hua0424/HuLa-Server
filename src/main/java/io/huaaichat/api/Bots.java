package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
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
    private final GroupRoomsController groups;

    Bots(JdbcTemplate db, HumanSession humans, AvatarController avatars, Hosts hosts) {
        this(db, humans, avatars, hosts, null);
    }

    @Autowired
    Bots(JdbcTemplate db, HumanSession humans, AvatarController avatars, Hosts hosts, GroupRoomsController groups) {
        this.db = db;
        this.humans = humans;
        this.avatars = avatars;
        this.hosts = hosts;
        this.groups = groups;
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
        String description = AccountController.description(input);
        String persona = option(input, "persona", 16000);
        String sharePolicy = input.has("sharePolicy")
                ? BotPolicy.SharePolicy.parse(text(input, "sharePolicy", 16, true)).name()
                : BotPolicy.SharePolicy.PRIVATE.name();
        db.update("""
                INSERT INTO account(id,username,display_name,avatar_url,description,account_type,status,created_at,updated_at)
                VALUES (?,?,?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, botId, name, avatar, description);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,avatar_url,persona,framework_id,model_id,
                  reasoning_effort,share_policy,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, host, owner, name, avatar, persona, framework(input),
                nonBlankOption(input, "modelId", 128), nonBlankOption(input, "reasoningEffort", 32), sharePolicy);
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
                SELECT b.*,a.description FROM bot b LEFT JOIN account a ON a.id=b.bot_id
                WHERE b.owner_id=? AND b.deleted_at IS NULL AND (? IS NULL OR b.host_id=?) ORDER BY b.bot_id
                """, owner, filter, filter).stream().map(Bots::project).toList());
    }

    @PatchMapping("/api/v2/bots/{botId}")
    @Transactional
    Map<String, Object> patch(@PathVariable String botId, @RequestBody JsonNode input, HttpServletRequest request) {
        var row = owned(botId, humans.require(request).userId(), true);
        var descRows = db.queryForList("SELECT description FROM account WHERE id=?", String.class, botId);
        String currentDescription = descRows.isEmpty() ? null : descRows.getFirst();
        String name = input.has("displayName") ? Hosts.name(input, true) : (String) row.get("display_name");
        String avatar = input.has("avatarUrl") ? avatars.avatarUrl(input) : (String) row.get("avatar_url");
        String description = input.has("description") ? AccountController.description(input) : currentDescription;
        String persona = input.has("persona") ? option(input, "persona", 16000) : (String) row.get("persona");
        String sharePolicy = input.has("sharePolicy")
                ? BotPolicy.SharePolicy.parse(text(input, "sharePolicy", 16, true)).name()
                : (String) row.get("share_policy");
        String framework = input.has("frameworkId") ? framework(input) : (String) row.get("framework_id");
        boolean reset = !Objects.equals(framework, row.get("framework_id"));
        String model = reset || input.has("modelId") ? nonBlankOption(input, "modelId", 128) : (String) row.get("model_id");
        String effort = reset && !input.has("modelId") ? null
                : reset || input.has("reasoningEffort") ? nonBlankOption(input, "reasoningEffort", 32) : (String) row.get("reasoning_effort");
        boolean enabled = Hosts.enabled(input, Hosts.enabled(row));
        boolean runtimeChanged = reset || enabled != Hosts.enabled(row) || !Objects.equals(model, row.get("model_id"))
                || !Objects.equals(effort, row.get("reasoning_effort")) || !Objects.equals(name, row.get("display_name"))
                || !Objects.equals(avatar, row.get("avatar_url")) || !Objects.equals(persona, row.get("persona"));
        boolean sharePolicyChanged = !Objects.equals(sharePolicy, row.get("share_policy"));
        boolean descriptionChanged = !Objects.equals(description, currentDescription);
        if (runtimeChanged || sharePolicyChanged) {
            db.update("""
                    UPDATE bot SET display_name=?,avatar_url=?,persona=?,enabled=?,share_policy=?,framework_id=?,model_id=?,
                      reasoning_effort=?,context_generation=context_generation+?,config_version=config_version+?,
                      updated_at=UTC_TIMESTAMP(3) WHERE bot_id=?
                    """, name, avatar, persona, enabled, sharePolicy, framework, model, effort,
                    reset ? 1 : 0, runtimeChanged ? 1 : 0, botId);
        }
        if (runtimeChanged || descriptionChanged) {
            db.update("""
                    UPDATE account SET display_name=?,avatar_url=?,description=?,status=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, name, avatar, description, enabled ? "ACTIVE" : "DISABLED", botId);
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

    @GetMapping("/api/v2/bots/{botId}/runtime")
    @Transactional(readOnly = true)
    Map<String, Object> runtime(@PathVariable String botId,
                                @RequestParam(required = false) String roomId,
                                HttpServletRequest request) {
        String actor = humans.require(request).userId();
        String targetBotId = identifier(botId);
        var botRows = db.queryForList("""
                SELECT b.bot_id, b.owner_id, b.framework_id, b.model_id, b.reasoning_effort,
                       b.enabled, b.deleted_at, a.status
                FROM bot b
                JOIN account a ON a.id = b.bot_id
                WHERE b.bot_id = ?
                """, targetBotId);
        if (botRows.isEmpty()
                || botRows.getFirst().get("deleted_at") != null
                || !"ACTIVE".equals(botRows.getFirst().get("status"))) {
            throw problem(404, "BOT_NOT_FOUND");
        }
        var botRow = botRows.getFirst();
        if (roomId != null && !roomId.isEmpty()) {
            String rid = identifier(roomId);
            RoomAccess access = RoomAccessPolicy.access(db, rid, actor, false, false);
            boolean botActiveInRoom = !db.queryForList(
                    "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                    rid, targetBotId).isEmpty();
            boolean botActiveInParent = !(access.isTopic() && "GROUP".equals(access.parentRoomType()))
                    || !db.queryForList(
                    "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                    access.governanceRoomId(), targetBotId).isEmpty();
            if (!botActiveInRoom || !botActiveInParent) {
                throw problem(404, "MEMBER_NOT_FOUND");
            }
            var roomMeta = new RoomBotConfigs.RoomMeta(
                    rid, access.roomType(),
                    access.isTopic() ? access.governanceRoomId() : null,
                    access.parentRoomType());
            EffectiveBotConfig effective = RoomBotConfigs.resolveEffective(db, roomMeta, targetBotId, botRow);
            return fields(
                    "botId", targetBotId,
                    "roomId", rid,
                    "frameworkId", effective.frameworkId(),
                    "modelId", effective.modelId(),
                    "reasoningEffort", effective.reasoningEffort());
        }
        boolean visible = actor.equals(botRow.get("owner_id"))
                || ContactsController.isFriend(db, ContactsController.Pair.of(actor, targetBotId))
                || Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (
                          SELECT 1 FROM room_member m1
                          JOIN room_member m2 ON m2.room_id = m1.room_id AND m2.user_id = ? AND m2.active = 1
                          JOIN room r ON r.id = m1.room_id AND r.room_type = 'GROUP' AND r.dissolved_at IS NULL
                          WHERE m1.user_id = ? AND m1.active = 1
                        )
                        """, Boolean.class, targetBotId, actor));
        if (!visible) {
            throw problem(404, "BOT_NOT_FOUND");
        }
        EffectiveBotConfig effective = EffectiveBotConfig.resolve(botRow, null, null);
        return fields(
                "botId", targetBotId,
                "frameworkId", effective.frameworkId(),
                "modelId", effective.modelId(),
                "reasoningEffort", effective.reasoningEffort());
    }

    @GetMapping("/api/v2/bots/{botId}/access")
    @Transactional(readOnly = true)
    Map<String, Object> access(@PathVariable String botId, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        owned(botId, owner, false);
        var friends = db.queryForList("SELECT " + AccountController.publicColumns("a") + """
                ,f.created_at FROM friendship f
                JOIN account a ON a.id=IF(f.pair_low_id=?,f.pair_high_id,f.pair_low_id)
                WHERE (f.pair_low_id=? OR f.pair_high_id=?) AND a.id<>? AND a.status='ACTIVE'
                ORDER BY f.created_at DESC,a.id ASC
                """, botId, botId, botId, owner).stream()
                .map(row -> fields("user", AccountController.publicUser(row),
                        "createdAt", RoomAccessPolicy.time(row.get("created_at"))))
                .toList();
        var groupList = db.queryForList("""
                SELECT r.id AS room_id,r.name,r.avatar_url,m.joined_at
                FROM room_member m JOIN room r ON r.id=m.room_id
                WHERE m.user_id=? AND m.active=1 AND r.room_type='GROUP' AND r.dissolved_at IS NULL
                ORDER BY m.joined_at DESC,r.id ASC
                """, botId).stream()
                .map(row -> fields("roomId", row.get("room_id"), "name", row.get("name"),
                        "avatarUrl", row.get("avatar_url"),
                        "joinedAt", RoomAccessPolicy.time(row.get("joined_at"))))
                .toList();
        return fields("friends", friends, "groups", groupList);
    }

    @DeleteMapping("/api/v2/bots/{botId}/groups/{roomId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    void removeGroup(@PathVariable String botId, @PathVariable String roomId, HttpServletRequest request) {
        owned(botId, humans.require(request).userId(), true);
        String room = identifier(roomId);
        if (db.queryForList("SELECT id FROM room WHERE id=? AND room_type='GROUP' AND dissolved_at IS NULL FOR UPDATE", room).isEmpty()) {
            return;
        }
        var member = db.queryForList("SELECT active FROM room_member WHERE room_id=? AND user_id=?", room, botId);
        if (!member.isEmpty() && RoomAccessPolicy.bool(member.getFirst().get("active"))) {
            groups.remove(room, botId, "MEMBER_REMOVED");
        }
    }

    @DeleteMapping("/api/v2/bots/{botId}/friends/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    void removeFriend(@PathVariable String botId, @PathVariable String userId, HttpServletRequest request) {
        owned(botId, humans.require(request).userId(), true);
        var pair = ContactsController.Pair.of(botId, identifier(userId));
        db.update("DELETE FROM friendship WHERE pair_low_id=? AND pair_high_id=?", pair.low(), pair.high());
    }

    Map<String, Object> owned(String botId, String owner, boolean lock) {
        var row = row(identifier(botId), lock);
        if (!owner.equals(row.get("owner_id")) || row.get("deleted_at") != null) throw problem(404, "USER_NOT_FOUND");
        return row;
    }

    Map<String, Object> row(String botId, boolean lock) {
        String sql = lock
                ? "SELECT * FROM bot WHERE bot_id=? FOR UPDATE"
                : "SELECT b.*,a.description FROM bot b LEFT JOIN account a ON a.id=b.bot_id WHERE b.bot_id=?";
        return db.queryForList(sql, botId).stream().findFirst().orElseGet(Map::of);
    }

    static Map<String, Object> project(Map<String, Object> row) {
        return fields("botId", row.get("bot_id"), "hostId", row.get("host_id"), "displayName", row.get("display_name"),
                "avatarUrl", row.get("avatar_url"), "description", row.get("description"),
                "persona", row.get("persona"), "enabled", Hosts.enabled(row),
                "sharePolicy", row.get("share_policy"),
                "frameworkId", row.get("framework_id"), "modelId", row.get("model_id"),
                "reasoningEffort", row.get("reasoning_effort"), "contextGeneration", row.get("context_generation").toString(),
                "configVersion", row.get("config_version").toString());
    }
}
