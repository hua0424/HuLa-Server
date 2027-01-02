package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.api.RoomAccessPolicy.bool;
import static io.huaaichat.api.RoomAccessPolicy.nullableTime;
import static io.huaaichat.api.RoomAccessPolicy.time;

/**
 * Unified room-scoped Bot 4-field override controller and shared kernel (#650).
 *
 * <p>Serves {@code GET /api/v2/rooms/{roomId}/bot-configs} and {@code PUT /api/v2/rooms/{roomId}/bot-configs/{botId}}
 * for {@code GROUP} main rooms, {@code GROUP} topics, and {@code DIRECT} topics (explicitly rejecting {@code DIRECT}
 * main rooms with {@code 400 INVALID_ARGUMENT}). Also backs the #645 {@code /topics/{topicId}/bot-workspaces}
 * thin proxies and provides unlocked primary-key point lookups for {@link BotTasks} and {@link Bots}.
 */
@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
@Transactional(isolation = Isolation.READ_COMMITTED)
class RoomBotConfigs {
    static final int MAX_CUSTOM_CWD_CODE_POINTS = 1024;
    static final int MAX_FRAMEWORK_ID_CODE_POINTS = 64;
    static final int MAX_MODEL_ID_CODE_POINTS = 128;
    static final int MAX_REASONING_EFFORT_CODE_POINTS = 32;

    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final RoomAccessPolicy accessPolicy;

    @Autowired
    RoomBotConfigs(JdbcTemplate db, HumanSession sessions, RoomAccessPolicy accessPolicy) {
        this.db = db;
        this.sessions = sessions;
        this.accessPolicy = accessPolicy;
    }

    record RoomMeta(String roomId, String roomType, String parentRoomId, String parentRoomType) {
        boolean isTopic() {
            return "TOPIC".equals(roomType);
        }
    }

    @GetMapping("/rooms/{roomId}/bot-configs")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> list(@PathVariable String roomId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String rid = identifier(roomId);
        // Check membership/access before room-type validation (MF-3 invariant).
        RoomAccess access = accessPolicy.access(rid, actor, false, false);
        if (!"GROUP".equals(access.roomType()) && !"TOPIC".equals(access.roomType())) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return fields("roomId", rid, "items", listOwnedBotConfigs(rid, access, actor));
    }

    @PutMapping("/rooms/{roomId}/bot-configs/{botId}")
    Map<String, Object> put(@PathVariable String roomId,
                            @PathVariable String botId,
                            @RequestBody JsonNode input,
                            HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String rid = identifier(roomId);
        String targetBotId = identifier(botId);
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        ParsedPatch patch = parsePatch(input, false);
        RoomAccess access = lockRoomAndAuthorize(rid, actor);
        String forbiddenCode = access.isTopic() ? "TOPIC_PERMISSION_DENIED" : "GROUP_PERMISSION_DENIED";
        return upsertResolved(rid, access, targetBotId, actor, patch, forbiddenCode);
    }

