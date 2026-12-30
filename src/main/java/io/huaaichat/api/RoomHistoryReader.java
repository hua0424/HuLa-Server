package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.huaaichat.api.ChatApi.*;

/**
 * Unified room message history reader serving both human (DirectRoomsController) and Bot
 * (HostBotCapabilityController) queries with authoritative message projection and a unified 7-day online window.
 */
@Component
@ConditionalOnRole(AichatRole.CORE)
class RoomHistoryReader {
    static final Duration HISTORY_WINDOW = Duration.ofDays(7);

    private final JdbcTemplate db;
    private final Outbox outbox;
    private final MessageWindow window;
    private final RoomSequence roomSequence;
    private final RoomAccessPolicy accessPolicy;
    private final Clock clock;

    RoomHistoryReader(JdbcTemplate db, Outbox outbox, MessageWindow window, RoomSequence roomSequence) {
        this(db, outbox, window, roomSequence, null, Clock.systemUTC());
    }

    @Autowired
    RoomHistoryReader(JdbcTemplate db, Outbox outbox, MessageWindow window, RoomSequence roomSequence,
                      RoomAccessPolicy accessPolicy) {
        this(db, outbox, window, roomSequence, accessPolicy, Clock.systemUTC());
    }

    RoomHistoryReader(JdbcTemplate db, Outbox outbox, MessageWindow window, RoomSequence roomSequence,
                      RoomAccessPolicy accessPolicy, Clock clock) {
        this.db = db;
        this.outbox = outbox;
        this.window = window;
        this.roomSequence = roomSequence;
        this.accessPolicy = accessPolicy;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    Instant historyCutoff() {
        return cutoffInstant(clock);
    }

    Timestamp historyCutoffTimestamp() {
        return Timestamp.from(historyCutoff());
    }

    static Instant cutoffInstant(Clock clock) {
        return (clock != null ? clock : Clock.systemUTC()).instant().minus(HISTORY_WINDOW);
    }

    static Timestamp cutoffTimestamp(Clock clock) {
        return Timestamp.from(cutoffInstant(clock));
    }

    BigInteger windowMinSeq(String roomId) {
        return windowMinSeq(db, roomId, historyCutoffTimestamp());
    }

    static BigInteger windowMinSeq(JdbcTemplate db, String roomId, Timestamp cutoff) {
        Object raw = db.queryForObject("""
                SELECT MIN(seq)
                FROM chat_message
                WHERE room_id = ? AND committed_at >= ?
                """, Object.class, roomId, cutoff);
        return raw == null ? null : sequence(raw.toString());
    }

    private RoomAccess access(String roomId, String actor) {
        return accessPolicy != null
                ? accessPolicy.access(roomId, actor, false, false)
                : RoomAccessPolicy.access(db, roomSequence, roomId, actor, false, false);
    }

    record BeforePage(String roomId, RoomAccess access, List<ObjectNode> messages,
                      String historyStartSeq, boolean hasMore, String nextBeforeSeq) {}

    record AfterPage(String roomId, RoomAccess access, List<ObjectNode> messages,
                     boolean hasMore, String nextAfterSeq) {}

    BeforePage pageBefore(String room, String actor, String beforeSeq, int limit) {
        limit(limit, 50);
        String roomId = identifier(room);
        RoomAccess access = access(roomId, actor);
        BigInteger upper = beforeSeq == null || beforeSeq.isEmpty()
                ? access.last()
                : access.last().min(sequence(beforeSeq).subtract(BigInteger.ONE));
        var redisRows = window.read(new MessageWindow.Range(roomId, BigInteger.ZERO, upper, limit + 1));
        boolean coveredToStart = upper.compareTo(BigInteger.ZERO) <= 0
                || isContiguousDownTo(redisRows, upper, BigInteger.ONE);
        boolean fellBackToDb = false;
        List<ObjectNode> combined = redisRows;
        if (redisRows.size() < limit + 1 && !coveredToStart) {
            BigInteger dbBeforeSeq = upper.add(BigInteger.ONE);
            if (dbBeforeSeq.compareTo(BigInteger.ONE) > 0) {
                fellBackToDb = true;
                BigInteger minSeq = windowMinSeq(roomId);
                if (minSeq != null && dbBeforeSeq.compareTo(minSeq) > 0) {
                    var dbRows = loadArchivedBefore(roomId, minSeq, dbBeforeSeq, limit + 1);
                    if (!dbRows.isEmpty()) {
                        combined = mergeNewestFirst(redisRows, dbRows);
                    }
                }
            }
        }
        var paged = page(combined, actor, upper, limit, fellBackToDb);
        String nextBeforeSeq = paged.more() && !paged.messages().isEmpty()
                ? paged.messages().getFirst().path("seq").asText()
                : null;
        return new BeforePage(roomId, access, paged.messages(), paged.start(), paged.more(), nextBeforeSeq);
    }

    AfterPage pageAfter(String room, String actor, String afterSeq, int limit) {
        limit(limit, 50);
        String roomId = identifier(room);
        BigInteger requestedAfter = sequence(afterSeq);
        RoomAccess access = access(roomId, actor);
        if (requestedAfter.compareTo(access.last()) >= 0) {
            return new AfterPage(roomId, access, List.of(), false, null);
        }
        BigInteger minSeq = windowMinSeq(roomId);
        List<ObjectNode> dbRows = List.of();
        if (minSeq != null) {
            BigInteger effectiveMinInclusive = requestedAfter.add(BigInteger.ONE).max(minSeq);
            if (effectiveMinInclusive.compareTo(access.last()) <= 0) {
                dbRows = loadArchivedAfter(roomId, effectiveMinInclusive, access.last(), limit + 1);
            }
        }
        var redisRows = window.read(new MessageWindow.Range(roomId, requestedAfter, access.last(), 0));
        var merged = mergeOldestFirst(redisRows, dbRows, requestedAfter, access.last());
        boolean more = merged.size() > limit;
        int count = Math.min(limit, merged.size());
        var messages = new ArrayList<ObjectNode>(count);
        for (int i = 0; i < count; i++) {
            messages.add(projectForActor(merged.get(i), actor));
        }
        String nextAfterSeq = more && !messages.isEmpty()
                ? messages.getLast().path("seq").asText()
                : null;
        return new AfterPage(roomId, access, messages, more, nextAfterSeq);
    }

    ObjectNode findById(String room, String actor, String messageId) {
        String roomId = identifier(room);
        String msgId = identifier(messageId);
        RoomAccess access = access(roomId, actor);
        if (access.last().compareTo(BigInteger.ZERO) <= 0) {
            return null;
        }
        Instant cutoff = historyCutoff();
        var dbRows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE id=? AND room_id=?
                """, msgId, roomId);
        if (!dbRows.isEmpty()) {
            var row = dbRows.getFirst();
            BigInteger seq = sequence(row.get("seq").toString());
            Instant committedAt = RoomAccessPolicy.toUtcInstant(row.get("committed_at"));
            if (seq.compareTo(BigInteger.ZERO) > 0
                    && seq.compareTo(access.last()) <= 0
                    && (committedAt == null || !committedAt.isBefore(cutoff))) {
                return projectForActor(toMessageNode(row), actor);
            }
            return null;
        }
        var redisRows = window.read(new MessageWindow.Range(roomId, BigInteger.ZERO, access.last(), 0));
        for (var row : redisRows) {
            if (msgId.equals(row.path("messageId").asText())) {
                BigInteger seq = sequence(row.path("seq").asText());
                if (seq.compareTo(BigInteger.ZERO) > 0 && seq.compareTo(access.last()) <= 0) {
                    return projectForActor(row, actor);
                }
            }
        }
        return null;
    }

    private List<ObjectNode> loadArchivedBefore(String room, BigInteger minSeqInclusive,
                                                BigInteger beforeSeqExclusive, int needed) {
        var rows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE room_id=? AND seq<? AND seq>=?
                ORDER BY seq DESC LIMIT ?
                """, room, beforeSeqExclusive, minSeqInclusive, needed);
        var out = new ArrayList<ObjectNode>(rows.size());
        for (var row : rows) {
            out.add(toMessageNode(row));
        }
        return out;
    }

