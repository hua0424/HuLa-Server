package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Objects;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.api.RoomAccessPolicy.bool;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
@Transactional(isolation = Isolation.READ_COMMITTED)
class GroupRoomsController {
    private final BotPolicy policy;
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final GroupChanges changes;
    private final AvatarController avatars;
    private final RoomMembersCache roomMembers;
    private final RoomSequence roomSequence;

    GroupRoomsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                         AvatarController avatars, BotPolicy policy) {
        this(db, sessions, changes, avatars, policy, null, null);
    }

    GroupRoomsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                         AvatarController avatars, BotPolicy policy, RoomMembersCache roomMembers) {
        this(db, sessions, changes, avatars, policy, roomMembers, null);
    }

    @Autowired
    GroupRoomsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                         AvatarController avatars, BotPolicy policy,
                         RoomMembersCache roomMembers, RoomSequence roomSequence) {
        this.policy = policy;
        this.db = db;
        this.sessions = sessions;
        this.changes = changes;
        this.avatars = avatars;
        this.roomMembers = roomMembers;
        this.roomSequence = roomSequence;
    }

    @PostMapping("/rooms/groups")
    ResponseEntity<?> create(@RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String name = name(input);
        String avatar = avatars.avatarUrl(input);
        String room = id("r_");
        db.update("""
                INSERT INTO room(id,room_type,name,avatar_url,owner_id,created_at,updated_at)
                VALUES (?,'GROUP',?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, room, name, avatar, actor);
        join(room, actor, "OWNER", "0");
        changes.roomEvent(room, "ROOM_CREATED", "1", (String) null);
        return ResponseEntity.status(201).body(fields("roomId", room, "roomType", "GROUP", "ownerId", actor,
                "name", name, "avatarUrl", avatar, "memberEpoch", "1", "membershipVersion", "1"));
    }

    @PatchMapping("/rooms/{room}")
    Map<String, Object> update(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        if (input == null || !input.isObject()) throw problem(400, "INVALID_ARGUMENT");
        var group = group(room, true);
        String actorRole = activeRole(room, actor);
        boolean hasAllMuted = input.has("allMuted");
        if (hasAllMuted) GroupPolicy.requireCanToggleAllMuted(actorRole);
        GroupPolicy.requireCanEditGroup(actorRole);
        String name = input.has("name") ? name(input) : (String) group.get("name");
        String avatar = input.has("avatarUrl") ? avatars.avatarUrl(input) : (String) group.get("avatar_url");
        String announcement = input.has("announcement")
                ? GroupPolicy.normalizeAnnouncement(input.get("announcement"))
                : (String) group.get("announcement");
        boolean currentAllMuted = bool(group.get("all_muted"));
        boolean allMuted = hasAllMuted ? requireBoolean(input, "allMuted") : currentAllMuted;
        String version = group.get("membership_version").toString();
        if (!Objects.equals(name, group.get("name"))
                || !Objects.equals(avatar, group.get("avatar_url"))
                || !Objects.equals(announcement, group.get("announcement"))
                || allMuted != currentAllMuted) {
            db.update("UPDATE room SET name=?,avatar_url=?,announcement=?,all_muted=? WHERE id=?",
                    name, avatar, announcement, allMuted, room);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "name", name, "avatarUrl", avatar, "announcement", announcement,
                "allMuted", allMuted, "membershipVersion", version);
    }

    @GetMapping("/rooms/{room}/members")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> members(@PathVariable String room, @RequestParam(defaultValue = "") String cursor,
                                @RequestParam(defaultValue = "100") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        return listRoomMembers(actor, room, cursor, limit, false);
    }

    Map<String, Object> listRoomMembers(String actor, String room, String cursor, int limit) {
        return listRoomMembers(actor, room, cursor, limit, false);
    }

    Map<String, Object> listRoomMembers(String actor, String room, String cursor, int limit,
                                        boolean includeRoomMetaAndBotEnabled) {
        limit(limit, 100);
        String roomId = identifier(room);
        String safeCursor = cursor == null || cursor.isEmpty() ? "" : identifier(cursor);
        var access = RoomAccessPolicy.access(db, roomId, actor, false, false);
        Map<String, Object> meta = includeRoomMetaAndBotEnabled
                ? db.queryForMap("""
                        SELECT r.room_type,r.parent_room_id,r.name,r.avatar_url,
                               CASE WHEN r.room_type='TOPIC' THEN p.owner_id ELSE r.owner_id END AS owner_id,
                               CASE WHEN r.room_type='TOPIC' THEN COALESCE(p.all_muted,0) ELSE r.all_muted END AS all_muted,
                               p.room_type AS parent_room_type
                        FROM room r
                        LEFT JOIN room p ON r.room_type='TOPIC' AND p.id=r.parent_room_id
                        WHERE r.id=?
                        """, roomId)
                : Map.of();
        String sql = includeRoomMetaAndBotEnabled
                ? "SELECT " + AccountController.publicColumns("a") + """
                  ,CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.role ELSE m.role END AS role,
                  m.member_epoch,
                  CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.nickname_in_room ELSE m.nickname_in_room END AS nickname_in_room,
                  CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.speak_muted_until ELSE m.speak_muted_until END AS speak_muted_until,
                  UTC_TIMESTAMP(3) AS db_now,
                  b.enabled AS bot_enabled,b.deleted_at AS bot_deleted_at
                  FROM room_member m
                  JOIN room r ON r.id=m.room_id
                  LEFT JOIN room p ON r.room_type='TOPIC' AND p.id=r.parent_room_id
                  LEFT JOIN room_member pm ON r.room_type='TOPIC' AND p.room_type='GROUP'
                    AND pm.room_id=p.id AND pm.user_id=m.user_id AND pm.active=1
                  JOIN account a ON a.id=m.user_id
                  LEFT JOIN bot b ON b.bot_id=m.user_id
                  WHERE m.room_id=? AND m.active=1
                    AND (r.room_type<>'TOPIC' OR p.room_type<>'GROUP' OR pm.user_id IS NOT NULL)
                    AND m.user_id>? ORDER BY m.user_id LIMIT ?
                  """
                : "SELECT " + AccountController.publicColumns("a") + """
                  ,CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.role ELSE m.role END AS role,
                  m.member_epoch,
                  CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.nickname_in_room ELSE m.nickname_in_room END AS nickname_in_room,
                  CASE WHEN r.room_type='TOPIC' AND p.room_type='GROUP' THEN pm.speak_muted_until ELSE m.speak_muted_until END AS speak_muted_until,
                  UTC_TIMESTAMP(3) AS db_now
                  FROM room_member m
                  JOIN room r ON r.id=m.room_id
                  LEFT JOIN room p ON r.room_type='TOPIC' AND p.id=r.parent_room_id
                  LEFT JOIN room_member pm ON r.room_type='TOPIC' AND p.room_type='GROUP'
                    AND pm.room_id=p.id AND pm.user_id=m.user_id AND pm.active=1
                  JOIN account a ON a.id=m.user_id
                  WHERE m.room_id=? AND m.active=1
                    AND (r.room_type<>'TOPIC' OR p.room_type<>'GROUP' OR pm.user_id IS NOT NULL)
                    AND m.user_id>? ORDER BY m.user_id LIMIT ?
                  """;
        var rows = db.queryForList(sql, roomId, safeCursor, limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        var items = page.stream().map(row -> {
            var item = fields("userId", row.get("id"), "role", row.get("role"),
                    "memberEpoch", row.get("member_epoch").toString(),
                    "nicknameInRoom", row.get("nickname_in_room"),
                    "speakMutedUntil", RoomAccessPolicy.activeMuteUntil(row.get("speak_muted_until"), row.get("db_now")),
                    "user", AccountController.publicUser(row));
            if (includeRoomMetaAndBotEnabled && "BOT".equals(row.get("account_type"))) {
                boolean botEnabled = row.get("bot_deleted_at") == null && bool(row.get("bot_enabled"));
                item.put("enabled", botEnabled);
            }
            return item;
        }).toList();
        Object nextCursor = rows.size() > limit ? page.getLast().get("id") : null;
        if (includeRoomMetaAndBotEnabled) {
            var view = fields("roomId", roomId,
                    "roomType", meta.get("room_type"),
                    "name", meta.get("name"),
                    "avatarUrl", meta.get("avatar_url"),
                    "ownerId", meta.get("owner_id"),
                    "allMuted", bool(meta.get("all_muted")),
                    "membershipVersion", access.version(),
                    "items", items,
                    "nextCursor", nextCursor);
            if ("TOPIC".equals(meta.get("room_type"))) {
                view.put("parentRoomId", meta.get("parent_room_id"));
                view.put("parentRoomType", meta.get("parent_room_type"));
            }
            return view;
        }
        return fields("roomId", roomId, "membershipVersion", access.version(),
                "items", items, "nextCursor", nextCursor);
    }

    @PatchMapping("/rooms/{room}/members/me")
    Map<String, Object> nickname(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        group(room, false);
        String nickname = text(input, "nicknameInRoom", 64, true);
        if (nickname.isEmpty()) nickname = null;
        var access = RoomAccessPolicy.access(db, room, actor, false, false);
        RoomAccessPolicy.requireEpoch(input, access);
        var previous = db.queryForList("""
                SELECT nickname_in_room FROM room_member
                WHERE room_id=? AND user_id=? AND active=1 AND member_epoch=? FOR UPDATE
                """, room, actor, access.epoch());
        if (previous.isEmpty()) throw problem(409, "MEMBER_EPOCH_STALE");
        if (!Objects.equals(nickname, previous.getFirst().get("nickname_in_room"))) {
            db.update("""
                    UPDATE room_member SET nickname_in_room=?,updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=?
                    """, nickname, room, actor);
            changes.roomEvent(room, "MEMBER_PROFILE_CHANGED", null, (String) null);
        }
        return fields("roomId", room, "memberEpoch", access.epoch().toString(), "nicknameInRoom", nickname);
    }

    @PatchMapping("/rooms/{room}/members/{botId}/nickname")
    Map<String, Object> botNickname(@PathVariable String room,
                                    @PathVariable String botId,
                                    @RequestBody JsonNode input,
                                    HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String roomId = identifier(room);
        String targetBotId = identifier(botId);
        if (input == null || !input.isObject() || !input.has("nicknameInRoom")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        JsonNode nickNode = input.get("nicknameInRoom");
        String nickname;
        if (nickNode == null || nickNode.isNull()) {
            nickname = null;
        } else {
            if (!nickNode.isTextual() || nickNode.textValue().codePointCount(0, nickNode.textValue().length()) > 64) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            String trimmed = nickNode.textValue().trim();
            nickname = trimmed.isEmpty() ? null : nickNode.textValue();
        }
        group(roomId, false);
        String actorRole = activeRole(roomId, actor);
        // Lock ONLY the single room_member row (never join account/bot under FOR UPDATE).
        var memberRows = db.queryForList("""
                SELECT nickname_in_room
                FROM room_member
                WHERE room_id = ? AND user_id = ? AND active = 1
                FOR UPDATE
                """, roomId, targetBotId);
        if (memberRows.isEmpty()) {
            throw problem(404, "MEMBER_NOT_FOUND");
        }
        // Plain unlocked reads for account.account_type and bot.owner_id.
        var accountTypes = db.queryForList(
                "SELECT account_type FROM account WHERE id = ?",
                String.class, targetBotId);
        if (accountTypes.isEmpty() || !"BOT".equals(accountTypes.getFirst())) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var botOwners = db.queryForList(
                "SELECT owner_id FROM bot WHERE bot_id = ?",
                String.class, targetBotId);
        String botOwnerId = botOwners.isEmpty() ? null : botOwners.getFirst();
        if (!actor.equals(botOwnerId) && !GroupPolicy.isManager(actorRole)) {
            throw problem(403, "GROUP_PERMISSION_DENIED");
        }
        if (!Objects.equals(nickname, memberRows.getFirst().get("nickname_in_room"))) {
            db.update("""
                    UPDATE room_member SET nickname_in_room=?,updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, nickname, roomId, targetBotId);
            changes.roomEvent(roomId, "MEMBER_PROFILE_CHANGED", null, (String) null);
        }
        return fields("roomId", roomId, "userId", targetBotId, "nicknameInRoom", nickname);
    }

    @PostMapping("/rooms/{room}/invites")
    ResponseEntity<?> invite(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String target = identifier(input, "targetUserId");
        group(room, false);
        member(room, actor);
        var botRow = GroupChanges.lockBotRow(db, target, true);
        boolean bot = botRow != null;
        var group = group(room, true);
        member(room, actor);
        if (bot) GroupChanges.lockHuman(db, actor);
        else if (!actor.equals(target)) ContactsController.lockHumanPair(db, ContactsController.Pair.of(actor, target));
        if (!actor.equals(target) && ContactsController.blocked(db, ContactsController.Pair.of(actor, target))) {
            throw problem(403, "USER_BLOCKED");
        }
        BotPolicy.Decision botDecision = null;
        BotPolicy.BotInfo botInfo = null;
        if (bot) {
            botInfo = BotPolicy.BotInfo.fromRow(botRow);
            botDecision = policy.requireGroupInvite(actor, botInfo);
        }
        if (active(room, target)) {
            return ResponseEntity.ok(fields("roomId", room, "targetUserId", target, "status", "ALREADY_MEMBER"));
        }
        if (bot && botDecision == BotPolicy.Decision.AUTO_ACCEPT) {
            String joinAfter = effectiveLastSeq(room, group.get("last_seq").toString());
            String epoch = join(room, target, "BOT", joinAfter);
            return ResponseEntity.ok(fields("roomId", room, "targetUserId", target, "status", "JOINED",
                    "memberEpoch", epoch, "membershipVersion", changed(room, "MEMBER_JOINED", null)));
        }
        String activeKey = room + ":" + target;
        var pending = db.queryForList("SELECT id FROM room_invite WHERE active_key=?", String.class, activeKey);
        if (!pending.isEmpty()) return ResponseEntity.ok(invitation(pending.getFirst(), room, target, "PENDING"));
        String invite = id("ri_");
        db.update("""
                INSERT INTO room_invite(id,room_id,inviter_id,invitee_id,active_key,status,created_at,updated_at)
                VALUES (?,?,?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, invite, room, actor, target, activeKey);
        String recipient = bot ? botInfo.ownerId() : target;
        String payloadJson = null;
        if (bot) {
            var payload = fields("targetBotId", target, "targetBotName", botRow.get("display_name"));
            if (group.get("name") != null) payload.put("roomName", group.get("name"));
            payloadJson = changes.encode(payload);
        }
        String notice = id("n_");
        db.update("""
                INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,room_id,payload_json,status,created_at,updated_at)
                VALUES (?,?,'ROOM_INVITE',?,?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, notice, recipient, invite, actor, room, payloadJson);
        changes.notice(notice, recipient, "ROOM_INVITE", "PENDING", "1", null);
        return ResponseEntity.status(201).body(invitation(invite, room, target, "PENDING"));
    }

    @PutMapping("/room-invites/{invite}/decision")
    Map<String, Object> decide(@PathVariable String invite, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String status = switch (text(input, "decision", 10, true)) {
            case "accept" -> "ACCEPTED";
            case "decline" -> "DECLINED";
            default -> throw problem(400, "INVALID_ARGUMENT");
        };
        var found = db.queryForList("SELECT room_id,inviter_id,invitee_id FROM room_invite WHERE id=?",
                identifier(invite)).stream().findFirst()
                .orElseThrow(() -> problem(404, "INVITE_NOT_FOUND"));
        String room = found.get("room_id").toString();
        String inviterId = found.get("inviter_id").toString();
        String inviteeId = found.get("invitee_id").toString();
        var botPre = db.queryForList("SELECT owner_id FROM bot WHERE bot_id=?", inviteeId);
        boolean inviteeIsBot = !botPre.isEmpty();
        if (inviteeIsBot) {
            if (!actor.equals(botPre.getFirst().get("owner_id"))) throw problem(404, "INVITE_NOT_FOUND");
        } else if (!actor.equals(inviteeId)) {
            throw problem(404, "INVITE_NOT_FOUND");
        }
        Map<String, Object> botRow = Map.of();
        if (inviteeIsBot) {
            botRow = db.queryForList("""
                    SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=? FOR UPDATE
                    """, inviteeId).stream().findFirst().orElseGet(Map::of);
            if (!actor.equals(botRow.get("owner_id"))) throw problem(404, "INVITE_NOT_FOUND");
        }
        var group = groupIncludingDissolved(room, true);
        var pair = ContactsController.Pair.of(inviteeId, inviterId);
        var accounts = db.queryForList("SELECT id,status FROM account WHERE id IN (?,?) ORDER BY id FOR UPDATE",
                pair.low(), pair.high());
        var row = db.queryForList("SELECT status,inviter_id,invitee_id FROM room_invite WHERE id=? FOR UPDATE",
                invite).stream().findFirst().orElseThrow(() -> problem(404, "INVITE_NOT_FOUND"));
        String current = (String) row.get("status");
        if (status.equals(current)) return invitation(invite, room, inviteeId, status);
        if ("EXPIRED".equals(current)) throw problem(409, "INVITE_EXPIRED");
        if (!"PENDING".equals(current)) throw problem(409, "INVITE_ALREADY_DECIDED");
        String inviter = (String) row.get("inviter_id");
        if (group.get("dissolved_at") != null || !active(room, inviter)
                || ContactsController.blocked(db, ContactsController.Pair.of(inviteeId, inviter))) {
            throw problem(409, "INVITE_EXPIRED");
        }
        if ("ACCEPTED".equals(status)) {
            if (inviteeIsBot && (!Hosts.enabled(botRow) || !GroupChanges.accountActive(accounts, inviteeId))) {
                throw problem(409, "INVITE_EXPIRED");
            }
            if (!active(room, inviteeId)) {
                String joinAfter = effectiveLastSeq(room, group.get("last_seq").toString());
                join(room, inviteeId, inviteeIsBot ? "BOT" : "MEMBER", joinAfter);
                changed(room, "MEMBER_JOINED", null);
            }
        }
        changes.finishInvite(invite, status);
        return invitation(invite, room, inviteeId, status);
    }

    @PostMapping("/rooms/{room}/leave")
    Map<String, Object> leave(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var group = group(room, true);
        if (actor.equals(group.get("owner_id"))) throw problem(409, "GROUP_OWNER_CANNOT_LEAVE");
        var access = RoomAccessPolicy.access(db, room, actor, false, false);
        RoomAccessPolicy.requireEpoch(input, access);
        return fields("roomId", room, "active", false, "memberEpoch", access.epoch().toString(),
                "membershipVersion", remove(room, actor, "MEMBER_LEFT"));
    }

    @DeleteMapping("/rooms/{room}/members/{target}")
    Map<String, Object> kick(@PathVariable String room, @PathVariable String target, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        group(room, false);
        String preRole = activeRole(room, actor);
        if (!GroupPolicy.isManager(preRole) || actor.equals(target)) {
            throw problem(403, "GROUP_PERMISSION_DENIED");
        }
        GroupChanges.lockBot(db, target, false);
        var group = group(room, true);
        String actorRole = activeRole(room, actor);
        if (!GroupPolicy.isManager(actorRole) || actor.equals(target)) {
            throw problem(403, "GROUP_PERMISSION_DENIED");
        }
        var member = db.queryForList("SELECT active,role FROM room_member WHERE room_id=? AND user_id=?", room, target)
                .stream().findFirst().orElseThrow(() -> problem(404, "MEMBER_NOT_FOUND"));
        GroupPolicy.requireCanManageTarget(actorRole, actor, (String) member.get("role"), target);
        String version = bool(member.get("active")) ? remove(room, target, "MEMBER_REMOVED")
                : group.get("membership_version").toString();
        return fields("roomId", room, "removedUserId", target, "membershipVersion", version);
    }

    @PutMapping("/rooms/{room}/admins/{target}")
    Map<String, Object> setAdmin(@PathVariable String room, @PathVariable String target, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        var group = group(room, true);
        GroupPolicy.requireOwner(activeRole(room, actor));
        if (actor.equals(target)) throw problem(400, "INVALID_ARGUMENT");
        var row = activeMemberWithAccount(room, target);
        GroupPolicy.requireEligibleHumanTarget(actor, target, (String) row.get("account_type"));
        if (!"ACTIVE".equals(row.get("status"))) throw problem(404, "MEMBER_NOT_FOUND");
        String version = group.get("membership_version").toString();
        if (!"ADMIN".equals(row.get("role")) || row.get("speak_muted_until") != null) {
            db.update("""
                    UPDATE room_member SET role='ADMIN',speak_muted_until=NULL,updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, room, target);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "userId", target, "role", "ADMIN", "membershipVersion", version);
    }

    @DeleteMapping("/rooms/{room}/admins/{target}")
    Map<String, Object> removeAdmin(@PathVariable String room, @PathVariable String target, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        var group = group(room, true);
        GroupPolicy.requireOwner(activeRole(room, actor));
        if (actor.equals(target)) throw problem(400, "INVALID_ARGUMENT");
        var row = activeMemberWithAccount(room, target);
        GroupPolicy.requireEligibleHumanTarget(actor, target, (String) row.get("account_type"));
        if (!"ACTIVE".equals(row.get("status"))) throw problem(404, "MEMBER_NOT_FOUND");
        String version = group.get("membership_version").toString();
        if ("ADMIN".equals(row.get("role"))) {
            db.update("""
                    UPDATE room_member SET role='MEMBER',updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, room, target);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "userId", target, "role", "MEMBER", "membershipVersion", version);
    }

    @PutMapping("/rooms/{room}/members/{target}/mute")
    Map<String, Object> muteMember(@PathVariable String room, @PathVariable String target,
                                   @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        Long durationSeconds = GroupPolicy.parseMuteDurationSeconds(input);
        var group = group(room, true);
        String actorRole = activeRole(room, actor);
        if (!GroupPolicy.isManager(actorRole) || actor.equals(target)) {
            throw problem(403, "GROUP_PERMISSION_DENIED");
        }
        var rows = db.queryForList("""
                SELECT role,speak_muted_until FROM room_member WHERE room_id=? AND user_id=? AND active=1
                """, room, target);
        if (rows.isEmpty()) throw problem(404, "MEMBER_NOT_FOUND");
        var row = rows.getFirst();
        GroupPolicy.requireCanManageTarget(actorRole, actor, (String) row.get("role"), target);
        String version = group.get("membership_version").toString();
        Object storedUntil = row.get("speak_muted_until");
        if (durationSeconds == null) {
            if (!GroupPolicy.PERMANENT_MUTE_UNTIL.equals(RoomAccessPolicy.toUtcInstant(storedUntil))) {
                db.update("""
                        UPDATE room_member SET speak_muted_until='9999-12-31 00:00:00.000',updated_at=UTC_TIMESTAMP(3)
                        WHERE room_id=? AND user_id=? AND active=1
                        """, room, target);
                storedUntil = db.queryForObject(
                        "SELECT speak_muted_until FROM room_member WHERE room_id=? AND user_id=?",
                        Object.class, room, target);
                version = changed(room, "ROOM_UPDATED", null);
            }
        } else {
            db.update("""
                    UPDATE room_member SET speak_muted_until=UTC_TIMESTAMP(3)+INTERVAL ? SECOND,updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, durationSeconds, room, target);
            storedUntil = db.queryForObject(
                    "SELECT speak_muted_until FROM room_member WHERE room_id=? AND user_id=?",
                    Object.class, room, target);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "userId", target,
                "speakMutedUntil", RoomAccessPolicy.nullableTime(storedUntil),
                "membershipVersion", version);
    }

    @DeleteMapping("/rooms/{room}/members/{target}/mute")
    Map<String, Object> unmuteMember(@PathVariable String room, @PathVariable String target, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        var group = group(room, true);
        String actorRole = activeRole(room, actor);
        if (!GroupPolicy.isManager(actorRole) || actor.equals(target)) {
            throw problem(403, "GROUP_PERMISSION_DENIED");
        }
        var rows = db.queryForList("""
                SELECT role,speak_muted_until FROM room_member WHERE room_id=? AND user_id=? AND active=1
                """, room, target);
        if (rows.isEmpty()) throw problem(404, "MEMBER_NOT_FOUND");
        var row = rows.getFirst();
        GroupPolicy.requireCanManageTarget(actorRole, actor, (String) row.get("role"), target);
        String version = group.get("membership_version").toString();
        if (row.get("speak_muted_until") != null) {
            db.update("""
                    UPDATE room_member SET speak_muted_until=NULL,updated_at=UTC_TIMESTAMP(3)
                    WHERE room_id=? AND user_id=? AND active=1
                    """, room, target);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "userId", target, "speakMutedUntil", null, "membershipVersion", version);
    }

    @PutMapping("/rooms/{room}/owner")
    Map<String, Object> transferOwner(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String target = identifier(input, "targetUserId");
        var group = group(room, true);
        GroupPolicy.requireOwner(activeRole(room, actor));
        if (actor.equals(target)) throw problem(400, "INVALID_ARGUMENT");
        var row = activeMemberWithAccount(room, target);
        GroupPolicy.requireEligibleHumanTarget(actor, target, (String) row.get("account_type"));
        if (!"ACTIVE".equals(row.get("status"))) throw problem(404, "MEMBER_NOT_FOUND");
        db.update("UPDATE room SET owner_id=? WHERE id=?", target, room);
        db.update("""
                UPDATE room_member SET role='OWNER',speak_muted_until=NULL,updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=? AND active=1
                """, room, target);
        db.update("""
                UPDATE room_member SET role='MEMBER',updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=? AND active=1
                """, room, actor);
        String version = changed(room, "ROOM_UPDATED", null);
        return fields("roomId", room, "ownerId", target, "membershipVersion", version);
    }

    @DeleteMapping("/rooms/{room}")
    Map<String, Object> dissolve(@PathVariable String room, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        group(room, true);
        GroupPolicy.requireOwner(activeRole(room, actor));
        var activeHumans = db.queryForList("""
                SELECT m.user_id FROM room_member m JOIN account a ON a.id=m.user_id
                WHERE m.room_id=? AND m.active=1 AND a.account_type='HUMAN' AND a.status='ACTIVE'
                ORDER BY m.user_id
                """, String.class, room);
        db.update("""
                UPDATE room SET dissolved_at=UTC_TIMESTAMP(3),membership_version=membership_version+1,
                  updated_at=UTC_TIMESTAMP(3)
                WHERE id=?
                """, room);
        String version = db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, room);
        db.update("""
                UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND active=1
                """, room);
        var childTopics = db.queryForList("""
                SELECT id FROM room
                WHERE parent_room_id=? AND room_type='TOPIC' AND dissolved_at IS NULL
                ORDER BY id FOR UPDATE
                """, String.class, room);
        if (!childTopics.isEmpty()) {
            db.update("""
                    UPDATE room SET dissolved_at=UTC_TIMESTAMP(3),membership_version=membership_version+1,
                      updated_at=UTC_TIMESTAMP(3)
                    WHERE parent_room_id=? AND room_type='TOPIC' AND dissolved_at IS NULL
                    """, room);
            String placeholders = String.join(",", java.util.Collections.nCopies(childTopics.size(), "?"));
            db.update("""
                    UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                    WHERE active=1 AND room_id IN (""" + placeholders + ")", childTopics.toArray());
            for (String topicId : childTopics) {
                if (roomMembers != null) roomMembers.evictAfterCommit(topicId);
            }
        }
        changes.expireInvites("room_id=?", room);
        if (roomMembers != null) roomMembers.evictAfterCommit(room);
        changes.roomEvent(room, "ROOM_DISSOLVED", version, activeHumans);
        return fields("roomId", room, "dissolved", true, "membershipVersion", version);
    }

    private Map<String, Object> group(String room, boolean lock) {
        return db.queryForList("SELECT * FROM room WHERE id=? AND room_type='GROUP' AND dissolved_at IS NULL" + (lock ? " FOR UPDATE" : ""),
                identifier(room)).stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
    }

    private Map<String, Object> groupIncludingDissolved(String room, boolean lock) {
        return db.queryForList("SELECT * FROM room WHERE id=? AND room_type='GROUP'" + (lock ? " FOR UPDATE" : ""),
                identifier(room)).stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
    }

    private String activeRole(String room, String actor) {
        var roles = db.queryForList(
                "SELECT role FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                String.class, room, actor);
        if (roles.isEmpty()) throw problem(404, "ROOM_FORBIDDEN");
        return roles.getFirst();
    }

    private Map<String, Object> activeMemberWithAccount(String room, String target) {
        return db.queryForList("""
                SELECT m.role,m.speak_muted_until,a.account_type,a.status
                FROM room_member m JOIN account a ON a.id=m.user_id
                WHERE m.room_id=? AND m.user_id=? AND m.active=1
                """, room, target).stream().findFirst().orElseThrow(() -> problem(404, "MEMBER_NOT_FOUND"));
    }

    private static boolean requireBoolean(JsonNode input, String field) {
        JsonNode node = input.path(field);
        if (!node.isBoolean()) throw problem(400, "INVALID_ARGUMENT");
        return node.booleanValue();
    }

    private static String name(JsonNode input) {
        String name = text(input, "name", 100, true);
        if (name.isBlank()) throw problem(400, "INVALID_ARGUMENT");
        return name;
    }

    private void member(String room, String actor) {
        if (!active(room, actor)) throw problem(404, "ROOM_FORBIDDEN");
    }

    private boolean active(String room, String actor) {
        return !db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1", room, actor).isEmpty();
    }

    private String effectiveLastSeq(String room, String dbLastSeq) {
        if (roomSequence == null) return dbLastSeq;
        return roomSequence.effectiveLastSeq(room, sequence(dbLastSeq)).toString();
    }

    private String join(String room, String actor, String role, String readSeq) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,join_after_seq,read_seq,joined_at,updated_at)
                VALUES (?,?,?,0,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE active=1,role=VALUES(role),member_epoch=member_epoch+1,
                  join_after_seq=0,read_seq=VALUES(read_seq),pinned=0,muted=0,
                  speak_muted_until=NULL,nickname_in_room=NULL,joined_at=VALUES(joined_at),left_at=NULL,
                  updated_at=VALUES(updated_at)
                """, room, actor, role, readSeq);
        if (roomMembers != null) roomMembers.evictAfterCommit(room);
        return db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                String.class, room, actor);
    }

    String remove(String room, String actor, String reason) {
        db.update("""
                UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=?
                """, room, actor);
        var childTopics = db.queryForList("""
                SELECT t.id FROM room t
                JOIN room_member tm ON tm.room_id=t.id AND tm.user_id=? AND tm.active=1
                WHERE t.parent_room_id=? AND t.room_type='TOPIC' AND t.dissolved_at IS NULL
                ORDER BY t.id
                """, String.class, actor, room);
        if (!childTopics.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(childTopics.size(), "?"));
            var args = new java.util.ArrayList<Object>(childTopics.size() + 1);
            args.add(actor);
            args.addAll(childTopics);
            db.update("""
                    UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                    WHERE user_id=? AND active=1 AND room_id IN (""" + placeholders + ")", args.toArray());
            for (String topicId : childTopics) {
                if (roomMembers != null) roomMembers.evictAfterCommit(topicId);
            }
        }
        if (roomMembers != null) roomMembers.evictAfterCommit(room);
        changes.expireInvites("room_id=? AND inviter_id=?", room, actor);
        var allChildTopics = db.queryForList("""
                SELECT id FROM room WHERE parent_room_id=? AND room_type='TOPIC' ORDER BY id
                """, String.class, room);
        var configRooms = new java.util.ArrayList<Object>(allChildTopics.size() + 2);
        configRooms.add(actor);
        configRooms.add(room);
        configRooms.addAll(allChildTopics);
        String configPlaceholders = String.join(",", java.util.Collections.nCopies(allChildTopics.size() + 1, "?"));
        db.update("DELETE FROM room_bot_config WHERE bot_id=? AND room_id IN (" + configPlaceholders + ")",
                configRooms.toArray());
        return changed(room, reason, actor);
    }

    private String changed(String room, String reason, String departed) {
        db.update("UPDATE room SET membership_version=membership_version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=?", room);
        String version = db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, room);
        changes.roomEvent(room, reason, version, departed);
        return version;
    }

    private static Map<String, Object> invitation(String invite, String room, String target, String status) {
        return fields("inviteId", invite, "roomId", room, "targetUserId", target, "status", status);
    }
}

