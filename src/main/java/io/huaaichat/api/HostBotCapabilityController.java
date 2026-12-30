package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static io.huaaichat.api.ChatApi.*;

/**
 * Unified Host Bot capability REST endpoints under /api/v2/host/bots/{botId}/... (#627, #628, #629).
 * Reuses Hosts.require(request) + single requireActiveBot(hostId, botId) auth check.
 */
@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/host/bots/{botId}")
class HostBotCapabilityController {
    private static final SystemConfigStore.BotChainLimits DEFAULT_CHAIN_LIMITS =
            new SystemConfigStore.BotChainLimits(
                    SystemConfigStore.DEFAULT_CHAIN_MAX_HOPS,
                    SystemConfigStore.DEFAULT_CHAIN_MAX_TASKS,
                    SystemConfigStore.DEFAULT_CHAIN_WINDOW_SECONDS);

    private final JdbcTemplate db;
    private final Hosts hosts;
    private final AccountController accounts;
    private final ContactsController contacts;
    private final DirectRoomsController directRooms;
    private final GroupRoomsController groupRooms;
    private final RoomHistoryReader historyReader;
    private final AttachmentsController attachments;
    private final BotPolicy policy;
    private final RoomSequence roomSequence;
    private final MessageSender messageSender;
    private final PlatformTransactionManager transactions;
    private final BotTasks botTasks;
    private final SystemConfigStore configStore;
    private final RoomAccessPolicy accessPolicy;

    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments) {
        this(db, hosts, accounts, contacts, directRooms, groupRooms, historyReader, attachments,
                new BotPolicy("ALL"), null, null, null, null, null, null);
    }

    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments, BotPolicy policy,
                                RoomSequence roomSequence, MessageSender messageSender,
                                PlatformTransactionManager transactions) {
        this(db, hosts, accounts, contacts, directRooms, groupRooms, historyReader, attachments,
                policy, roomSequence, messageSender, transactions, null, null, null);
    }

    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments, BotPolicy policy,
                                RoomSequence roomSequence, MessageSender messageSender,
                                PlatformTransactionManager transactions, BotTasks botTasks,
                                SystemConfigStore configStore) {
        this(db, hosts, accounts, contacts, directRooms, groupRooms, historyReader, attachments,
                policy, roomSequence, messageSender, transactions, botTasks, configStore, null);
    }

    @Autowired
    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments, BotPolicy policy,
                                RoomSequence roomSequence, MessageSender messageSender,
                                PlatformTransactionManager transactions, BotTasks botTasks,
                                SystemConfigStore configStore, RoomAccessPolicy accessPolicy) {
        this.db = db;
        this.hosts = hosts;
        this.accounts = accounts;
        this.contacts = contacts;
        this.directRooms = directRooms;
        this.groupRooms = groupRooms;
        this.historyReader = historyReader;
        this.attachments = attachments;
        this.policy = policy;
        this.roomSequence = roomSequence;
        this.messageSender = messageSender;
        this.transactions = transactions;
        this.botTasks = botTasks;
        this.configStore = configStore;
        this.accessPolicy = accessPolicy != null ? accessPolicy : new RoomAccessPolicy(db, roomSequence, policy);
    }

    @GetMapping("/profile")
    @Transactional(readOnly = true)
    Map<String, Object> profile(@PathVariable String botId, HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        var row = requireActiveBot(hostId, botId);
        return fields("user", AccountController.publicUser(row),
                "ownerId", row.get("owner_id"),
                "sharePolicy", row.get("share_policy"),
                "enabled", RoomAccessPolicy.bool(row.get("enabled")));
    }

    @GetMapping("/users/search")
    @Transactional(readOnly = true)
    Map<String, Object> searchUsers(@PathVariable String botId,
                                    @RequestParam String q,
                                    @RequestParam(defaultValue = "") String cursor,
                                    @RequestParam(defaultValue = "20") int limit,
                                    HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        return accounts.searchUsers(bot, q, cursor, limit);
    }

    @PostMapping("/users/batch")
    @Transactional(readOnly = true)
    Map<String, Object> batchUsers(@PathVariable String botId,
                                   @RequestBody JsonNode body,
                                   HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        if (body == null || !body.isObject()) throw problem(400, "INVALID_ARGUMENT");
        JsonNode values = body.path("userIds");
        if (!values.isArray() || values.size() > 100) throw problem(400, "INVALID_ARGUMENT");
        var ids = new LinkedHashSet<String>();
        for (JsonNode value : values) {
            ids.add(identifier(value.textValue()));
        }
        var users = fields();
        if (!ids.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
            var args = new ArrayList<Object>(ids.size() + 4);
            args.addAll(ids);
            args.add(bot);
            args.add(bot);
            args.add(bot);
            args.add(bot);
            db.queryForList("SELECT " + AccountController.publicColumns("a") + """
                     FROM account a
                    LEFT JOIN bot b ON b.bot_id=a.id
                    WHERE a.status='ACTIVE'
                      AND a.id IN (""" + placeholders + """
                    )
                      AND (
                        a.account_type='HUMAN'
                        OR a.id=?
                        OR (
                          b.bot_id IS NOT NULL AND b.enabled=1 AND b.deleted_at IS NULL
                          AND (
                            b.share_policy<>'PRIVATE'
                            OR EXISTS (
                              SELECT 1 FROM friendship f
                              WHERE (f.pair_low_id=? AND f.pair_high_id=a.id)
                                 OR (f.pair_low_id=a.id AND f.pair_high_id=?)
                            )
                            OR EXISTS (
                              SELECT 1 FROM room_member m1
                              JOIN room_member m2 ON m2.room_id=m1.room_id AND m2.user_id=a.id AND m2.active=1
                              JOIN room r ON r.id=m1.room_id AND r.room_type='GROUP' AND r.dissolved_at IS NULL
                              WHERE m1.user_id=? AND m1.active=1
                            )
                          )
                        )
                      )
                    """, args.toArray()).forEach(row -> users.put((String) row.get("id"), AccountController.publicUser(row)));
        }
        return Map.of("users", users);
    }

    @GetMapping("/contacts")
    @Transactional(readOnly = true)
    Map<String, Object> contacts(@PathVariable String botId,
                                 @RequestParam(defaultValue = "") String cursor,
                                 @RequestParam(defaultValue = "50") int limit,
                                 HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        return contacts.listContacts(bot, cursor, limit, true);
    }

    @GetMapping("/rooms")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> rooms(@PathVariable String botId,
                              @RequestParam(defaultValue = "50") int limit,
                              @RequestParam(defaultValue = "") String cursor,
                              HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        return directRooms.listRoomsForActor(bot, limit, cursor, 1, false);
    }

    @GetMapping("/rooms/{roomId}/members")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> roomMembers(@PathVariable String botId,
                                    @PathVariable String roomId,
                                    @RequestParam(defaultValue = "") String cursor,
                                    @RequestParam(defaultValue = "100") int limit,
                                    HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        return groupRooms.listRoomMembers(bot, roomId, cursor, limit, true);
    }

    @GetMapping("/rooms/{roomId}/messages")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> roomMessages(@PathVariable String botId,
                                     @PathVariable String roomId,
                                     @RequestParam(required = false) String beforeSeq,
                                     @RequestParam(required = false) String afterSeq,
                                     @RequestParam(defaultValue = "50") int limit,
                                     HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        boolean hasBefore = beforeSeq != null && !beforeSeq.isEmpty();
        boolean hasAfter = afterSeq != null && !afterSeq.isEmpty();
        if (hasBefore && hasAfter) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (hasAfter) {
            var page = historyReader.pageAfter(roomId, bot, afterSeq, limit);
            var access = page.access();
            return fields("roomId", page.roomId(),
                    "memberEpoch", access.epoch().toString(),
                    "membershipVersion", access.version(),
                    "roomLastSeq", access.last().toString(),
                    "messages", page.messages(),
                    "hasMore", page.hasMore(),
                    "nextBeforeSeq", null,
                    "nextAfterSeq", page.nextAfterSeq());
        }
        var page = historyReader.pageBefore(roomId, bot, beforeSeq, limit);
        var access = page.access();
        return fields("roomId", page.roomId(),
                "memberEpoch", access.epoch().toString(),
                "membershipVersion", access.version(),
                "roomLastSeq", access.last().toString(),
                "messages", page.messages(),
                "hasMore", page.hasMore(),
                "nextBeforeSeq", page.nextBeforeSeq(),
                "nextAfterSeq", null);
    }

    @GetMapping("/rooms/{roomId}/messages/{messageId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> roomMessageById(@PathVariable String botId,
                                        @PathVariable String roomId,
                                        @PathVariable String messageId,
                                        HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        var message = historyReader.findById(roomId, bot, messageId);
        if (message == null) {
            throw problem(404, "MESSAGE_NOT_FOUND");
        }
        return fields("message", message);
    }

    @RequestMapping(path = "/rooms/{roomId}/attachments/{attachmentId}/content",
            method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<Void> roomAttachmentContent(@PathVariable String botId,
                                               @PathVariable String roomId,
                                               @PathVariable String attachmentId,
                                               @RequestParam(required = false) String disposition,
                                               HttpServletRequest request) {
        request.setAttribute("attachmentContent", true);
        String hostId = hosts.require(request).actor();
        String bot = requireActiveBotId(hostId, botId);
        String room = identifier(roomId);
        return attachments.contentForActor(bot, room, attachmentId, disposition, request);
    }

    @PostMapping("/rooms/direct")
    ResponseEntity<Map<String, Object>> openDirectRoom(@PathVariable String botId,
                                                       @RequestBody JsonNode body,
                                                       HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = identifier(botId);
        var botRow = requireActiveBot(hostId, bot);
        if (body == null || !body.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String peerId = identifier(body, "peerUserId");
        accessPolicy.requireBotProactiveDirect(selfBotInfo(bot, botRow), peerId);
        return directRooms.openDirectRoom(bot, peerId);
    }

    private record SendContext(Map<String, Object> botRow, RoomAccess access) {}

    private record TriggeredSendResult(MessageSender.SentMessage sent, List<BotTasks.EnqueuedBotTask> triggeredBots) {}

    @PostMapping("/rooms/{roomId}/messages")
    ResponseEntity<Map<String, Object>> sendMessage(@PathVariable String botId,
                                                    @PathVariable String roomId,
                                                    @RequestBody JsonNode body,
                                                    HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = identifier(botId);
        String room = identifier(roomId);
        var initial = requireSendAccess(hostId, bot, room);
        var access = initial.access();
        if (body == null || !body.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        List<String> mentions = parseMentions(body, bot);
        if (access.peer() != null && !mentions.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String inReplyTo = text(body, "inReplyTo", 64, false);
        if (inReplyTo != null) {
            identifier(inReplyTo);
        }
        directRooms.validateReplyTarget(room, access, inReplyTo);
        List<String> targetBotIds = directRooms.validateMentions(room, mentions, true);
        String sourceRunId = targetBotIds.isEmpty() ? null : requireSourceRunId(body);
        MessageBody.ParsedBotContent content = MessageBody.parseBotContent(
                body.path("text"), body.path("attachments"));

        List<AttachmentService.StagedAttachment> staged = content.hasAttachments()
                ? messageSender.stageAttachments(content.attachmentIds(), content.rolesById(),
                        room, bot, access.epoch())
                : List.of();
        if (targetBotIds.isEmpty()) {
            MessageSender.SentMessage sent = commitProactiveBotMessage(
                    hostId, room, bot, access, content.text(), staged, mentions, inReplyTo);
            return ResponseEntity.status(201).body(fields(
                    "roomId", room,
                    "messageId", sent.messageId(),
                    "seq", sent.seq().toString(),
                    "triggeredBots", List.of()));
        }

        TriggeredSendResult triggered = commitBotToBotTriggerMessage(
                hostId, room, bot, access, content.text(), staged, mentions, targetBotIds, inReplyTo, sourceRunId);
        return ResponseEntity.status(201).body(fields(
                "roomId", room,
                "messageId", triggered.sent().messageId(),
                "seq", triggered.sent().seq().toString(),
                "triggeredBots", triggered.triggeredBots().stream().map(BotTasks.EnqueuedBotTask::toView).toList()));
    }

    private SendContext requireSendAccess(String hostId, String botId, String room) {
        var botRow = requireActiveBot(hostId, botId);
        var access = accessPolicy.access(room, botId, false, true);
        if (access.peer() == null) {
            if (!policy.allowsGroup()) {
                throw BotPolicy.denied();
            }
        } else {
            accessPolicy.requireBotProactiveDirect(selfBotInfo(botId, botRow), access.peer());
        }
        return new SendContext(botRow, access);
    }

    private SendContext revalidateStagedSendAccess(String hostId, String botId, String room,
                                                   RoomAccess stagedAccess) {
        var latest = requireSendAccess(hostId, botId, room);
        if (!stagedAccess.epoch().equals(latest.access().epoch())) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        return latest;
    }

    private MessageSender.SentMessage commitProactiveBotMessage(String hostId, String room, String botId,
                                                                RoomAccess stagedAccess,
                                                                String text,
                                                                List<AttachmentService.StagedAttachment> staged,
                                                                List<String> mentions, String inReplyTo) {
        if (staged.isEmpty()) {
            String parentRoomId = stagedAccess.isTopic() ? stagedAccess.governanceRoomId() : null;
            MessageSender.SentMessage sent = messageSender.commitTransient(SendCommand.transientText(
                    room, parentRoomId, botId, "BOT", stagedAccess.epoch(),
                    text, mentions, inReplyTo, null, stagedAccess.last()));
            DirectRoomsController.recordTopicMentions(db, stagedAccess, botId, mentions, sent.seq());
            return sent;
        }
        if (transactions == null) {
            var latest = revalidateStagedSendAccess(hostId, botId, room, stagedAccess).access();
            String parentRoomId = latest.isTopic() ? latest.governanceRoomId() : null;
            MessageSender.SentMessage sent = messageSender.commitInTransaction(SendCommand.transactional(
                    room, parentRoomId, botId, "BOT", latest.epoch(),
                    text, staged, mentions, inReplyTo, null, null, false, latest.last()));
            DirectRoomsController.recordTopicMentions(db, latest, botId, mentions, sent.seq());
            return sent;
        }
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        return tx.execute(status -> {
            var latest = revalidateStagedSendAccess(hostId, botId, room, stagedAccess).access();
            String parentRoomId = latest.isTopic() ? latest.governanceRoomId() : null;
            MessageSender.SentMessage sent = messageSender.commitInTransaction(SendCommand.transactional(
                    room, parentRoomId, botId, "BOT", latest.epoch(),
                    text, staged, mentions, inReplyTo, null, null, false, latest.last()));
            DirectRoomsController.recordTopicMentions(db, latest, botId, mentions, sent.seq());
            return sent;
        });
    }

    private TriggeredSendResult commitBotToBotTriggerMessage(String hostId, String room, String botId,
                                                             RoomAccess stagedAccess,
                                                             String text,
                                                             List<AttachmentService.StagedAttachment> staged,
                                                             List<String> mentions, List<String> targetBotIds,
                                                             String inReplyTo, String sourceRunId) {
        if (botTasks == null) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        SystemConfigStore.BotChainLimits limits =
                configStore != null ? configStore.botChainLimits() : DEFAULT_CHAIN_LIMITS;
        java.util.function.Supplier<TriggeredSendResult> action = () -> {
            // Strict global lock order: bot_host (S, host_id ASC) -> bot (X, bot_id ASC) -> bot_task (X: sourceRunId).
            var hostIds = new TreeSet<String>();
            hostIds.add(hostId);
            var allBotIds = new TreeSet<String>();
            allBotIds.add(botId);
            allBotIds.addAll(targetBotIds);
            for (String target : targetBotIds) {
                hostIds.addAll(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, target));
            }
            Hosts.lockHostsForShare(db, hostIds);
            Map<String, Map<String, Object>> lockedBots = new LinkedHashMap<>();
            for (String lockedBot : allBotIds) {
                var rows = db.queryForList("""
                        SELECT bot_id,host_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=? FOR UPDATE
                        """, lockedBot);
                if (!rows.isEmpty()) {
                    lockedBots.put(lockedBot, rows.getFirst());
                }
            }

            var latest = revalidateStagedSendAccess(hostId, botId, room, stagedAccess);
            if (latest.access().peer() != null) {
                throw problem(404, "ROOM_FORBIDDEN");
            }
            String senderOwnerId = (String) latest.botRow().get("owner_id");
            List<String> lockedTargetBotIds = directRooms.validateMentions(room, mentions, true);
            if (lockedTargetBotIds.isEmpty()
                    || !new LinkedHashSet<>(lockedTargetBotIds).equals(new LinkedHashSet<>(targetBotIds))) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            for (String target : lockedTargetBotIds.stream().sorted().toList()) {
                var targetRow = lockedBots.get(target);
                if (targetRow == null || targetRow.isEmpty()) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
                policy.requireGroupTrigger(botId, senderOwnerId, BotPolicy.BotInfo.fromRow(targetRow));
            }

            BotTasks.ChainContext chainContext = botTasks.prepareBotChainTrigger(
                    hostId, botId, sourceRunId, lockedTargetBotIds, limits);

            @SuppressWarnings("unchecked")
            List<BotTasks.EnqueuedBotTask>[] enqueuedHolder = new List[1];
            // Per Option A ruling on aichatoverview#629: proactive messages pass archive sourceRunId = null
            // so chat_message.uk_msg_source_run remains exclusive to BotTasks.finish(), while bot_task records
            // the real sourceRunId via chainContext for per-turn dedup, legacy guard, and sliding-window checks.
            String parentRoomId = latest.access().isTopic() ? latest.access().governanceRoomId() : null;
            var command = SendCommand.transactional(
                    room, parentRoomId, botId, "BOT", latest.access().epoch(),
                    text, staged, mentions, inReplyTo, null, null,
                    true, latest.access().last());
            MessageSender.SentMessage sent = messageSender.commitInTransaction(command,
                    committed -> enqueuedHolder[0] = botTasks.enqueue(
                            room, botId, latest.access().epoch(),
                            committed.messageId(), committed.seq(),
                            lockedTargetBotIds, null, null, committed.committedAt(), chainContext));
            DirectRoomsController.recordTopicMentions(db, latest.access(), botId, mentions, sent.seq());
            return new TriggeredSendResult(sent, enqueuedHolder[0] != null ? enqueuedHolder[0] : List.of());
        };
        if (transactions == null) {
            return action.get();
        }
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        return tx.execute(status -> action.get());
    }

    private static BotPolicy.BotInfo selfBotInfo(String botId, Map<String, Object> botRow) {
        return new BotPolicy.BotInfo(
                botId,
                (String) botRow.get("owner_id"),
                true,
                BotPolicy.SharePolicy.fromDb(botRow.get("share_policy")));
    }

    private static String requireSourceRunId(JsonNode body) {
        JsonNode node = body.path("sourceRunId");
        if (!node.isTextual()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return identifier(node.textValue());
    }

    private static List<String> parseMentions(JsonNode body, String selfBotId) {
        JsonNode mentions = body.path("mentions");
        if (mentions.isMissingNode()) {
            return List.of();
        }
        if (!mentions.isArray()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var unique = new LinkedHashSet<String>();
        for (JsonNode target : mentions) {
            String targetId = identifier(target.textValue());
            if (selfBotId.equals(targetId)) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            unique.add(targetId);
        }
        return List.copyOf(unique);
    }

    Map<String, Object> requireActiveBot(String hostId, String rawBotId) {
        String botId = identifier(rawBotId);
        return db.queryForList("SELECT " + AccountController.publicColumns("a") + """
                ,b.owner_id,b.share_policy,b.enabled
                FROM bot b JOIN account a ON a.id=b.bot_id
                WHERE b.bot_id=? AND b.host_id=? AND b.enabled=1 AND b.deleted_at IS NULL AND a.status='ACTIVE'
                """, botId, hostId).stream().findFirst().orElseThrow(() -> problem(404, "BOT_NOT_FOUND"));
    }

    private String requireActiveBotId(String hostId, String rawBotId) {
        String botId = identifier(rawBotId);
        requireActiveBot(hostId, botId);
        return botId;
    }
}
