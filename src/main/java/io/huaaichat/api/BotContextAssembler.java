package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class BotContextAssembler {
    static final int MAX_HISTORY_ROWS = 500;
    private static final int DB_PAGE_SIZE = 100;
    private static final int NAME_BATCH_SIZE = 200;

    private final JdbcTemplate db;
    private final Hosts hosts;
    private final BotTasks tasks;
    private final MessageWindow window;
    private final SystemConfigStore configStore;
    private final ObjectMapper json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    BotContextAssembler(JdbcTemplate db, Hosts hosts, BotTasks tasks,
                        MessageWindow window, SystemConfigStore configStore, ObjectMapper json) {
        this(db, hosts, tasks, window, configStore, json, Clock.systemUTC());
    }

    BotContextAssembler(JdbcTemplate db, Hosts hosts, BotTasks tasks,
                        MessageWindow window, SystemConfigStore configStore, ObjectMapper json, Clock clock) {
        this.db = db;
        this.hosts = hosts;
        this.tasks = tasks;
        this.window = window;
        this.configStore = configStore;
        this.json = json;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @GetMapping("/api/v2/host/deliveries/{delivery}/context")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> context(@PathVariable String delivery,
                                @RequestParam(defaultValue = "0") String afterSeq,
                                HttpServletRequest request) {
        String hostId = hosts.require(request).actor();
        BigInteger requestedAfterSeq = sequence(afterSeq);
        String deliveryId = identifier(delivery);

        var task = tasks.findDelivery(deliveryId);
        if (!hostId.equals(task.get("host_id")) || !tasks.canReadInput(task)) {
            throw problem(404, "DELIVERY_NOT_FOUND");
        }

        String roomId = (String) task.get("room_id");
        String botId = (String) task.get("target_bot_id");
        String triggerSenderId = (String) task.get("trigger_user_id");
        String triggerMessageId = (String) task.get("message_id");
        BigInteger triggerSeq = sequence(task.get("message_seq").toString());
        BigInteger targetMemberEpoch = sequence(task.get("target_member_epoch").toString());

        var roomRows = db.queryForList("""
                SELECT r.room_type, r.name AS room_name, r.parent_room_id, parent.room_type AS parent_room_type
                FROM room r
                LEFT JOIN room parent ON r.room_type = 'TOPIC' AND parent.id = r.parent_room_id AND parent.dissolved_at IS NULL
                JOIN room_member bm
                  ON bm.room_id = r.id
                 AND bm.user_id = ?
                 AND bm.active = 1
                 AND bm.member_epoch = ?
                WHERE r.id = ? AND r.dissolved_at IS NULL
                  AND (r.room_type <> 'TOPIC' OR parent.id IS NOT NULL)
                """, botId, targetMemberEpoch, roomId);
        if (roomRows.isEmpty()) {
            throw problem(404, "DELIVERY_NOT_FOUND");
        }
        var roomRow = roomRows.getFirst();
        String roomType = (String) roomRow.get("room_type");
        boolean isTopic = "TOPIC".equals(roomType);
        String parentRoomId = isTopic ? (String) roomRow.get("parent_room_id") : null;
        String parentRoomType = isTopic ? (String) roomRow.get("parent_room_type") : null;
        boolean effectiveGroup = "GROUP".equals(roomType) || (isTopic && "GROUP".equals(parentRoomType));
        String governanceRoomId = isTopic && parentRoomId != null ? parentRoomId : roomId;
        String roomName = (String) roomRow.get("room_name");

        Timestamp cutoff = RoomHistoryReader.cutoffTimestamp(clock);
        BigInteger effectiveAfterSeq = requestedAfterSeq;

        String promptTemplate = configStore.promptTemplate(effectiveGroup);
        int maxChars = configStore.maxContextChars();
        int replyInlineMaxBytes = configStore.replyInlineMaxBytes();

        List<ObjectNode> contextNodes;
        ObjectNode quotedNode = null;

        if (effectiveGroup) {
            List<ObjectNode> redisAll = window.read(new MessageWindow.Range(roomId, BigInteger.ZERO, triggerSeq, 0));
            String inReplyTo = resolveTriggerInReplyTo(roomId, triggerMessageId, triggerSeq, redisAll);
            boolean includeSelf = requestedAfterSeq.equals(BigInteger.ZERO);
            BigInteger windowMinSeq = RoomHistoryReader.windowMinSeq(db, roomId, cutoff);
            BigInteger dbFloorExclusive = windowMinSeq == null ? null
                    : requestedAfterSeq.max(windowMinSeq.subtract(BigInteger.ONE).max(BigInteger.ZERO));
            if (dbFloorExclusive != null) {
                effectiveAfterSeq = dbFloorExclusive;
            }

            List<ObjectNode> redisHistory = new ArrayList<>();
            for (var node : redisAll) {
                BigInteger seq = seqOf(node);
                if (seq.compareTo(requestedAfterSeq) > 0 && seq.compareTo(triggerSeq) < 0) {
                    redisHistory.add(node);
                }
            }
            contextNodes = assembleGroupHistory(roomId, botId, requestedAfterSeq, dbFloorExclusive, triggerSeq,
                    includeSelf, maxChars, redisHistory);

            if (inReplyTo != null && !inReplyTo.isBlank()) {
                quotedNode = findQuotedMessage(roomId, inReplyTo, triggerSeq, cutoff, redisAll);
            }
        } else {
            contextNodes = List.of();
            BigInteger triggerAfter = triggerSeq.subtract(BigInteger.ONE).max(BigInteger.ZERO);
            List<ObjectNode> triggerWindow = window.read(new MessageWindow.Range(roomId, triggerAfter, triggerSeq, 1));
            String inReplyTo = resolveTriggerInReplyTo(roomId, triggerMessageId, triggerSeq, triggerWindow);
            if (inReplyTo != null && !inReplyTo.isBlank()
                    && triggerSeq.compareTo(BigInteger.ONE) > 0) {
                List<ObjectNode> directWindow = window.read(
                        new MessageWindow.Range(roomId, BigInteger.ZERO, triggerSeq.subtract(BigInteger.ONE), 0));
                quotedNode = findQuotedMessage(roomId, inReplyTo, triggerSeq, cutoff, directWindow);
            }
        }

        Set<String> userIds = new LinkedHashSet<>();
        userIds.add(botId);
        userIds.add(triggerSenderId);
        for (var node : contextNodes) {
            userIds.add(node.path("senderId").asText());
        }
        if (quotedNode != null) {
            userIds.add(quotedNode.path("senderId").asText());
        }
        ResolvedSenders senders = resolveDisplayNames(governanceRoomId, effectiveGroup, userIds);
        Map<String, String> displayNames = senders.displayNames();
        String triggerSenderType = senders.accountTypes().getOrDefault(triggerSenderId, "HUMAN");

        List<Map<String, Object>> projectedContext = new ArrayList<>(contextNodes.size());
        for (var node : contextNodes) {
            projectedContext.add(projectMessage(node, displayNames));
        }
        Map<String, Object> projectedQuoted = quotedNode == null ? null : projectMessage(quotedNode, displayNames);

        var response = fields(
                "deliveryId", deliveryId,
                "roomId", roomId,
                "roomType", roomType,
                "roomName", roomName,
                "botId", botId,
                "botDisplayName", displayNames.getOrDefault(botId, botId),
                "triggerSenderId", triggerSenderId,
                "triggerSenderDisplayName", displayNames.getOrDefault(triggerSenderId, triggerSenderId),
                "triggerSenderType", triggerSenderType,
                "triggerMessageSeq", triggerSeq.toString(),
                "effectiveAfterSeq", effectiveAfterSeq.toString(),
                "targetMemberEpoch", targetMemberEpoch.toString(),
                "replyInlineMaxBytes", replyInlineMaxBytes,
                "promptTemplate", promptTemplate,
                "contextMessages", projectedContext,
                "quotedMessage", projectedQuoted
        );
        if (isTopic) {
            response.put("parentRoomId", parentRoomId);
            response.put("parentRoomType", parentRoomType);
        }
        return response;
    }

    private List<ObjectNode> assembleGroupHistory(String roomId, String botId,
                                                  BigInteger redisAfterSeq, BigInteger dbFloorExclusive,
                                                  BigInteger triggerSeq, boolean includeSelf, int maxChars,
                                                  List<ObjectNode> redisHistory) {
        BigInteger minIncluded = redisAfterSeq.add(BigInteger.ONE);
        if (triggerSeq.compareTo(minIncluded) <= 0) {
            return List.of();
        }

        var redisBySeq = new TreeMap<BigInteger, ObjectNode>(Comparator.reverseOrder());
        for (var node : redisHistory) {
            BigInteger seq = seqOf(node);
            if (seq.compareTo(redisAfterSeq) > 0 && seq.compareTo(triggerSeq) < 0) {
                redisBySeq.putIfAbsent(seq, node);
            }
        }

        List<ObjectNode> selected = new ArrayList<>();
        Set<String> seenMessageIds = new HashSet<>();
        int totalChars = 0;
        boolean budgetFull = false;

        // 1. Consume Redis window first (newest to oldest), tolerating legal ADR-0017 seq jumps/gaps.
        for (ObjectNode candidate : redisBySeq.values()) {
            String messageId = candidate.path("messageId").asText();
            if (!seenMessageIds.add(messageId)) {
                continue;
            }
            if (!includeSelf && botId.equals(candidate.path("senderId").asText())) {
                continue;
            }
            int cost = messageCharLength(candidate);
            if (selected.isEmpty()) {
                selected.add(candidate);
                totalChars += cost;
                if (totalChars >= maxChars) {
                    budgetFull = true;
                    break;
                }
            } else {
                if (totalChars + cost > maxChars) {
                    budgetFull = true;
                    break;
                }
                selected.add(candidate);
                totalChars += cost;
            }
            if (selected.size() >= MAX_HISTORY_ROWS) {
                budgetFull = true;
                break;
            }
        }

        // 2. Only when Redis is exhausted without filling budget and 7-day archived messages exist before minRedisSeq,
        //    query MySQL backwards with upper exclusive bound minRedisSeq and 7-day lower exclusive bound dbFloorExclusive.
        if (!budgetFull && dbFloorExclusive != null) {
            BigInteger dbMinIncluded = dbFloorExclusive.add(BigInteger.ONE);
            BigInteger dbUpperExclusive = redisBySeq.isEmpty() ? triggerSeq : redisBySeq.lastKey();
            int dbRowsRead = 0;
            while (!budgetFull
                    && selected.size() < MAX_HISTORY_ROWS
                    && dbRowsRead < MAX_HISTORY_ROWS
                    && dbUpperExclusive.compareTo(dbMinIncluded) > 0) {
                int batchLimit = Math.min(DB_PAGE_SIZE, MAX_HISTORY_ROWS - dbRowsRead);
                List<ObjectNode> page = loadArchivedPage(roomId, dbFloorExclusive, dbUpperExclusive, batchLimit);
                dbRowsRead += page.size();
                if (page.isEmpty()) {
                    break;
                }
                dbUpperExclusive = seqOf(page.getLast());
                for (ObjectNode candidate : page) {
                    String messageId = candidate.path("messageId").asText();
                    if (!seenMessageIds.add(messageId)) {
                        continue;
                    }
                    if (!includeSelf && botId.equals(candidate.path("senderId").asText())) {
                        continue;
                    }
                    int cost = messageCharLength(candidate);
                    if (selected.isEmpty()) {
                        selected.add(candidate);
                        totalChars += cost;
                        if (totalChars >= maxChars) {
                            budgetFull = true;
                            break;
                        }
                    } else {
                        if (totalChars + cost > maxChars) {
                            budgetFull = true;
                            break;
                        }
                        selected.add(candidate);
                        totalChars += cost;
                    }
                    if (selected.size() >= MAX_HISTORY_ROWS) {
                        budgetFull = true;
                        break;
                    }
                }
                if (page.size() < batchLimit) {
                    break;
                }
            }
        }

        Collections.reverse(selected);
        return selected;
    }

    private String resolveTriggerInReplyTo(String roomId, String triggerMessageId, BigInteger triggerSeq,
                                           List<ObjectNode> redisRows) {
        for (var node : redisRows) {
            if (triggerMessageId.equals(node.path("messageId").textValue())) {
                return node.path("inReplyTo").textValue();
            }
        }
        var rows = db.queryForList("""
                SELECT in_reply_to
                FROM chat_message
                WHERE room_id = ? AND id = ? AND seq = ?
                """, roomId, triggerMessageId, triggerSeq);
        if (rows.isEmpty()) {
            return null;
        }
        return (String) rows.getFirst().get("in_reply_to");
    }

    private ObjectNode findQuotedMessage(String roomId, String quotedMessageId,
                                         BigInteger triggerSeq, Timestamp cutoff,
                                         List<ObjectNode> redisRows) {
        for (var node : redisRows) {
            if (quotedMessageId.equals(node.path("messageId").textValue())) {
                BigInteger seq = seqOf(node);
                if (seq.compareTo(BigInteger.ZERO) > 0 && seq.compareTo(triggerSeq) < 0) {
                    return node;
                }
                return null;
            }
        }
        var rows = db.queryForList("""
                SELECT id, room_id, seq, sender_id, sender_type, kind, body_json, mentions_json, in_reply_to, committed_at
                FROM chat_message
                WHERE room_id = ? AND id = ? AND seq < ? AND committed_at >= ?
                """, roomId, quotedMessageId, triggerSeq, cutoff);
        if (rows.isEmpty()) {
            return null;
        }
        return toMessageNode(rows.getFirst());
    }

    private List<ObjectNode> loadArchivedPage(String roomId, BigInteger effectiveAfterSeq,
                                              BigInteger beforeSeq, int limit) {
        var rows = db.queryForList("""
                SELECT id, room_id, seq, sender_id, sender_type, kind, body_json, mentions_json, in_reply_to, committed_at
                FROM chat_message
                WHERE room_id = ? AND seq < ? AND seq > ?
                ORDER BY seq DESC
                LIMIT ?
                """, roomId, beforeSeq, effectiveAfterSeq, limit);
        List<ObjectNode> result = new ArrayList<>(rows.size());
        for (var row : rows) {
            result.add(toMessageNode(row));
        }
        return result;
    }

    private record ResolvedSenders(Map<String, String> displayNames, Map<String, String> accountTypes) {}

    private ResolvedSenders resolveDisplayNames(String roomId, boolean group, Set<String> userIds) {
        Map<String, String> names = new HashMap<>(userIds.size());
        Map<String, String> accountTypes = new HashMap<>(userIds.size());
        if (userIds.isEmpty()) {
            return new ResolvedSenders(names, accountTypes);
        }
        List<String> allIds = new ArrayList<>(userIds);
        for (int start = 0; start < allIds.size(); start += NAME_BATCH_SIZE) {
            List<String> chunk = allIds.subList(start, Math.min(start + NAME_BATCH_SIZE, allIds.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            // Do NOT filter account.status = 'ACTIVE' so deleted bots / disabled accounts keep historical display names.
            var accountRows = db.queryForList(
                    "SELECT id, display_name, account_type FROM account WHERE id IN (" + placeholders + ")",
                    chunk.toArray());
            for (var row : accountRows) {
                String id = (String) row.get("id");
                String displayName = (String) row.get("display_name");
                String accountType = (String) row.get("account_type");
                if (id != null && displayName != null && !displayName.isBlank()) {
                    names.put(id, displayName);
                }
                if (id != null && accountType != null && !accountType.isBlank()) {
                    accountTypes.put(id, accountType);
                }
            }
            if (group) {
                Object[] params = new Object[chunk.size() + 1];
                params[0] = roomId;
                for (int i = 0; i < chunk.size(); i++) {
                    params[i + 1] = chunk.get(i);
                }
                var memberRows = db.queryForList(
                        "SELECT user_id, nickname_in_room FROM room_member WHERE room_id = ? AND active = 1 AND user_id IN ("
                                + placeholders + ")",
                        params);
                for (var row : memberRows) {
                    String userId = (String) row.get("user_id");
                    String nickname = (String) row.get("nickname_in_room");
                    if (userId != null && nickname != null && !nickname.isBlank()) {
                        names.put(userId, nickname.trim());
                    }
                }
            }
        }
        return new ResolvedSenders(names, accountTypes);
    }

    private ObjectNode toMessageNode(Map<String, Object> row) {
        ObjectNode node = json.createObjectNode();
        node.put("messageId", (String) row.get("id"));
        node.put("seq", row.get("seq").toString());
        node.put("senderId", (String) row.get("sender_id"));
        node.put("senderType", (String) row.get("sender_type"));
        node.put("kind", (String) row.get("kind"));
        node.set("body", parseJson((String) row.get("body_json")));
        String inReplyTo = (String) row.get("in_reply_to");
        if (inReplyTo != null) {
            node.put("inReplyTo", inReplyTo);
        } else {
            node.putNull("inReplyTo");
        }
        node.put("committedAt", RoomAccessPolicy.time(row.get("committed_at")));
        return node;
    }

    private JsonNode parseJson(String raw) {
        try {
            return json.readTree(raw);
        } catch (Exception failure) {
            throw new IllegalStateException("Corrupt chat_message body_json", failure);
        }
    }

    private Map<String, Object> projectMessage(ObjectNode node, Map<String, String> displayNames) {
        String senderId = node.path("senderId").asText();
        String kind = node.path("kind").asText();
        JsonNode sanitizedBody = MessageBody.sanitizeForOutput(kind, node.path("body"), json);
        return fields(
                "messageId", node.path("messageId").asText(),
                "seq", node.path("seq").asText(),
                "senderId", senderId,
                "senderType", node.path("senderType").asText(),
                "senderDisplayName", displayNames.getOrDefault(senderId, senderId),
                "kind", kind,
                "body", sanitizedBody,
                "inReplyTo", node.path("inReplyTo").textValue(),
                "committedAt", node.path("committedAt").asText()
        );
    }

    static int messageCharLength(ObjectNode node) {
        return MessageBody.estimateCharLength(node.path("kind").asText(), node.path("body"));
    }

    private static BigInteger seqOf(ObjectNode node) {
        return sequence(node.path("seq").asText());
    }
}
