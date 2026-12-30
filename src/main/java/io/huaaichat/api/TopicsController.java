package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
import java.util.*;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.api.RoomAccessPolicy.bool;
import static io.huaaichat.api.RoomAccessPolicy.nullableTime;
import static io.huaaichat.api.RoomAccessPolicy.time;

/**
 * Focused control plane for Topic sub-rooms (#645 / ADR-0020):
 * 9 narrow capabilities (list, create, rename/delete, self-join, add members, leave, remove member,
 * owner-scoped bot-workspaces list/update) with strict 1-level flat parent validation.
 */
@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
@Transactional(isolation = Isolation.READ_COMMITTED)
class TopicsController {
    private static final int MAX_TOPIC_NAME_CODE_POINTS = 64;
    private static final int MAX_CUSTOM_CWD_CODE_POINTS = 1024;
    private static final int MAX_BATCH_MEMBERS = 100;

    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final GroupChanges changes;
    private final RoomMembersCache roomMembers;
    private final RoomSequence roomSequence;
    private final RoomAccessPolicy accessPolicy;

    @Autowired
    TopicsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                     RoomMembersCache roomMembers, RoomSequence roomSequence, RoomAccessPolicy accessPolicy) {
        this.db = db;
        this.sessions = sessions;
        this.changes = changes;
        this.roomMembers = roomMembers;
        this.roomSequence = roomSequence;
        this.accessPolicy = accessPolicy;
    }

    @GetMapping("/rooms/{roomId}/topics")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> list(@PathVariable String roomId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String parentId = identifier(roomId);
        RoomAccess parentAccess = accessPolicy.access(parentId, actor, false, false);
        if (parentAccess.isTopic()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String parentRoomType = parentAccess.roomType();
        var rows = db.queryForList("""
                SELECT t.id, t.parent_room_id, t.name, t.creator_id, t.last_seq, t.created_at, t.updated_at,
                       tm.active AS joined_active, tm.read_seq, tm.last_mention_seq
                FROM room t
                LEFT JOIN room_member tm ON tm.room_id = t.id AND tm.user_id = ? AND tm.active = 1
                WHERE t.parent_room_id = ? AND t.room_type = 'TOPIC' AND t.dissolved_at IS NULL
                ORDER BY t.updated_at DESC, t.id DESC
                """, actor, parentId);

        List<String> joinedIds = new ArrayList<>();
        Map<String, BigInteger> dbLastSeqs = new HashMap<>();
        for (var row : rows) {
            if (row.get("joined_active") != null && bool(row.get("joined_active"))) {
                String tid = (String) row.get("id");
                joinedIds.add(tid);
                dbLastSeqs.put(tid, sequence(row.get("last_seq").toString()));
            }
        }
        Map<String, BigInteger> effectiveLastSeqs = joinedIds.isEmpty() ? Map.of()
                : roomSequence == null ? dbLastSeqs : roomSequence.effectiveLastSeqs(joinedIds, dbLastSeqs);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var row : rows) {
            String tid = (String) row.get("id");
            boolean joined = row.get("joined_active") != null && bool(row.get("joined_active"));
            var item = fields(
                    "topicId", tid,
                    "parentRoomId", parentId,
                    "parentRoomType", parentRoomType,
                    "name", row.get("name"),
                    "creatorId", row.get("creator_id"),
                    "joined", joined);
            if (joined) {
                BigInteger readSeq = sequence(row.get("read_seq").toString());
                BigInteger lastMentionSeq = sequence(row.get("last_mention_seq").toString());
                BigInteger lastSeq = effectiveLastSeqs.getOrDefault(tid, sequence(row.get("last_seq").toString()));
                item.put("roomLastSeq", lastSeq.toString());
                item.put("readSeq", readSeq.toString());
                item.put("lastMentionSeq", lastMentionSeq.toString());
                item.put("hasUnreadMention", lastMentionSeq.compareTo(readSeq) > 0);
            } else {
                item.put("hasUnreadMention", false);
            }
            item.put("updatedAt", time(row.get("updated_at")));
            item.put("createdAt", time(row.get("created_at")));
            items.add(item);
        }
        return fields("parentRoomId", parentId, "items", items);
    }

    @PostMapping("/rooms/{roomId}/topics")
    ResponseEntity<Map<String, Object>> create(@PathVariable String roomId,
                                               @RequestBody JsonNode input,
                                               HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String parentId = identifier(roomId);
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String topicName = topicName(input);

        var parentRows = db.queryForList(
                "SELECT id, room_type, dissolved_at FROM room WHERE id=? FOR UPDATE", parentId);
        if (parentRows.isEmpty() || parentRows.getFirst().get("dissolved_at") != null) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        RoomAccess parentAccess = accessPolicy.access(parentId, actor, false, false);
        String parentType = (String) parentRows.getFirst().get("room_type");
        if (!"GROUP".equals(parentType) && !"DIRECT".equals(parentType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        LinkedHashMap<String, String> initialMemberRoles = resolveInitialMembers(
                parentId, parentType, actor, parentAccess, input);

        LinkedHashMap<String, String> initialWorkspaces = parseCreateBotWorkspaces(
                input, actor, initialMemberRoles);

        String topicId = id("r_");
        db.update("""
                INSERT INTO room(id,room_type,parent_room_id,name,creator_id,last_seq,membership_version,created_at,updated_at)
                VALUES (?,'TOPIC',?,?,?,0,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, topicId, parentId, topicName, actor);

        for (var entry : initialMemberRoles.entrySet()) {
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,read_seq,last_mention_seq,joined_at,updated_at)
                    VALUES (?,?,?,1,1,0,0,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, topicId, entry.getKey(), entry.getValue());
        }
        for (var entry : initialWorkspaces.entrySet()) {
            if (entry.getValue() != null) {
                db.update("""
                        INSERT INTO topic_bot_workspace(topic_room_id,bot_id,custom_cwd,workspace_generation,updated_by,updated_at)
                        VALUES (?,?,?,1,?,UTC_TIMESTAMP(3))
                        """, topicId, entry.getKey(), entry.getValue(), actor);
            }
        }
        if (roomMembers != null) {
            roomMembers.evictAfterCommit(topicId);
        }
        changes.topicEvent(parentId, topicId, "TOPIC_CREATED", "1");

        var createdRow = db.queryForMap("SELECT created_at, updated_at FROM room WHERE id=?", topicId);
        var topicView = fields(
                "topicId", topicId,
                "parentRoomId", parentId,
                "parentRoomType", parentType,
                "name", topicName,
                "creatorId", actor,
                "joined", true,
                "roomLastSeq", "0",
                "readSeq", "0",
                "lastMentionSeq", "0",
                "hasUnreadMention", false,
                "updatedAt", time(createdRow.get("updated_at")),
                "createdAt", time(createdRow.get("created_at")));
        return ResponseEntity.status(201).body(fields("topic", topicView));
    }

    @PatchMapping("/topics/{topicId}")
    Map<String, Object> rename(@PathVariable String topicId,
                               @RequestBody JsonNode input,
                               HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String newName = topicName(input);
        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        requireParentMemberAndManagePermission(parentId, parentType, (String) topic.get("creator_id"), actor);

        if (!Objects.equals(newName, topic.get("name"))) {
            db.update("""
                    UPDATE room SET name=?,membership_version=membership_version+1,updated_at=UTC_TIMESTAMP(3)
                    WHERE id=?
                    """, newName, tid);
            String version = db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, tid);
            changes.topicEvent(parentId, tid, "TOPIC_UPDATED", version);
        }
        var updatedAt = db.queryForObject("SELECT updated_at FROM room WHERE id=?", Object.class, tid);
        return fields("topicId", tid, "parentRoomId", parentId, "name", newName, "updatedAt", time(updatedAt));
    }

    @DeleteMapping("/topics/{topicId}")
    Map<String, Object> delete(@PathVariable String topicId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        requireParentMemberAndManagePermission(parentId, parentType, (String) topic.get("creator_id"), actor);

        db.update("""
                UPDATE room SET dissolved_at=UTC_TIMESTAMP(3),membership_version=membership_version+1,
                  updated_at=UTC_TIMESTAMP(3)
                WHERE id=?
                """, tid);
        String version = db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, tid);
        db.update("""
                UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND active=1
                """, tid);
        if (roomMembers != null) {
            roomMembers.evictAfterCommit(tid);
        }
        changes.topicEvent(parentId, tid, "TOPIC_DELETED", version);
        return fields("topicId", tid, "parentRoomId", parentId, "dissolved", true);
    }

    @PostMapping("/topics/{topicId}/join")
    Map<String, Object> join(@PathVariable String topicId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        accessPolicy.access(parentId, actor, false, false);
        if (!"GROUP".equals(parentType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        var existing = db.queryForList(
                "SELECT active, member_epoch, read_seq FROM room_member WHERE room_id=? AND user_id=?",
                tid, actor);
        if (!existing.isEmpty() && bool(existing.getFirst().get("active"))) {
            return fields(
                    "topicId", tid,
                    "parentRoomId", parentId,
                    "joined", true,
                    "memberEpoch", existing.getFirst().get("member_epoch").toString(),
                    "readSeq", existing.getFirst().get("read_seq").toString());
        }

        String readSeq = effectiveLastSeq(tid, topic.get("last_seq").toString());
        upsertTopicMember(tid, actor, "MEMBER", readSeq);
        String version = bumpTopicVersion(tid);
        if (roomMembers != null) {
            roomMembers.evictAfterCommit(tid);
        }
        changes.topicEvent(parentId, tid, "TOPIC_MEMBER_CHANGED", version);
        String memberEpoch = db.queryForObject(
                "SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                String.class, tid, actor);
        return fields(
                "topicId", tid,
                "parentRoomId", parentId,
                "joined", true,
                "memberEpoch", memberEpoch,
                "readSeq", readSeq);
    }

    @PostMapping("/topics/{topicId}/members")
    Map<String, Object> addMembers(@PathVariable String topicId,
                                   @RequestBody JsonNode input,
                                   HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        JsonNode idsNode = input.path("userIds");
        if (!idsNode.isArray() || idsNode.isEmpty() || idsNode.size() > MAX_BATCH_MEMBERS) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var targetIds = new LinkedHashSet<String>();
        for (JsonNode node : idsNode) {
            targetIds.add(identifier(node.textValue()));
        }

        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        // Caller must be an active member of both parent room and this topic before checking room type.
        accessPolicy.access(tid, actor, false, false);
        if (!"GROUP".equals(parentType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        Map<String, String> validatedRoles = validateParentGroupMembers(parentId, targetIds);
        String readSeq = effectiveLastSeq(tid, topic.get("last_seq").toString());

        List<String> added = new ArrayList<>();
        for (String userId : targetIds) {
            var existing = db.queryForList(
                    "SELECT active FROM room_member WHERE room_id=? AND user_id=?", tid, userId);
            if (!existing.isEmpty() && bool(existing.getFirst().get("active"))) {
                continue;
            }
            upsertTopicMember(tid, userId, validatedRoles.get(userId), readSeq);
            added.add(userId);
        }

        String version = topic.get("membership_version").toString();
        if (!added.isEmpty()) {
            version = bumpTopicVersion(tid);
            if (roomMembers != null) {
                roomMembers.evictAfterCommit(tid);
            }
            changes.topicEvent(parentId, tid, "TOPIC_MEMBER_CHANGED", version);
        }
        return fields(
                "topicId", tid,
                "parentRoomId", parentId,
                "addedUserIds", added,
                "membershipVersion", version);
    }

    @DeleteMapping("/topics/{topicId}/members/me")
    Map<String, Object> leave(@PathVariable String topicId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        accessPolicy.access(tid, actor, false, false);
        if (!"GROUP".equals(parentType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        db.update("""
                UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=? AND active=1
                """, tid, actor);
        String version = bumpTopicVersion(tid);
        if (roomMembers != null) {
            roomMembers.evictAfterCommit(tid);
        }
        changes.topicEvent(parentId, tid, "TOPIC_MEMBER_CHANGED", version);
        return fields("topicId", tid, "parentRoomId", parentId, "active", false);
    }

    @DeleteMapping("/topics/{topicId}/members/{userId}")
    Map<String, Object> removeMember(@PathVariable String topicId,
                                     @PathVariable String userId,
                                     HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        String target = identifier(userId);
        var topic = requireTopic(tid, true);
        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        requireParentMemberAndManagePermission(parentId, parentType, (String) topic.get("creator_id"), actor);
        if (!"GROUP".equals(parentType)) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        var member = db.queryForList(
                "SELECT active FROM room_member WHERE room_id=? AND user_id=?", tid, target);
        if (member.isEmpty()) {
            throw problem(404, "MEMBER_NOT_FOUND");
        }
        if (bool(member.getFirst().get("active"))) {
            db.update("""
                    UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, tid, target);
            String version = bumpTopicVersion(tid);
            if (roomMembers != null) {
                roomMembers.evictAfterCommit(tid);
            }
            changes.topicEvent(parentId, tid, "TOPIC_MEMBER_CHANGED", version);
        }
        return fields("topicId", tid, "parentRoomId", parentId, "removedUserId", target);
    }

    @GetMapping("/topics/{topicId}/bot-workspaces")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> listBotWorkspaces(@PathVariable String topicId, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        requireTopic(tid, false);
        accessPolicy.access(tid, actor, false, false);

        var rows = db.queryForList("""
                SELECT b.bot_id, tw.custom_cwd, tw.workspace_generation, tw.updated_at,
                       EXISTS (
                         SELECT 1 FROM bot_task bt
                         WHERE bt.room_id = ? AND bt.target_bot_id = b.bot_id
                         LIMIT 1
                       ) AS has_conversation
                FROM room_member tm
                JOIN bot b ON b.bot_id = tm.user_id AND b.owner_id = ? AND b.enabled = 1 AND b.deleted_at IS NULL
                JOIN account a ON a.id = b.bot_id AND a.status = 'ACTIVE'
                LEFT JOIN topic_bot_workspace tw ON tw.topic_room_id = tm.room_id AND tw.bot_id = b.bot_id
                WHERE tm.room_id = ? AND tm.active = 1
                ORDER BY b.bot_id
                """, tid, actor, tid);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var row : rows) {
            Object wsGen = row.get("workspace_generation");
            items.add(fields(
                    "botId", row.get("bot_id"),
                    "customCwd", row.get("custom_cwd"),
                    "workspaceGeneration", wsGen == null ? "1" : wsGen.toString(),
                    "hasConversation", bool(row.get("has_conversation")),
                    "updatedAt", nullableTime(row.get("updated_at"))));
        }
        return fields("topicId", tid, "items", items);
    }

    @PutMapping("/topics/{topicId}/bot-workspaces/{botId}")
    Map<String, Object> updateBotWorkspace(@PathVariable String topicId,
                                           @PathVariable String botId,
                                           @RequestBody JsonNode input,
                                           HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String tid = identifier(topicId);
        String targetBotId = identifier(botId);
        if (input == null || !input.isObject() || !input.has("customCwd")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String newCwd = normalizeCustomCwd(input.get("customCwd"));

        var topic = requireTopic(tid, true);
        accessPolicy.access(tid, actor, false, false);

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
            throw problem(403, "TOPIC_PERMISSION_DENIED");
        }

        String parentId = (String) topic.get("parent_room_id");
        String parentType = (String) topic.get("parent_room_type");
        boolean botActiveInTopic = !db.queryForList(
                "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                tid, targetBotId).isEmpty();
        boolean botActiveInParent = !"GROUP".equals(parentType) || !db.queryForList(
                "SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                parentId, targetBotId).isEmpty();
        if (!botActiveInTopic || !botActiveInParent) {
            throw problem(404, "MEMBER_NOT_FOUND");
        }

        var existing = db.queryForList("""
                SELECT custom_cwd, workspace_generation, updated_at
                FROM topic_bot_workspace
                WHERE topic_room_id=? AND bot_id=?
                FOR UPDATE
                """, tid, targetBotId);

        if (existing.isEmpty()) {
            if (newCwd == null) {
                return fields(
                        "topicId", tid,
                        "botId", targetBotId,
                        "customCwd", null,
                        "workspaceGeneration", "1",
                        "updatedAt", null);
            }
            // First non-null PUT after topic creation transitions implicit gen 1 (default dir) -> gen 2,
            // guaranteeing contextGeneration "<botGen>:w2" so plugin SQLite bot_sessions never collides with "<botGen>".
            db.update("""
                    INSERT INTO topic_bot_workspace(topic_room_id,bot_id,custom_cwd,workspace_generation,updated_by,updated_at)
                    VALUES (?,?,?,2,?,UTC_TIMESTAMP(3))
                    """, tid, targetBotId, newCwd, actor);
        } else {
            var row = existing.getFirst();
            String oldCwd = (String) row.get("custom_cwd");
            if (Objects.equals(oldCwd, newCwd)) {
                return fields(
                        "topicId", tid,
                        "botId", targetBotId,
                        "customCwd", oldCwd,
                        "workspaceGeneration", row.get("workspace_generation").toString(),
                        "updatedAt", time(row.get("updated_at")));
            }
            // Never DELETE the row on clear; always UPDATE custom_cwd=NULL and increment workspace_generation
            // so contextGeneration stays "<botGen>:w<wsGen>" and never reverts to an earlier "<botGen>" slot.
            db.update("""
                    UPDATE topic_bot_workspace
                    SET custom_cwd=?, workspace_generation=workspace_generation+1, updated_by=?, updated_at=UTC_TIMESTAMP(3)
                    WHERE topic_room_id=? AND bot_id=?
                    """, newCwd, actor, tid, targetBotId);
        }

        var saved = db.queryForMap("""
                SELECT custom_cwd, workspace_generation, updated_at
                FROM topic_bot_workspace
                WHERE topic_room_id=? AND bot_id=?
                """, tid, targetBotId);
        return fields(
                "topicId", tid,
                "botId", targetBotId,
                "customCwd", saved.get("custom_cwd"),
                "workspaceGeneration", saved.get("workspace_generation").toString(),
                "updatedAt", time(saved.get("updated_at")));
    }

    private LinkedHashMap<String, String> resolveInitialMembers(String parentId, String parentType,
                                                                String actor, RoomAccess parentAccess,
                                                                JsonNode input) {
        if ("DIRECT".equals(parentType)) {
            String peerId = parentAccess.peer();
            if (peerId == null) {
                throw problem(404, "ROOM_FORBIDDEN");
            }
            var roles = new LinkedHashMap<String, String>();
            roles.put(actor, "MEMBER");
            roles.put(peerId, parentAccess.botPeer() ? "BOT" : "MEMBER");
            return roles;
        }
        var memberIds = new LinkedHashSet<String>();
        memberIds.add(actor);
        JsonNode requested = input.path("memberIds");
        if (!requested.isMissingNode()) {
            if (!requested.isArray() || requested.size() > MAX_BATCH_MEMBERS) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            for (JsonNode node : requested) {
                memberIds.add(identifier(node.textValue()));
            }
        }
        return validateParentGroupMembers(parentId, memberIds);
    }

    private LinkedHashMap<String, String> validateParentGroupMembers(String parentGroupId,
                                                                     Set<String> candidateIds) {
        String placeholders = String.join(",", Collections.nCopies(candidateIds.size(), "?"));
        var args = new ArrayList<Object>(candidateIds.size() + 1);
        args.add(parentGroupId);
        args.addAll(candidateIds);
        var rows = db.queryForList("""
                SELECT m.user_id, a.account_type, b.bot_id AS enabled_bot_id
                FROM room_member m
                JOIN account a ON a.id = m.user_id AND a.status = 'ACTIVE'
                LEFT JOIN bot b ON b.bot_id = a.id AND b.enabled = 1 AND b.deleted_at IS NULL
                WHERE m.room_id = ? AND m.active = 1 AND m.user_id IN (""" + placeholders + ")",
                args.toArray());

        Map<String, String> eligibleRoles = new HashMap<>(rows.size());
        for (var row : rows) {
            String uid = (String) row.get("user_id");
            String accountType = (String) row.get("account_type");
            if ("HUMAN".equals(accountType)) {
                eligibleRoles.put(uid, "MEMBER");
            } else if ("BOT".equals(accountType) && row.get("enabled_bot_id") != null) {
                eligibleRoles.put(uid, "BOT");
            }
        }
        var ordered = new LinkedHashMap<String, String>(candidateIds.size());
        for (String uid : candidateIds) {
            String role = eligibleRoles.get(uid);
            if (role == null) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            ordered.put(uid, role);
        }
        return ordered;
    }

    private LinkedHashMap<String, String> parseCreateBotWorkspaces(JsonNode input, String actor,
                                                                   Map<String, String> initialMemberRoles) {
        JsonNode workspaces = input.path("botWorkspaces");
        var result = new LinkedHashMap<String, String>();
        if (workspaces.isMissingNode()) {
            return result;
        }
        if (!workspaces.isArray()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        for (JsonNode entry : workspaces) {
            if (entry == null || !entry.isObject()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            String botId = identifier(entry, "botId");
            if (result.containsKey(botId)) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            if (!"BOT".equals(initialMemberRoles.get(botId))) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            var botRows = db.queryForList("""
                    SELECT owner_id, enabled, deleted_at FROM bot WHERE bot_id=?
                    """, botId);
            if (botRows.isEmpty() || botRows.getFirst().get("deleted_at") != null
                    || !bool(botRows.getFirst().get("enabled"))) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            if (!actor.equals(botRows.getFirst().get("owner_id"))) {
                throw problem(403, "TOPIC_PERMISSION_DENIED");
            }
            JsonNode cwdNode = entry.has("customCwd") ? entry.get("customCwd") : null;
            String normalized = cwdNode == null ? null : normalizeCustomCwd(cwdNode);
            result.put(botId, normalized);
        }
        return result;
    }

    private Map<String, Object> requireTopic(String topicId, boolean lock) {
        if (!lock) {
            var rows = db.queryForList("""
                    SELECT t.id, t.parent_room_id, t.name, t.creator_id, t.last_seq, t.membership_version,
                           t.dissolved_at, p.room_type AS parent_room_type, p.dissolved_at AS parent_dissolved_at
                    FROM room t
                    LEFT JOIN room p ON p.id = t.parent_room_id
                    WHERE t.id = ? AND t.room_type = 'TOPIC'
                    """, topicId);
            if (rows.isEmpty()) {
                throw problem(404, "TOPIC_NOT_FOUND");
            }
            var row = rows.getFirst();
            if (row.get("dissolved_at") != null
                    || row.get("parent_room_id") == null
                    || row.get("parent_room_type") == null
                    || row.get("parent_dissolved_at") != null) {
                throw problem(404, "TOPIC_NOT_FOUND");
            }
            return row;
        }
        // Positive lock order matching GroupRoomsController.dissolve(): parent (S) -> topic (X).
        // Uses MySQL 5.7.41 native LOCK IN SHARE MODE (not MySQL 8 FOR SHARE).
        var lookup = db.queryForList("""
                SELECT parent_room_id FROM room
                WHERE id = ? AND room_type = 'TOPIC' AND dissolved_at IS NULL
                """, topicId);
        if (lookup.isEmpty()) {
            throw problem(404, "TOPIC_NOT_FOUND");
        }
        String parentId = (String) lookup.getFirst().get("parent_room_id");
        if (parentId == null) {
            throw problem(404, "TOPIC_NOT_FOUND");
        }
        var parentRows = db.queryForList("""
                SELECT id, room_type FROM room
                WHERE id = ? AND dissolved_at IS NULL
                LOCK IN SHARE MODE
                """, parentId);
        if (parentRows.isEmpty() || parentRows.getFirst().get("room_type") == null) {
            throw problem(404, "TOPIC_NOT_FOUND");
        }
        String parentRoomType = (String) parentRows.getFirst().get("room_type");

        var topicRows = db.queryForList("""
                SELECT id, parent_room_id, name, creator_id, last_seq, membership_version, dissolved_at
                FROM room
                WHERE id = ? AND room_type = 'TOPIC' AND dissolved_at IS NULL
                FOR UPDATE
                """, topicId);
        if (topicRows.isEmpty()) {
            throw problem(404, "TOPIC_NOT_FOUND");
        }
        var row = new HashMap<String, Object>(topicRows.getFirst());
        if (row.get("dissolved_at") != null || !parentId.equals(row.get("parent_room_id"))) {
            throw problem(404, "TOPIC_NOT_FOUND");
        }
        row.put("parent_room_type", parentRoomType);
        return row;
    }

    private void requireParentMemberAndManagePermission(String parentId, String parentType,
                                                        String creatorId, String actor) {
        accessPolicy.access(parentId, actor, false, false);
        if ("DIRECT".equals(parentType)) {
            return;
        }
        if (actor.equals(creatorId)) {
            return;
        }
        var roles = db.queryForList(
                "SELECT role FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                String.class, parentId, actor);
        if (roles.isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        if (!GroupPolicy.isManager(roles.getFirst())) {
            throw problem(403, "TOPIC_PERMISSION_DENIED");
        }
    }

    private void upsertTopicMember(String topicId, String userId, String role, String readSeq) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,read_seq,last_mention_seq,joined_at,updated_at)
                VALUES (?,?,?,1,1,0,?,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE active=1,role=VALUES(role),member_epoch=member_epoch+1,
                  join_after_seq=0,read_seq=VALUES(read_seq),last_mention_seq=0,pinned=0,muted=0,
                  speak_muted_until=NULL,nickname_in_room=NULL,joined_at=VALUES(joined_at),left_at=NULL,
                  updated_at=VALUES(updated_at)
                """, topicId, userId, role, readSeq);
    }

    private String bumpTopicVersion(String topicId) {
        db.update("UPDATE room SET membership_version=membership_version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=?", topicId);
        return db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, topicId);
    }

    private String effectiveLastSeq(String roomId, String dbLastSeq) {
        if (roomSequence == null) {
            return dbLastSeq;
        }
        return roomSequence.effectiveLastSeq(roomId, sequence(dbLastSeq)).toString();
    }

    private static String topicName(JsonNode input) {
        String raw = text(input, "name", MAX_TOPIC_NAME_CODE_POINTS * 2, true);
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > MAX_TOPIC_NAME_CODE_POINTS) {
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
