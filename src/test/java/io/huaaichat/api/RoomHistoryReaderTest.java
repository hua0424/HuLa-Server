package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomHistoryReaderTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private Outbox outbox;
    private MessageWindow window;
    private RoomSequence roomSequence;
    private RoomHistoryReader reader;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        window = mock(MessageWindow.class);
        roomSequence = mock(RoomSequence.class);
        reader = new RoomHistoryReader(db, outbox, window, roomSequence, null,
                java.time.Clock.fixed(Instant.parse("2026-12-27T10:00:00Z"), java.time.ZoneOffset.UTC));
    }

    @Test
    void pageBeforeContiguousRedisHitSkipsDbPreservesMentionsSanitizesSha256AndComputesNextBeforeSeq() {
        stubAccess("bot_1", "r_1", 10L, 12L, false);
        ObjectNode m12 = redisNode("m_12", "12", "u_alice", "HUMAN", "IMAGE",
                "{\"attachmentId\":\"att_1\",\"fileName\":\"a.png\",\"contentType\":\"image/png\",\"byteSize\":42,\"sha256\":\"deadbeef\"}",
                List.of("bot_1"), "cid_alice");
        ObjectNode m11 = redisNode("m_11", "11", "bot_1", "BOT", "TEXT",
                "{\"text\":\"hello\"}", List.of("u_alice"), "cid_bot");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m12, m11));

        var page = reader.pageBefore("r_1", "bot_1", null, 1);

        assertThat(page.hasMore()).isTrue();
        assertThat(page.historyStartSeq()).isEqualTo("12");
        assertThat(page.nextBeforeSeq()).isEqualTo("12");
        assertThat(page.messages()).hasSize(1);
        ObjectNode msg = page.messages().getFirst();
        assertThat(msg.path("messageId").asText()).isEqualTo("m_12");
        assertThat(msg.path("body").has("sha256")).isFalse();
        assertThat(msg.path("body").path("attachmentId").asText()).isEqualTo("att_1");
        assertThat(msg.path("mentions")).hasSize(1);
        assertThat(msg.path("mentions").get(0).asText()).isEqualTo("bot_1");
        assertThat(msg.has("clientMessageId")).isFalse();
        verify(db, never()).queryForList(contains("FROM chat_message"), any(Object[].class));

        // Second page covers down to seq 1 with hasMore=false -> nextBeforeSeq is null.
        stubAccess("bot_1", "r_1", 0L, 2L, false);
        ObjectNode m1 = redisNode("m_1", "1", "bot_1", "BOT", "TEXT",
                "{\"text\":\"hello\"}", List.of("u_alice"), "cid_bot");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m1));
        var lastPage = reader.pageBefore("r_1", "bot_1", "2", 5);
        assertThat(lastPage.hasMore()).isFalse();
        assertThat(lastPage.nextBeforeSeq()).isNull();
        assertThat(lastPage.historyStartSeq()).isEqualTo("1");
        assertThat(lastPage.messages()).hasSize(1);
        assertThat(lastPage.messages().getFirst().path("clientMessageId").asText()).isEqualTo("cid_bot");
        verify(db, never()).queryForList(contains("FROM chat_message"), any(Object[].class));
    }

    @Test
    void pageAfterShortCircuitsWhenEffectiveAfterReachesRoomLastSeq() {
        stubAccess("bot_1", "r_1", 10L, 15L, false);

        // afterSeq == roomLastSeq -> short-circuit empty without hitting MySQL or Redis window.
        var atLast = reader.pageAfter("r_1", "bot_1", "15", 10);
        assertThat(atLast.messages()).isEmpty();
        assertThat(atLast.hasMore()).isFalse();
        assertThat(atLast.nextAfterSeq()).isNull();

        // afterSeq > roomLastSeq -> short-circuit empty.
        var beyondLast = reader.pageAfter("r_1", "bot_1", "20", 10);
        assertThat(beyondLast.messages()).isEmpty();
        assertThat(beyondLast.hasMore()).isFalse();
        assertThat(beyondLast.nextAfterSeq()).isNull();

        verify(db, never()).queryForList(contains("FROM chat_message"), any(Object[].class));
        verifyNoInteractions(window);
    }

    @Test
    void pageAfterMergesOutOfOrderArchivedDbAndRedisAscendingDeduplicatesClamps7dWindowMinSeqAndClearsNextAfterOnLastPage() {
        stubAccess("bot_1", "r_1", 10L, 15L, false);

        // 7-day covering index windowMinSeq = 11; request afterSeq = 5 (< 11) clamps archived SQL to seq >= 11!
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_1"), any(java.sql.Timestamp.class)))
                .thenReturn(BigInteger.valueOf(11));

        // Out-of-order archival: MySQL has [11, 13, 15], Redis has newest-first [14, 13, 12] (13 duplicated, 12 & 14 not yet archived).
        var db11 = dbRow("m_11", 11L, "u_alice", "HUMAN", "MIXED",
                "{\"text\":\"hi\",\"attachments\":[{\"kind\":\"FILE\",\"attachmentId\":\"att_11\",\"fileName\":\"a.md\",\"contentType\":\"text/markdown\",\"byteSize\":10,\"sha256\":\"legacy\",\"role\":\"FULL_TEXT\"}]}",
                "[\"bot_1\",\"u_bob\"]", null, "cid_alice_11");
        var db13 = dbRow("m_13", 13L, "u_bob", "HUMAN", "TEXT",
                "{\"text\":\"from db 13\"}", "[]", "m_11", "cid_bob_13");
        var db15 = dbRow("m_15", 15L, "bot_1", "BOT", "TEXT",
                "{\"text\":\"from db 15\"}", "[]", null, "cid_bot_15");
        when(db.queryForList(contains("ORDER BY seq ASC LIMIT ?"),
                eq("r_1"), eq(BigInteger.valueOf(11)), eq(BigInteger.valueOf(15)), eq(3)))
                .thenReturn(List.of(db11, db13, db15));

        ObjectNode r14 = redisNode("m_14", "14", "u_alice", "HUMAN", "TEXT",
                "{\"text\":\"from redis 14\"}", List.of("bot_1"), "cid_alice_14");
        ObjectNode r13 = redisNode("m_13", "13", "u_bob", "HUMAN", "TEXT",
                "{\"text\":\"from redis 13\"}", List.of("u_alice"), "cid_bob_13");
        ObjectNode r12 = redisNode("m_12", "12", "bot_1", "BOT", "IMAGE",
                "{\"attachmentId\":\"att_12\",\"fileName\":\"b.png\",\"contentType\":\"image/png\",\"byteSize\":99,\"sha256\":\"old\"}",
                List.of(), "cid_bot_12");
        when(window.read(new MessageWindow.Range("r_1", BigInteger.valueOf(5), BigInteger.valueOf(15), 0)))
                .thenReturn(List.of(r14, r13, r12));

        // Page 1 (limit=2): returns [11, 12] in ascending order, hasMore=true, nextAfterSeq="12".
        var page1 = reader.pageAfter("r_1", "bot_1", "5", 2);
        assertThat(page1.hasMore()).isTrue();
        assertThat(page1.nextAfterSeq()).isEqualTo("12");
        assertThat(page1.messages()).hasSize(2);
        assertThat(page1.messages().get(0).path("seq").asText()).isEqualTo("11");
        assertThat(page1.messages().get(0).path("mentions")).hasSize(2);
        assertThat(page1.messages().get(0).path("body").path("attachments").get(0).has("sha256")).isFalse();
        assertThat(page1.messages().get(0).path("body").path("attachments").get(0).path("role").asText()).isEqualTo("FULL_TEXT");
        assertThat(page1.messages().get(0).has("clientMessageId")).isFalse();
        assertThat(page1.messages().get(1).path("seq").asText()).isEqualTo("12");
        assertThat(page1.messages().get(1).path("body").has("sha256")).isFalse();
        assertThat(page1.messages().get(1).path("clientMessageId").asText()).isEqualTo("cid_bot_12");

        // Verify SQL used 7d windowMinSeq=11, upper=15, limit+1=3.
        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).queryForList(sqlCaptor.capture(), eq("r_1"), eq(BigInteger.valueOf(11)), eq(BigInteger.valueOf(15)), eq(3));
        assertThat(sqlCaptor.getValue()).contains("WHERE room_id=? AND seq>=? AND seq<=?").contains("ORDER BY seq ASC LIMIT ?");

        // Final page afterSeq=13 with limit=5: returns [14, 15], hasMore=false, nextAfterSeq=null!
        when(db.queryForList(contains("ORDER BY seq ASC LIMIT ?"),
                eq("r_1"), eq(BigInteger.valueOf(14)), eq(BigInteger.valueOf(15)), eq(6)))
                .thenReturn(List.of(db15));
        when(window.read(new MessageWindow.Range("r_1", BigInteger.valueOf(13), BigInteger.valueOf(15), 0)))
                .thenReturn(List.of(r14));

        var lastPage = reader.pageAfter("r_1", "bot_1", "13", 5);
        assertThat(lastPage.messages()).extracting(m -> m.path("seq").asText()).containsExactly("14", "15");
        assertThat(lastPage.hasMore()).isFalse();
        assertThat(lastPage.nextAfterSeq()).isNull();
    }

    @Test
    void findByIdChecksMySqlPrimaryKeyFirstThenRedisFallbackRespects7dWindowPreservesMentionsAndSanitizesBody() {
        stubAccess("bot_1", "r_1", 10L, 20L, false);

        // 1. MySQL primary-key point lookup hit within 7 days -> skips Redis window completely.
        var dbRow12 = dbRow("m_12", 12L, "bot_1", "BOT", "IMAGE",
                "{\"attachmentId\":\"att_12\",\"fileName\":\"img.png\",\"contentType\":\"image/png\",\"byteSize\":55,\"sha256\":\"oldhash\"}",
                "[\"u_alice\"]", "m_11", "cid_bot_12");
        when(db.queryForList(contains("WHERE id=? AND room_id=?"), eq("m_12"), eq("r_1")))
                .thenReturn(List.of(dbRow12));

        ObjectNode foundDb = reader.findById("r_1", "bot_1", "m_12");
        assertThat(foundDb).isNotNull();
        assertThat(foundDb.path("messageId").asText()).isEqualTo("m_12");
        assertThat(foundDb.path("seq").asText()).isEqualTo("12");
        assertThat(foundDb.path("mentions")).hasSize(1);
        assertThat(foundDb.path("mentions").get(0).asText()).isEqualTo("u_alice");
        assertThat(foundDb.path("inReplyTo").asText()).isEqualTo("m_11");
        assertThat(foundDb.path("body").has("sha256")).isFalse();
        assertThat(foundDb.path("clientMessageId").asText()).isEqualTo("cid_bot_12");
        verify(window, never()).read(any(MessageWindow.Range.class));

        // 2. Archived message older than 7 days -> returns null immediately without scanning Redis!
        var dbRowOld = dbRow("m_9", 9L, "u_alice", "HUMAN", "TEXT",
                "{\"text\":\"expired over 7d\"}", "[]", null, null);
        dbRowOld.put("committed_at", LocalDateTime.of(2026, 12, 19, 9, 59, 59));
        when(db.queryForList(contains("WHERE id=? AND room_id=?"), eq("m_9"), eq("r_1")))
                .thenReturn(List.of(dbRowOld));
        assertThat(reader.findById("r_1", "bot_1", "m_9")).isNull();
        verify(window, never()).read(any(MessageWindow.Range.class));

        // 3. MySQL miss (unarchived hot message) -> falls back to Redis window, sanitizes sha256, keeps mentions, strips other sender clientMessageId.
        when(db.queryForList(contains("WHERE id=? AND room_id=?"), eq("m_18"), eq("r_1")))
                .thenReturn(List.of());
        ObjectNode redisHit = redisNode("m_18", "18", "u_alice", "HUMAN", "FILE",
                "{\"attachmentId\":\"att_18\",\"fileName\":\"doc.pdf\",\"contentType\":\"application/pdf\",\"byteSize\":123,\"sha256\":\"abc\"}",
                List.of("bot_1", "u_bob"), "cid_alice_18");
        when(window.read(new MessageWindow.Range("r_1", BigInteger.ZERO, BigInteger.valueOf(20), 0)))
                .thenReturn(List.of(redisHit));

        ObjectNode foundRedis = reader.findById("r_1", "bot_1", "m_18");
        assertThat(foundRedis).isNotNull();
        assertThat(foundRedis.path("messageId").asText()).isEqualTo("m_18");
        assertThat(foundRedis.path("mentions")).hasSize(2);
        assertThat(foundRedis.path("body").has("sha256")).isFalse();
        assertThat(foundRedis.has("clientMessageId")).isFalse();

        // 4. Redis row with seq > roomLastSeq is rejected even if returned by a loose cache stub.
        when(db.queryForList(contains("WHERE id=? AND room_id=?"), eq("m_25"), eq("r_1")))
                .thenReturn(List.of());
        ObjectNode beyondLast = redisNode("m_25", "25", "u_alice", "HUMAN", "TEXT",
                "{\"text\":\"beyond last\"}", List.of(), null);
        when(window.read(new MessageWindow.Range("r_1", BigInteger.ZERO, BigInteger.valueOf(20), 0)))
                .thenReturn(List.of(beyondLast));
        assertThat(reader.findById("r_1", "bot_1", "m_25")).isNull();
    }

    @Test
    void enforcesLimitBoundsRoomForbiddenAndHumanMessagesContractRegression() {
        assertThatThrownBy(() -> reader.pageBefore("r_1", "bot_1", null, 51))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        assertThatThrownBy(() -> reader.pageAfter("r_1", "bot_1", "1", 0))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });

        // Blocked DIRECT room or non-member -> 404 ROOM_FORBIDDEN.
        stubAccess("bot_1", "r_blocked", 0L, 10L, true);
        assertThatThrownBy(() -> reader.pageAfter("r_blocked", "bot_1", "0", 10))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("ROOM_FORBIDDEN");
                });
        assertThatThrownBy(() -> reader.findById("r_blocked", "bot_1", "m_1"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("ROOM_FORBIDDEN");
                });

        // Human DirectRoomsController.messages() regression via shared RoomHistoryReader.
        stubAccess("u_alice", "r_1", 0L, 2L, false);
        ObjectNode m2 = redisNode("m_2", "2", "u_alice", "HUMAN", "TEXT", "{\"text\":\"hi\"}", List.of(), "cid_2");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m2));
        var sessions = mock(HumanSession.class);
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_alice", "H5", Instant.MAX, Map.of()));
        var direct = new DirectRoomsController(db, sessions, outbox, mock(PlatformTransactionManager.class),
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, roomSequence, null, reader);

        var humanResp = direct.messages("r_1", null, 50, req);
        assertThat(humanResp).containsOnlyKeys(
                "roomId", "memberEpoch", "membershipVersion", "roomLastSeq", "readSeq",
                "historyStartSeq", "messages", "activeRuns", "hasMore");
        assertThat(humanResp.get("roomId")).isEqualTo("r_1");
        assertThat(humanResp.get("roomLastSeq")).isEqualTo("2");
        assertThat(humanResp.get("hasMore")).isEqualTo(false);
    }

    @SuppressWarnings("unchecked")
    private void stubAccess(String actor, String room, long joinAfter, long lastSeq, boolean blocked) {
        when(roomSequence.effectiveLastSeq(room, BigInteger.valueOf(lastSeq))).thenReturn(BigInteger.valueOf(lastSeq));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(blocked);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
            when(rs.getString("membership_version")).thenReturn("3");
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }

    private ObjectNode redisNode(String messageId, String seq, String senderId, String senderType,
                                 String kind, String bodyJson, List<String> mentions, String clientMessageId) {
        ObjectNode node = json.createObjectNode();
        node.put("messageId", messageId);
        node.put("seq", seq);
        node.put("senderId", senderId);
        node.put("senderType", senderType);
        node.put("kind", kind);
        node.set("body", outbox.parse(bodyJson));
        var arr = node.putArray("mentions");
        for (String m : mentions) arr.add(m);
        node.putNull("inReplyTo");
        node.put("committedAt", "2026-12-26T10:00:00.000Z");
        if (clientMessageId != null) node.put("clientMessageId", clientMessageId);
        return node;
    }

    private static Map<String, Object> dbRow(String id, long seq, String senderId, String senderType,
                                             String kind, String bodyJson, String mentionsJson,
                                             String inReplyTo, String clientMessageId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("room_id", "r_1");
        row.put("seq", BigInteger.valueOf(seq));
        row.put("sender_id", senderId);
        row.put("sender_type", senderType);
        row.put("kind", kind);
        row.put("body_json", bodyJson);
        row.put("mentions_json", mentionsJson);
        row.put("in_reply_to", inReplyTo);
        row.put("source_run_id", null);
        row.put("client_message_id", clientMessageId);
        row.put("committed_at", LocalDateTime.of(2026, 12, 26, 10, 0, 0));
        return row;
    }
}
