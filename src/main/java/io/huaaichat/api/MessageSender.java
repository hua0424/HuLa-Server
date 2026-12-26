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

import static io.huaaichat.api.ChatApi.*;

/**
 * Reusable room message send core converged by actorId + senderType (decoupled from HumanSession),
 * shared by DirectRoomsController (HUMAN), BotTasks.finish() (BOT, #625), and proactive Bot sends (#614).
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

    SentMessage commitMessage(String roomId, String actorId, String senderType, BigInteger uploaderMemberEpoch,
                              String text, List<AttachmentService.StagedAttachment> stagedAttachments,
                              List<String> mentions, String inReplyTo, String clientMessageId,
                              String sourceRunId, boolean hasTasks, BigInteger fallbackLastSeq,
                              boolean stageInTransaction) {
        return commitMessage(roomId, actorId, senderType, uploaderMemberEpoch, text, stagedAttachments,
                mentions, inReplyTo, clientMessageId, sourceRunId, hasTasks, fallbackLastSeq,
                stageInTransaction, null);
    }

    SentMessage commitMessage(String roomId, String actorId, String senderType, BigInteger uploaderMemberEpoch,
                              String text, List<AttachmentService.StagedAttachment> stagedAttachments,
                              List<String> mentions, String inReplyTo, String clientMessageId,
                              String sourceRunId, boolean hasTasks, BigInteger fallbackLastSeq,
                              boolean stageInTransaction, java.util.function.Consumer<SentMessage> beforeStage) {
        BigInteger seq = allocateSeq(roomId, fallbackLastSeq);
        String messageId = id("m_");
        Timestamp committedTs;
        String committedIso;
        if (stageInTransaction) {
            committedTs = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
            committedIso = DirectRoomsController.time(committedTs);
        } else {
            Instant now = Instant.now();
            committedTs = Timestamp.from(now);
            committedIso = HumanSession.time(now);
        }

        List<MessageBody.AttachmentMeta> bound = List.of();
        if (stagedAttachments != null && !stagedAttachments.isEmpty()) {
            if (attachments == null) {
                throw problem(503, "ATTACHMENT_UNAVAILABLE");
            }
            bound = attachments.bindStaged(stagedAttachments, roomId, actorId, uploaderMemberEpoch,
                    messageId, seq, committedTs);
        }

        MessageBody.Built built = MessageBody.build(text, bound);
        Map<String, Object> message = fields(
                "messageId", messageId,
                "seq", seq.toString(),
                "senderId", actorId,
                "senderType", senderType,
                "kind", built.kind(),
                "body", built.body(),
                "mentions", mentions == null ? List.of() : mentions,
                "inReplyTo", inReplyTo,
                "committedAt", committedIso);
        if (clientMessageId != null) {
            message.put("clientMessageId", clientMessageId);
        }

        var sent = new SentMessage(messageId, seq, built.kind(), built.body(), message, committedIso, committedTs);
        if (beforeStage != null) {
            beforeStage.accept(sent);
        }
        if (stageInTransaction) {
            window.stage(roomId, seq, message, sourceRunId, hasTasks);
        }
        return sent;
    }

    BigInteger allocateSeq(String roomId, BigInteger fallbackLastSeq) {
        return roomSequence == null ? fallbackLastSeq.add(BigInteger.ONE) : roomSequence.nextSeq(roomId);
    }
}
