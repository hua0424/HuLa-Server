package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static io.huaaichat.v2.api.ChatApi.*;

@RestController
@RequestMapping("/api/v2")
class ContactsController {
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final Outbox outbox;

    ContactsController(JdbcTemplate db, HumanSession sessions, Outbox outbox) {
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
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
        limit(limit, 100);
        var rows = db.queryForList("""
                SELECT a.id,a.username,a.display_name,a.avatar_url,a.account_type,
                  IF(f.pair_low_id=?,f.low_remark,f.high_remark) remark
                FROM friendship f JOIN account a ON a.id=IF(f.pair_low_id=?,f.pair_high_id,f.pair_low_id)
                WHERE (f.pair_low_id=? OR f.pair_high_id=?) AND a.id>? AND a.status='ACTIVE'
                ORDER BY a.id LIMIT ?
                """, actor, actor, actor, actor, cursor.isEmpty() ? "" : identifier(cursor), limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        return fields("items", page.stream().map(row -> fields("user", AccountController.publicUser(row),
                "remark", row.get("remark"))).toList(), "nextCursor", rows.size() > limit ? page.getLast().get("id") : null);
    }

    @PostMapping("/contact-requests")
    @Transactional
    ResponseEntity<?> request(@RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String target = identifier(input, "targetUserId");
        Pair pair = Pair.of(actor, target);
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
        return ResponseEntity.status(201).body(Map.of("contactRequest", projection(findRequest(requestId, target))));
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
        var found = findRequest(identifier(requestId), actor);
        Pair pair = Pair.of((String) found.get("requester_id"), actor);
        lockPair(pair);
        var current = db.queryForMap("SELECT * FROM contact_request WHERE id=? FOR UPDATE", requestId);
        if (status.equals(current.get("status"))) return Map.of("contactRequest", projection(current));
        if (!"PENDING".equals(current.get("status"))) throw problem(409, "CONTACT_REQUEST_DECIDED");
        if (status.equals("ACCEPTED")) {
            if (blocked(db, pair)) throw problem(403, "USER_BLOCKED");
            db.update("""
                    INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                    VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE pair_low_id=pair_low_id
                    """, pair.low, pair.high, found.get("requester_id"));
        }
        db.update("""
                UPDATE contact_request SET status=?,active_key=NULL,decided_at=UTC_TIMESTAMP(3),
                    updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, status, requestId);
        db.update("""
                UPDATE notification SET status=?,version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE recipient_id=? AND kind='CONTACT_REQUEST' AND subject_id=?
                """, status, actor, requestId);
        db.queryForList("SELECT id,version FROM notification WHERE recipient_id=? AND kind='CONTACT_REQUEST' AND subject_id=?",
                actor, requestId).forEach(notice -> notificationEvent(notice.get("id").toString(), actor, status,
                notice.get("version").toString()));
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

    @GetMapping("/notifications")
    Map<String, Object> notifications(@RequestParam(defaultValue = "") String cursor,
                                      @RequestParam(defaultValue = "30") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 100);
        var rows = db.queryForList("""
                SELECT * FROM notification WHERE recipient_id=? AND id>?
                ORDER BY id LIMIT ?
                """, actor, cursor.isEmpty() ? "" : identifier(cursor), limit + 1);
        var page = rows.subList(0, Math.min(rows.size(), limit));
        return fields("items", page.stream().map(row -> fields("notificationId", row.get("id"), "kind", row.get("kind"),
                "subjectId", row.get("subject_id"), "actorId", row.get("actor_id"), "status", row.get("status"),
                "version", row.get("version").toString(), "createdAt", DirectRoomsController.time(row.get("created_at")),
                "seenAt", row.get("seen_at") == null ? null : DirectRoomsController.time(row.get("seen_at")))).toList(),
                "nextCursor", rows.size() > limit ? page.getLast().get("id") : null);
    }

    @PutMapping("/notifications/{notice}/seen")
    @Transactional
    Map<String, Object> seen(@PathVariable String notice, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(notice);
        db.update("""
                UPDATE notification SET seen_at=UTC_TIMESTAMP(3),version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE recipient_id=? AND id=? AND seen_at IS NULL
                """, actor, notice);
        var row = db.queryForList("SELECT seen_at,version FROM notification WHERE recipient_id=? AND id=?", actor, notice)
                .stream().findFirst().orElseThrow(() -> problem(404, "NOTIFICATION_NOT_FOUND"));
        return fields("notificationId", notice, "seenAt", DirectRoomsController.time(row.get("seen_at")),
                "version", row.get("version").toString());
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
        // Use the same room row as sends before changing visibility.
        var rooms = db.queryForList("SELECT id,membership_version FROM room WHERE direct_pair_key=? FOR UPDATE", pair.key());
        lockPair(pair);
        if (blocked) {
            db.update("""
                    INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE blocker_id=blocker_id
                    """, actor, peer);
        } else {
            db.update("DELETE FROM user_block WHERE blocker_id=? AND blocked_id=?", actor, peer);
        }
        for (var room : rooms) {
            String roomId = room.get("id").toString();
            for (String target : java.util.List.of(actor, peer)) {
                outbox.append("rooms.changed", roomId, fields("actorId", target,
                        "frame", fields("roomId", roomId, "reason", blocked ? "USER_BLOCKED" : "USER_UNBLOCKED",
                                "membershipVersion", room.get("membership_version").toString())));
            }
        }
        return fields("userId", peer, "blocked", blocked);
    }

    private void lockPair(Pair pair) {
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

    private Map<String, Object> findRequest(String id, String target) {
        return db.queryForList("SELECT * FROM contact_request WHERE id=? AND target_id=?", id, target)
                .stream().findFirst().orElseThrow(() -> problem(404, "CONTACT_REQUEST_NOT_FOUND"));
    }

    private static Map<String, Object> projection(Map<String, Object> row) {
        return fields("requestId", row.get("id"), "requesterUserId", row.get("requester_id"),
                "targetUserId", row.get("target_id"), "greeting", row.get("greeting"), "status", row.get("status"),
                "createdAt", DirectRoomsController.time(row.get("created_at")));
    }
}
