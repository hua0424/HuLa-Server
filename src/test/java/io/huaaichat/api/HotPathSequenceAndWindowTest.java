package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Issue #632 Group 1: RoomSequence atomic Lua, MessageWindow bounded/summary read,
 * MySQL PK-first lookup for reply/findById, and BotContextAssembler jump tolerance.
 */
class HotPathSequenceAndWindowTest {
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void roomSequenceNextSeqUsesConstantAtomicLuaAndNeverReturnsSeqOneAfterKeyLoss() {
        assertThat(RoomSequence.NEXT_SEQ.getScriptAsString())
                .contains("EXISTS")
                .contains("-1")
                .contains("INCR");

        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var db = mock(JdbcTemplate.class);

        Map<String, String> store = new ConcurrentHashMap<>();
        when(redis.execute(eq(RoomSequence.NEXT_SEQ), anyList())).thenAnswer(inv -> {
            String key = inv.<List<String>>getArgument(1).getFirst();
            if (!store.containsKey(key)) {
                return "-1";
            }
            BigInteger next = new BigInteger(store.get(key)).add(BigInteger.ONE);
            store.put(key, next.toString());
            return next.toString();
        });
        when(values.setIfAbsent(anyString(), anyString())).thenAnswer(inv ->
                store.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_hist"), eq("r_hist")))
                .thenReturn(BigInteger.valueOf(88));

        var seq = new RoomSequence(redis, db);

        // 1. Key absent -> atomic Lua returns -1 -> DB fallback (88 + 1000 = 1088) + SET NX -> retry returns 1089 (never 1!).
        assertThat(seq.nextSeq("r_hist")).isEqualTo(BigInteger.valueOf(1089));
        // 2. Steady-state hot path: single Redis script call, zero hasKey, zero DB fallback.
        assertThat(seq.nextSeq("r_hist")).isEqualTo(BigInteger.valueOf(1090));
        verify(redis, never()).hasKey(anyString());
        verify(db, times(1)).queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_hist"), eq("r_hist"));

        // 3. Simulate Redis eviction/restart wiping key: next call MUST jump again (never reset to 1).
        store.clear();
        when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_hist"), eq("r_hist")))
                .thenReturn(BigInteger.valueOf(1090));
        assertThat(seq.nextSeq("r_hist")).isEqualTo(BigInteger.valueOf(2091));

        // 4. Simulate concurrent race where another pod wins SET NX before us -> retry uses winner's key cleanly.
        store.clear();
        when(values.setIfAbsent(eq("aichat:v2:seq:r_race"), anyString())).thenAnswer(inv -> {
            store.put("aichat:v2:seq:r_race", "5000");
            return false;
        });
        when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_race"), eq("r_race")))
                .thenReturn(BigInteger.valueOf(4000));
        assertThat(seq.nextSeq("r_race")).isEqualTo(BigInteger.valueOf(5001));
    }

    @SuppressWarnings("unchecked")
    @Test
    void messageWindowReadSummariesInvokesReadRoomSummaryLuaAndProbesEmptyRooms() {
        var redis = mock(StringRedisTemplate.class);
        var outbox = new Outbox(mock(JdbcTemplate.class), json, mock(ApplicationEventPublisher.class), "events");
        var window = new MessageWindow(redis, outbox,
                new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(OutboxRelayJob.class),
                1800, 12, 10);

        String previewJson = "{\"roomId\":\"r_1\",\"messageId\":\"m_25\",\"seq\":\"25\",\"senderId\":\"u_2\",\"kind\":\"TEXT\",\"body\":{\"text\":\"hi\"}}";
        when(redis.execute(any(RedisScript.class), eq(List.of("aichat:v2:recent:r_1", "aichat:v2:recent:r_2")),
                eq("u_1"),
                eq("00000000000000000025"), eq("00000000000000000000"), eq("20"), eq("10"),
                eq("00000000000000000005"), eq("00000000000000000005"), eq("5"), eq("10")))
                .thenReturn(List.of("r_1", "25", previewJson, "3"));

        var summaries = window.readSummaries("u_1", List.of(
                new MessageWindow.SummaryRange("r_1", BigInteger.ZERO, BigInteger.valueOf(25), BigInteger.valueOf(20), 10),
                new MessageWindow.SummaryRange("r_2", BigInteger.valueOf(5), BigInteger.valueOf(5), BigInteger.valueOf(5), 10)));

        assertThat(summaries.get("r_1").previewMessage().path("messageId").asText()).isEqualTo("m_25");
        assertThat(summaries.get("r_1").visibleUnreadCount()).isEqualTo(3L);
        assertThat(summaries.get("r_2").previewMessage()).isNull();
        assertThat(summaries.get("r_2").visibleUnreadCount()).isEqualTo(0L);

        // Empty room list still probes Redis health via READ_SUMMARY (503 on outage).
        when(redis.execute(any(RedisScript.class), eq(List.of()), eq("u_1")))
                .thenThrow(new RedisConnectionFailureException("down"));
        assertThatThrownBy(() -> window.readSummaries("u_1", List.of()))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(503);
                    assertThat(ex.getMessage()).isEqualTo("MESSAGE_CACHE_UNAVAILABLE");
                });
    }

    @SuppressWarnings("unchecked")
    @Test
    void pageBeforePassesLimitPlusOneAndValidateReplyTargetUsesMySqlPkBeforeRedis() {
        var db = mock(JdbcTemplate.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var window = mock(MessageWindow.class);
        var roomSequence = mock(RoomSequence.class);
        var accessPolicy = new RoomAccessPolicy(db, roomSequence, new BotPolicy("ALL"));
        var clock = java.time.Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), java.time.ZoneOffset.UTC);
        var reader = new RoomHistoryReader(db, outbox, window, roomSequence, accessPolicy, clock);

        stubAccess(db, roomSequence, "u_1", "r_1", 10L, 50L);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of());
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_1"), any(java.sql.Timestamp.class)))
                .thenReturn(BigInteger.ONE);
        when(db.queryForList(contains("FROM chat_message"), any(Object[].class))).thenReturn(List.of());

        // 1. RoomHistoryReader.pageBefore passes limit + 1 (21, never 0) and after=0 (unified 7d window) to Redis window.
        reader.pageBefore("r_1", "u_1", null, 20);
        var rangeCaptor = ArgumentCaptor.forClass(MessageWindow.Range.class);
        verify(window).read(rangeCaptor.capture());
        assertThat(rangeCaptor.getValue().limit()).isEqualTo(21);
        assertThat(rangeCaptor.getValue().after()).isEqualTo(BigInteger.ZERO);
        assertThat(rangeCaptor.getValue().upper()).isEqualTo(BigInteger.valueOf(50));

        // 2. DirectRoomsController.validateReplyTarget checks MySQL PK (id, room_id) FIRST:
        //    - Archived valid target within 7 days -> succeeds with ZERO Redis window.read!
        var sessions = mock(HumanSession.class);
        var receipts = mock(SendReceipts.class);
        var sender = mock(MessageSender.class);
        var direct = new DirectRoomsController(db, sessions, outbox, mock(PlatformTransactionManager.class),
                window, receipts, new BotPolicy("ALL"), null, roomSequence, sender, reader, accessPolicy);
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        String cid1 = UUID.randomUUID().toString();
        when(receipts.acquire(eq("u_1"), eq(cid1), anyString()))
                .thenReturn(new SendReceipts.Claim("k1", "tok1", "d1", null));
        when(db.queryForList(contains("SELECT seq, committed_at FROM chat_message WHERE id=? AND room_id=?"), eq("m_archived"), eq("r_1")))
                .thenReturn(List.of(fields("seq", BigInteger.valueOf(20), "committed_at", java.sql.Timestamp.from(Instant.parse("2026-12-25T12:00:00Z")))));
        when(sender.commitTransient(any(SendCommand.class), any(Runnable.class)))
                .thenReturn(new MessageSender.SentMessage("m_new", BigInteger.valueOf(51), "TEXT",
                        fields("text", "ok"),
                        fields("messageId", "m_new", "seq", "51", "senderId", "u_1", "kind", "TEXT", "body", fields("text", "ok")),
                        "2026-12-27T12:00:00.000Z", java.sql.Timestamp.from(Instant.parse("2026-12-27T12:00:00Z"))));

        clearInvocations(window);
        var okBody = json.valueToTree(fields("clientMessageId", cid1, "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "replying"), "inReplyTo", "m_archived"));
        var resp = direct.send("r_1", okBody, req);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);
        verify(db).queryForList(contains("SELECT seq, committed_at FROM chat_message WHERE id=? AND room_id=?"), eq("m_archived"), eq("r_1"));
        verify(window, never()).read(any(MessageWindow.Range.class));

        // 3. Archived target older than 7 days -> 400 INVALID_ARGUMENT immediately, ZERO Redis scan!
        String cid2 = UUID.randomUUID().toString();
        when(receipts.acquire(eq("u_1"), eq(cid2), anyString()))
                .thenReturn(new SendReceipts.Claim("k2", "tok2", "d2", null));
        when(db.queryForList(contains("SELECT seq, committed_at FROM chat_message WHERE id=? AND room_id=?"), eq("m_expired_7d"), eq("r_1")))
                .thenReturn(List.of(fields("seq", BigInteger.valueOf(8), "committed_at", java.sql.Timestamp.from(Instant.parse("2026-12-19T12:00:00Z")))));
        var badBody = json.valueToTree(fields("clientMessageId", cid2, "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "bad reply"), "inReplyTo", "m_expired_7d"));
        assertThatThrownBy(() -> direct.send("r_1", badBody, req))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        verify(window, never()).read(any(MessageWindow.Range.class));

        // 4. Unarchived hot message (MySQL miss) -> falls back to Redis window cleanly!
        String cid3 = UUID.randomUUID().toString();
        when(receipts.acquire(eq("u_1"), eq(cid3), anyString()))
                .thenReturn(new SendReceipts.Claim("k3", "tok3", "d3", null));
        when(db.queryForList(contains("SELECT seq, committed_at FROM chat_message WHERE id=? AND room_id=?"), eq("m_hot"), eq("r_1")))
                .thenReturn(List.of());
        when(window.read(new MessageWindow.Range("r_1", BigInteger.ZERO, BigInteger.valueOf(50), 0)))
                .thenReturn(List.of(json.createObjectNode().put("messageId", "m_hot").put("seq", "49")));
        var hotBody = json.valueToTree(fields("clientMessageId", cid3, "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "reply hot"), "inReplyTo", "m_hot"));
        assertThat(direct.send("r_1", hotBody, req).getStatusCode().value()).isEqualTo(201);
        verify(window, times(1)).read(new MessageWindow.Range("r_1", BigInteger.ZERO, BigInteger.valueOf(50), 0));
    }

    @SuppressWarnings("unchecked")
    @Test
    void botContextAssemblerToleratesLegalSeqJumpsAndOnlyQueriesMySqlWhenRedisExhausted() {
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var window = mock(MessageWindow.class);
        var configStore = mock(SystemConfigStore.class);
        var assembler = new BotContextAssembler(db, hosts, tasks, window, configStore, json);

        var req = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_1/context");
        when(hosts.require(req)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(configStore.promptTemplate(true)).thenReturn("TPL");

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("delivery_id", "del_1");
        task.put("host_id", "h_1");
        task.put("room_id", "r_grp");
        task.put("message_id", "m_1050");
        task.put("message_seq", BigInteger.valueOf(1050));
        task.put("trigger_user_id", "u_1");
        task.put("target_bot_id", "bot_1");
        task.put("target_member_epoch", BigInteger.ONE);
        when(tasks.findDelivery("del_1")).thenReturn(task);
        when(tasks.canReadInput(task)).thenReturn(true);
        when(db.queryForList(contains("FROM room r"), eq("bot_1"), eq(BigInteger.ONE), eq("r_grp")))
                .thenReturn(List.of(fields("room_type", "GROUP", "room_name", "JumpGrp", "join_after_seq", BigInteger.ZERO)));
        when(db.queryForList(startsWith("SELECT id, display_name FROM account"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "bot_1", "display_name", "Bot"),
                        Map.of("id", "u_1", "display_name", "Alice")));
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room"), any(Object[].class))).thenReturn(List.of());

        // Case 1: Legal seq jump in Redis (1050 -> 1045 -> 40) fills budget -> ZERO MySQL chat_message fallback!
        when(configStore.maxContextChars()).thenReturn(20);
        ObjectNode m1050 = textMsg("m_1050", "1050", "u_1", "trigger msg");
        ObjectNode m1045 = textMsg("m_1045", "1045", "u_1", "after jump msg 12345");
        ObjectNode m40 = textMsg("m_40", "40", "u_1", "before jump msg");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m1050, m1045, m40));

        var ctxNoDb = assembler.context("del_1", "0", req);
        var histNoDb = (List<Map<String, Object>>) ctxNoDb.get("contextMessages");
        assertThat(histNoDb).extracting(m -> m.get("seq")).containsExactly("1045");
        verify(db, never()).queryForList(contains("FROM chat_message"), any(Object[].class));

        // Case 2: Large budget (65536), Redis has [1050, 1045] with gap below 1045 -> queries MySQL with upper seq < 1045!
        when(configStore.maxContextChars()).thenReturn(65536);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m1050, m1045));
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_grp"), any(java.sql.Timestamp.class)))
                .thenReturn(BigInteger.ONE);
        Map<String, Object> dbRow40 = new LinkedHashMap<>();
        dbRow40.put("id", "m_40");
        dbRow40.put("seq", BigInteger.valueOf(40));
        dbRow40.put("sender_id", "u_1");
        dbRow40.put("sender_type", "HUMAN");
        dbRow40.put("kind", "TEXT");
        dbRow40.put("body_json", "{\"text\":\"archived 40\"}");
        dbRow40.put("mentions_json", "[]");
        dbRow40.put("in_reply_to", null);
        dbRow40.put("committed_at", LocalDateTime.of(2026, 12, 27, 10, 0, 0));
        AtomicInteger dbCalls = new AtomicInteger();
        when(db.queryForList(contains("FROM chat_message"),
                eq("r_grp"), eq(BigInteger.valueOf(1045)), eq(BigInteger.ZERO), anyInt()))
                .thenAnswer(inv -> {
                    dbCalls.incrementAndGet();
                    return List.of(dbRow40);
                });

        var ctxWithDb = assembler.context("del_1", "0", req);
        var histWithDb = (List<Map<String, Object>>) ctxWithDb.get("contextMessages");
        assertThat(dbCalls.get()).isEqualTo(1);
        assertThat(histWithDb).extracting(m -> m.get("seq")).containsExactly("40", "1045");
    }

    @SuppressWarnings("unchecked")
    private static void stubAccess(JdbcTemplate db, RoomSequence roomSequence, String actor, String room,
                                   long joinAfter, long lastSeq) {
        when(roomSequence.effectiveLastSeq(room, BigInteger.valueOf(lastSeq))).thenReturn(BigInteger.valueOf(lastSeq));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("room_type")).thenReturn("GROUP");
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("direct_peer")).thenReturn(null);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getBoolean("bot_available")).thenReturn(false);
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }

    private ObjectNode textMsg(String id, String seq, String sender, String text) {
        ObjectNode node = json.createObjectNode();
        node.put("messageId", id);
        node.put("seq", seq);
        node.put("senderId", sender);
        node.put("senderType", "HUMAN");
        node.put("kind", "TEXT");
        node.putObject("body").put("text", text);
        node.putArray("mentions");
        node.putNull("inReplyTo");
        node.put("committedAt", "2026-12-27T10:00:00.000Z");
        return node;
    }
}
