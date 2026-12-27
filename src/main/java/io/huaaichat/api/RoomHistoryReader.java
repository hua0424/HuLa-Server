package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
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
 * (HostBotCapabilityController) queries with authoritative message projection.
 */
@Component
@ConditionalOnRole(AichatRole.CORE)
class RoomHistoryReader {
    private final JdbcTemplate db;
    private final Outbox outbox;
    private final MessageWindow window;
    private final RoomSequence roomSequence;
    private final RoomAccessPolicy accessPolicy;

    RoomHistoryReader(JdbcTemplate db, Outbox outbox, MessageWindow window, RoomSequence roomSequence) {
        this(db, outbox, window, roomSequence, null);
    }

    @Autowired
    RoomHistoryReader(JdbcTemplate db, Outbox outbox, MessageWindow window, RoomSequence roomSequence,
                      RoomAccessPolicy accessPolicy) {
        this.db = db;
        this.outbox = outbox;
        this.window = window;
        this.roomSequence = roomSequence;
        this.accessPolicy = accessPolicy;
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
        var redisRows = window.read(new MessageWindow.Range(roomId, access.joinAfter(), upper, limit + 1));
        boolean coveredToJoinAfter = upper.compareTo(access.joinAfter()) <= 0
                || isContiguousDownTo(redisRows, upper, access.joinAfter().add(BigInteger.ONE));
        boolean fellBackToDb = false;
        List<ObjectNode> combined = redisRows;
        if (redisRows.size() < limit + 1 && !coveredToJoinAfter) {
            BigInteger dbBeforeSeq = upper.add(BigInteger.ONE);
            if (dbBeforeSeq.compareTo(access.joinAfter().add(BigInteger.ONE)) > 0) {
                fellBackToDb = true;
                var dbRows = loadArchivedBefore(roomId, access.joinAfter(), dbBeforeSeq, limit + 1);
                if (!dbRows.isEmpty()) {
                    combined = mergeNewestFirst(redisRows, dbRows);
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
        BigInteger effectiveAfter = requestedAfter.max(access.joinAfter());
        if (effectiveAfter.compareTo(access.last()) >= 0) {
            return new AfterPage(roomId, access, List.of(), false, null);
        }
        var dbRows = loadArchivedAfter(roomId, effectiveAfter, access.last(), limit + 1);
        var redisRows = window.read(new MessageWindow.Range(roomId, effectiveAfter, access.last(), 0));
        var merged = mergeOldestFirst(redisRows, dbRows, effectiveAfter, access.last());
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
        if (access.last().compareTo(access.joinAfter()) <= 0) {
            return null;
        }
        var dbRows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE id=? AND room_id=?
                """, msgId, roomId);
        if (!dbRows.isEmpty()) {
            var row = dbRows.getFirst();
            BigInteger seq = sequence(row.get("seq").toString());
            if (seq.compareTo(access.joinAfter()) > 0 && seq.compareTo(access.last()) <= 0) {
                return projectForActor(toMessageNode(row), actor);
            }
            return null;
        }
        var redisRows = window.read(new MessageWindow.Range(roomId, access.joinAfter(), access.last(), 0));
        for (var row : redisRows) {
            if (msgId.equals(row.path("messageId").asText())) {
                BigInteger seq = sequence(row.path("seq").asText());
                if (seq.compareTo(access.joinAfter()) > 0 && seq.compareTo(access.last()) <= 0) {
                    return projectForActor(row, actor);
                }
            }
        }
        return null;
    }

    private List<ObjectNode> loadArchivedBefore(String room, BigInteger joinAfter,
                                                BigInteger beforeSeq, int needed) {
        var rows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE room_id=? AND seq<? AND seq>?
                ORDER BY seq DESC LIMIT ?
                """, room, beforeSeq, joinAfter, needed);
        var out = new ArrayList<ObjectNode>(rows.size());
        for (var row : rows) {
            out.add(toMessageNode(row));
        }
        return out;
    }

    private List<ObjectNode> loadArchivedAfter(String room, BigInteger effectiveAfter,
                                               BigInteger upperInclusive, int needed) {
        var rows = db.queryForList("""
                SELECT id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,
                  in_reply_to,source_run_id,client_message_id,committed_at
                FROM chat_message
                WHERE room_id=? AND seq>? AND seq<=?
                ORDER BY seq ASC LIMIT ?
                """, room, effectiveAfter, upperInclusive, needed);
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
