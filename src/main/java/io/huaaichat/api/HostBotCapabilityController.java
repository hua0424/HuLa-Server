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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

/**
 * Unified Host Bot capability REST endpoints under /api/v2/host/bots/{botId}/... (#627, #628).
 * Reuses Hosts.require(request) + single requireActiveBot(hostId, botId) auth check.
 */
@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/host/bots/{botId}")
class HostBotCapabilityController {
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

    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments) {
        this(db, hosts, accounts, contacts, directRooms, groupRooms, historyReader, attachments,
                new BotPolicy("ALL"), null, null, null);
    }

    @Autowired
    HostBotCapabilityController(JdbcTemplate db, Hosts hosts, AccountController accounts,
                                ContactsController contacts, DirectRoomsController directRooms,
                                GroupRoomsController groupRooms, RoomHistoryReader historyReader,
                                AttachmentsController attachments, BotPolicy policy,
                                RoomSequence roomSequence, MessageSender messageSender,
                                PlatformTransactionManager transactions) {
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
    }

    @GetMapping("/profile")
    @Transactional(readOnly = true)
    Map<String, Object> profile(@PathVariable String botId, HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        var row = requireActiveBot(hostId, botId);
        return fields("user", AccountController.publicUser(row),
                "ownerId", row.get("owner_id"),
                "sharePolicy", row.get("share_policy"),
                "enabled", DirectRoomsController.bool(row.get("enabled")));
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
        requireBotDirectPolicy(selfBotInfo(bot, botRow), peerId);
        return directRooms.openDirectRoom(bot, peerId);
    }

    @PostMapping("/rooms/{roomId}/messages")
    ResponseEntity<Map<String, Object>> sendMessage(@PathVariable String botId,
                                                    @PathVariable String roomId,
                                                    @RequestBody JsonNode body,
                                                    HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = identifier(botId);
        String room = identifier(roomId);
        var access = requireSendAccess(hostId, bot, room);
        if (body == null || !body.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        List<String> mentions = parseMentions(body);
        if (access.peer() != null && !mentions.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String inReplyTo = text(body, "inReplyTo", 64, false);
        if (inReplyTo != null) {
            identifier(inReplyTo);
        }
        directRooms.validateReplyTarget(room, access, inReplyTo);
        directRooms.validateMentions(room, mentions, false);
        MessageBody.ParsedBotContent content = MessageBody.parseBotContent(
                body.path("text"), body.path("attachments"));

        List<AttachmentService.StagedAttachment> staged = content.hasAttachments()
                ? messageSender.stageAttachments(content.attachmentIds(), content.rolesById(),
                        room, bot, access.epoch())
                : List.of();
        MessageSender.SentMessage sent = commitProactiveBotMessage(
                hostId, room, bot, access, content.text(), staged, mentions, inReplyTo);
        return ResponseEntity.status(201).body(fields(
                "roomId", room,
                "messageId", sent.messageId(),
                "seq", sent.seq().toString()));
    }

    private DirectRoomsController.Access requireSendAccess(String hostId, String botId, String room) {
        var botRow = requireActiveBot(hostId, botId);
        var access = DirectRoomsController.access(db, roomSequence, room, botId, false, true);
        if (access.peer() == null) {
            if (!policy.allowsGroup()) {
                throw BotPolicy.denied();
            }
        } else {
            requireBotDirectPolicy(selfBotInfo(botId, botRow), access.peer());
        }
        return access;
    }

    private DirectRoomsController.Access revalidateStagedSendAccess(String hostId, String botId, String room,
                                                                    DirectRoomsController.Access stagedAccess) {
        var latest = requireSendAccess(hostId, botId, room);
        if (!stagedAccess.epoch().equals(latest.epoch())) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        return latest;
    }

    private MessageSender.SentMessage commitProactiveBotMessage(String hostId, String room, String botId,
                                                                DirectRoomsController.Access stagedAccess,
                                                                String text,
                                                                List<AttachmentService.StagedAttachment> staged,
                                                                List<String> mentions, String inReplyTo) {
        if (staged.isEmpty()) {
            return messageSender.commitMessage(room, botId, "BOT", stagedAccess.epoch(),
                    text, staged, mentions, inReplyTo, null, null, false, stagedAccess.last(), true, null);
        }
        if (transactions == null) {
            var latest = revalidateStagedSendAccess(hostId, botId, room, stagedAccess);
            return messageSender.commitMessage(room, botId, "BOT", latest.epoch(),
                    text, staged, mentions, inReplyTo, null, null, false, latest.last(), true, null);
        }
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        return tx.execute(status -> {
            var latest = revalidateStagedSendAccess(hostId, botId, room, stagedAccess);
            return messageSender.commitMessage(room, botId, "BOT", latest.epoch(),
                    text, staged, mentions, inReplyTo, null, null, false, latest.last(), true, null);
        });
    }

    private static BotPolicy.BotInfo selfBotInfo(String botId, Map<String, Object> botRow) {
        return new BotPolicy.BotInfo(
                botId,
                (String) botRow.get("owner_id"),
                true,
                BotPolicy.SharePolicy.fromDb(botRow.get("share_policy")));
    }

    private void requireBotDirectPolicy(BotPolicy.BotInfo selfBot, String peerId) {
        var pair = ContactsController.Pair.of(selfBot.botId(), peerId);
        boolean hasFriendship = selfBot.isOwner(peerId)
                || ContactsController.isFriend(db, pair);
        policy.requireDirectTrigger(peerId, selfBot, hasFriendship, true);
        var activePeer = db.queryForList("""
                SELECT a.id
                FROM account a
                LEFT JOIN bot b ON b.bot_id=a.id
                WHERE a.id=? AND a.status='ACTIVE'
                  AND (a.account_type='HUMAN' OR (b.bot_id IS NOT NULL AND b.enabled=1 AND b.deleted_at IS NULL))
                """, peerId);
        if (activePeer.isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
    }

    private static List<String> parseMentions(JsonNode body) {
        JsonNode mentions = body.path("mentions");
        if (mentions.isMissingNode()) {
            return List.of();
        }
        if (!mentions.isArray()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var unique = new LinkedHashSet<String>();
        for (JsonNode target : mentions) {
            unique.add(identifier(target.textValue()));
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