@Component
@ConditionalOnRole(AichatRole.CORE)
class GroupChanges {
    private final JdbcTemplate db;
    private final Outbox outbox;

    GroupChanges(JdbcTemplate db, Outbox outbox) {
        this.db = db;
        this.outbox = outbox;
    }

    static boolean lockBot(JdbcTemplate db, String target) {
        return lockBot(db, target, true);
    }

    static boolean lockBot(JdbcTemplate db, String target, boolean requireAvailable) {
        return lockBotRow(db, target, requireAvailable) != null;
    }

    static Map<String, Object> lockBotRow(JdbcTemplate db, String target, boolean requireAvailable) {
        var types = db.queryForList("SELECT account_type FROM account WHERE id=?", String.class, target);
        if (types.isEmpty() || !"BOT".equals(types.getFirst())) return null;
        var instance = db.queryForList("""
                SELECT bot_id,owner_id,display_name,enabled,deleted_at,share_policy FROM bot WHERE bot_id=? FOR UPDATE
                """, target);
        if (requireAvailable && (instance.isEmpty() || !bool(instance.getFirst().get("enabled"))
                || instance.getFirst().get("deleted_at") != null
                || db.queryForList("SELECT id FROM account WHERE id=? AND status='ACTIVE'", target).isEmpty())) {
            throw problem(404, "USER_NOT_FOUND");
        }
        return instance.isEmpty() ? Map.of() : instance.getFirst();
    }

