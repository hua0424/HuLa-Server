package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.attachment.ObjectStoragePort;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
class AttachmentsController {
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final ObjectStoragePort storage;
    private final AttachmentService attachments;
    private final BotPolicy policy;

    @Autowired
    private Hosts hosts;

    @Autowired
    private BotTasks tasks;

    AttachmentsController(JdbcTemplate db, HumanSession sessions, ObjectStoragePort storage,
                          String ttlSeconds, BotPolicy policy) {
        this(db, sessions, storage, new AttachmentService(db, storage, ttlSeconds,
                AttachmentService.DEFAULT_PRESIGN_PUT_SECONDS, AttachmentService.DEFAULT_PRESIGN_GET_SECONDS), policy);
    }

    @Autowired
    AttachmentsController(JdbcTemplate db, HumanSession sessions, ObjectStoragePort storage,
                          AttachmentService attachments, BotPolicy policy) {
        this.db = db;
        this.sessions = sessions;
        this.storage = storage;
        this.attachments = attachments;
        this.policy = policy;
    }

    @PostMapping("/rooms/{room}/attachments/presign")
    ResponseEntity<?> presign(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        String roomId = identifier(room);
        var access = DirectRoomsController.access(db, roomId, actor, false, true);
        if (access.botPeer()) requireDirectBotUpload(actor, access);
        return presignForActor(actor, roomId, access.epoch(), input);
    }

