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
import static io.huaaichat.api.DirectRoomsController.bool;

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
        changes.roomEvent(room, "ROOM_CREATED", "1", null);
        return ResponseEntity.status(201).body(fields("roomId", room, "roomType", "GROUP", "ownerId", actor,
                "name", name, "avatarUrl", avatar, "memberEpoch", "1", "membershipVersion", "1"));
    }

    @PatchMapping("/rooms/{room}")
    Map<String, Object> update(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var group = group(room, true);
        owner(group, actor);
        String name = input.has("name") ? name(input) : (String) group.get("name");
        String avatar = input.has("avatarUrl") ? avatars.avatarUrl(input) : (String) group.get("avatar_url");
        String version = group.get("membership_version").toString();
        if (!Objects.equals(name, group.get("name")) || !Objects.equals(avatar, group.get("avatar_url"))) {
            db.update("UPDATE room SET name=?,avatar_url=? WHERE id=?", name, avatar, room);
            version = changed(room, "ROOM_UPDATED", null);
        }
        return fields("roomId", room, "name", name, "avatarUrl", avatar, "membershipVersion", version);
    }

    @GetMapping("/rooms/{room}/members")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> members(@PathVariable String room, @RequestParam(defaultValue = "") String cursor,
                                @RequestParam(defaultValue = "100") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 100);
        var access = DirectRoomsController.access(db, identifier(room), actor, false, false);
        var rows = db.queryForList("""
                SELECT a.id,a.username,a.display_name,a.avatar_url,a.account_type,m.role,m.member_epoch,m.nickname_in_room
                FROM room_member m JOIN account a ON a.id=m.user_id
                WHERE m.room_id=? AND m.active=1 AND m.user_id>? ORDER BY m.user_id LIMIT ?
                """, room, cursor.isEmpty() ? cursor : identifier(cursor), limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        return fields("roomId", room, "membershipVersion", access.version(),
                "items", page.stream().map(row -> fields("userId", row.get("id"), "role", row.get("role"),
                        "memberEpoch", row.get("member_epoch").toString(), "nicknameInRoom", row.get("nickname_in_room"),
                        "user", AccountController.publicUser(row))).toList(),
                "nextCursor", rows.size() > limit ? page.getLast().get("id") : null);
    }

    @PatchMapping("/rooms/{room}/members/me")
    Map<String, Object> nickname(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        group(room, false);
        String nickname = text(input, "nicknameInRoom", 64, true);
        if (nickname.isEmpty()) nickname = null;
        var access = DirectRoomsController.access(db, room, actor, false, false);
        DirectRoomsController.requireEpoch(input, access);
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
            changes.roomEvent(room, "MEMBER_PROFILE_CHANGED", null, null);
        }
        return fields("roomId", room, "memberEpoch", access.epoch().toString(), "nicknameInRoom", nickname);
    }

    @PostMapping("/rooms/{room}/invites")
    ResponseEntity<?> invite(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String target = identifier(input, "targetUserId");
        group(room, false);
        member(room, actor);
        boolean bot = GroupChanges.lockBot(db, target);
        var group = group(room, true);
        member(room, actor);
        if (bot) GroupChanges.lockHuman(db, actor);
        else if (!actor.equals(target)) ContactsController.lockHumanPair(db, ContactsController.Pair.of(actor, target));
        if (!actor.equals(target) && ContactsController.blocked(db, ContactsController.Pair.of(actor, target))) {
            throw problem(403, "USER_BLOCKED");
        }
        if (bot && !policy.allowsGroup()) throw BotPolicy.denied();
        if (active(room, target)) {
            return ResponseEntity.ok(fields("roomId", room, "targetUserId", target, "status", "ALREADY_MEMBER"));
        }
        if (bot) {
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
        String notice = id("n_");
        db.update("""
                INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,room_id,status,created_at,updated_at)
                VALUES (?,?,'ROOM_INVITE',?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, notice, target, invite, actor, room);
        changes.notice(notice, target, "ROOM_INVITE", "PENDING", "1", null);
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
        var found = db.queryForList("SELECT room_id,inviter_id FROM room_invite WHERE id=? AND invitee_id=?",
                identifier(invite), actor).stream().findFirst()
                .orElseThrow(() -> problem(404, "INVITE_NOT_FOUND"));
        String room = found.get("room_id").toString();
        var group = group(room, true);
        var pair = ContactsController.Pair.of(actor, found.get("inviter_id").toString());
        db.queryForList("SELECT id FROM account WHERE id IN (?,?) ORDER BY id FOR UPDATE", String.class,
                pair.low(), pair.high());
        var row = db.queryForList("SELECT status,inviter_id FROM room_invite WHERE id=? AND invitee_id=? FOR UPDATE",
                invite, actor).stream().findFirst().orElseThrow(() -> problem(404, "INVITE_NOT_FOUND"));
        String current = (String) row.get("status");
        if (status.equals(current)) return invitation(invite, room, actor, status);
        if ("EXPIRED".equals(current)) throw problem(409, "INVITE_EXPIRED");
        if (!"PENDING".equals(current)) throw problem(409, "INVITE_ALREADY_DECIDED");
        String inviter = (String) row.get("inviter_id");
        if (!active(room, inviter) || ContactsController.blocked(db, ContactsController.Pair.of(actor, inviter))) {
            throw problem(409, "INVITE_EXPIRED");
        }
        if ("ACCEPTED".equals(status) && !active(room, actor)) {
            String joinAfter = effectiveLastSeq(room, group.get("last_seq").toString());
            join(room, actor, "MEMBER", joinAfter);
            changed(room, "MEMBER_JOINED", null);
        }
        changes.finishInvite(invite, actor, status);
        return invitation(invite, room, actor, status);
    }

    @PostMapping("/rooms/{room}/leave")
    Map<String, Object> leave(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var group = group(room, true);
        if (actor.equals(group.get("owner_id"))) throw problem(409, "GROUP_OWNER_CANNOT_LEAVE");
        var access = DirectRoomsController.access(db, room, actor, false, false);
        DirectRoomsController.requireEpoch(input, access);
        return fields("roomId", room, "active", false, "memberEpoch", access.epoch().toString(),
                "membershipVersion", remove(room, actor, "MEMBER_LEFT"));
    }

    @DeleteMapping("/rooms/{room}/members/{target}")
    Map<String, Object> kick(@PathVariable String room, @PathVariable String target, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(target);
        owner(group(room, false), actor);
        if (!target.equals(actor)) GroupChanges.lockBot(db, target, false);
        var group = group(room, true);
        owner(group, actor);
        if (actor.equals(target)) throw problem(409, "GROUP_OWNER_CANNOT_LEAVE");
        var member = db.queryForList("SELECT active FROM room_member WHERE room_id=? AND user_id=?", room, target)
                .stream().findFirst().orElseThrow(() -> problem(404, "MEMBER_NOT_FOUND"));
        String version = bool(member.get("active")) ? remove(room, target, "MEMBER_REMOVED")
                : group.get("membership_version").toString();
        return fields("roomId", room, "removedUserId", target, "membershipVersion", version);
    }

    private Map<String, Object> group(String room, boolean lock) {
        return db.queryForList("SELECT * FROM room WHERE id=? AND room_type='GROUP'" + (lock ? " FOR UPDATE" : ""),
                identifier(room)).stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
    }

    private static void owner(Map<String, Object> group, String actor) {
        if (!actor.equals(group.get("owner_id"))) throw problem(404, "ROOM_FORBIDDEN");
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

    private String join(String room, String actor, String role, String seq) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,join_after_seq,read_seq,joined_at,updated_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE active=1,role=VALUES(role),member_epoch=member_epoch+1,
                  join_after_seq=VALUES(join_after_seq),read_seq=VALUES(read_seq),pinned=0,muted=0,
                  nickname_in_room=NULL,joined_at=VALUES(joined_at),left_at=NULL,updated_at=VALUES(updated_at)
                """, room, actor, role, seq, seq);
        if (roomMembers != null) roomMembers.evictAfterCommit(room);
        return db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                String.class, room, actor);
    }

    private String remove(String room, String actor, String reason) {
        db.update("""
                UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=?
                """, room, actor);
        if (roomMembers != null) roomMembers.evictAfterCommit(room);
        changes.expireInvites("room_id=? AND inviter_id=?", room, actor);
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
        var types = db.queryForList("SELECT account_type FROM account WHERE id=?", String.class, target);
        if (types.isEmpty() || !"BOT".equals(types.getFirst())) return false;
        var instance = db.queryForList("""
                SELECT enabled,deleted_at FROM bot WHERE bot_id=? FOR UPDATE
                """, target);
        if (requireAvailable && (instance.isEmpty() || !bool(instance.getFirst().get("enabled"))
                || instance.getFirst().get("deleted_at") != null
                || db.queryForList("SELECT id FROM account WHERE id=? AND status='ACTIVE'", target).isEmpty())) {
            throw problem(404, "USER_NOT_FOUND");
        }
        return true;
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
        var targets = db.queryForList("""
                SELECT m.user_id FROM room_member m JOIN account a ON a.id=m.user_id
                WHERE m.room_id=? AND (m.active=1 OR m.user_id=?) AND a.account_type='HUMAN' AND a.status='ACTIVE'
                ORDER BY m.user_id
                """, String.class, room, departed);
        for (String target : targets) roomEvent(room, reason, version, target, null);
    }

    void roomEvent(String room, String reason, String version, String target, String session) {
        var frame = fields("roomId", room, "reason", reason);
        if (version != null) frame.put("membershipVersion", version);
        var event = fields("actorId", target, "frame", frame);
        if (session != null) event.put("sessionId", session);
        outbox.append("rooms.changed", room, event);
    }

    void expireInvites(String filter, Object... args) {
        for (var row : db.queryForList("""
                SELECT id,invitee_id FROM room_invite WHERE status='PENDING' AND (
                """ + filter + ") ORDER BY id FOR UPDATE", args)) {
            finishInvite(row.get("id").toString(), row.get("invitee_id").toString(), "EXPIRED");
        }
    }

    void finishInvite(String invite, String target, String status) {
        db.update("""
                UPDATE room_invite SET status=?,active_key=NULL,decided_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND status='PENDING'
                """, status, invite);
        db.update("""
                UPDATE notification SET status=?,version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE recipient_id=? AND kind='ROOM_INVITE' AND subject_id=?
                """, status, target, invite);
        for (var row : db.queryForList("""
                SELECT id,version FROM notification WHERE recipient_id=? AND kind='ROOM_INVITE' AND subject_id=?
                """, target, invite)) {
            notice(row.get("id").toString(), target, "ROOM_INVITE", status, row.get("version").toString(), null);
        }
    }
}
