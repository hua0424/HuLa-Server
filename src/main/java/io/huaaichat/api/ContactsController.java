package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
class ContactsController {
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final Outbox outbox;
    private final GroupChanges changes;
    private final BotPolicy policy;

    ContactsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, GroupChanges changes) {
        this(db, sessions, outbox, changes, new BotPolicy("ALL"));
    }

    @Autowired
    ContactsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, GroupChanges changes, BotPolicy policy) {
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
        this.changes = changes;
        this.policy = policy;
    }

    record Pair(String low, String high) {
        static Pair of(String actor, String peer) {
            if (actor.equals(peer)) throw problem(400, "INVALID_ARGUMENT");
            return actor.compareTo(peer) < 0 ? new Pair(actor, peer) : new Pair(peer, actor);
        }

        String key() {
            return low + ":" + high;
        }

        String remarkColumn(String actor) {
            return low.equals(actor) ? "low_remark" : "high_remark";
        }
    }

    @GetMapping("/contacts")
    Map<String, Object> contacts(@RequestParam(defaultValue = "") String cursor,
                                 @RequestParam(defaultValue = "50") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        return listContacts(actor, cursor, limit, false);
    }

    Map<String, Object> listContacts(String actor, String cursor, int limit) {
        return listContacts(actor, cursor, limit, false);
    }

    Map<String, Object> listContacts(String actor, String cursor, int limit, boolean includeBotEnabled) {
        limit(limit, 100);
        String safeCursor = cursor == null || cursor.isEmpty() ? "" : identifier(cursor);
        String sql = includeBotEnabled
                ? "SELECT " + AccountController.publicColumns("a") + """
                  , IF(f.pair_low_id=?,f.low_remark,f.high_remark) remark
                  FROM friendship f
                  JOIN account a ON a.id=IF(f.pair_low_id=?,f.pair_high_id,f.pair_low_id)
                  LEFT JOIN bot b ON b.bot_id=a.id
                  WHERE (f.pair_low_id=? OR f.pair_high_id=?) AND a.id>? AND a.status='ACTIVE'
                    AND (a.account_type='HUMAN' OR (b.bot_id IS NOT NULL AND b.enabled=1 AND b.deleted_at IS NULL))
                  ORDER BY a.id LIMIT ?
                  """
                : "SELECT " + AccountController.publicColumns("a") + """
                  , IF(f.pair_low_id=?,f.low_remark,f.high_remark) remark
                  FROM friendship f JOIN account a ON a.id=IF(f.pair_low_id=?,f.pair_high_id,f.pair_low_id)
                  WHERE (f.pair_low_id=? OR f.pair_high_id=?) AND a.id>? AND a.status='ACTIVE'
                  ORDER BY a.id LIMIT ?
                  """;
        var rows = db.queryForList(sql, actor, actor, actor, actor, safeCursor, limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        return fields("items", page.stream().map(row -> {
            var item = fields("user", AccountController.publicUser(row), "remark", row.get("remark"));
            if (includeBotEnabled && "BOT".equals(row.get("account_type"))) {
                item.put("enabled", true);
            }
            return item;
        }).toList(), "nextCursor", rows.size() > limit ? page.getLast().get("id") : null);
    }

    @PostMapping("/contact-requests")
    @Transactional
    ResponseEntity<?> request(@RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String target = identifier(input, "targetUserId");
        Pair pair = Pair.of(actor, target);
        var botRow = GroupChanges.lockBotRow(db, target, true);
        if (botRow != null) {
            GroupChanges.lockHuman(db, actor);
            String greeting = text(input, "greeting", 256, false);
            if (blocked(db, pair)) throw problem(403, "USER_BLOCKED");
            var botInfo = BotPolicy.BotInfo.fromRow(botRow);
            var decision = policy.requireContactAdd(actor, botInfo);
            if (decision == BotPolicy.Decision.AUTO_ACCEPT) {
                db.update("""
                        INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                        VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        ON DUPLICATE KEY UPDATE pair_low_id=pair_low_id
                        """, pair.low, pair.high, actor);
                var user = db.queryForMap("SELECT " + AccountController.publicColumns(null) + " FROM account WHERE id=?", target);
                return ResponseEntity.ok(fields("autoAccepted", true, "contact", fields("user", AccountController.publicUser(user))));
            }
            if (isFriend(db, pair)) throw problem(409, "ALREADY_CONTACTS");
            if (db.queryForObject("SELECT COUNT(*) FROM contact_request WHERE active_key=?", Integer.class, pair.key()) > 0) {
                throw problem(409, "CONTACT_REQUEST_PENDING");
            }
            String requestId = id("cr_");
            db.update("""
                    INSERT INTO contact_request
                      (id,requester_id,target_id,pair_low_id,pair_high_id,active_key,greeting,status,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, requestId, actor, target, pair.low, pair.high, pair.key(), greeting);
            var payload = fields("targetBotId", target, "targetBotName", botRow.get("display_name"));
            if (greeting != null && !greeting.isEmpty()) payload.put("greeting", greeting);
            String notice = id("n_");
            db.update("""
                    INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,payload_json,status,created_at,updated_at)
                    VALUES (?,?,'CONTACT_REQUEST',?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, notice, botInfo.ownerId(), requestId, actor, outbox.encode(payload));
            notificationEvent(notice, botInfo.ownerId(), "PENDING", "1");
            return ResponseEntity.status(201).body(Map.of("contactRequest", projection(findRequestById(requestId))));
        }
        lockPair(pair);
        if (blocked(db, pair)) throw problem(403, "USER_BLOCKED");
        if (isFriend(db, pair)) throw problem(409, "ALREADY_CONTACTS");
        if (db.queryForObject("SELECT COUNT(*) FROM contact_request WHERE active_key=?", Integer.class, pair.key()) > 0) {
            throw problem(409, "CONTACT_REQUEST_PENDING");
        }
        String greeting = text(input, "greeting", 256, false);
        String requestId = id("cr_");
        db.update("""
                INSERT INTO contact_request
                  (id,requester_id,target_id,pair_low_id,pair_high_id,active_key,greeting,status,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, requestId, actor, target, pair.low, pair.high, pair.key(), greeting);
        String notice = id("n_");
        db.update("""
                INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,status,created_at,updated_at)
                VALUES (?,?,'CONTACT_REQUEST',?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, notice, target, requestId, actor);
        notificationEvent(notice, target, "PENDING", "1");
        return ResponseEntity.status(201).body(Map.of("contactRequest", projection(findRequestById(requestId))));
    }

    @PutMapping("/contact-requests/{requestId}/decision")
    @Transactional
    Map<String, Object> decide(@PathVariable String requestId, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String decision = text(input, "decision", 10, true);
        String status = switch (decision) {
            case "accept" -> "ACCEPTED";
            case "decline" -> "DECLINED";
            default -> throw problem(400, "INVALID_ARGUMENT");
        };
        var found = findRequestById(identifier(requestId));
        String requesterId = (String) found.get("requester_id");
        String targetId = (String) found.get("target_id");
        var botPre = db.queryForList("SELECT owner_id FROM bot WHERE bot_id=?", targetId);
        boolean targetIsBot = !botPre.isEmpty();
        if (targetIsBot) {
            if (!actor.equals(botPre.getFirst().get("owner_id"))) throw problem(404, "CONTACT_REQUEST_NOT_FOUND");
        } else if (!actor.equals(targetId)) {
            throw problem(404, "CONTACT_REQUEST_NOT_FOUND");
        }
        Pair pair = Pair.of(requesterId, targetId);
        Map<String, Object> botRow = Map.of();
        java.util.List<Map<String, Object>> accounts = java.util.List.of();
        if (targetIsBot) {
            botRow = db.queryForList("""
                    SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=? FOR UPDATE
                    """, targetId).stream().findFirst().orElseGet(Map::of);
            if (!actor.equals(botRow.get("owner_id"))) throw problem(404, "CONTACT_REQUEST_NOT_FOUND");
            accounts = db.queryForList("SELECT id,status FROM account WHERE id IN (?,?) ORDER BY id FOR UPDATE",
                    pair.low(), pair.high());
        } else {
            lockPair(pair);
        }
        var current = db.queryForMap("SELECT * FROM contact_request WHERE id=? FOR UPDATE", requestId);
        if (status.equals(current.get("status"))) return Map.of("contactRequest", projection(current));
        if (!"PENDING".equals(current.get("status"))) throw problem(409, "CONTACT_REQUEST_DECIDED");
        if (status.equals("ACCEPTED")) {
            if (targetIsBot && (!Hosts.enabled(botRow)
                    || !GroupChanges.accountActive(accounts, targetId)
                    || !GroupChanges.accountActive(accounts, requesterId))) {
                throw problem(409, "CONTACT_REQUEST_EXPIRED");
            }
            if (blocked(db, pair)) throw problem(403, "USER_BLOCKED");
            db.update("""
                    INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                    VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE pair_low_id=pair_low_id
                    """, pair.low, pair.high, requesterId);
        }
        db.update("""
                UPDATE contact_request SET status=?,active_key=NULL,decided_at=UTC_TIMESTAMP(3),
                    updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, status, requestId);
        db.update("""
                UPDATE notification SET status=?,version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE kind='CONTACT_REQUEST' AND subject_id=?
                """, status, requestId);
        db.queryForList("SELECT id,recipient_id,version FROM notification WHERE kind='CONTACT_REQUEST' AND subject_id=?",
                requestId).forEach(notice -> notificationEvent(notice.get("id").toString(),
                notice.get("recipient_id").toString(), status, notice.get("version").toString()));
        current.put("status", status);
        return Map.of("contactRequest", projection(current));
    }

    @PatchMapping("/contacts/{peer}/remark")
    Map<String, Object> remark(@PathVariable String peer, @RequestBody JsonNode body, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        Pair pair = Pair.of(actor, identifier(peer));
        String remark = text(body, "remark", 64, true);
        int updated = db.update("UPDATE friendship SET " + pair.remarkColumn(actor)
                + "=?,updated_at=UTC_TIMESTAMP(3) WHERE pair_low_id=? AND pair_high_id=?",
                remark.isEmpty() ? null : remark, pair.low, pair.high);
        if (updated == 0) throw problem(404, "CONTACT_NOT_FOUND");
        return fields("peerUserId", peer, "remark", remark);
    }

    @DeleteMapping("/contacts/{peer}")
    ResponseEntity<Void> delete(@PathVariable String peer, HttpServletRequest request) {
        Pair pair = Pair.of(sessions.require(request).userId(), identifier(peer));
        db.update("DELETE FROM friendship WHERE pair_low_id=? AND pair_high_id=?", pair.low, pair.high);
        return ResponseEntity.noContent().build();
    }

    private void notificationEvent(String notice, String target, String status, String version) {
        outbox.append("notifications.changed", notice, fields("actorId", target,
                "frame", fields("notificationId", notice, "kind", "CONTACT_REQUEST", "status", status, "version", version)));
    }

    @GetMapping("/blocks")
    Map<String, Object> blocks(HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var blocked = db.queryForList("SELECT blocked_id FROM user_block WHERE blocker_id=? ORDER BY blocked_id",
                String.class, actor);
        return fields("items", blocked.stream().map(peer -> fields("userId", peer, "blocked", true)).toList());
    }

    @PutMapping("/blocks/{peer}")
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    Map<String, Object> block(@PathVariable String peer, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        Pair pair = Pair.of(actor, identifier(peer));
        if (!input.path("blocked").isBoolean()) throw problem(400, "INVALID_ARGUMENT");
        boolean blocked = input.path("blocked").booleanValue();
        boolean bot = GroupChanges.lockBot(db, peer, false);
        var rooms = db.queryForList("""
                SELECT id,membership_version FROM room WHERE room_type='DIRECT' AND direct_pair_key=? FOR UPDATE
                """, pair.key());
        if (bot) GroupChanges.lockHuman(db, actor);
        else lockPair(pair);
        if (blocked) {
            db.update("""
                    INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE blocker_id=blocker_id
                    """, actor, peer);
            changes.expireInvites("(inviter_id=? AND invitee_id=?) OR (inviter_id=? AND invitee_id=?)",
                    actor, peer, peer, actor);
        } else {
            db.update("DELETE FROM user_block WHERE blocker_id=? AND blocked_id=?", actor, peer);
        }
        for (var room : rooms) {
            String roomId = room.get("id").toString();
            for (String target : bot ? java.util.List.of(actor) : java.util.List.of(actor, peer)) {
                outbox.append("rooms.changed", roomId, fields("actorId", target,
                        "frame", fields("roomId", roomId, "reason", blocked ? "USER_BLOCKED" : "USER_UNBLOCKED",
                                "membershipVersion", room.get("membership_version").toString())));
            }
        }
        return fields("userId", peer, "blocked", blocked);
    }

    private void lockPair(Pair pair) {
        lockHumanPair(db, pair);
    }

    static void lockHumanPair(JdbcTemplate db, Pair pair) {
        var ids = db.queryForList("""
                SELECT id FROM account WHERE id IN (?,?) AND account_type='HUMAN' AND status='ACTIVE'
                ORDER BY id FOR UPDATE
                """, String.class, pair.low, pair.high);
        if (ids.size() != 2) throw problem(404, "USER_NOT_FOUND");
    }

    static boolean blocked(JdbcTemplate db, Pair pair) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM user_block
                WHERE (blocker_id=? AND blocked_id=?) OR (blocker_id=? AND blocked_id=?))
                """, Boolean.class, pair.low, pair.high, pair.high, pair.low);
    }

    static boolean isFriend(JdbcTemplate db, Pair pair) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM friendship WHERE pair_low_id=? AND pair_high_id=?)
                """, Boolean.class, pair.low, pair.high);
    }

    private Map<String, Object> findRequestById(String id) {
        return db.queryForList("SELECT * FROM contact_request WHERE id=?", id)
                .stream().findFirst().orElseThrow(() -> problem(404, "CONTACT_REQUEST_NOT_FOUND"));
    }

    private static Map<String, Object> projection(Map<String, Object> row) {
        return fields("requestId", row.get("id"), "requesterUserId", row.get("requester_id"),
                "targetUserId", row.get("target_id"), "greeting", row.get("greeting"), "status", row.get("status"),
                "createdAt", DirectRoomsController.time(row.get("created_at")));
    }
}
