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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static io.huaaichat.api.ChatApi.*;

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

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy) {
        this(db, sessions, outbox, transactions, window, receipts, policy, null, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy, RoomMembersCache roomMembers) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, null, null);
    }

    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence) {
        this(db, sessions, outbox, transactions, window, receipts, policy, roomMembers, roomSequence, null);
    }

    @Autowired
    DirectRoomsController(JdbcTemplate db, HumanSession sessions, Outbox outbox, PlatformTransactionManager transactions,
                          MessageWindow window, SendReceipts receipts, BotPolicy policy,
                          RoomMembersCache roomMembers, RoomSequence roomSequence, MessageSender sender) {
        this.policy = policy;
        this.window = window;
        this.receipts = receipts;
        this.db = db;
        this.sessions = sessions;
        this.outbox = outbox;
        this.roomMembers = roomMembers;
        this.roomSequence = roomSequence;
        this.sender = sender != null ? sender : new MessageSender(db, null, window, roomSequence);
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
        var pageArgs = new ArrayList<Object>(List.of(actor));
        String filter = "";
        if (!cursor.isEmpty()) {
            String[] parts = cursor.split(",", -1);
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
        var rows = db.queryForList("""
                SELECT r.id,r.updated_at,r.room_type,r.name,r.avatar_url,r.owner_id,r.all_muted,r.membership_version,r.last_seq,
                  me.role,me.speak_muted_until,me.member_epoch,me.read_seq,
                  me.join_after_seq,me.pinned,me.muted,UTC_TIMESTAMP(3) AS db_now,peer.user_id AS peer_id,
                  IF(f.pair_low_id=me.user_id,f.low_remark,f.high_remark) AS remark
                FROM room r JOIN room_member me ON me.room_id=r.id AND me.user_id=? AND me.active=1
                LEFT JOIN room_member peer ON r.room_type='DIRECT' AND peer.room_id=r.id AND peer.user_id<>me.user_id AND peer.active=1
                LEFT JOIN friendship f ON f.pair_low_id=LEAST(me.user_id,peer.user_id)
                  AND f.pair_high_id=GREATEST(me.user_id,peer.user_id)
                WHERE r.dissolved_at IS NULL AND (r.room_type='GROUP' OR (peer.user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                  (b.blocker_id=me.user_id AND b.blocked_id=peer.user_id) OR
                  (b.blocked_id=me.user_id AND b.blocker_id=peer.user_id))))
                """ + filter + " ORDER BY me.pinned DESC,r.updated_at DESC,r.id ASC LIMIT ?",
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
        var windows = window.read(page.stream().map(row -> {
            String roomId = (String) row.get("id");
            return new MessageWindow.Range(roomId, sequence(row.get("join_after_seq").toString()),
                    effectiveLastSeqs.get(roomId), 10);
        }).toList());
        var items = page.stream().map(row -> {
            var room = (String) row.get("id");
            var read = sequence(row.get("read_seq").toString());
            var roomLast = effectiveLastSeqs.get(room);
            var visible = windows.get(room);
            var preview = visible.isEmpty() ? null : project(visible.getFirst(), actor);
            long unread = visible.stream().filter(msg -> !actor.equals(msg.path("senderId").asText())
                    && sequence(msg.path("seq").asText()).compareTo(read) > 0).count();
            var item = fields("roomId", room, "roomType", row.get("room_type"), "peerUserId", row.get("peer_id"),
                    "updatedAt", time(row.get("updated_at")), "memberEpoch", row.get("member_epoch").toString(),
                    "membershipVersion", row.get("membership_version").toString(),
                    "roomLastSeq", roomLast.toString(), "readSeq", row.get("read_seq").toString(),
                    "pinned", bool(row.get("pinned")), "muted", bool(row.get("muted")), "remark", row.get("remark"),
                    "previewMessage", preview, "visibleUnreadCount", unread);
            if ("GROUP".equals(row.get("room_type"))) {
                item.put("name", row.get("name"));
                item.put("avatarUrl", row.get("avatar_url"));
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
        var redisRows = window.read(new MessageWindow.Range(room, access.joinAfter, upper, 0));
        boolean coveredToJoinAfter = upper.compareTo(access.joinAfter) <= 0
                || isContiguousDownTo(redisRows, upper, access.joinAfter.add(BigInteger.ONE));
        boolean fellBackToDb = false;
        List<ObjectNode> combined = redisRows;
        if (redisRows.size() < limit + 1 && !coveredToJoinAfter) {
            BigInteger dbBeforeSeq = upper.add(BigInteger.ONE);
            if (dbBeforeSeq.compareTo(access.joinAfter.add(BigInteger.ONE)) > 0) {
                fellBackToDb = true;
                var dbRows = loadArchivedMessages(room, access.joinAfter, dbBeforeSeq, limit + 1);
                if (!dbRows.isEmpty()) {
                    combined = mergeNewestFirst(redisRows, dbRows);
                }
            }
        }
        var page = page(combined, actor, upper, limit, fellBackToDb);
        return fields("roomId", room, "memberEpoch", access.epoch.toString(), "membershipVersion", access.version,
                "roomLastSeq", access.last.toString(), "readSeq", access.read.toString(), "historyStartSeq", page.start,
                "messages", page.messages,
                "activeRuns", tasks == null ? List.of() : tasks.activeRuns(room, access.joinAfter), "hasMore", page.more);
    }

    @PutMapping("/{room}/read-position")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, ?> read(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        var session = sessions.require(request);
        String actor = session.userId();
        Access access = access(identifier(room), actor, false);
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

        Access probe = access(room, actor, false, true);
        boolean hasAttachments = !pending.attachmentIds().isEmpty();
        boolean needsTx = hasAttachments
                || probe.botPeer()
                || (probe.peer() == null && containsBotTarget(pending.mentions()));
        if (!needsTx) {
            return commitPlainTextSend(room, actor, clientId, epoch, pending, probe);
        }
        if (hasAttachments) {
            return sendWithAttachments(room, actor, clientId, epoch, pending, probe);
        }
        return sends.execute(status -> commitTransactionalSend(room, actor, clientId, epoch, pending, List.of(), null));
    }

    @Autowired
    private BotTasks tasks;

    private record PendingMessage(MessageBody.ParsedInput input, List<String> mentions, String reply, String digest) {
        String text() { return input.text(); }
        List<String> attachmentIds() { return input.attachmentIds(); }
        boolean isPureText() { return input.isPureText(); }
    }

    private ResponseEntity<?> sendWithAttachments(String room, String actor, String clientId, BigInteger epoch,
                                                  PendingMessage pending, Access probe) {
        if (!probe.epoch.equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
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

        // Idempotency-first invariant: MUST check SendReceipts BEFORE any staging statObject/copyObject/bind!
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
            List<AttachmentService.StagedAttachment> staged = sender.stageAttachments(pending.attachmentIds(), room, actor, epoch);
            return sends.execute(status -> commitTransactionalSend(room, actor, clientId, epoch, pending, staged, claim));
        } catch (RuntimeException failure) {
            releaseClaimSafely(claim);
            throw failure;
        }
    }

    private ChatApi.Problem checkPreliminaryBotPolicy(Access probe, String actor, PendingMessage pending) {
        if (probe.botPeer()) {
            if (!probe.botAvailable()) throw problem(404, "USER_NOT_FOUND");
            var botRow = db.queryForList("""
                    SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?
                    """, probe.peer()).stream().findFirst().orElseGet(Map::of);
            var directBot = BotPolicy.BotInfo.fromRow(botRow);
            boolean hasFriendship = directBot.isOwner(actor)
                    || ContactsController.isFriend(db, ContactsController.Pair.of(actor, probe.peer()));
            return policy.checkDirectTrigger(actor, directBot, hasFriendship, pending.isPureText());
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
                    var denied = policy.checkGroupTrigger(actor, botInfo);
                    if (denied != null) return denied;
                }
            }
        }
        return null;
    }

    private ResponseEntity<?> checkDurableBotTaskReplay(String room, String actor, Access access, String clientId,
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
                                                  PendingMessage pending, Access access) {
        if (!access.epoch.equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        var claim = receipts.acquire(actor, clientId, pending.digest);
        if (claim.receipt() != null) {
            var prior = claim.receipt();
            return replay(room, actor, access, clientId, prior.path("messageId").asText(),
                    prior.path("seq").asText(), prior.path("committedAt").asText());
        }
        var durableReplay = checkDurableBotTaskReplay(room, actor, access, clientId, pending.digest, claim);
        if (durableReplay != null) return durableReplay;

        boolean slotWritten = false;
        BigInteger seq = null;
        try {
            if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
            validateReplyTarget(room, access, pending.reply);
            validateMentions(room, pending.mentions);
            var sent = sender.commitMessage(room, actor, "HUMAN", epoch, pending.text(), List.of(),
                    pending.mentions(), pending.reply, clientId, null, false, access.last, false);
            seq = sent.seq();
            window.write(room, seq, sent.message(), null);
            slotWritten = true;
            boolean published = window.publish(room, sent.message(), null, false);
            if (!published) {
                // Q1: 3 plain Redis DEL/ZREM commands (no rollback Lua script), return HTTP 503.
                window.deleteSlot(room, seq);
                receipts.deleteKey(claim);
                throw problem(503, "MESSAGE_DELIVERY_UNAVAILABLE");
            }
            try {
                receipts.complete(claim, room, epoch.toString(), sent.messageId(), seq.toString(), sent.committedAtIso());
            } catch (RuntimeException failure) {
                LOG.warn("chat.receipt_upgrade_unconfirmed roomId={} messageId={} seq={} error={}",
                        hash(room).substring(0, 12), hash(sent.messageId()).substring(0, 12), seq,
                        failure instanceof Problem ? "MESSAGE_CACHE_UNAVAILABLE" : failure.getClass().getSimpleName());
            }
            return ResponseEntity.status(201).body(result(sent.messageId(), seq.toString(), clientId,
                    sent.committedAtIso(), sent.message(), actor));
        } catch (RuntimeException failure) {
            if (!slotWritten && claim.owner() != null) {
                receipts.deleteKey(claim);
            }
            throw failure;
        }
    }

    private ResponseEntity<?> commitTransactionalSend(String room, String actor, String clientId, BigInteger epoch,
                                                      PendingMessage pending,
                                                      List<AttachmentService.StagedAttachment> staged,
                                                      SendReceipts.Claim existingClaim) {
        Access candidate = access(room, actor, false, true);
        List<String> targets = candidate.peer() == null ? pending.mentions()
                : candidate.botPeer() ? List.of(candidate.peer()) : List.of();
        // Lock every host before any bot, including multi-mention sends.
        var hosts = new TreeSet<String>();
        for (String target : targets) {
            hosts.addAll(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, target));
        }
        for (String host : hosts) {
            db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? FOR UPDATE", host);
        }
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
        Access access = access(room, actor, false, true);
        if (!access.epoch.equals(epoch)) throw problem(409, "MEMBER_EPOCH_STALE");
        // A changed peer must be resolved in a new transaction before taking any bot lock.
        if (!Objects.equals(candidate.peer(), access.peer()) || candidate.botPeer() != access.botPeer()) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        if (access.botPeer()) {
            if (!access.botAvailable()) throw problem(404, "USER_NOT_FOUND");
            if (!directBotLocked) throw problem(503, "ROUTE_UNCERTAIN");
        }

        // A denied new send must still replay old keys, without ever reserving a new one.
        ChatApi.Problem deniedProblem = null;
        if (access.botPeer()) {
            var directBot = BotPolicy.BotInfo.fromRow(directBotRows.getFirst());
            boolean hasFriendship = directBot.isOwner(actor)
                    || ContactsController.isFriend(db, ContactsController.Pair.of(actor, access.peer()));
            deniedProblem = policy.checkDirectTrigger(actor, directBot, hasFriendship, pending.isPureText());
        } else if (!mentionedBots.isEmpty()) {
            if (!policy.allowsGroup()) {
                deniedProblem = BotPolicy.denied();
            } else {
                for (var botInfo : mentionedBots) {
                    if (!botInfo.enabled()) continue;
                    deniedProblem = policy.checkGroupTrigger(actor, botInfo);
                    if (deniedProblem != null) break;
                }
            }
        }

        SendReceipts.Claim claim = existingClaim;
        if (claim == null) {
            claim = deniedProblem != null ? receipts.probe(actor, clientId, pending.digest)
                    : receipts.acquire(actor, clientId, pending.digest);
            if (claim.receipt() != null) {
                var prior = claim.receipt();
                return replay(room, actor, access, clientId, prior.path("messageId").asText(),
                        prior.path("seq").asText(), prior.path("committedAt").asText());
            }
            // Even a plain TEXT sent to a different room may reuse a durable task key.
            var durableReplay = checkDurableBotTaskReplay(room, actor, access, clientId, pending.digest, claim);
            if (durableReplay != null) return durableReplay;
        }

        if (deniedProblem != null) {
            validateMentions(room, pending.mentions, false);
            throw deniedProblem;
        }

        if (access.peer() != null && !pending.mentions().isEmpty()) throw problem(400, "INVALID_ARGUMENT");
        validateReplyTarget(room, access, pending.reply);
        validateMentions(room, pending.mentions, true);
        if (tasks != null && !targets.isEmpty()) {
            tasks.ensureNoInFlightLegacy(room, actor, epoch, targets);
        }
        // Synchronizations run in registration order: finalize the receipt before staging/publishing.
        var finalClaim = claim;
        var sent = sender.commitMessage(room, actor, "HUMAN", epoch, pending.text(), staged,
                pending.mentions(), pending.reply, clientId, null, access.botPeer(), access.last, true,
                committed -> receipts.onCommit(finalClaim, room, epoch.toString(),
                        committed.messageId(), committed.seq().toString(), committed.committedAtIso()));
        if (tasks != null && !targets.isEmpty()) {
            tasks.enqueue(room, actor, epoch, sent.messageId(), sent.seq(), targets, clientId,
                    pending.digest, sent.committedAt());
        }
        return ResponseEntity.status(201).body(result(sent.messageId(), sent.seq().toString(), clientId,
                sent.committedAtIso(), sent.message(), actor));
    }

    private BigInteger allocateSeq(String room, BigInteger fallbackLast) {
        return roomSequence == null ? fallbackLast.add(BigInteger.ONE) : roomSequence.nextSeq(room);
    }

    private void validateReplyTarget(String room, Access access, String reply) {
        if (reply == null) return;
        boolean inWindow = window.read(new MessageWindow.Range(room, access.joinAfter, access.last, 0)).stream()
                .anyMatch(m -> reply.equals(m.path("messageId").asText()));
        if (inWindow) return;
        var archived = db.queryForList("""
                SELECT sender_id FROM chat_message WHERE room_id=? AND id=? AND seq>? AND seq<=?
                """, String.class, room, reply, access.joinAfter, access.last);
        if (archived.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
    }

    private void validateMentions(String room, List<String> mentions) {
        validateMentions(room, mentions, true);
    }

    private void validateMentions(String room, List<String> mentions, boolean checkBotMuted) {
        boolean anyBotMuted = false;
        for (String mentioned : mentions) {
            var rows = db.queryForList("""
                    SELECT a.account_type,m.speak_muted_until,UTC_TIMESTAMP(3) AS db_now
                    FROM room_member m
                    JOIN room r ON r.id=m.room_id AND r.room_type='GROUP' AND r.dissolved_at IS NULL
                    JOIN account a ON a.id=m.user_id AND a.status='ACTIVE'
                    LEFT JOIN bot i ON i.bot_id=a.id AND i.enabled=1 AND i.deleted_at IS NULL
                    WHERE m.room_id=? AND m.user_id=? AND m.active=1
                    AND (a.account_type='HUMAN' OR i.bot_id IS NOT NULL)
                    """, room, mentioned);
            if (rows.isEmpty()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            if (checkBotMuted) {
                var row = rows.getFirst();
                if ("BOT".equals(row.get("account_type"))) {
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
                number.min(access.last), 1);
        var original = window.read(range).stream().filter(m -> messageId.equals(m.path("messageId").asText())
                && actor.equals(m.path("senderId").asText())).findFirst().orElse(null);
        return ResponseEntity.ok(result(messageId, seq, clientId, committedAt, original, actor));
    }

    private List<ObjectNode> loadArchivedMessages(String room, BigInteger joinAfter,
                                                  BigInteger beforeSeq, int needed) {
        var rows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE room_id=? AND seq<? AND seq>?
                ORDER BY seq DESC LIMIT ?
                """, room, beforeSeq, joinAfter, needed);
        var out = new ArrayList<ObjectNode>(rows.size());
        for (var row : rows) {
            out.add(toMessageNode(row));
        }
        return out;
    }

    private ObjectNode toMessageNode(Map<String, Object> row) {
        ObjectNode node = (ObjectNode) outbox.parse("{}");
        node.put("messageId", (String) row.get("id"));
        node.put("seq", row.get("seq").toString());
        node.put("senderId", (String) row.get("sender_id"));
        node.put("senderType", (String) row.get("sender_type"));
        String kind = (String) row.get("kind");
        node.put("kind", kind);
        node.set("body", MessageBody.sanitizeForOutput(kind, outbox.parse((String) row.get("body_json")), null));
        String mentionsJson = (String) row.get("mentions_json");
        node.set("mentions", mentionsJson == null ? outbox.parse("[]") : outbox.parse(mentionsJson));
        String inReplyTo = (String) row.get("in_reply_to");
        if (inReplyTo != null) node.put("inReplyTo", inReplyTo);
        else node.putNull("inReplyTo");
        node.put("committedAt", time(row.get("committed_at")));
        String clientMsgId = (String) row.get("client_message_id");
        if (clientMsgId != null) node.put("clientMessageId", clientMsgId);
        return node;
    }

    private static boolean isContiguousDownTo(List<ObjectNode> newestFirst, BigInteger upper, BigInteger targetLow) {
        if (newestFirst.isEmpty()) return false;
        BigInteger expected = upper;
        for (var row : newestFirst) {
            BigInteger seq = sequence(row.path("seq").asText());
            if (!seq.equals(expected)) return false;
            if (seq.equals(targetLow)) return true;
            expected = seq.subtract(BigInteger.ONE);
        }
        return false;
    }

    private static List<ObjectNode> mergeNewestFirst(List<ObjectNode> redisRows, List<ObjectNode> dbRows) {
        var bySeq = new TreeMap<BigInteger, ObjectNode>(Comparator.reverseOrder());
        var seenIds = new HashSet<String>();
        for (var row : redisRows) {
            String messageId = row.path("messageId").asText();
            if (seenIds.add(messageId)) {
                bySeq.put(sequence(row.path("seq").asText()), row);
            }
        }
        for (var row : dbRows) {
            String messageId = row.path("messageId").asText();
            BigInteger seq = sequence(row.path("seq").asText());
            if (!bySeq.containsKey(seq) && seenIds.add(messageId)) {
                bySeq.put(seq, row);
            }
        }
        return new ArrayList<>(bySeq.values());
    }

    private static ObjectNode project(ObjectNode row, String actor) {
        if (!actor.equals(row.path("senderId").asText())) row.remove("clientMessageId");
        JsonNode body = row.path("body");
        JsonNode sanitized = MessageBody.sanitizeForOutput(row.path("kind").asText(), body, null);
        if (sanitized != body) {
            row.set("body", sanitized);
        }
        return row;
    }

    record Page(List<ObjectNode> messages, String start, boolean more) {}

    static Page page(List<ObjectNode> rows, String actor, BigInteger upper, int limit) {
        return page(rows, actor, upper, limit, false);
    }

    static Page page(List<ObjectNode> rows, String actor, BigInteger upper, int limit,
                     boolean fellBackToDb) {
        var messages = new ArrayList<ObjectNode>();
        String start = null;
        boolean more = false;
        boolean hasGap = false;
        BigInteger expected = upper;
        for (var row : rows) {
            if (messages.size() == limit) {
                more = true;
                break;
            }
            var seq = sequence(row.path("seq").asText());
            if (!hasGap && seq.equals(expected)) {
                start = seq.toString();
                expected = seq.subtract(BigInteger.ONE);
            } else {
                hasGap = true;
            }
            messages.add(project(row, actor));
        }
        Collections.reverse(messages);
        // Hard red line: conservatively output historyStartSeq = null on any cross-layer DB fallback or seq gap.
        String effectiveStart = (fellBackToDb || hasGap) ? null : start;
        return new Page(messages, effectiveStart, more);
    }

    private Access access(String room, String actor, boolean lock) {
        return access(room, actor, lock, false);
    }

    private Access access(String room, String actor, boolean lock, boolean sending) {
        return access(db, roomSequence, room, actor, lock, sending);
    }

    static Access access(JdbcTemplate db, String room, String actor, boolean lock, boolean sending) {
        return access(db, null, room, actor, lock, sending);
    }

    static Access access(JdbcTemplate db, RoomSequence roomSequence, String room, String actor, boolean lock, boolean sending) {
        if (lock && db.queryForList("SELECT id FROM room WHERE id=? AND dissolved_at IS NULL FOR UPDATE", room).isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        Access raw = db.query("""
                SELECT r.room_type,r.all_muted,r.last_seq,r.membership_version,
                  m.role,m.speak_muted_until,m.member_epoch,m.join_after_seq,m.read_seq,
                  UTC_TIMESTAMP(3) AS db_now,
                  peer.user_id AS direct_peer,peer_account.account_type='BOT' AS bot_peer,
                  (peer_account.status='ACTIVE' AND EXISTS (SELECT 1 FROM bot i
                   WHERE i.bot_id=peer.user_id AND i.enabled=1 AND i.deleted_at IS NULL)) AS bot_available,
                  EXISTS (SELECT 1 FROM user_block b WHERE
                   (b.blocker_id=m.user_id AND b.blocked_id=peer.user_id) OR
                   (b.blocked_id=m.user_id AND b.blocker_id=peer.user_id)) AS blocked
                FROM room r JOIN room_member m ON m.room_id=r.id AND m.user_id=? AND m.active=1
                LEFT JOIN room_member peer ON r.room_type='DIRECT' AND peer.room_id=r.id AND peer.user_id<>m.user_id AND peer.active=1
                LEFT JOIN account peer_account ON peer_account.id=peer.user_id
                WHERE r.id=? AND r.dissolved_at IS NULL AND (r.room_type='GROUP' OR peer.user_id IS NOT NULL)
                """, (rs, index) -> {
            if (rs.getBoolean("blocked")) throw sending ? problem(403, "USER_BLOCKED") : problem(404, "ROOM_FORBIDDEN");
            if (sending) {
                Instant dbNow = toUtcInstant(rs.getObject("db_now"));
                GroupPolicy.requireCanSpeak(
                        rs.getString("room_type"),
                        rs.getString("role"),
                        rs.getBoolean("all_muted"),
                        toUtcInstant(rs.getObject("speak_muted_until")),
                        dbNow != null ? dbNow : Instant.now());
            }
            return new Access(new BigInteger(rs.getString("member_epoch")),
                    new BigInteger(rs.getString("join_after_seq")), new BigInteger(rs.getString("read_seq")),
                    new BigInteger(rs.getString("last_seq")), rs.getString("membership_version"),
                    rs.getString("direct_peer"), rs.getBoolean("bot_peer"), rs.getBoolean("bot_available"));
        }, actor, room)
                .stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
        if (roomSequence == null) {
            return raw;
        }
        BigInteger effectiveLast = roomSequence.effectiveLastSeq(room, raw.last);
        if (effectiveLast.equals(raw.last)) {
            return raw;
        }
        return new Access(raw.epoch, raw.joinAfter, raw.read, effectiveLast, raw.version,
                raw.peer, raw.botPeer, raw.botAvailable);
    }

    static void requireEpoch(JsonNode input, Access access) {
        if (!access.epoch.equals(sequence(text(input, "memberEpoch", 20, true)))) throw problem(409, "MEMBER_EPOCH_STALE");
    }

    static String time(Object value) {
        if (value instanceof LocalDateTime local) return HumanSession.time(local.toInstant(ZoneOffset.UTC));
        return HumanSession.time(((Timestamp) value).toInstant());
    }

    static Instant toUtcInstant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant;
        if (value instanceof LocalDateTime local) return local.toInstant(ZoneOffset.UTC);
        if (value instanceof Timestamp ts) return ts.toInstant();
        return Instant.parse(value.toString());
    }

    static String nullableTime(Object value) {
        return value == null ? null : time(value);
    }

    static String activeMuteUntil(Object speakMutedUntil, Object dbNow) {
        Instant until = toUtcInstant(speakMutedUntil);
        Instant now = toUtcInstant(dbNow);
        if (!GroupPolicy.isSpeakMuted(until, now != null ? now : Instant.now())) {
            return null;
        }
        return HumanSession.time(until);
    }

    static boolean bool(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0;
    }

    record Access(BigInteger epoch, BigInteger joinAfter, BigInteger read, BigInteger last, String version,
                  String peer, boolean botPeer, boolean botAvailable) {}
}
