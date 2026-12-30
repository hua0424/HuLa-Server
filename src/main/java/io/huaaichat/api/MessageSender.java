package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.huaaichat.api.ChatApi.*;

/**
 * Reusable room message send core converged by actorId + senderType (decoupled from HumanSession),
 * shared by DirectRoomsController (HUMAN), BotTasks.finish() (BOT, #625), and proactive Bot sends (#614).
 *
 * Exposes two distinct commit semantics:
 * - {@link #commitTransient}: zero-MySQL-write path (plain human text without triggers, proactive Bot text without attachments/triggers).
 *   Checks synchronous MQ publish result; cleans up Redis slot/index (and optional receipt) on failure and throws 503.
 * - {@link #commitInTransaction}: DB-side-effect path (attachments, BotTasks.finish, @Bot triggers).
 *   Preserves short-tx binding, beforeStage hook registration order, rollback cleanup, and post-commit publish.
 */
@Component
@ConditionalOnRole(AichatRole.CORE)
class MessageSender {
    private final JdbcTemplate db;
    private final AttachmentService attachments;
    private final MessageWindow window;
    private final RoomSequence roomSequence;

    @Autowired
    MessageSender(JdbcTemplate db, AttachmentService attachments, MessageWindow window, RoomSequence roomSequence) {
        this.db = db;
        this.attachments = attachments;
        this.window = window;
        this.roomSequence = roomSequence;
    }

    record SentMessage(String messageId, BigInteger seq, String kind, Map<String, Object> body,
                       Map<String, Object> message, String committedAtIso, Timestamp committedAt) {}

    List<AttachmentService.StagedAttachment> stageAttachments(List<String> attachmentIds, String roomId,
                                                              String actorId, BigInteger uploaderMemberEpoch) {
        return stageAttachments(attachmentIds, Map.of(), roomId, actorId, uploaderMemberEpoch);
    }

    List<AttachmentService.StagedAttachment> stageAttachments(List<String> attachmentIds,
                                                              Map<String, String> rolesByAttachmentId,
                                                              String roomId, String actorId,
                                                              BigInteger uploaderMemberEpoch) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return List.of();
        }
        if (attachments == null) {
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
        return attachments.verifyAndStage(attachmentIds, rolesByAttachmentId, roomId, actorId, uploaderMemberEpoch);
    }

    SentMessage commitTransient(SendCommand command) {
        return commitTransient(command, null);
    }

    SentMessage commitTransient(SendCommand command, Runnable onDeliveryFailure) {
        if (!command.stagedAttachments().isEmpty()) {
            throw new IllegalArgumentException("Transient send cannot bind attachments");
        }
        BigInteger seq = allocateSeq(command.roomId(), command.fallbackLastSeq());
        Instant now = Instant.now();
        SentMessage sent = buildMessage(command, seq, List.of(), Timestamp.from(now), HumanSession.time(now));
        window.write(command.roomId(), seq, sent.message(), command.sourceRunId());
        boolean published = command.parentRoomId() == null
                ? window.publish(command.roomId(), sent.message(), command.sourceRunId(), command.hasTasks())
                : window.publish(command.roomId(), command.parentRoomId(), sent.message(), command.sourceRunId(), command.hasTasks());
        if (!published) {
            window.deleteSlot(command.roomId(), seq);
            if (onDeliveryFailure != null) {
                onDeliveryFailure.run();
            }
            throw problem(503, "MESSAGE_DELIVERY_UNAVAILABLE");
        }
        return sent;
    }

    SentMessage commitInTransaction(SendCommand command) {
        return commitInTransaction(command, null);
    }

    SentMessage commitInTransaction(SendCommand command, Consumer<SentMessage> beforeStage) {
        BigInteger seq = allocateSeq(command.roomId(), command.fallbackLastSeq());
        String messageId = id("m_");
        Timestamp committedTs = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        String committedIso = RoomAccessPolicy.time(committedTs);

        List<MessageBody.AttachmentMeta> bound = List.of();
        if (!command.stagedAttachments().isEmpty()) {
            if (attachments == null) {
                throw problem(503, "ATTACHMENT_UNAVAILABLE");
            }
            bound = attachments.bindStaged(command.stagedAttachments(), command.roomId(), command.actorId(),
                    command.uploaderMemberEpoch(), messageId, seq, committedTs);
        }

        SentMessage sent = buildMessage(command, messageId, seq, bound, committedTs, committedIso);
        if (beforeStage != null) {
            beforeStage.accept(sent);
        }
        if (command.parentRoomId() == null) {
            window.stage(command.roomId(), seq, sent.message(), command.sourceRunId(), command.hasTasks());
        } else {
            window.stage(command.roomId(), command.parentRoomId(), seq, sent.message(), command.sourceRunId(), command.hasTasks());
        }
        return sent;
    }

    private SentMessage buildMessage(SendCommand command, BigInteger seq, List<MessageBody.AttachmentMeta> bound,
                                     Timestamp committedTs, String committedIso) {
        return buildMessage(command, id("m_"), seq, bound, committedTs, committedIso);
    }

    private SentMessage buildMessage(SendCommand command, String messageId, BigInteger seq,
                                     List<MessageBody.AttachmentMeta> bound,
                                     Timestamp committedTs, String committedIso) {
        MessageBody.Built built = MessageBody.build(command.text(), bound);
        Map<String, Object> message = fields(
                "messageId", messageId,
                "seq", seq.toString(),
                "senderId", command.actorId(),
                "senderType", command.senderType(),
                "kind", built.kind(),
                "body", built.body(),
                "mentions", command.mentions(),
                "inReplyTo", command.inReplyTo(),
                "committedAt", committedIso);
        if (command.clientMessageId() != null) {
            message.put("clientMessageId", command.clientMessageId());
        }
        return new SentMessage(messageId, seq, built.kind(), built.body(), message, committedIso, committedTs);
    }

    BigInteger allocateSeq(String roomId, BigInteger fallbackLastSeq) {
        return roomSequence == null ? fallbackLastSeq.add(BigInteger.ONE) : roomSequence.nextSeq(roomId);
    }
}
