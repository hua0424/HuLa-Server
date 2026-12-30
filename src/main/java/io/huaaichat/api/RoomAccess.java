package io.huaaichat.api;

import java.math.BigInteger;

/**
 * Resolved room access snapshot separating message timeline identity ({@link #roomId})
 * from group governance identity ({@link #governanceRoomId}) and topic scope ({@link #topicId}).
 */
record RoomAccess(
        String roomId,
        String governanceRoomId,
        String roomType,
        String parentRoomType,
        String topicId,
        BigInteger epoch,
        BigInteger joinAfter,
        BigInteger read,
        BigInteger last,
        String version,
        String peer,
        boolean botPeer,
        boolean botAvailable
) {
    RoomAccess(
            String roomId,
            String governanceRoomId,
            String roomType,
            String topicId,
            BigInteger epoch,
            BigInteger joinAfter,
            BigInteger read,
            BigInteger last,
            String version,
            String peer,
            boolean botPeer,
            boolean botAvailable) {
        this(roomId, governanceRoomId, roomType, null, topicId,
                epoch, joinAfter, read, last, version, peer, botPeer, botAvailable);
    }

    boolean isTopic() {
        return "TOPIC".equals(roomType);
    }

    String effectiveRoomType() {
        return isTopic() ? parentRoomType : roomType;
    }

    boolean isGroupScoped() {
        return "GROUP".equals(effectiveRoomType());
    }

    RoomAccess withLast(BigInteger effectiveLast) {
        if (effectiveLast.equals(last)) {
            return this;
        }
        return new RoomAccess(roomId, governanceRoomId, roomType, parentRoomType, topicId,
                epoch, joinAfter, read, effectiveLast, version, peer, botPeer, botAvailable);
    }
}