    @PostMapping("/host/bots/{botId}/rooms/{roomId}/attachments/presign")
    ResponseEntity<?> hostPresign(@PathVariable String botId, @PathVariable String roomId,
                                  @RequestBody JsonNode input, HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        String bot = identifier(botId);
        String room = identifier(roomId);
        // Intentionally checks only host ownership, active/enabled bot, active room membership,
        // and non-dissolved room; skips group mute and direct user_block (enforced at send/finish).
        var rows = db.queryForList("""
                SELECT bm.member_epoch
                FROM bot b
                JOIN account a ON a.id = b.bot_id AND a.status = 'ACTIVE'
                JOIN room r ON r.id = ? AND r.dissolved_at IS NULL
                JOIN room_member bm ON bm.room_id = r.id AND bm.user_id = b.bot_id AND bm.active = 1
                WHERE b.bot_id = ?
                  AND b.host_id = ?
                  AND b.enabled = 1
                  AND b.deleted_at IS NULL
                """, room, bot, hostId);
        if (rows.isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        Object rawEpoch = rows.getFirst().get("member_epoch");
        BigInteger memberEpoch = rawEpoch == null ? BigInteger.ZERO : sequence(rawEpoch.toString());
        return presignForActor(bot, room, memberEpoch, input);
    }

    private ResponseEntity<?> presignForActor(String actorId, String roomId, BigInteger memberEpoch, JsonNode input) {
        if (input == null || !input.isObject()) throw problem(400, "INVALID_ARGUMENT");
        String fileName = text(input, "fileName", 255, true);
        String contentType = input.path("contentType").isMissingNode()
                ? null : text(input, "contentType", 128, true);
        JsonNode byteSizeNode = input.path("byteSize");
        if (!byteSizeNode.isIntegralNumber()) throw problem(400, "INVALID_ARGUMENT");
        long byteSize = byteSizeNode.longValue();
        var result = attachments.presign(actorId, roomId, memberEpoch, fileName, contentType, byteSize);
        return ResponseEntity.status(201).body(result.toResponse());
    }

    private void requireDirectBotUpload(String actor, DirectRoomsController.Access access) {
        if (!policy.allowsDirect(false)) throw BotPolicy.denied();
        if (!access.botAvailable()) throw problem(404, "USER_NOT_FOUND");
        var botRow = db.queryForList("""
                SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?
                """, access.peer()).stream().findFirst().orElseGet(Map::of);
        var botInfo = BotPolicy.BotInfo.fromRow(botRow);
        boolean hasFriendship = botInfo.isOwner(actor)
                || ContactsController.isFriend(db, ContactsController.Pair.of(actor, access.peer()));
        policy.requireDirectTrigger(actor, botInfo, hasFriendship, false);
    }

    void reclaimOrphan(String attachment) {
        if (!registered(db, attachment)) {
            try {
                storage.deleteObject(ATTACHMENTS, attachment);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    static boolean registered(JdbcTemplate db, String attachment) {
        return !db.queryForList("""
                SELECT id FROM attachment WHERE object_key=?
                  AND (state IN ('UPLOADED','BOUND') OR (state='PENDING' AND upload_by>UTC_TIMESTAMP(3)))
                """, ATTACHMENTS.key(attachment)).isEmpty();
    }

    ResponseEntity<Void> content(String attachment, HttpServletRequest request) {
        return content(attachment, request.getParameter("disposition"), request);
    }

    @RequestMapping(path = "/attachments/{attachment}/content", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<Void> content(@PathVariable String attachment,
                                 @RequestParam(required = false) String disposition,
                                 HttpServletRequest request) {
        request.setAttribute("attachmentContent", true);
        String actor = sessions.require(request).userId();
        return contentForActor(actor, null, attachment, disposition, request);
    }

    ResponseEntity<Void> contentForActor(String actorId, String expectedRoomId, String attachment,
                                         String disposition, HttpServletRequest request) {
        request.setAttribute("attachmentContent", true);
        String attachmentId = identifier(attachment);
        var row = db.queryForList("SELECT * FROM attachment WHERE id=?", attachmentId)
                .stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
        String state = (String) row.get("state");
        Object messageSeq = row.get("message_seq");
        if ((!"BOUND".equals(state) && !"DELETED".equals(state)) || messageSeq == null) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        String room = (String) row.get("room_id");
        if (expectedRoomId != null && !expectedRoomId.equals(room)) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        DirectRoomsController.Access access;
        try {
            access = DirectRoomsController.access(db, room, actorId, false, false);
        } catch (Problem failure) {
            if (failure.status == 404) throw problem(404, "ATTACHMENT_NOT_FOUND");
            throw failure;
        }
        if (sequence(messageSeq.toString()).compareTo(access.joinAfter()) <= 0) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        if (expired(db, row)) throw problem(410, "ATTACHMENT_EXPIRED");
        if (!"BOUND".equals(state)) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        return deliverContent(attachmentId, request, row, disposition);
    }

    ResponseEntity<Void> hostContent(String delivery, String attachment, HttpServletRequest request) {
        return hostContent(delivery, attachment, request.getParameter("disposition"), request);
    }

    @RequestMapping(path = "/host/deliveries/{delivery}/attachments/{attachment}/content",
            method = {RequestMethod.GET, RequestMethod.HEAD})
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ResponseEntity<Void> hostContent(@PathVariable String delivery,
                                     @PathVariable String attachment,
                                     @RequestParam(required = false) String disposition,
                                     HttpServletRequest request) {
        request.setAttribute("attachmentContent", true);
        String actor = hosts.require(request).actor();
        var task = tasks.findDelivery(identifier(delivery));
        if (!actor.equals(task.get("host_id")) || !tasks.canReadInput(task)) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        String attachmentId = identifier(attachment);
        var row = db.queryForList("""
                SELECT a.*
                FROM attachment a
                JOIN room_member bm
                  ON bm.room_id = a.room_id
                 AND bm.user_id = ?
                 AND bm.active = 1
                 AND bm.member_epoch = ?
                WHERE a.id = ?
                  AND a.room_id = ?
                  AND a.state = 'BOUND'
                  AND a.message_seq IS NOT NULL
                  AND a.message_seq > bm.join_after_seq
                  AND a.message_seq <= ?
                """, task.get("target_bot_id"), task.get("target_member_epoch"),
                attachmentId, task.get("room_id"), task.get("message_seq"))
                .stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
        if (expired(db, row)) throw problem(410, "ATTACHMENT_EXPIRED");
        return deliverContent(attachmentId, request, row, disposition);
    }

    private ResponseEntity<Void> deliverContent(String attachmentId, HttpServletRequest request,
                                                Map<String, Object> row, String disposition) {
        String fileName = (String) row.get("file_name");
        String contentType = (String) row.get("content_type");
        if ("HEAD".equals(request.getMethod())) {
            // HEAD returns 200 directly after auth & expiry check without 302 or any OSS call.
            long size = ((Number) row.get("byte_size")).longValue();
            return ResponseEntity.ok()
                    .header("Cache-Control", "private, no-store")
                    .header("X-Content-Type-Options", "nosniff")
                    .header("Content-Type", AttachmentService.responseContentTypeForHead(contentType))
                    .contentLength(size)
                    .build();
        }
        boolean forceAttachment = "attachment".equalsIgnoreCase(disposition);
        String presignedUrl = attachments.presignDownloadUrl(attachmentId, fileName, contentType, forceAttachment);
        return ResponseEntity.status(302)
                .header("Cache-Control", "private, no-store")
                .header("Location", presignedUrl)
                .build();
    }

    private static boolean expired(JdbcTemplate db, Map<String, Object> row) {
        Object expiresAt = row.get("expires_at");
        if (expiresAt == null) return true;
        Instant now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class).toInstant();
        Instant expiry = DirectRoomsController.toUtcInstant(expiresAt);
        return expiry == null || !now.isBefore(expiry);
    }
}
