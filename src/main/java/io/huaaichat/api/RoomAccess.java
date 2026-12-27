package io.huaaichat.api;

import java.math.BigInteger;

/**
 * Resolved room access snapshot separating message timeline identity ({@link #roomId})
 * from group governance identity ({@link #governanceRoomId}) and future topic scope ({@link #topicId}).
 */
record RoomAccess(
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
        boolean botAvailable
) {
    boolean isGroupScoped() {
        return "GROUP".equals(roomType);
    }

    RoomAccess withLast(BigInteger effectiveLast) {
        if (effectiveLast.equals(last)) {
            return this;
        }
        return new RoomAccess(roomId, governanceRoomId, roomType, topicId,
                epoch, joinAfter, read, effectiveLast, version, peer, botPeer, botAvailable);
    }
}
