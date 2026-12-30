package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static io.huaaichat.api.ChatApi.problem;
import static io.huaaichat.api.ChatApi.sequence;
import static io.huaaichat.api.ChatApi.text;

/**
 * Deep module centralizing room access authorization, directional direct-bot policies,
 * common DB time/boolean conversion utilities, and the governance/timeline seam for future topics.
 */
@Component
@ConditionalOnRole(AichatRole.CORE)
class RoomAccessPolicy {
    private final JdbcTemplate db;
    private final RoomSequence roomSequence;
    private final BotPolicy policy;

    @Autowired
    RoomAccessPolicy(JdbcTemplate db, RoomSequence roomSequence, BotPolicy policy) {
        this.db = db;
        this.roomSequence = roomSequence;
        this.policy = policy;
    }

    RoomAccess access(String room, String actor, boolean lock, boolean sending) {
        return access(db, roomSequence, room, actor, lock, sending);
    }

    static RoomAccess access(JdbcTemplate db, String room, String actor, boolean lock, boolean sending) {
        return access(db, null, room, actor, lock, sending);
    }

    static RoomAccess access(JdbcTemplate db, RoomSequence roomSequence,
                             String room, String actor, boolean lock, boolean sending) {
        if (lock && db.queryForList("SELECT id FROM room WHERE id=? AND dissolved_at IS NULL FOR UPDATE", room).isEmpty()) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
        RoomAccess raw = db.query("""
                SELECT r.room_type,r.parent_room_id,r.all_muted,r.last_seq,r.membership_version,
                  parent.room_type AS parent_room_type,parent.all_muted AS parent_all_muted,
                  m.role,m.speak_muted_until,m.member_epoch,m.join_after_seq,m.read_seq,
                  pm.role AS parent_role,pm.speak_muted_until AS parent_speak_muted_until,
                  UTC_TIMESTAMP(3) AS db_now,
                  peer.user_id AS direct_peer,peer_account.account_type='BOT' AS bot_peer,
                  (peer_account.status='ACTIVE' AND EXISTS (SELECT 1 FROM bot i
                   WHERE i.bot_id=peer.user_id AND i.enabled=1 AND i.deleted_at IS NULL)) AS bot_available,
                  EXISTS (SELECT 1 FROM user_block b WHERE
                   (b.blocker_id=m.user_id AND b.blocked_id=peer.user_id) OR
                   (b.blocked_id=m.user_id AND b.blocker_id=peer.user_id)) AS blocked
                FROM room r JOIN room_member m ON m.room_id=r.id AND m.user_id=? AND m.active=1
                LEFT JOIN room parent ON r.room_type='TOPIC' AND parent.id=r.parent_room_id AND parent.dissolved_at IS NULL
                LEFT JOIN room_member pm ON r.room_type='TOPIC' AND parent.room_type='GROUP'
                  AND pm.room_id=parent.id AND pm.user_id=m.user_id AND pm.active=1
                LEFT JOIN room_member peer ON (
                  (r.room_type='DIRECT' AND peer.room_id=r.id)
                  OR (r.room_type='TOPIC' AND parent.room_type='DIRECT' AND peer.room_id=parent.id)
                ) AND peer.user_id<>m.user_id AND peer.active=1
                LEFT JOIN account peer_account ON peer_account.id=peer.user_id
                WHERE r.id=? AND r.dissolved_at IS NULL AND (
                  r.room_type='GROUP'
                  OR (r.room_type='DIRECT' AND peer.user_id IS NOT NULL)
                  OR (r.room_type='TOPIC' AND parent.id IS NOT NULL AND (
                    (parent.room_type='GROUP' AND pm.user_id IS NOT NULL)
                    OR (parent.room_type='DIRECT' AND peer.user_id IS NOT NULL)
                  ))
                )
                """, (rs, index) -> {
            if (rs.getBoolean("blocked")) throw sending ? problem(403, "USER_BLOCKED") : problem(404, "ROOM_FORBIDDEN");
            String roomType = rs.getString("room_type");
            boolean isTopic = "TOPIC".equals(roomType);
            String parentRoomId = isTopic ? rs.getString("parent_room_id") : null;
            String parentRoomType = isTopic ? rs.getString("parent_room_type") : null;
            String governanceRoomId = isTopic && parentRoomId != null ? parentRoomId : room;
            String effectiveRoomType = isTopic ? parentRoomType : roomType;
            if (sending) {
                Instant dbNow = toUtcInstant(rs.getObject("db_now"));
                String speakRole = isTopic && "GROUP".equals(parentRoomType)
                        ? rs.getString("parent_role") : rs.getString("role");
                boolean speakAllMuted = isTopic && "GROUP".equals(parentRoomType)
                        ? rs.getBoolean("parent_all_muted") : rs.getBoolean("all_muted");
                Instant speakMutedUntil = toUtcInstant(isTopic && "GROUP".equals(parentRoomType)
                        ? rs.getObject("parent_speak_muted_until") : rs.getObject("speak_muted_until"));
                GroupPolicy.requireCanSpeak(
                        effectiveRoomType,
                        speakRole,
                        speakAllMuted,
                        speakMutedUntil,
                        dbNow != null ? dbNow : Instant.now());
            }
            return new RoomAccess(
                    room,
                    governanceRoomId,
                    roomType,
                    parentRoomType,
                    isTopic ? room : null,
                    new BigInteger(rs.getString("member_epoch")),
                    new BigInteger(rs.getString("join_after_seq")),
                    new BigInteger(rs.getString("read_seq")),
                    new BigInteger(rs.getString("last_seq")),
                    rs.getString("membership_version"),
                    rs.getString("direct_peer"),
                    rs.getBoolean("bot_peer"),
                    rs.getBoolean("bot_available"));
        }, actor, room)
                .stream().findFirst().orElseThrow(() -> problem(404, "ROOM_FORBIDDEN"));
        if (roomSequence == null) {
            return raw;
        }
        return raw.withLast(roomSequence.effectiveLastSeq(room, raw.last()));
    }