    static boolean accountActive(java.util.List<Map<String, Object>> accounts, String id) {
        for (var account : accounts) {
            if (id.equals(account.get("id")) && "ACTIVE".equals(account.get("status"))) return true;
        }
        return false;
    }

    String encode(Object value) {
        return outbox.encode(value);
    }

    JsonNode parse(String value) {
        return outbox.parse(value);
    }

    static void lockHuman(JdbcTemplate db, String actor) {
        if (db.queryForList("""
                SELECT id FROM account WHERE id=? AND account_type='HUMAN' AND status='ACTIVE' FOR UPDATE
                """, actor).isEmpty()) throw problem(404, "USER_NOT_FOUND");
    }

    void notice(String id, String target, String kind, String status, String version, String session) {
        var event = fields("actorId", target, "frame",
                fields("notificationId", id, "kind", kind, "status", status, "version", version));
        if (session != null) event.put("sessionId", session);
        outbox.append("notifications.changed", id, event);
    }

    void roomEvent(String room, String reason, String version, String departed) {
        var frame = fields("roomId", room, "reason", reason);
        if (version != null) frame.put("membershipVersion", version);
        var event = fields("roomId", room, "frame", frame);
        if (departed != null) {
            event.put("extraRecipients", java.util.List.of(departed));
        }
        outbox.append("rooms.changed", room, event);
    }