    private List<ObjectNode> loadArchivedAfter(String room, BigInteger minSeqInclusive,
                                               BigInteger upperInclusive, int needed) {
        var rows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE room_id=? AND seq>=? AND seq<=?
                ORDER BY seq ASC LIMIT ?
                """, room, minSeqInclusive, upperInclusive, needed);
        var out = new ArrayList<ObjectNode>(rows.size());
        for (var row : rows) {
            out.add(toMessageNode(row));
        }
        return out;
    }

    ObjectNode toMessageNode(Map<String, Object> row) {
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
        node.put("committedAt", RoomAccessPolicy.time(row.get("committed_at")));
        String clientMsgId = (String) row.get("client_message_id");
        if (clientMsgId != null) node.put("clientMessageId", clientMsgId);
        return node;
    }

    static ObjectNode projectForActor(ObjectNode row, String actor) {
        if (!actor.equals(row.path("senderId").asText())) row.remove("clientMessageId");
        JsonNode body = row.path("body");
        JsonNode sanitized = MessageBody.sanitizeForOutput(row.path("kind").asText(), body, null);
        if (sanitized != body) {
            row.set("body", sanitized);
        }
        if (!row.has("mentions") || row.get("mentions").isNull()) {
            row.putArray("mentions");
        }
        return row;
    }

    static DirectRoomsController.Page page(List<ObjectNode> rows, String actor, BigInteger upper, int limit,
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
            messages.add(projectForActor(row, actor));
        }
        Collections.reverse(messages);
        // Hard red line: conservatively output historyStartSeq = null on any cross-layer DB fallback or seq gap.
        String effectiveStart = (fellBackToDb || hasGap) ? null : start;
        return new DirectRoomsController.Page(messages, effectiveStart, more);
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

    private static List<ObjectNode> mergeOldestFirst(List<ObjectNode> redisRows, List<ObjectNode> dbRows,
                                                     BigInteger effectiveAfter, BigInteger upperInclusive) {
        var bySeq = new TreeMap<BigInteger, ObjectNode>();
        var seenIds = new HashSet<String>();
        for (var row : redisRows) {
            BigInteger seq = sequence(row.path("seq").asText());
            if (seq.compareTo(effectiveAfter) <= 0 || seq.compareTo(upperInclusive) > 0) continue;
            String messageId = row.path("messageId").asText();
            if (seenIds.add(messageId)) {
                bySeq.put(seq, row);
            }
        }
        for (var row : dbRows) {
            BigInteger seq = sequence(row.path("seq").asText());
            if (seq.compareTo(effectiveAfter) <= 0 || seq.compareTo(upperInclusive) > 0) continue;
            String messageId = row.path("messageId").asText();
            if (!bySeq.containsKey(seq) && seenIds.add(messageId)) {
                bySeq.put(seq, row);
            }
        }
        return new ArrayList<>(bySeq.values());
    }
}
