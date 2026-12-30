package io.huaaichat.api;

import java.math.BigInteger;
import java.util.List;

/**
 * Immutable command for sending a room message through {@link MessageSender}.
 */
record SendCommand(
        String roomId,
        String parentRoomId,
        String actorId,
        String senderType,
        BigInteger uploaderMemberEpoch,
        String text,
        List<AttachmentService.StagedAttachment> stagedAttachments,
        List<String> mentions,
        String inReplyTo,
        String clientMessageId,
        String sourceRunId,
        boolean hasTasks,
        BigInteger fallbackLastSeq
) {
    SendCommand {
        stagedAttachments = stagedAttachments == null ? List.of() : List.copyOf(stagedAttachments);
        mentions = mentions == null ? List.of() : List.copyOf(mentions);
    }

    static SendCommand transientText(String roomId, String actorId, String senderType,
                                     BigInteger uploaderMemberEpoch, String text,
                                     List<String> mentions, String inReplyTo,
                                     String clientMessageId, BigInteger fallbackLastSeq) {
        return transientText(roomId, null, actorId, senderType, uploaderMemberEpoch, text,
                mentions, inReplyTo, clientMessageId, fallbackLastSeq);
    }

    static SendCommand transientText(String roomId, String parentRoomId, String actorId, String senderType,
                                     BigInteger uploaderMemberEpoch, String text,
                                     List<String> mentions, String inReplyTo,
                                     String clientMessageId, BigInteger fallbackLastSeq) {
        return new SendCommand(roomId, parentRoomId, actorId, senderType, uploaderMemberEpoch, text,
                List.of(), mentions, inReplyTo, clientMessageId, null, false, fallbackLastSeq);
    }

    static SendCommand transactional(String roomId, String actorId, String senderType,
                                     BigInteger uploaderMemberEpoch, String text,
                                     List<AttachmentService.StagedAttachment> stagedAttachments,
                                     List<String> mentions, String inReplyTo,
                                     String clientMessageId, String sourceRunId,
                                     boolean hasTasks, BigInteger fallbackLastSeq) {
        return transactional(roomId, null, actorId, senderType, uploaderMemberEpoch, text,
                stagedAttachments, mentions, inReplyTo, clientMessageId, sourceRunId, hasTasks, fallbackLastSeq);
    }

    static SendCommand transactional(String roomId, String parentRoomId, String actorId, String senderType,
                                     BigInteger uploaderMemberEpoch, String text,
                                     List<AttachmentService.StagedAttachment> stagedAttachments,
                                     List<String> mentions, String inReplyTo,
                                     String clientMessageId, String sourceRunId,
                                     boolean hasTasks, BigInteger fallbackLastSeq) {
        return new SendCommand(roomId, parentRoomId, actorId, senderType, uploaderMemberEpoch, text,
                stagedAttachments, mentions, inReplyTo, clientMessageId, sourceRunId, hasTasks, fallbackLastSeq);
    }
}
