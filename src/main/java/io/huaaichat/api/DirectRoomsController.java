package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.api.RoomAccessPolicy.activeMuteUntil;
import static io.huaaichat.api.RoomAccessPolicy.bool;
import static io.huaaichat.api.RoomAccessPolicy.requireEpoch;
import static io.huaaichat.api.RoomAccessPolicy.time;
import static io.huaaichat.api.RoomAccessPolicy.toUtcInstant;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/rooms")
class DirectRoomsController {
    private static final Logger LOG = LoggerFactory.getLogger(DirectRoomsController.class);
    private final BotPolicy policy;
    private final MessageWindow window;
    private final SendReceipts receipts;
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final Outbox outbox;
    private final TransactionTemplate sends;
    private final RoomMembersCache roomMembers;
    private final RoomSequence roomSequence;
    private final MessageSender sender;
    private final RoomHistoryReader historyReader;
    private final RoomAccessPolicy accessPolicy;

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy) {
        this(db, sessions, outbox, transactions, window, receipts, policy, null, null, null, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy, RoomMembersCache roomMembers) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, null, null, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, roomSequence, null, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence, MessageSender sender) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, roomSequence, sender, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence, MessageSender sender,
                          RoomHistoryReader historyReader) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, roomSequence, sender, historyReader, null);
    }

    @Autowired
    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence, MessageSender sender,
                          RoomHistoryReader historyReader, RoomAccessPolicy accessPolicy) {
        this.policy = policy;
        this.window = window;
        this.receipts = receipts;
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
        this.roomMembers = roomMembers;
        this.roomSequence = roomSequence;
        this.sender = sender != null ? sender : new MessageSender(db, null, window, roomSequence);
        this.accessPolicy = accessPolicy != null ? accessPolicy : new RoomAccessPolicy(db, roomSequence, policy);
        this.historyReader = historyReader != null ? historyReader : new RoomHistoryReader(db, outbox, window, roomSequence, this.accessPolicy);
        sends = new TransactionTemplate(transactions);
        sends.setTimeout(20);
        sends.setIsolationLevel(Isolation.READ_COMMITTED.value());
    }

    @PostMapping("/direct")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ResponseEntity<?> direct(@RequestBody JsonNode body, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        if (body == null || !body.isObject()) throw problem(400, "INVALID_ARGUMENT");
        String peer = identifier(body, "peerUserId");
        return openDirectRoom(actor, peer);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ResponseEntity<Map<String, Object>> openDirectRoom(String actorId, String peerId) {
        String actor = identifier(actorId);
        String peer = identifier(peerId);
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
        RoomAccess access = access(room, actor, false);
        return ResponseEntity.status(newRoom ? 201 : 200).body(fields("roomId", room, "roomType", "DIRECT",
                "memberEpoch", access.epoch().toString(), "membershipVersion", access.version()));
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, ?> rooms(@RequestParam(defaultValue = "50") int limit,
                         @RequestParam(defaultValue = "") String cursor, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var result = listRoomsForActor(actor, limit, cursor, 10, true);
        result.put("botMode", policy.mode().name());
        return result;
    }

    Map<String, Object> listRoomsForActor(String actor, int limit, String cursor, int previewLimit) {
        return listRoomsForActor(actor, limit, cursor, previewLimit, true);
    }

    Map<String, Object> listRoomsForActor(String actor, int limit, String cursor, int previewLimit,
                                          boolean includeHumanDetails) {
        limit(limit, 100);
        int effectivePreviewLimit = Math.max(1, previewLimit);
        String safeCursor = cursor == null ? "" : cursor;
        var pageArgs = new ArrayList<Object>(List.of(actor));
        String filter = "";
        if (!safeCursor.isEmpty()) {
            String[] parts = safeCursor.split(",", -1);
            if (parts.length != 3 || !parts[0].matches("[01]")) throw problem(400, "INVALID_ARGUMENT");
            Timestamp updated;
            try {
                updated = Timestamp.from(Instant.parse(parts[1]));
            } catch (java.time.format.DateTimeParseException failure) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            int pinned = Integer.parseInt(parts[0]);
            filter = " AND (me.pinned < ? OR (me.pinned=? AND (r.updated_at < ? OR (r.updated_at=? AND r.id>?))))";
            pageArgs.addAll(List.of(pinned, pinned, updated, updated, identifier(parts[2])));
        }
        pageArgs.add(limit + 1);
        String sql = includeHumanDetails
                ? """
                  SELECT r.id,r.updated_at,r.room_type,r.name,r.avatar_url,r.announcement,r.owner_id,r.all_muted,r.membership_version,r.last_seq,
                    me.role,me.speak_muted_until,me.member_epoch,me.read_seq,
                    me.join_after_seq,me.pinned,me.muted,UTC_TIMESTAMP(3) AS db_now,peer.user_id AS peer_id,
                    IF(f.pair_low_id=me.user_id,f.low_remark,f.high_remark) AS remark,
                    EXISTS (
                      SELECT 1 FROM room t
                      JOIN room_member tm ON tm.room_id=t.id
                      WHERE t.parent_room_id=r.id AND t.room_type='TOPIC' AND t.dissolved_at IS NULL
                        AND tm.user_id=me.user_id AND tm.active=1 AND tm.last_mention_seq>tm.read_seq
                    ) AS has_topic_unread_mention
                  FROM room r JOIN room_member me ON me.room_id=r.id AND me.user_id=? AND me.active=1
                  LEFT JOIN room_member peer ON r.room_type='DIRECT' AND peer.room_id=r.id AND peer.user_id<>me.user_id AND peer.active=1
                  LEFT JOIN friendship f ON f.pair_low_id=LEAST(me.user_id,peer.user_id)
                    AND f.pair_high_id=GREATEST(me.user_id,peer.user_id)
                  WHERE r.dissolved_at IS NULL AND (r.room_type='GROUP' OR (r.room_type='DIRECT' AND peer.user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                    (b.blocker_id=me.user_id AND b.blocked_id=peer.user_id) OR
                    (b.blocked_id=me.user_id AND b.blocker_id=peer.user_id))))
                  """
                : """
                  SELECT r.id,r.updated_at,r.room_type,r.parent_room_id,r.name,r.avatar_url,
                    CASE WHEN r.room_type='TOPIC' THEN parent.owner_id ELSE r.owner_id END AS owner_id,
                    CASE WHEN r.room_type='TOPIC' THEN COALESCE(parent.all_muted,0) ELSE r.all_muted END AS all_muted,
                    r.membership_version,r.last_seq,
                    parent.room_type AS parent_room_type,
                    CASE WHEN r.room_type='TOPIC' AND parent.room_type='GROUP' THEN pm.role ELSE me.role END AS role,
                    CASE WHEN r.room_type='TOPIC' AND parent.room_type='GROUP' THEN pm.speak_muted_until ELSE me.speak_muted_until END AS speak_muted_until,
                    me.member_epoch,me.read_seq,me.join_after_seq,me.pinned,me.muted,
                    UTC_TIMESTAMP(3) AS db_now,peer.user_id AS peer_id,
                    NULL AS remark
                  FROM room r JOIN room_member me ON me.room_id=r.id AND me.user_id=? AND me.active=1
                  LEFT JOIN room parent ON r.room_type='TOPIC' AND parent.id=r.parent_room_id AND parent.dissolved_at IS NULL
                  LEFT JOIN room_member pm ON r.room_type='TOPIC' AND parent.room_type='GROUP'
                    AND pm.room_id=parent.id AND pm.user_id=me.user_id AND pm.active=1
                  LEFT JOIN room_member peer ON (
                    (r.room_type='DIRECT' AND peer.room_id=r.id)
                    OR (r.room_type='TOPIC' AND parent.room_type='DIRECT' AND peer.room_id=parent.id)
                  ) AND peer.user_id<>me.user_id AND peer.active=1
                  WHERE r.dissolved_at IS NULL AND (
                    r.room_type='GROUP'
                    OR (r.room_type='DIRECT' AND peer.user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                      (b.blocker_id=me.user_id AND b.blocked_id=peer.user_id) OR
                      (b.blocked_id=me.user_id AND b.blocker_id=peer.user_id)))
                    OR (r.room_type='TOPIC' AND parent.id IS NOT NULL AND (
                      (parent.room_type='GROUP' AND pm.user_id IS NOT NULL)
                      OR (parent.room_type='DIRECT' AND peer.user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                        (b.blocker_id=me.user_id AND b.blocked_id=peer.user_id) OR
                        (b.blocked_id=me.user_id AND b.blocker_id=peer.user_id)))
                    ))
                  )
                  """;
        var rows = db.queryForList(sql + filter + " ORDER BY me.pinned DESC,r.updated_at DESC,r.id ASC LIMIT ?",
                pageArgs.toArray());
        var page = rows.subList(0, Math.min(limit, rows.size()));
        var roomIds = new ArrayList<String>(page.size());
        var dbLastSeqs = new HashMap<String, BigInteger>(page.size());
        for (var row : page) {
            String roomId = (String) row.get("id");
            roomIds.add(roomId);
            dbLastSeqs.put(roomId, sequence(row.get("last_seq").toString()));
        }
        var effectiveLastSeqs = roomSequence == null ? dbLastSeqs : roomSequence.effectiveLastSeqs(roomIds, dbLastSeqs);
        var summaries = window.readSummaries(actor, page.stream().map(row -> {
            String roomId = (String) row.get("id");
            BigInteger readSeq = includeHumanDetails ? sequence(row.get("read_seq").toString()) : effectiveLastSeqs.get(roomId);
            return new MessageWindow.SummaryRange(roomId, BigInteger.ZERO,
                    effectiveLastSeqs.get(roomId), readSeq, effectivePreviewLimit);
        }).toList());
        var items = page.stream().map(row -> {
            var room = (String) row.get("id");
            var roomLast = effectiveLastSeqs.get(room);
            var summary = summaries.getOrDefault(room, MessageWindow.RoomSummary.EMPTY);
            var preview = summary.previewMessage() == null ? null : RoomHistoryReader.projectForActor(summary.previewMessage(), actor);
            String roomType = (String) row.get("room_type");
            boolean isTopic = "TOPIC".equals(roomType);
            String parentRoomType = isTopic ? (String) row.get("parent_room_type") : null;
            var item = fields("roomId", room, "roomType", roomType, "peerUserId", row.get("peer_id"),
                    "updatedAt", time(row.get("updated_at")), "memberEpoch", row.get("member_epoch").toString(),
                    "membershipVersion", row.get("membership_version").toString(),
                    "roomLastSeq", roomLast.toString());
            if (isTopic) {
                item.put("parentRoomId", row.get("parent_room_id"));
                item.put("parentRoomType", parentRoomType);
                item.put("name", row.get("name"));
            }
            if (includeHumanDetails) {
                item.put("readSeq", row.get("read_seq").toString());
                item.put("pinned", bool(row.get("pinned")));
                item.put("muted", bool(row.get("muted")));
                item.put("remark", row.get("remark"));
                item.put("previewMessage", preview);
                item.put("visibleUnreadCount", summary.visibleUnreadCount());
                item.put("hasTopicUnreadMention", bool(row.get("has_topic_unread_mention")));
            } else {
                item.put("previewMessage", preview);
            }
            if ("GROUP".equals(roomType)) {
                item.put("name", row.get("name"));
                item.put("avatarUrl", row.get("avatar_url"));
                if (includeHumanDetails) {
                    item.put("announcement", row.get("announcement"));
                }
                item.put("ownerId", row.get("owner_id"));
                item.put("myRole", row.get("role"));
                item.put("allMuted", bool(row.get("all_muted")));
                item.put("mySpeakMutedUntil", activeMuteUntil(row.get("speak_muted_until"), row.get("db_now")));
            } else if (isTopic && "GROUP".equals(parentRoomType)) {
                item.put("ownerId", row.get("owner_id"));
                item.put("myRole", row.get("role"));
                item.put("allMuted", bool(row.get("all_muted")));
                item.put("mySpeakMutedUntil", activeMuteUntil(row.get("speak_muted_until"), row.get("db_now")));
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
        RoomAccess access = access(identifier(room), actor, false);
        if (access.isTopic()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        requireEpoch(input, access);
        Boolean pinned = preference(input, "pinned");
        Boolean muted = preference(input, "muted");
        if (pinned == null && muted == null) throw problem(400, "INVALID_ARGUMENT");
        int updated = db.update("""
                UPDATE room_member SET pinned=COALESCE(?,pinned),muted=COALESCE(?,muted),updated_at=UTC_TIMESTAMP(3)
                WHERE room_id=? AND user_id=? AND active=1 AND member_epoch=?
                """, pinned, muted, room, actor, access.epoch());
        if (updated == 0) throw problem(409, "MEMBER_EPOCH_STALE");
        var values = db.queryForMap("SELECT pinned,muted FROM room_member WHERE room_id=? AND user_id=?", room, actor);
        outbox.append("rooms.changed", room, fields("actorId", actor, "sessionId", session.id(),
                "frame", fields("roomId", room, "reason", "SELF_PREFERENCES_CHANGED", "membershipVersion", access.version())));
        return fields("roomId", room, "memberEpoch", access.epoch().toString(),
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
        var page = historyReader.pageBefore(room, actor, beforeSeq, limit);
        var access = page.access();
        return fields("roomId", page.roomId(), "memberEpoch", access.epoch().toString(), "membershipVersion", access.version(),
                "roomLastSeq", access.last().toString(), "readSeq", access.read().toString(),
                "historyStartSeq", page.historyStartSeq(),
                "messages", page.messages(),
                "activeRuns", tasks == null ? List.of() : tasks.activeRuns(page.roomId(), BigInteger.ZERO),
                "hasMore", page.hasMore());
    }

    @PutMapping("/{room}/read-position")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, ?> read(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        var session = sessions.require(request);
        String actor = session.userId();
        RoomAccess access = access(identifier(room), actor, false);
        requireEpoch(input, access);
        BigInteger read = sequence(text(input, "throughSeq", 20, true)).min(access.last())
                .max(access.read());
        if (read.compareTo(access.read()) > 0) {
            db.update("UPDATE room_member SET read_seq=?,updated_at=UTC_TIMESTAMP(3) WHERE room_id=? AND user_id=?",
                    read, room, actor);
            outbox.append("chat.read.updated", room, fields("actorId", actor, "sessionId", session.id(),
                    "frame", fields("roomId", room, "memberEpoch", access.epoch().toString(), "readSeq", read.toString())));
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
        String clientId = suppliedId.toLowerCase(Locale.ROOT);
        BigInteger epoch = sequence(text(input, "memberEpoch", 20, true));
        MessageBody.ParsedInput parsed = MessageBody.parseHumanSend(input);

        JsonNode mentions = input.path("mentions");
        var mentioned = new LinkedHashSet<String>();
        if (!mentions.isMissingNode()) {
            if (!mentions.isArray()) throw problem(400, "INVALID_ARGUMENT");
            for (JsonNode target : mentions) mentioned.add(identifier(target.textValue()));
        }
        String reply = text(input, "inReplyTo", 64, false);
        if (reply != null) identifier(reply);
        var canonical = fields("roomId", room, "memberEpoch", epoch.toString(), "kind", parsed.canonicalKind(),
                "body", parsed.canonicalBody(), "inReplyTo", reply);
        // Keep legacy TEXT receipts with no mentions byte-compatible.
        if (!mentioned.isEmpty()) canonical.put("mentions", mentioned);
        var pending = new PendingMessage(parsed, List.copyOf(mentioned), reply, hash(outbox.encode(canonical)));

        RoomAccess probe = access(room, actor, false, true);
        boolean hasAttachments = !pending.attachmentIds().isEmpty();
        boolean needsTx = hasAttachments
                || probe.botPeer()
                || (probe.isTopic() && probe.isGroupScoped() && !pending.mentions().isEmpty())
                || (probe.peer() == null && containsBotTarget(pending.mentions()));
        if (!needsTx) {
            return commitPlainTextSend(room, actor, clientId, epoch, pending, probe);
        }
        return sendTransactional(room, actor, clientId, epoch, pending, probe, hasAttachments);
    }

    @Autowired
    private BotTasks tasks;

    private record PendingMessage(MessageBody.ParsedInput input, List<String> mentions, String reply, String digest) {
        String text() { return input.text(); }
        List<String> attachmentIds() { return input.attachmentIds(); }
        boolean isPureText() { return input.isPureText(); }
    }

    private ResponseEntity<?> sendTransactional(String room, String actor, String clientId, BigInteger epoch,
                                                PendingMessage pending, RoomAccess probe, boolean hasAttachments) {
        if (!probe.epoch().equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        ChatApi.Problem probeDenied = checkPreliminaryBotPolicy(probe, actor, pending);
        if (probeDenied != null) {
            var probed = receipts.probe(actor, clientId, pending.digest);
            if (probed.receipt() != null) {
                var prior = probed.receipt();
                return replay(room, actor, probe, clientId, prior.path("messageId").asText(),
                        prior.path("seq").asText(), prior.path("committedAt").asText());
            }
            var durableReplay = checkDurableBotTaskReplay(room, actor, probe, clientId, pending.digest, null);
            if (durableReplay != null) return durableReplay;
            validateMentions(room, pending.mentions, false);
            throw probeDenied;
        }

        // Idempotency-first invariant: MUST check SendReceipts BEFORE any staging statObject/copyObject/bind or DB tx!
        var claim = receipts.acquire(actor, clientId, pending.digest);
        if (claim.receipt() != null) {
            var prior = claim.receipt();
            return replay(room, actor, probe, clientId, prior.path("messageId").asText(),
                    prior.path("seq").asText(), prior.path("committedAt").asText());
        }
        var durableReplay = checkDurableBotTaskReplay(room, actor, probe, clientId, pending.digest, claim);
        if (durableReplay != null) return durableReplay;

        try {
            if (probe.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
            validateReplyTarget(room, probe, pending.reply);
            validateMentions(room, pending.mentions, true);
            // Strictly OUTSIDE any DB transaction/lock: statObject + 12B magic sniff + copyObject(staging -> attachments).
            List<AttachmentService.StagedAttachment> staged = hasAttachments
                    ? sender.stageAttachments(pending.attachmentIds(), room, actor, epoch)
                    : List.of();
            return sends.execute(status -> commitTransactionalSend(room, actor, clientId, epoch, pending, staged, claim));
        } catch (RuntimeException failure) {
            releaseClaimSafely(claim);
            throw failure;
        }
    }

    private ChatApi.Problem checkPreliminaryBotPolicy(RoomAccess probe, String actor, PendingMessage pending) {
        if (probe.botPeer()) {
            ChatApi.Problem denied = accessPolicy.checkHumanDirectBot(actor, probe, pending.isPureText(), null);
            if (denied != null && denied.status == 404) {
                throw denied;
            }
            return denied;
        }
        if (probe.peer() == null && !pending.mentions().isEmpty()) {
            var mentionedBots = new ArrayList<BotPolicy.BotInfo>();
            for (String target : pending.mentions().stream().sorted().toList()) {
                var botRow = db.queryForList("""
                        SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?
                        """, target).stream().findFirst().orElse(null);
                if (botRow != null && !botRow.isEmpty()) {
                    mentionedBots.add(BotPolicy.BotInfo.fromRow(botRow));
                }
            }
            if (!mentionedBots.isEmpty()) {
                if (!policy.allowsGroup()) {
                    return BotPolicy.denied();
                }
                for (var botInfo : mentionedBots) {
                    if (!botInfo.enabled()) continue;
                    var denied = policy.checkGroupTrigger(actor, null, botInfo);
                    if (denied != null) return denied;
                }
            }
        }
        return null;
    }

    private ResponseEntity<?> checkDurableBotTaskReplay(String room, String actor, RoomAccess access, String clientId,
                                                        String digest, SendReceipts.Claim claim) {
        var prior = db.queryForList("""
                SELECT DISTINCT message_id,message_seq,trigger_request_digest,trigger_committed_at
                FROM bot_task WHERE trigger_user_id=? AND trigger_client_message_id=?
                """, actor, clientId);
        if (prior.isEmpty()) return null;
        var old = prior.getFirst();
        if (claim != null && claim.owner() != null) releaseClaimSafely(claim);
        if (prior.size() != 1 || !digest.equals(old.get("trigger_request_digest"))
                || old.get("trigger_committed_at") == null) throw problem(409, "SEND_KEY_CONFLICT");
        return replay(room, actor, access, clientId, old.get("message_id").toString(),
                old.get("message_seq").toString(), time(old.get("trigger_committed_at")));
    }

    private void releaseClaimSafely(SendReceipts.Claim claim) {
        if (claim == null || claim.owner() == null) return;
        try {
            receipts.release(claim);
        } catch (RuntimeException unavailable) {
            LOG.warn("chat.claim_release deferred to TTL error={}", unavailable.getClass().getSimpleName());
        }
    }

    private boolean containsBotTarget(List<String> mentions) {
        if (mentions.isEmpty()) return false;
        for (String target : mentions) {
            var types = db.queryForList("SELECT account_type FROM account WHERE id=?", String.class, target);
            if (!types.isEmpty() && "BOT".equals(types.getFirst())) return true;
        }
        return false;
    }

    private ResponseEntity<?> commitPlainTextSend(String room, String actor, String clientId, BigInteger epoch,
                                                  PendingMessage pending, RoomAccess access) {
        if (!access.epoch().equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        var claim = receipts.acquire(actor, clientId, pending.digest);
        if (claim.receipt() != null) {
            var prior = claim.receipt();
            return replay(room, actor, access, clientId, prior.path("messageId").asText(),
                    prior.path("seq").asText(), prior.path("committedAt").asText());
        }
        var durableReplay = checkDurableBotTaskReplay(room, actor, access, clientId, pending.digest, claim);
        if (durableReplay != null) return durableReplay;

        AtomicBoolean committedOrCleaned = new AtomicBoolean(false);
        try {
            if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
            validateReplyTarget(room, access, pending.reply);
            validateMentions(room, pending.mentions);
            String parentRoomId = access.isTopic() ? access.governanceRoomId() : null;
            var command = SendCommand.transientText(room, parentRoomId, actor, "HUMAN", epoch, pending.text(),
                    pending.mentions(), pending.reply, clientId, access.last());
            var sent = sender.commitTransient(command, () -> {
                committedOrCleaned.set(true);
                receipts.deleteKey(claim);
            });
            committedOrCleaned.set(true);
            try {
                receipts.complete(claim, room, epoch.toString(), sent.messageId(), sent.seq().toString(), sent.committedAtIso());
            } catch (RuntimeException failure) {
                LOG.warn("chat.receipt_upgrade_unconfirmed roomId={} messageId={} seq={} error={}",
                        hash(room).substring(0, 12), hash(sent.messageId()).substring(0, 12), sent.seq(),
                        failure instanceof Problem ? "MESSAGE_CACHE_UNAVAILABLE" : failure.getClass().getSimpleName());
            }
            return ResponseEntity.status(201).body(result(sent.messageId(), sent.seq().toString(), clientId,
                    sent.committedAtIso(), sent.message(), actor));
        } catch (RuntimeException failure) {
            if (!committedOrCleaned.get() && claim.owner() != null) {
                receipts.deleteKey(claim);
            }
            throw failure;
        }
    }

    private ResponseEntity<?> commitTransactionalSend(String room, String actor, String clientId, BigInteger epoch,
                                                      PendingMessage pending,
                                                      List<AttachmentService.StagedAttachment> staged,
                                                      SendReceipts.Claim existingClaim) {
        RoomAccess candidate = access(room, actor, false, true);
        List<String> targets = candidate.peer() == null ? pending.mentions()
                : candidate.botPeer() ? List.of(candidate.peer()) : List.of();
        // Lock every host in shared mode before any bot, including multi-mention sends.
        var hostIds = new TreeSet<String>();
        for (String target : targets) {
            hostIds.addAll(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, target));
        }
        Hosts.lockHostsForShare(db, hostIds);
        var directBotRows = candidate.botPeer() ? db.queryForList("""
                SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=? FOR UPDATE
                """, candidate.peer()) : List.<Map<String, Object>>of();
        boolean directBotLocked = !directBotRows.isEmpty();
        var mentionedBots = new ArrayList<BotPolicy.BotInfo>();
        if (candidate.peer() == null) {
            for (String target : targets.stream().sorted().toList()) {
                var botRow = GroupChanges.lockBotRow(db, target, false);
                if (botRow != null && !botRow.isEmpty()) {
                    mentionedBots.add(BotPolicy.BotInfo.fromRow(botRow));
                }
            }
        }
        RoomAccess access = access(room, actor, false, true);
        if (!access.epoch().equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        // A changed peer must be resolved in a new transaction before taking any bot lock.
        if (!Objects.equals(candidate.peer(), access.peer()) || candidate.botPeer() != access.botPeer()) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }

        // A denied new send must still replay old keys, without ever reserving a new one.
        ChatApi.Problem deniedProblem = null;
        if (access.botPeer()) {
            deniedProblem = accessPolicy.checkHumanDirectBot(actor, access, pending.isPureText(),
                    directBotLocked ? directBotRows.getFirst() : null);
            if (deniedProblem != null && deniedProblem.status == 404) {
                throw deniedProblem;
            }
            if (deniedProblem == null && !directBotLocked) {
                throw problem(503, "ROUTE_UNCERTAIN");
            }
        } else if (!mentionedBots.isEmpty()) {
            if (!policy.allowsGroup()) {
                deniedProblem = BotPolicy.denied();
            } else {
                for (var botInfo : mentionedBots) {
                    if (!botInfo.enabled()) continue;
                    deniedProblem = policy.checkGroupTrigger(actor, null, botInfo);
                    if (deniedProblem != null) break;
                }
            }
        }

        if (deniedProblem != null) {
            validateMentions(room, pending.mentions, false);
            throw deniedProblem;
        }

        if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
        validateMentions(room, pending.mentions, true);
        if (tasks != null && !targets.isEmpty()) {
            tasks.ensureNoInFlightLegacy(room, actor, epoch, targets);
        }
        // Synchronizations run in registration order: finalize the receipt before staging/publishing.
        String parentRoomId = access.isTopic() ? access.governanceRoomId() : null;
        var command = SendCommand.transactional(room, parentRoomId, actor, "HUMAN", epoch, pending.text(), staged,
                pending.mentions(), pending.reply, clientId, null, access.botPeer(), access.last());
        var sent = sender.commitInTransaction(command,
                committed -> receipts.onCommit(existingClaim, room, epoch.toString(),
                        committed.messageId(), committed.seq().toString(), committed.committedAtIso()));
        recordTopicMentions(db, access, actor, pending.mentions(), sent.seq());
        if (tasks != null && !targets.isEmpty()) {
            tasks.enqueue(room, actor, epoch, sent.messageId(), sent.seq(), targets, clientId,
                    pending.digest, sent.committedAt());
        }
        return ResponseEntity.status(201).body(result(sent.messageId(), sent.seq().toString(), clientId,
                sent.committedAtIso(), sent.message(), actor));
    }

    static void recordTopicMentions(JdbcTemplate db, RoomAccess access, String senderId,
                                    List<String> mentions, BigInteger seq) {
        if (access == null || !access.isTopic() || !access.isGroupScoped()
                || mentions == null || mentions.isEmpty() || seq == null) {
            return;
        }
        List<String> targets = mentions.stream()
                .filter(id -> id != null && !id.equals(senderId))
                .distinct()
                .toList();
        if (targets.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(targets.size(), "?"));
        var args = new ArrayList<Object>(targets.size() + 2);
        args.add(seq);
        args.add(access.roomId());
        args.addAll(targets);
        db.update("""
                UPDATE room_member
                SET last_mention_seq = GREATEST(last_mention_seq, ?), updated_at = UTC_TIMESTAMP(3)
                WHERE room_id = ? AND active = 1 AND user_id IN (""" + placeholders + ")",
                args.toArray());
    }

    void validateReplyTarget(String room, RoomAccess access, String reply) {
        if (reply == null) return;
        Instant cutoff = historyReader.historyCutoff();
        var archived = db.queryForList("""
                SELECT seq, committed_at FROM chat_message WHERE id=? AND room_id=?
                """, reply, room);
        if (!archived.isEmpty()) {
            var row = archived.getFirst();
            Object rawSeq = row.get("seq");
            BigInteger seq = rawSeq == null ? null : sequence(rawSeq.toString());
            Instant committedAt = toUtcInstant(row.get("committed_at"));
            if (seq != null && seq.compareTo(BigInteger.ZERO) > 0 && seq.compareTo(access.last()) <= 0
                    && (committedAt == null || !committedAt.isBefore(cutoff))) {
                return;
            }
            throw problem(400, "INVALID_ARGUMENT");
        }
        boolean inWindow = window.read(new MessageWindow.Range(room, BigInteger.ZERO, access.last(), 0)).stream()
                .anyMatch(m -> {
                    if (!reply.equals(m.path("messageId").asText())) return false;
                    BigInteger seq = sequence(m.path("seq").asText());
                    return seq.compareTo(BigInteger.ZERO) > 0 && seq.compareTo(access.last()) <= 0;
                });
        if (!inWindow) {
            throw problem(400, "INVALID_ARGUMENT");
        }
    }

    List<String> validateMentions(String room, List<String> mentions) {
        return validateMentions(room, mentions, true);
    }

    List<String> validateMentions(String room, List<String> mentions, boolean checkBotMuted) {
        boolean anyBotMuted = false;
        List<String> botTargets = new ArrayList<>();
        for (String mentioned : mentions) {
            var rows = db.queryForList("""
                    SELECT a.account_type,
                      CASE WHEN r.room_type='TOPIC' THEN pm.speak_muted_until ELSE m.speak_muted_until END AS speak_muted_until,
                      UTC_TIMESTAMP(3) AS db_now
                    FROM room_member m
                    JOIN room r ON r.id=m.room_id AND r.dissolved_at IS NULL
                    LEFT JOIN room parent ON r.room_type='TOPIC' AND parent.id=r.parent_room_id AND parent.dissolved_at IS NULL
                    LEFT JOIN room_member pm ON r.room_type='TOPIC' AND parent.room_type='GROUP'
                      AND pm.room_id=parent.id AND pm.user_id=m.user_id AND pm.active=1
                    JOIN account a ON a.id=m.user_id AND a.status='ACTIVE'
                    LEFT JOIN bot i ON i.bot_id=a.id AND i.enabled=1 AND i.deleted_at IS NULL
                    WHERE m.room_id=? AND m.user_id=? AND m.active=1
                    AND (r.room_type='GROUP' OR (r.room_type='TOPIC' AND parent.room_type='GROUP' AND pm.user_id IS NOT NULL))
                    AND (a.account_type='HUMAN' OR i.bot_id IS NOT NULL)
                    """, room, mentioned);
            if (rows.isEmpty()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            var row = rows.getFirst();
            if ("BOT".equals(row.get("account_type"))) {
                botTargets.add(mentioned);
                if (checkBotMuted) {
                    Instant dbNow = toUtcInstant(row.get("db_now"));
                    Instant mutedUntil = toUtcInstant(row.get("speak_muted_until"));
                    if (GroupPolicy.isSpeakMuted(mutedUntil, dbNow != null ? dbNow : Instant.now())) {
                        anyBotMuted = true;
                    }
                }
            }
        }
        if (anyBotMuted) {
            throw problem(403, "BOT_MUTED");
        }
        return List.copyOf(botTargets);
    }

    private Map<String, Object> result(String messageId, String seq, String clientId, String committed,
                                       Object message, String actor) {
        return fields("receipt", fields("messageId", messageId, "seq", seq, "clientMessageId", clientId,
                "committedAt", committed), "message", message, "deliveries", tasks == null ? List.of() : tasks.deliveries(messageId, actor));
    }

    private ResponseEntity<?> replay(String room, String actor, RoomAccess access, String clientId,
                                     String messageId, String seq, String committedAt) {
        var number = sequence(seq);
        var range = new MessageWindow.Range(room, number.subtract(BigInteger.ONE).max(BigInteger.ZERO),
                number.min(access.last()), 1);
        var original = window.read(range).stream().filter(m -> messageId.equals(m.path("messageId").asText())
                && actor.equals(m.path("senderId").asText())).findFirst().orElse(null);
        return ResponseEntity.ok(result(messageId, seq, clientId, committedAt, original, actor));
    }

    record Page(List<ObjectNode> messages, String start, boolean more) {}

    static Page page(List<ObjectNode> rows, String actor, BigInteger upper, int limit) {
        return page(rows, actor, upper, limit, false);
    }

    static Page page(List<ObjectNode> rows, String actor, BigInteger upper, int limit,
                     boolean fellBackToDb) {
        return RoomHistoryReader.page(rows, actor, upper, limit, fellBackToDb);
    }

    private RoomAccess access(String room, String actor, boolean lock) {
        return access(room, actor, lock, false);
    }

    private RoomAccess access(String room, String actor, boolean lock, boolean sending) {
        return accessPolicy.access(room, actor, lock, sending);
    }
}
