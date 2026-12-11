package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.huaaichat.v2.api.ChatApi.*;

@RestController
@RequestMapping("/api/v2/rooms")
class DirectRoomsController {
    private static final String VISIBLE = """
            AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
             (b.blocker_id=? AND b.blocked_id=m.sender_id) OR
             (b.blocked_id=? AND b.blocker_id=m.sender_id))
            """;
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final Outbox outbox;
    private final TransactionTemplate sends;

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions) {
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
        sends = new TransactionTemplate(transactions);
        sends.setIsolationLevel(Isolation.READ_COMMITTED.value());
    }

    @PostMapping("/direct")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ResponseEntity<?> direct(@RequestBody JsonNode body, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String peer = identifier(body, "peerUserId");
        var pair = ContactsController.Pair.of(actor, peer);
        String created = id("r_");
        db.update("""
                INSERT INTO room (id,room_type,direct_pair_key,created_at,updated_at)
                VALUES (?,'DIRECT',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE id=id
                """, created, pair.key());
        String room = db.queryForObject("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE", String.class, pair.key());
        if (ContactsController.blocked(db, pair)) throw problem(403, "USER_BLOCKED");
        boolean newRoom = created.equals(room);
        if (newRoom) {
            if (!ContactsController.isFriend(db, pair)) throw problem(404, "ROOM_FORBIDDEN");
            for (String member : List.of(pair.low(), pair.high())) {
                db.update("""
                        INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at)
                        VALUES (?,?,'MEMBER',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        """, room, member);
            }
        }
        Access access = access(room, actor, false);
        return ResponseEntity.status(newRoom ? 201 : 200).body(fields("roomId", room, "roomType", "DIRECT",
                "memberEpoch", access.epoch.toString(), "membershipVersion", access.version));
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, ?> rooms(@RequestParam(defaultValue = "50") int limit,
                         @RequestParam(defaultValue = "") String cursor, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 100);
        var pageArgs = new java.util.ArrayList<Object>(List.of(actor));
        String filter = "";
        if (!cursor.isEmpty()) {
            String[] parts = cursor.split(",", -1);
            if (parts.length != 3 || !parts[0].matches("[01]")) throw problem(400, "INVALID_ARGUMENT");
            Timestamp updated;
            try {
                updated = Timestamp.from(java.time.Instant.parse(parts[1]));
            } catch (java.time.format.DateTimeParseException failure) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            int pinned = Integer.parseInt(parts[0]);
            filter = " AND (me.pinned < ? OR (me.pinned=? AND (r.updated_at < ? OR (r.updated_at=? AND r.id>?))))";
            pageArgs.addAll(List.of(pinned, pinned, updated, updated, identifier(parts[2])));
        }
        pageArgs.add(limit + 1);
        var rows = db.queryForList("""
                SELECT r.id,r.updated_at,r.room_type,r.name,r.avatar_url,r.owner_id,r.membership_version,r.last_seq,me.member_epoch,me.read_seq,
                  me.join_after_seq,me.pinned,me.muted,peer.user_id AS peer_id,
                  IF(f.pair_low_id=me.user_id,f.low_remark,f.high_remark) AS remark
                FROM room r JOIN room_member me ON me.room_id=r.id AND me.user_id=? AND me.active=1
                LEFT JOIN room_member peer ON r.room_type='DIRECT' AND peer.room_id=r.id AND peer.user_id<>me.user_id AND peer.active=1
                LEFT JOIN friendship f ON f.pair_low_id=LEAST(me.user_id,peer.user_id)
                  AND f.pair_high_id=GREATEST(me.user_id,peer.user_id)
                WHERE (r.room_type='GROUP' OR (peer.user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                  (b.blocker_id=me.user_id AND b.blocked_id=peer.user_id) OR
                  (b.blocked_id=me.user_id AND b.blocker_id=peer.user_id))))
                """ + filter + " ORDER BY me.pinned DESC,r.updated_at DESC,r.id ASC LIMIT ?",
                pageArgs.toArray());
        var page = rows.subList(0, Math.min(limit, rows.size()));
        var items = page.stream().map(row -> {
            var room = (String) row.get("id");
            var preview = page(room, actor, row.get("join_after_seq"), null, 1);
            var unread = db.queryForObject("SELECT COUNT(*) FROM chat_message m WHERE room_id=? AND seq>? "
                            + "AND sender_id<>? " + VISIBLE, Long.class, room, row.get("read_seq"), actor, actor, actor);
            var item = fields("roomId", room, "roomType", row.get("room_type"), "peerUserId", row.get("peer_id"),
                    "updatedAt", time(row.get("updated_at")), "memberEpoch", row.get("member_epoch").toString(),
                    "membershipVersion", row.get("membership_version").toString(),
                    "roomLastSeq", row.get("last_seq").toString(), "readSeq", row.get("read_seq").toString(),
                    "pinned", bool(row.get("pinned")), "muted", bool(row.get("muted")), "remark", row.get("remark"),
                    "previewMessage", preview.isEmpty() ? null : preview.getFirst(), "visibleUnreadCount", unread);
            if ("GROUP".equals(row.get("room_type"))) {
                item.put("name", row.get("name"));
                item.put("avatarUrl", row.get("avatar_url"));
                item.put("ownerId", row.get("owner_id"));
            }
            return item;
        }).toList();
        String next = null;
        if (rows.size() > limit) {
            var last = page.getLast();
            next = (bool(last.get("pinned")) ? "1" : "0") + "," + time(last.get("updated_at")) + "," + last.get("id");
        }
        return fields("items", items, "nextCursor", next);
    }

    @PatchMapping("/{room}/preferences")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, Object> preferences(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        var session = sessions.require(request);
        String actor = session.userId();
        Access access = access(identifier(room), actor, false);
        requireEpoch(input, access);
        Boolean pinned = preference(input, "pinned");
        Boolean muted = preference(input, "muted");
        if (pinned == null && muted == null) throw problem(400, "INVALID_ARGUMENT");
        int updated = db.update("""
                UPDATE room_member SET pinned=COALESCE(?,pinned),muted=COALESCE(?,muted),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=? AND active=1 AND member_epoch=?
                """, pinned, muted, room, actor, access.epoch);
        if (updated == 0) throw problem(409, "MEMBER_EPOCH_STALE");
        var values = db.queryForMap("SELECT pinned,muted FROM room_member WHERE room_id=? AND user_id=?", room, actor);
        outbox.append("rooms.changed", room, fields("actorId", actor, "sessionId", session.id(),
                "frame", fields("roomId", room, "reason", "SELF_PREFERENCES_CHANGED", "membershipVersion", access.version)));
        return fields("roomId", room, "memberEpoch", access.epoch.toString(),
                "pinned", bool(values.get("pinned")), "muted", bool(values.get("muted")));
    }

    private static Boolean preference(JsonNode input, String field) {
        var value = input.path(field);
        if (value.isMissingNode()) return null;
        if (!value.isBoolean()) throw problem(400, "INVALID_ARGUMENT");
        return value.booleanValue();
    }

    @GetMapping("/{room}/messages")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, ?> messages(@PathVariable String room, @RequestParam(required = false) String beforeSeq,
                            @RequestParam(defaultValue = "50") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 50);
        Access access = access(identifier(room), actor, false);
        var rows = page(room, actor, access.joinAfter, beforeSeq == null || beforeSeq.isEmpty() ? null : sequence(beforeSeq),
                limit + 1);
        var page = rows.subList(0, Math.min(limit, rows.size()));
        Collections.reverse(page);
        return fields("roomId", room, "memberEpoch", access.epoch.toString(), "membershipVersion", access.version,
                "roomLastSeq", access.last.toString(), "readSeq", access.read.toString(), "messages", page,
                "activeRuns", tasks == null ? List.of() : tasks.activeRuns(room, actor, access.joinAfter), "hasMore", rows.size() > limit);
    }

    @PutMapping("/{room}/read-position")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, ?> read(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        var session = sessions.require(request);
        String actor = session.userId();
        Access access = access(identifier(room), actor, true);
        requireEpoch(input, access);
        BigInteger read = sequence(text(input, "throughSeq", 20, true)).min(access.last)
                .max(access.joinAfter).max(access.read);
        if (read.compareTo(access.read) > 0) {
            db.update("UPDATE room_member SET read_seq=?,updated_at=UTC_TIMESTAMP(3) WHERE room_id=? AND user_id=?",
                    read, room, actor);
            outbox.append("chat.read.updated", room, fields("actorId", actor, "sessionId", session.id(),
                    "frame", fields("roomId", room, "memberEpoch", access.epoch.toString(), "readSeq", read.toString())));
        }
        return fields("roomId", room, "readSeq", read.toString());
    }

    @PostMapping("/{room}/messages")
    ResponseEntity<?> send(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        identifier(room);
        sessions.rateSend(actor);
        String suppliedId = identifier(input, "clientMessageId");
        try {
            if (!UUID.fromString(suppliedId).toString().equalsIgnoreCase(suppliedId)) throw problem(400, "INVALID_ARGUMENT");
        } catch (IllegalArgumentException failure) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String clientId = suppliedId.toLowerCase(java.util.Locale.ROOT);
        BigInteger epoch = sequence(text(input, "memberEpoch", 20, true));
        String kind = text(input, "kind", 8, true);
        if (!java.util.Set.of("TEXT", "IMAGE", "FILE").contains(kind)
                || !input.path("body").isObject() || input.path("body").size() != 1) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String attachment = null;
        Map<String, Object> payload;
        if ("TEXT".equals(kind)) {
            String content = text(input.path("body"), "text", 32768, true);
            if (content.isBlank()) throw problem(400, "INVALID_ARGUMENT");
            payload = fields("text", content);
        } else {
            attachment = identifier(input.path("body"), "attachmentId");
            payload = fields("attachmentId", attachment);
        }
        JsonNode mentions = input.path("mentions");
        var mentioned = new java.util.LinkedHashSet<String>();
        if (!mentions.isMissingNode()) {
            if (!mentions.isArray()) throw problem(400, "INVALID_ARGUMENT");
            for (JsonNode target : mentions) mentioned.add(identifier(target.textValue()));
        }
        String reply = text(input, "inReplyTo", 64, false);
        if (reply != null) identifier(reply);
        var canonical = fields("roomId", room, "memberEpoch", epoch.toString(), "kind", kind,
                "body", payload, "inReplyTo", reply);
        // Keep legacy TEXT receipts with no mentions byte-compatible.
        if (!mentioned.isEmpty()) canonical.put("mentions", mentioned);
        var pending = new PendingMessage(kind, payload, attachment, List.copyOf(mentioned), reply,
                hash(outbox.encode(canonical)));
        return sends.execute(status -> commitSend(room, actor, clientId, epoch, pending));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AiclawTasks tasks;

    private record PendingMessage(String kind, Map<String, Object> payload, String attachment,
                                  List<String> mentions, String reply, String digest) {}

    private ResponseEntity<?> commitSend(String room, String actor, String clientId, BigInteger epoch,
                                         PendingMessage pending) {
        Access candidate = access(room, actor, false, true);
        List<String> targets = candidate.peer() == null ? pending.mentions()
                : candidate.aiclawPeer() ? List.of(candidate.peer()) : List.of();
        boolean directInstanceLocked = candidate.aiclawPeer() && !db.queryForList("""
                SELECT aiclaw_id FROM aiclaw_instance WHERE aiclaw_id=? FOR UPDATE
                """, candidate.peer()).isEmpty();
        if (candidate.peer() == null) {
            for (String target : targets.stream().sorted().toList()) {
                GroupChanges.lockAiclaw(db, target, false);
            }
        }
        Access access = access(room, actor, true, true);
        if (!access.epoch.equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        // A changed peer must be resolved in a new transaction before taking any instance lock.
        if (!java.util.Objects.equals(candidate.peer(), access.peer()) || candidate.aiclawPeer() != access.aiclawPeer()) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        if (access.aiclawPeer()) {
            if (!access.aiclawAvailable()) throw problem(404, "USER_NOT_FOUND");
            if (!directInstanceLocked) throw problem(503, "ROUTE_UNCERTAIN");
        }

        BigInteger seq = access.last.add(BigInteger.ONE);
        String messageId = id("m_");
        Timestamp committed = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        // The receipt primary key arbitrates concurrent keys across rooms within the room-first lock order.
        db.update("""
                DELETE FROM client_send_receipt WHERE actor_id=? AND client_message_id=? AND expires_at<=UTC_TIMESTAMP(3)
                """, actor, clientId);
        db.update("""
                INSERT INTO client_send_receipt
                  (actor_id,client_message_id,room_id,member_epoch,message_id,seq,request_digest,committed_at,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?+INTERVAL 24 HOUR)
                ON DUPLICATE KEY UPDATE message_id=message_id
                """, actor, clientId, room, epoch, messageId, seq, pending.digest, committed, committed);
        var old = db.queryForMap("""
                SELECT * FROM client_send_receipt WHERE actor_id=? AND client_message_id=?
                """, actor, clientId);
        if (!messageId.equals(old.get("message_id"))) {
            if (!pending.digest.equals(old.get("request_digest"))) throw problem(409, "SEND_KEY_CONFLICT");
            var existing = db.query("SELECT m.* FROM chat_message m WHERE id=?", (rs, row) -> message(rs, clientId),
                    old.get("message_id")).stream().findFirst().orElse(null);
            return ResponseEntity.ok(result(old.get("message_id").toString(), old.get("seq").toString(),
                    clientId, time(old.get("committed_at")), existing, actor));
        }
        if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
        var payload = pending.attachment == null ? pending.payload
                : AttachmentsController.bind(db, pending.attachment, room, actor, epoch, pending.kind, messageId, seq);
        if (pending.reply != null && db.queryForObject("""
                SELECT COUNT(*) FROM chat_message m WHERE room_id=? AND id=? AND seq>?
                """ + VISIBLE, Integer.class, room, pending.reply, access.joinAfter, actor, actor) == 0) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        for (String mentioned : pending.mentions) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM room_member m
                    JOIN room r ON r.id=m.room_id AND r.room_type='GROUP'
                    JOIN account a ON a.id=m.user_id AND a.status='ACTIVE'
                    LEFT JOIN aiclaw_instance i ON i.aiclaw_id=a.id AND i.enabled=1 AND i.deleted_at IS NULL
                    WHERE m.room_id=? AND m.user_id=? AND m.active=1
                    AND (a.account_type='HUMAN' OR i.aiclaw_id IS NOT NULL)
                    AND NOT EXISTS (SELECT 1 FROM user_block b
                        WHERE (b.blocker_id=? AND b.blocked_id=m.user_id)
                           OR (b.blocked_id=? AND b.blocker_id=m.user_id)))
                    """, Boolean.class, room, mentioned, actor, actor))) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }
        db.update("UPDATE room SET last_seq=?,updated_at=? WHERE id=?", seq, committed, room);
        db.update("""
                INSERT INTO chat_message
                    (id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,in_reply_to,committed_at)
                VALUES (?,?,?,?,'HUMAN',?,?,?,?,?)
                """, messageId, room, seq, actor, pending.kind, outbox.encode(payload), outbox.encode(pending.mentions),
                pending.reply, committed);
        var message = fields("messageId", messageId, "seq", seq.toString(), "senderId", actor, "senderType", "HUMAN",
                "kind", pending.kind, "body", payload, "mentions", pending.mentions, "inReplyTo", pending.reply,
                "committedAt", time(committed), "clientMessageId", clientId);
        if (tasks != null && !targets.isEmpty()) tasks.enqueue(room, actor, epoch, messageId, seq, targets);
        var event = fields("roomId", room, "message", message);
        if (access.aiclawPeer()) event.put("hasTasks", true);
        outbox.append("chat.message.committed", room, event);
        return ResponseEntity.status(201).body(result(messageId, seq.toString(), clientId, time(committed), message, actor));
    }

    private Map<String, Object> result(String messageId, String seq, String clientId, String committed,
                                               Map<String, Object> message, String actor) {
        return fields("receipt", fields("messageId", messageId, "seq", seq, "clientMessageId", clientId,
                "committedAt", committed), "message", message, "deliveries", tasks == null ? List.of() : tasks.deliveries(messageId, actor));
    }

    private List<Map<String, Object>> page(String room, String actor, Object joinAfter, BigInteger before, int count) {
        return db.query("""
                SELECT m.*,r.client_message_id FROM chat_message m LEFT JOIN client_send_receipt r
                  ON r.actor_id=? AND r.message_id=m.id AND r.expires_at>UTC_TIMESTAMP(3)
                WHERE m.room_id=? AND m.seq>? AND (? IS NULL OR m.seq<?)
                """ + VISIBLE + " ORDER BY m.seq DESC LIMIT ?",
                (rs, row) -> message(rs, rs.getString("client_message_id")),
                actor, room, joinAfter, before, before, actor, actor, count);
    }

    private Map<String, Object> message(ResultSet rs, String clientId) throws SQLException {
        String mentions = rs.getString("mentions_json");
        var view = fields("messageId", rs.getString("id"), "seq", rs.getString("seq"), "senderId", rs.getString("sender_id"),
                "senderType", rs.getString("sender_type"), "kind", rs.getString("kind"),
                "body", outbox.parse(rs.getString("body_json")), "mentions", mentions == null ? List.of() : outbox.parse(mentions),
                "inReplyTo", rs.getString("in_reply_to"), "committedAt", time(rs.getTimestamp("committed_at")));
        if (clientId != null) view.put("clientMessageId", clientId);
        return view;
    }

    private Access access(String room, String actor, boolean lock) {
        return access(room, actor, lock, false);
    }

    private Access access(String room, String actor, boolean lock, boolean sending) {
        return access(db, room, actor, lock, sending);
    }

    static Access access(JdbcTemplate db, String room, String actor, boolean lock, boolean sending) {
        if (lock && db.queryForList("SELECT id FROM room WHERE id=? FOR UPDATE", room).isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        return db.query("""
                SELECT r.last_seq,r.membership_version,m.member_epoch,m.join_after_seq,m.read_seq,
                  peer.user_id AS direct_peer,peer_account.account_type='AICLAW' AS aiclaw_peer,
                  (peer_account.status='ACTIVE' AND EXISTS (SELECT 1 FROM aiclaw_instance i
                   WHERE i.aiclaw_id=peer.user_id AND i.enabled=1 AND i.deleted_at IS NULL)) AS aiclaw_available,
                  EXISTS (SELECT 1 FROM user_block b WHERE
                   (b.blocker_id=m.user_id AND b.blocked_id=peer.user_id) OR
                   (b.blocked_id=m.user_id AND b.blocker_id=peer.user_id)) AS blocked
                FROM room r JOIN room_member m ON m.room_id=r.id AND m.user_id=? AND m.active=1
                LEFT JOIN room_member peer ON r.room_type='DIRECT' AND peer.room_id=r.id AND peer.user_id<>m.user_id AND peer.active=1
                LEFT JOIN account peer_account ON peer_account.id=peer.user_id
                WHERE r.id=? AND (r.room_type='GROUP' OR peer.user_id IS NOT NULL)
                """, (rs, index) -> {
            if (rs.getBoolean("blocked")) throw sending ? problem(403, "USER_BLOCKED") : problem(404, "ROOM_FORBIDDEN");
            return new Access(new BigInteger(rs.getString("member_epoch")),
                    new BigInteger(rs.getString("join_after_seq")), new BigInteger(rs.getString("read_seq")),
                    new BigInteger(rs.getString("last_seq")), rs.getString("membership_version"),
                    rs.getString("direct_peer"), rs.getBoolean("aiclaw_peer"), rs.getBoolean("aiclaw_available"));
        }, actor, room)
                .stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
    }

    static void requireEpoch(JsonNode input, Access access) {
        if (!access.epoch.equals(sequence(text(input, "memberEpoch", 20, true)))) throw problem(409, "MEMBER_EPOCH_STALE");
    }

    static String time(Object value) {
        if (value instanceof LocalDateTime local) return HumanSession.time(local.toInstant(ZoneOffset.UTC));
        return HumanSession.time(((Timestamp) value).toInstant());
    }

    static boolean bool(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0;
    }

    record Access(BigInteger epoch, BigInteger joinAfter, BigInteger read, BigInteger last, String version,
                  String peer, boolean aiclawPeer, boolean aiclawAvailable) {}
}