    /**
     * Thin-proxy helper for {@code GET /api/v2/topics/{topicId}/bot-workspaces}.
     */
    List<Map<String, Object>> listOwnedBotConfigs(String roomId, RoomAccess access, String actor) {
        boolean groupTopic = access.isTopic() && "GROUP".equals(access.parentRoomType());
        List<Map<String, Object>> rows;
        if (groupTopic) {
            rows = db.queryForList("""
                    SELECT b.bot_id, c.custom_cwd, c.framework_id, c.model_id, c.reasoning_effort,
                           c.config_generation, c.workspace_generation, c.updated_at,
                           EXISTS (
                             SELECT 1 FROM bot_task bt
                             WHERE bt.room_id = ? AND bt.target_bot_id = b.bot_id
                             LIMIT 1
                           ) AS has_conversation
                    FROM room_member tm
                    JOIN room_member pm ON pm.room_id = ? AND pm.user_id = tm.user_id AND pm.active = 1
                    JOIN bot b ON b.bot_id = tm.user_id AND b.owner_id = ? AND b.enabled = 1 AND b.deleted_at IS NULL
                    JOIN account a ON a.id = b.bot_id AND a.status = 'ACTIVE'
                    LEFT JOIN room_bot_config c ON c.room_id = tm.room_id AND c.bot_id = b.bot_id
                    WHERE tm.room_id = ? AND tm.active = 1
                    ORDER BY b.bot_id
                    """, roomId, access.governanceRoomId(), actor, roomId);
        } else {
            rows = db.queryForList("""
                    SELECT b.bot_id, c.custom_cwd, c.framework_id, c.model_id, c.reasoning_effort,
                           c.config_generation, c.workspace_generation, c.updated_at,
                           EXISTS (
                             SELECT 1 FROM bot_task bt
                             WHERE bt.room_id = ? AND bt.target_bot_id = b.bot_id
                             LIMIT 1
                           ) AS has_conversation
                    FROM room_member tm
                    JOIN bot b ON b.bot_id = tm.user_id AND b.owner_id = ? AND b.enabled = 1 AND b.deleted_at IS NULL
                    JOIN account a ON a.id = b.bot_id AND a.status = 'ACTIVE'
                    LEFT JOIN room_bot_config c ON c.room_id = tm.room_id AND c.bot_id = b.bot_id
                    WHERE tm.room_id = ? AND tm.active = 1
                    ORDER BY b.bot_id
                    """, roomId, actor, roomId);
        }

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var row : rows) {
            Object cfgGen = row.get("config_generation");
            Object wsGen = row.get("workspace_generation");
            items.add(fields(
                    "botId", row.get("bot_id"),
                    "customCwd", row.get("custom_cwd"),
                    "frameworkId", row.get("framework_id"),
                    "modelId", row.get("model_id"),
                    "reasoningEffort", row.get("reasoning_effort"),
                    "configGeneration", cfgGen == null ? "1" : cfgGen.toString(),
                    "workspaceGeneration", wsGen == null ? "1" : wsGen.toString(),
                    "hasConversation", bool(row.get("has_conversation")),
                    "updatedAt", nullableTime(row.get("updated_at"))));
        }
        return items;
    }

    /**
     * Locates and locks a TOPIC room in positive lock order (parent {@code LOCK IN SHARE MODE} -> topic {@code FOR UPDATE})
     * and performs a single {@link RoomAccessPolicy#access} check. Missing, dissolved, non-topic, parent-dissolved, and
     * non-member requests all unify on {@code 404 ROOM_FORBIDDEN}.
     */
    RoomAccess lockTopicAndAuthorize(String topicId, String actor) {
        var lookup = db.queryForList("""
                SELECT parent_room_id FROM room
                WHERE id = ? AND room_type = 'TOPIC' AND dissolved_at IS NULL
                """, topicId);
        if (lookup.isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        String parentId = (String) lookup.getFirst().get("parent_room_id");
        if (parentId == null) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        return lockTopicByParentAndAuthorize(topicId, parentId, actor);
    }

    /**
     * Inserts initial bot workspaces during {@code POST /api/v2/rooms/{roomId}/topics}.
     * Preserves #645 contract: initial row uses {@code config_generation=1, workspace_generation=1}.
     */
    void insertInitialWorkspaces(String topicId, Map<String, String> initialWorkspaces, String actor) {
        for (var entry : initialWorkspaces.entrySet()) {
            if (entry.getValue() != null) {
                db.update("""
                        INSERT INTO room_bot_config(room_id,bot_id,custom_cwd,config_generation,workspace_generation,updated_by,updated_at)
                        VALUES (?,?,?,1,1,?,UTC_TIMESTAMP(3))
                        """, topicId, entry.getKey(), entry.getValue(), actor);
            }
        }
    }

    private RoomAccess lockTopicByParentAndAuthorize(String topicId, String parentId, String actor) {
        // Positive lock order matching #636 / #645: parent (LOCK IN SHARE MODE) -> topic (FOR UPDATE).
        var parentRows = db.queryForList("""
                SELECT id, room_type FROM room
                WHERE id = ? AND dissolved_at IS NULL
                LOCK IN SHARE MODE
                """, parentId);
        if (parentRows.isEmpty() || parentRows.getFirst().get("room_type") == null) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        var topicRows = db.queryForList("""
                SELECT id, parent_room_id FROM room
                WHERE id = ? AND room_type = 'TOPIC' AND dissolved_at IS NULL
                FOR UPDATE
                """, topicId);
        if (topicRows.isEmpty() || !parentId.equals(topicRows.getFirst().get("parent_room_id"))) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        return accessPolicy.access(topicId, actor, false, false);
    }

    private RoomAccess lockRoomAndAuthorize(String roomId, String actor) {
        var lookup = db.queryForList("""
                SELECT id, room_type, parent_room_id, dissolved_at FROM room WHERE id = ?
                """, roomId);
        if (lookup.isEmpty() || lookup.getFirst().get("dissolved_at") != null) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        String roomType = (String) lookup.getFirst().get("room_type");
        if ("TOPIC".equals(roomType)) {
            String parentId = (String) lookup.getFirst().get("parent_room_id");
            if (parentId == null) {
                throw problem(404, "ROOM_FORBIDDEN");
            }
            return lockTopicByParentAndAuthorize(roomId, parentId, actor);
        }
        if ("GROUP".equals(roomType)) {
            var groupRows = db.queryForList("""
                    SELECT id FROM room
                    WHERE id = ? AND room_type = 'GROUP' AND dissolved_at IS NULL
                    FOR UPDATE
                    """, roomId);
            if (groupRows.isEmpty()) {
                throw problem(404, "ROOM_FORBIDDEN");
            }
            return accessPolicy.access(roomId, actor, false, false);
        }
        // DIRECT (or any other non-GROUP/TOPIC room): authenticate membership first (MF-3 -> 404 for non-members),
        // then explicitly reject DIRECT main rooms with 400 INVALID_ARGUMENT.
        accessPolicy.access(roomId, actor, false, false);
        throw problem(400, "INVALID_ARGUMENT");
    }

    /**
     * Persists an already-validated {@link ParsedPatch} under a room lock already held and authorized by the caller.
     */
    Map<String, Object> upsertResolved(String roomId, RoomAccess access, String targetBotId,
                                       String actor, ParsedPatch patch, String forbiddenCode) {
        var botRows = db.queryForList("""
                SELECT b.bot_id, b.owner_id, b.enabled, b.deleted_at, a.status
                FROM bot b JOIN account a ON a.id = b.bot_id
                WHERE b.bot_id = ?
                """, targetBotId);
        if (botRows.isEmpty() || botRows.getFirst().get("deleted_at") != null
                || !bool(botRows.getFirst().get("enabled"))
                || !"ACTIVE".equals(botRows.getFirst().get("status"))) {
            throw problem(404, "BOT_NOT_FOUND");
        }
        if (!actor.equals(botRows.getFirst().get("owner_id"))) {
            throw problem(403, forbiddenCode);
        }

        boolean botActiveInRoom = !db.queryForList(
                "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                roomId, targetBotId).isEmpty();
        boolean botActiveInParent = !(access.isTopic() && "GROUP".equals(access.parentRoomType()))
                || !db.queryForList(
                "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                access.governanceRoomId(), targetBotId).isEmpty();
        if (!botActiveInRoom || !botActiveInParent) {
            throw problem(404, "MEMBER_NOT_FOUND");
        }

        var existing = db.queryForList("""
                SELECT custom_cwd, framework_id, model_id, reasoning_effort,
                       config_generation, workspace_generation, updated_at
                FROM room_bot_config
                WHERE room_id=? AND bot_id=?
                FOR UPDATE
                """, roomId, targetBotId);

        if (existing.isEmpty()) {
            String newCwd = patch.hasCustomCwd ? patch.customCwd : null;
            String newFramework = patch.hasFrameworkId ? patch.frameworkId : null;
            String newModel = patch.hasModelId ? patch.modelId : null;
            String newEffort = (newFramework != null && !patch.hasModelId)
                    ? null
                    : (patch.hasReasoningEffort ? patch.reasoningEffort : null);
            if (newCwd == null && newFramework == null && newModel == null && newEffort == null) {
                return fields(
                        "roomId", roomId,
                        "botId", targetBotId,
                        "customCwd", null,
                        "frameworkId", null,
                        "modelId", null,
                        "reasoningEffort", null,
                        "configGeneration", "1",
                        "workspaceGeneration", "1",
                        "updatedAt", null);
            }
            long cfgGen = newFramework != null ? 2L : 1L;
            long wsGen = newCwd != null ? 2L : 1L;
            db.update("""
                    INSERT INTO room_bot_config(room_id,bot_id,custom_cwd,framework_id,model_id,reasoning_effort,
                      config_generation,workspace_generation,updated_by,updated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
                    """, roomId, targetBotId, newCwd, newFramework, newModel, newEffort, cfgGen, wsGen, actor);
        } else {
            var row = existing.getFirst();
            String oldCwd = (String) row.get("custom_cwd");
            String oldFramework = (String) row.get("framework_id");
            String oldModel = (String) row.get("model_id");
            String oldEffort = (String) row.get("reasoning_effort");

            String newCwd = patch.hasCustomCwd ? patch.customCwd : oldCwd;
            String newFramework = patch.hasFrameworkId ? patch.frameworkId : oldFramework;
            boolean cwdChanged = !Objects.equals(oldCwd, newCwd);
            boolean frameworkChanged = !Objects.equals(oldFramework, newFramework);

            String newModel = patch.hasModelId ? patch.modelId : (frameworkChanged ? null : oldModel);
            String newEffort;
            if (frameworkChanged && !patch.hasModelId) {
                newEffort = null;
            } else if (frameworkChanged) {
                newEffort = patch.hasReasoningEffort ? patch.reasoningEffort : null;
            } else {
                newEffort = patch.hasReasoningEffort ? patch.reasoningEffort : oldEffort;
            }

            boolean modelChanged = !Objects.equals(oldModel, newModel);
            boolean effortChanged = !Objects.equals(oldEffort, newEffort);
            if (!cwdChanged && !frameworkChanged && !modelChanged && !effortChanged) {
                return fields(
                        "roomId", roomId,
                        "botId", targetBotId,
                        "customCwd", oldCwd,
                        "frameworkId", oldFramework,
                        "modelId", oldModel,
                        "reasoningEffort", oldEffort,
                        "configGeneration", row.get("config_generation").toString(),
                        "workspaceGeneration", row.get("workspace_generation").toString(),
                        "updatedAt", time(row.get("updated_at")));
            }
            // Never DELETE the row on clear; always UPDATE and bump only the changed generation(s)
            // so contextGeneration remains strictly monotonic and never collides with earlier session slots.
            db.update("""
                    UPDATE room_bot_config
                    SET custom_cwd=?, framework_id=?, model_id=?, reasoning_effort=?,
                        config_generation=config_generation+?, workspace_generation=workspace_generation+?,
                        updated_by=?, updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND bot_id=?
                    """, newCwd, newFramework, newModel, newEffort,
                    frameworkChanged ? 1L : 0L, cwdChanged ? 1L : 0L,
                    actor, roomId, targetBotId);
        }

        var saved = db.queryForMap("""
                SELECT custom_cwd, framework_id, model_id, reasoning_effort,
                       config_generation, workspace_generation, updated_at
                FROM room_bot_config
                WHERE room_id=? AND bot_id=?
                """, roomId, targetBotId);
        return fields(
                "roomId", roomId,
                "botId", targetBotId,
                "customCwd", saved.get("custom_cwd"),
                "frameworkId", saved.get("framework_id"),
                "modelId", saved.get("model_id"),
                "reasoningEffort", saved.get("reasoning_effort"),
                "configGeneration", saved.get("config_generation").toString(),
                "workspaceGeneration", saved.get("workspace_generation").toString(),
                "updatedAt", time(saved.get("updated_at")));
    }

    // ---- Unlocked PK point lookups shared by BotTasks.enqueue() and Bots.runtime() ----

    static RoomMeta loadRoomMeta(JdbcTemplate db, String roomId) {
        var rows = db.queryForList("""
                SELECT r.id, r.room_type, r.parent_room_id, pr.room_type AS parent_room_type
                FROM room r
                LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id
                WHERE r.id=?
                """, roomId);
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.getFirst();
        return new RoomMeta(
                roomId,
                (String) row.get("room_type"),
                (String) row.get("parent_room_id"),
                (String) row.get("parent_room_type"));
    }

    static EffectiveBotConfig resolveEffective(JdbcTemplate db, RoomMeta meta,
                                               String botId, Map<String, Object> botRow) {
        if (meta == null || "DIRECT".equals(meta.roomType())) {
            return EffectiveBotConfig.resolve(botRow, null, null);
        }
        if ("GROUP".equals(meta.roomType())) {
            var groupCfg = loadLayer(db, meta.roomId(), botId);
            return EffectiveBotConfig.resolve(botRow, groupCfg, null);
        }
        if ("TOPIC".equals(meta.roomType())) {
            if ("GROUP".equals(meta.parentRoomType()) && meta.parentRoomId() != null) {
                var layers = loadLayers(db, botId, meta.parentRoomId(), meta.roomId());
                return EffectiveBotConfig.resolve(botRow, layers.get(meta.parentRoomId()), layers.get(meta.roomId()));
            }
            var topicCfg = loadLayer(db, meta.roomId(), botId);
            return EffectiveBotConfig.resolve(botRow, null, topicCfg);
        }
        return EffectiveBotConfig.resolve(botRow, null, null);
    }

    static EffectiveBotConfig.ConfigLayer loadLayer(JdbcTemplate db, String roomId, String botId) {
        var rows = db.queryForList("""
                SELECT custom_cwd, framework_id, model_id, reasoning_effort, config_generation, workspace_generation
                FROM room_bot_config
                WHERE room_id=? AND bot_id=?
                """, roomId, botId);
        return rows.isEmpty() ? null : EffectiveBotConfig.ConfigLayer.fromRow(rows.getFirst());
    }

    private static Map<String, EffectiveBotConfig.ConfigLayer> loadLayers(JdbcTemplate db, String botId,
                                                                          String roomA, String roomB) {
        var rows = db.queryForList("""
                SELECT room_id, custom_cwd, framework_id, model_id, reasoning_effort,
                       config_generation, workspace_generation
                FROM room_bot_config
                WHERE bot_id=? AND room_id IN (?,?)
                """, botId, roomA, roomB);
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<String, EffectiveBotConfig.ConfigLayer> result = new HashMap<>(rows.size());
        for (var row : rows) {
            result.put((String) row.get("room_id"), EffectiveBotConfig.ConfigLayer.fromRow(row));
        }
        return result;
    }

    // ---- Pure input parsing & validation helpers ----

    record ParsedPatch(
            boolean hasCustomCwd, String customCwd,
            boolean hasFrameworkId, String frameworkId,
            boolean hasModelId, String modelId,
            boolean hasReasoningEffort, String reasoningEffort
    ) {}

    static ParsedPatch parseWorkspaceOnlyPatch(JsonNode input) {
        if (input == null || !input.isObject() || !input.has("customCwd")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return parsePatch(input, true);
    }

    private static ParsedPatch parsePatch(JsonNode input, boolean workspaceOnly) {
        boolean hasCustomCwd = input.has("customCwd");
        boolean hasFrameworkId = !workspaceOnly && input.has("frameworkId");
        boolean hasModelId = !workspaceOnly && input.has("modelId");
        boolean hasReasoningEffort = !workspaceOnly && input.has("reasoningEffort");
        if (!hasCustomCwd && !hasFrameworkId && !hasModelId && !hasReasoningEffort) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String customCwd = hasCustomCwd ? normalizeCustomCwd(input.get("customCwd")) : null;
        String frameworkId = hasFrameworkId ? normalizeFrameworkId(input.get("frameworkId")) : null;
        String modelId = hasModelId ? normalizeOptionalText(input.get("modelId"), MAX_MODEL_ID_CODE_POINTS) : null;
        String reasoningEffort = hasReasoningEffort
                ? normalizeOptionalText(input.get("reasoningEffort"), MAX_REASONING_EFFORT_CODE_POINTS)
                : null;
        return new ParsedPatch(
                hasCustomCwd, customCwd,
                hasFrameworkId, frameworkId,
                hasModelId, modelId,
                hasReasoningEffort, reasoningEffort);
    }

    private static String normalizeFrameworkId(JsonNode node) {
        String trimmed = normalizeOptionalText(node, MAX_FRAMEWORK_ID_CODE_POINTS);
        return trimmed == null ? null : identifier(trimmed);
    }

    private static String normalizeOptionalText(JsonNode node, int maxCodePoints) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String raw = node.textValue();
        if (raw.codePoints().anyMatch(cp -> Character.getType(cp) == Character.CONTROL)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > maxCodePoints) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return trimmed;
    }

    private static boolean isEcmaTrimWhitespace(int cp) {
        return cp == 0xFEFF
                || cp == 0x2028
                || cp == 0x2029
                || Character.getType(cp) == Character.SPACE_SEPARATOR;
    }

    private static String trimEcmaWhitespace(String raw) {
        int start = 0;
        int end = raw.length();
        while (start < end) {
            int cp = raw.codePointAt(start);
            if (!isEcmaTrimWhitespace(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = raw.codePointBefore(end);
            if (!isEcmaTrimWhitespace(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return raw.substring(start, end);
    }

    static String normalizeCustomCwd(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String raw = node.textValue();
        // Reject all Unicode CONTROL code points (C0 U+0000..U+001F, DEL U+007F, C1 U+0080..U+009F incl. U+0085 NEL)
        // before trimming so control characters never slip through.
        if (raw.codePoints().anyMatch(cp -> Character.getType(cp) == Character.CONTROL)) {
            throw problem(400, "WORKSPACE_PATH_INVALID");
        }
        String trimmed = trimEcmaWhitespace(raw);
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_CUSTOM_CWD_CODE_POINTS) {
            throw problem(400, "WORKSPACE_PATH_INVALID");
        }
        return trimmed;
    }
}
