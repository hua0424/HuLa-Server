package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import java.util.HashSet;
import java.util.ArrayList;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/rooms")
class DirectRoomsController {
    private final BotPolicy policy;
    private final MessageWindow window;
    private final SendReceipts receipts;
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final Outbox outbox;
    private final TransactionTemplate sends;
    private final RoomMembersCache roomMembers;

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy) {
        this(db, sessions, outbox, transactions, window, receipts, policy, null);
    }

    @Autowired
    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy, RoomMembersCache roomMembers) {
        this.policy = policy;
        this.window = window;
        this.receipts = receipts;
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
        this.roomMembers = roomMembers;
        sends = new TransactionTemplate(transactions);
        sends.setTimeout(20);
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
                        VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        """, room, member, member.startsWith("bot_") ? "BOT" : "MEMBER");
            }
            if (roomMembers != null) roomMembers.evictAfterCommit(room);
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
        var windows = window.read(page.stream().map(row -> new MessageWindow.Range((String) row.get("id"),
                sequence(row.get("join_after_seq").toString()), sequence(row.get("last_seq").toString()))).toList());
        var blocked = blocked(actor);
        var items = page.stream().map(row -> {
            var room = (String) row.get("id");
            var read = sequence(row.get("read_seq").toString());
            var visible = windows.get(room).stream().filter(msg -> !blocked.contains(msg.path("senderId").asText())).toList();
            var preview = visible.isEmpty() ? null : project(visible.getFirst(), actor);
            long unread = visible.stream().filter(msg -> !actor.equals(msg.path("senderId").asText())
                    && sequence(msg.path("seq").asText()).compareTo(read) > 0).count();
            var item = fields("roomId", room, "roomType", row.get("room_type"), "peerUserId", row.get("peer_id"),
                    "updatedAt", time(row.get("updated_at")), "memberEpoch", row.get("member_epoch").toString(),
                    "membershipVersion", row.get("membership_version").toString(),
                    "roomLastSeq", row.get("last_seq").toString(), "readSeq", row.get("read_seq").toString(),
                    "pinned", bool(row.get("pinned")), "muted", bool(row.get("muted")), "remark", row.get("remark"),
                    "previewMessage", preview, "visibleUnreadCount", unread);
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
        return fields("items", items, "nextCursor", next, "botMode", policy.mode().name());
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
        BigInteger upper = beforeSeq == null || beforeSeq.isEmpty() ? access.last
                : access.last.min(sequence(beforeSeq).subtract(BigInteger.ONE));
        var rows = window.read(new MessageWindow.Range(room, access.joinAfter, upper));
        var page = page(rows, actor, blocked(actor), upper, limit);
        return fields("roomId", room, "memberEpoch", access.epoch.toString(), "membershipVersion", access.version,
                "roomLastSeq", access.last.toString(), "readSeq", access.read.toString(), "historyStartSeq", page.start,
                "messages", page.messages,
                "activeRuns", tasks == null ? List.of() : tasks.activeRuns(room, actor, access.joinAfter), "hasMore", page.more);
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
    private BotTasks tasks;

    private record PendingMessage(String kind, Map<String, Object> payload, String attachment,
                                  List<String> mentions, String reply, String digest) {}

    private ResponseEntity<?> commitSend(String room, String actor, String clientId, BigInteger epoch,
                                         PendingMessage pending) {
        Access candidate = access(room, actor, false, true);
        List<String> targets = candidate.peer() == null ? pending.mentions()
                : candidate.botPeer() ? List.of(candidate.peer()) : List.of();
        // Lock every host before any bot, including multi-mention sends.
        var hosts = new java.util.TreeSet<String>();
        for (String target : targets) {
            hosts.addAll(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, target));
        }
        for (String host : hosts) {
            db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? FOR UPDATE", host);
        }
        boolean directBotLocked = candidate.botPeer() && !db.queryForList("""
                SELECT bot_id FROM bot WHERE bot_id=? FOR UPDATE
                """, candidate.peer()).isEmpty();
        boolean mentionsBot = false;
        if (candidate.peer() == null) {
            for (String target : targets.stream().sorted().toList()) {
                mentionsBot |= GroupChanges.lockBot(db, target, false);
            }
        }
        Access access = access(room, actor, true, true);
        if (!access.epoch.equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        // A changed peer must be resolved in a new transaction before taking any bot lock.
        if (!java.util.Objects.equals(candidate.peer(), access.peer()) || candidate.botPeer() != access.botPeer()) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        if (access.botPeer()) {
            if (!access.botAvailable()) throw problem(404, "USER_NOT_FOUND");
            if (!directBotLocked) throw problem(503, "ROUTE_UNCERTAIN");
        }

        // A denied new send must still replay old keys, without ever reserving a new one.
        boolean policyDenied = access.botPeer() && !policy.allowsDirect("TEXT".equals(pending.kind))
                || mentionsBot && !policy.allowsGroup();
        var claim = policyDenied ? receipts.probe(actor, clientId, pending.digest)
                : receipts.acquire(actor, clientId, pending.digest);
        if (claim.receipt() != null) {
            var prior = claim.receipt();
            return replay(room, actor, access, clientId, prior.path("messageId").asText(),
                    prior.path("seq").asText(), prior.path("committedAt").asText());
        }
        // Even a plain TEXT sent to a different room may reuse a durable task key.
        var prior = db.queryForList("""
                SELECT DISTINCT message_id,message_seq,trigger_request_digest,trigger_committed_at
                FROM bot_task WHERE trigger_user_id=? AND trigger_client_message_id=?
                """, actor, clientId);
        if (!prior.isEmpty()) {
            var old = prior.getFirst();
            if (prior.size() != 1 || !pending.digest.equals(old.get("trigger_request_digest"))
                    || old.get("trigger_committed_at") == null) throw problem(409, "SEND_KEY_CONFLICT");
            if (claim.owner() != null) receipts.release(claim);
            return replay(room, actor, access, clientId, old.get("message_id").toString(),
                    old.get("message_seq").toString(), time(old.get("trigger_committed_at")));
        }

        if (policyDenied) {
            validateMentions(room, actor, pending.mentions);
            throw BotPolicy.denied();
        }

        BigInteger seq = access.last.add(BigInteger.ONE);
        String messageId = id("m_");
        if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
        var payload = pending.attachment == null ? pending.payload
                : AttachmentsController.bind(db, pending.attachment, room, actor, epoch, pending.kind, messageId, seq);
        if (pending.reply != null) {
            var denied = blocked(actor);
            if (window.read(new MessageWindow.Range(room, access.joinAfter, access.last)).stream()
                    .noneMatch(m -> pending.reply.equals(m.path("messageId").asText())
                            && !denied.contains(m.path("senderId").asText()))) throw problem(400, "INVALID_ARGUMENT");
        }
        validateMentions(room, actor, pending.mentions);
        Timestamp committed = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        var message = fields("messageId", messageId, "seq", seq.toString(), "senderId", actor, "senderType", "HUMAN",
                "kind", pending.kind, "body", payload, "mentions", pending.mentions, "inReplyTo", pending.reply,
                "committedAt", time(committed), "clientMessageId", clientId);
        // Synchronizations run in registration order: finalize the receipt before publishing.
        receipts.onCommit(claim, room, epoch.toString(), messageId, seq.toString(), time(committed));
        window.stage(room, seq, message, null, access.botPeer());
        db.update("UPDATE room SET last_seq=?,updated_at=? WHERE id=?", seq, committed, room);
        if (tasks != null && !targets.isEmpty()) {
            tasks.enqueue(room, actor, epoch, messageId, seq, targets, clientId, pending.digest, committed);
        }
        return ResponseEntity.status(201).body(result(messageId, seq.toString(), clientId, time(committed), message, actor));
    }

    private void validateMentions(String room, String actor, List<String> mentions) {
        for (String mentioned : mentions) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM room_member m
                    JOIN room r ON r.id=m.room_id AND r.room_type='GROUP'
                    JOIN account a ON a.id=m.user_id AND a.status='ACTIVE'
                    LEFT JOIN bot i ON i.bot_id=a.id AND i.enabled=1 AND i.deleted_at IS NULL
                    WHERE m.room_id=? AND m.user_id=? AND m.active=1
                    AND (a.account_type='HUMAN' OR i.bot_id IS NOT NULL)
                    AND NOT EXISTS (SELECT 1 FROM user_block b
                        WHERE (b.blocker_id=? AND b.blocked_id=m.user_id)
                           OR (b.blocked_id=? AND b.blocker_id=m.user_id)))
                    """, Boolean.class, room, mentioned, actor, actor))) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }
    }

    private Map<String, Object> result(String messageId, String seq, String clientId, String committed,
                                               Object message, String actor) {
        return fields("receipt", fields("messageId", messageId, "seq", seq, "clientMessageId", clientId,
                "committedAt", committed), "message", message, "deliveries", tasks == null ? List.of() : tasks.deliveries(messageId, actor));
    }

    private ResponseEntity<?> replay(String room, String actor, Access access, String clientId,
                                     String messageId, String seq, String committedAt) {
        var number = sequence(seq);
        var range = new MessageWindow.Range(room, number.subtract(BigInteger.ONE).max(access.joinAfter),
                number.min(access.last));
        var original = window.read(range).stream().filter(m -> messageId.equals(m.path("messageId").asText())
                && actor.equals(m.path("senderId").asText())).findFirst().orElse(null);
        return ResponseEntity.ok(result(messageId, seq, clientId, committedAt, original, actor));
    }

    private Set<String> blocked(String actor) {
        return new HashSet<>(db.queryForList("""
                SELECT blocked_id FROM user_block WHERE blocker_id=?
                UNION ALL SELECT blocker_id FROM user_block WHERE blocked_id=?
                """, String.class, actor, actor));
    }

    private static ObjectNode project(ObjectNode row, String actor) {
        if (!actor.equals(row.path("senderId").asText())) row.remove("clientMessageId");
        return row;
    }

    record Page(List<ObjectNode> messages, String start, boolean more) {}

    static Page page(List<ObjectNode> rows, String actor, Set<String> blocked, BigInteger upper, int limit) {
        var messages = new ArrayList<ObjectNode>();
        String start = null;
        boolean more = false;
        // Once a gap is encountered no lower sequence can extend the proven interval.
        BigInteger expected = upper;
        for (var row : rows) {
            boolean visible = !blocked.contains(row.path("senderId").asText());
            if (messages.size() == limit) {
                if (visible) {
                    more = true;
                    break;
                }
                continue;
            }
            var seq = sequence(row.path("seq").asText());
            if (seq.equals(expected)) {
                start = seq.toString();
                expected = seq.subtract(BigInteger.ONE);
            }
            if (visible) messages.add(project(row, actor));
        }
        Collections.reverse(messages);
        return new Page(messages, start, more);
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
                  peer.user_id AS direct_peer,peer_account.account_type='BOT' AS bot_peer,
                  (peer_account.status='ACTIVE' AND EXISTS (SELECT 1 FROM bot i
                   WHERE i.bot_id=peer.user_id AND i.enabled=1 AND i.deleted_at IS NULL)) AS bot_available,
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
                    rs.getString("direct_peer"), rs.getBoolean("bot_peer"), rs.getBoolean("bot_available"));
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
                  String peer, boolean botPeer, boolean botAvailable) {}
}