    void roomEvent(String room, String reason, String version, java.util.List<String> targets) {
        var frame = fields("roomId", room, "reason", reason);
        if (version != null) frame.put("membershipVersion", version);
        var event = fields("roomId", room, "recipients",
                targets == null ? java.util.List.of() : java.util.List.copyOf(targets), "frame", frame);
        outbox.append("rooms.changed", room, event);
    }

    void topicEvent(String parentRoomId, String topicId, String reason, String version) {
        var frame = fields("roomId", topicId, "parentRoomId", parentRoomId, "topicId", topicId, "reason", reason);
        if (version != null) frame.put("membershipVersion", version);
        var event = fields("roomId", parentRoomId, "frame", frame);
        outbox.append("rooms.changed", parentRoomId, event);
    }

    void expireInvites(String filter, Object... args) {
        for (var row : db.queryForList("""
                SELECT id FROM room_invite WHERE status='PENDING' AND (
                """ + filter + ") ORDER BY id FOR UPDATE", args)) {
            finishInvite(row.get("id").toString(), "EXPIRED");
        }
    }

    void finishInvite(String invite, String status) {
        db.update("""
                UPDATE room_invite SET status=?,active_key=NULL,decided_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND status='PENDING'
                """, status, invite);
        db.update("""
                UPDATE notification SET status=?,version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE kind='ROOM_INVITE' AND subject_id=?
                """, status, invite);
        for (var row : db.queryForList("""
                SELECT id,recipient_id,version FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?
                """, invite)) {
            notice(row.get("id").toString(), row.get("recipient_id").toString(),
                    "ROOM_INVITE", status, row.get("version").toString(), null);
        }
    }
}