    /**
     * Human -> Bot direct chat policy check.
     * Strictly checks platform BotMode {@code allowsDirect(textOnly)} (403) BEFORE {@code botAvailable} (404),
     * preserving attachment upload 403/404 ordering under DIRECT_ONLY + disabled Bot.
     */
    ChatApi.Problem checkHumanDirectBot(String actor, RoomAccess access, boolean textOnly,
                                        Map<String, Object> preloadedBotRow) {
        if (!policy.allowsDirect(textOnly)) {
            return BotPolicy.denied();
        }
        if (!access.botAvailable()) {
            return problem(404, "USER_NOT_FOUND");
        }
        Map<String, Object> botRow = preloadedBotRow != null ? preloadedBotRow : loadBotRow(access.peer());
        var directBot = BotPolicy.BotInfo.fromRow(botRow);
        boolean hasFriendship = directBot.isOwner(actor)
                || ContactsController.isFriend(db, ContactsController.Pair.of(actor, access.peer()));
        return policy.checkDirectTrigger(actor, directBot, hasFriendship, textOnly);
    }

    void requireHumanDirectBot(String actor, RoomAccess access, boolean textOnly) {
        ChatApi.Problem denied = checkHumanDirectBot(actor, access, textOnly, null);
        if (denied != null) {
            throw denied;
        }
    }

    /**
     * Bot -> Peer proactive direct chat policy check (#628 / #629).
     * Active BOT peers are denied with 403 BOT_POLICY_DENIED; missing or inactive peers return 404 ROOM_FORBIDDEN.
     */
    void requireBotProactiveDirect(BotPolicy.BotInfo selfBot, String peerId) {
        var pair = ContactsController.Pair.of(selfBot.botId(), peerId);
        var peerRows = db.queryForList("""
                SELECT a.account_type,a.status
                FROM account a
                WHERE a.id=?
                """, peerId);
        if (!peerRows.isEmpty()) {
            var peer = peerRows.getFirst();
            if ("ACTIVE".equals(peer.get("status")) && "BOT".equals(peer.get("account_type"))) {
                throw BotPolicy.denied();
            }
        }
        boolean hasFriendship = selfBot.isOwner(peerId)
                || ContactsController.isFriend(db, pair);
        policy.requireDirectTrigger(peerId, selfBot, hasFriendship, true);
        if (peerRows.isEmpty()
                || !"ACTIVE".equals(peerRows.getFirst().get("status"))
                || !"HUMAN".equals(peerRows.getFirst().get("account_type"))) {
            throw problem(404, "ROOM_FORBIDDEN");
        }
    }

    private Map<String, Object> loadBotRow(String botId) {
        return db.queryForList("""
                SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?
                """, botId).stream().findFirst().orElseGet(Map::of);
    }

    static void requireEpoch(JsonNode input, RoomAccess access) {
        if (!access.epoch().equals(sequence(text(input, "memberEpoch", 20, true)))) {
            throw problem(409, "MEMBER_EPOCH_STALE");
        }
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
}
