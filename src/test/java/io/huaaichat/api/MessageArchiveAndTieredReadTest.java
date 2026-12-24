package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MessageArchiveAndTieredReadTest {
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void archiveBatchUsesOnDuplicateKeyIgnoresDeliverUntilAdvancesRoomGreatestAndFlushesOnStop() {
        var db = mock(JdbcTemplate.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        var consumer = mock(DefaultLitePullConsumer.class);

        var archive = new MessageArchiveConsumer(db, tx, outbox, consumer,
                "aichat_v2_events", "aichat_v2_archive", 30_000L, 500, "core-1");

        // Shutdown phase strictly between 0 (DataSource/Lettuce) and Tomcat graceful pause (2147482623).
        assertThat(archive.getPhase())
                .isGreaterThan(0)
                .isLessThan(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE);

        // Event 1: Human message with deliverUntil 2 hours in the past (MUST NOT be dropped!) + clientMessageId.
        var humanEvent = json.valueToTree(fields(
                "eventId", "ev_1",
                "roomId", "r_1",
                "deliverUntil", Instant.now().minusSeconds(7200).toEpochMilli(),
                "message", fields(
                        "messageId", "m_1", "seq", "10", "senderId", "u_1", "senderType", "HUMAN",
                        "kind", "TEXT", "body", fields("text", "old human msg"),
                        "mentions", List.of("bot_1"), "inReplyTo", null,
                        "committedAt", "2026-12-24T10:00:00.000Z", "clientMessageId", "cid_1")));

        // Event 2: Bot terminal reply in same room with sourceRunId and newer seq=11.
        var botEvent = json.valueToTree(fields(
                "eventId", "ev_2",
                "roomId", "r_1",
                "sourceRunId", "run_99",
                "deliverUntil", 1L, // ancient deliverUntil — still archived!
                "message", fields(
                        "messageId", "m_2", "seq", "11", "senderId", "bot_1", "senderType", "BOT",
                        "kind", "TEXT", "body", fields("text", "bot answer"),
                        "mentions", List.of(), "inReplyTo", "m_1",
                        "committedAt", "2026-12-24T10:01:00.000Z")));

        assertThat(archive.enqueue(humanEvent)).isTrue();
        assertThat(archive.enqueue(botEvent)).isTrue();
        assertThat(archive.bufferedCount()).isEqualTo(2);

        // First flush fails transiently -> MQ offset MUST NOT be committed and buffer stays intact.
        when(db.update(anyString(), any(Object[].class))).thenThrow(new QueryTimeoutException("transient"));
        assertThatThrownBy(archive::flushBufferedAndCommit).isInstanceOf(QueryTimeoutException.class);
        verify(consumer, never()).commitSync();
        assertThat(archive.bufferedCount()).isEqualTo(2);

        // Retry via shutdown stop() succeeds -> flushes buffer, uses ON DUPLICATE KEY UPDATE id = id (never INSERT IGNORE),
        // advances room.last_seq with GREATEST(last_seq, 11), commits MQ offset, then shuts down consumer.
        reset(db);
        when(db.update(anyString(), any(Object[].class))).thenReturn(2);
        archive.stop();

        var insertSql = ArgumentCaptor.forClass(String.class);
        var insertArgs = ArgumentCaptor.forClass(Object[].class);
        verify(db).update(insertSql.capture(), insertArgs.capture());
        assertThat(insertSql.getValue())
                .contains("INSERT INTO chat_message")
                .contains("client_message_id")
                .contains("source_run_id")
                .contains("ON DUPLICATE KEY UPDATE id = id")
                .doesNotContainIgnoringCase("INSERT IGNORE");
        Object[] args = insertArgs.getValue();
        assertThat(args).hasSize(24);
        assertThat(args[0]).isEqualTo("m_1");
        assertThat(args[9]).isNull(); // source_run_id for human
        assertThat(args[10]).isEqualTo("cid_1"); // client_message_id for human
        assertThat(args[12]).isEqualTo("m_2");
        assertThat(args[21]).isEqualTo("run_99"); // source_run_id for bot
        assertThat(args[22]).isNull(); // client_message_id for bot

        var roomSql = ArgumentCaptor.forClass(String.class);
        var roomBatch = ArgumentCaptor.forClass(List.class);
        verify(db).batchUpdate(roomSql.capture(), roomBatch.capture());
        assertThat(roomSql.getValue())
                .contains("UPDATE room")
                .contains("GREATEST(last_seq, ?)")
                .contains("GREATEST(updated_at, ?)");
        List<Object[]> roomArgs = roomBatch.getValue();
        assertThat(roomArgs).hasSize(1);
        assertThat(roomArgs.getFirst()[0]).isEqualTo(BigInteger.valueOf(11));
        assertThat(roomArgs.getFirst()[1]).isEqualTo(LocalDateTime.ofInstant(Instant.parse("2026-12-24T10:01:00.000Z"), ZoneOffset.UTC));
        assertThat(roomArgs.getFirst()[2]).isEqualTo("r_1");

        var ordered = inOrder(db, consumer);
        ordered.verify(db).update(anyString(), any(Object[].class));
        ordered.verify(db).batchUpdate(anyString(), anyList());
        ordered.verify(consumer).commitSync();
        ordered.verify(consumer).shutdown();
        assertThat(archive.bufferedCount()).isZero();
    }

    @SuppressWarnings("unchecked")
    @Test
    void pollBackpressureSkipsPollWhenFlushFailsAndIsolatesPoisonMessagesAndRecords() {
        var db = mock(JdbcTemplate.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        var consumer = mock(DefaultLitePullConsumer.class);

        var archive = new MessageArchiveConsumer(db, tx, outbox, consumer,
                "aichat_v2_events", "aichat_v2_archive", 30_000L, 2, "core-1");

        // 1. Poison JSON message in same poll batch as 2 valid messages: poison is skipped, 2 valid messages buffered.
        var poisonExt = new MessageExt();
        poisonExt.setMsgId("mq_poison");
        poisonExt.setQueueId(1);
        poisonExt.setQueueOffset(10L);
        poisonExt.setBody("{not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var good1 = new MessageExt();
        good1.setMsgId("mq_good1");
        good1.setBody(outbox.encode(fields("eventId", "e1", "roomId", "r_1", "message", fields(
                "messageId", "m_good", "seq", "1", "senderId", "u_1", "senderType", "HUMAN",
                "kind", "TEXT", "body", fields("text", "ok"), "committedAt", "2026-12-24T10:00:00Z")))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var badRecord = new MessageExt();
        badRecord.setMsgId("mq_badrec");
        badRecord.setBody(outbox.encode(fields("eventId", "e2", "roomId", "r_1", "message", fields(
                "messageId", "m_bad", "seq", "2", "senderId", "u_1", "senderType", "HUMAN",
                "kind", "TEXT", "body", fields("text", "bad"), "committedAt", "2026-12-24T10:01:00Z")))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        when(consumer.poll(anyLong())).thenReturn(List.of(poisonExt, good1, badRecord));
        // First flush fails with transient timeout -> buffer stays at size 2 (>= batchSize).
        when(db.update(anyString(), any(Object[].class))).thenThrow(new QueryTimeoutException("mysql down"));
        assertThatThrownBy(archive::pollOnce).isInstanceOf(QueryTimeoutException.class);
        assertThat(archive.bufferedCount()).isEqualTo(2);
        verify(consumer, times(1)).poll(anyLong());
        verify(consumer, never()).commitSync();

        // 2. Backpressure: while buffer is full (size 2 >= batchSize 2), next pollOnce retries flush WITHOUT calling consumer.poll().
        assertThatThrownBy(archive::pollOnce).isInstanceOf(QueryTimeoutException.class);
        verify(consumer, times(1)).poll(anyLong()); // Still only 1 poll!
        verify(consumer, never()).commitSync();

        // 3. Batch DataIntegrityViolationException degrades to per-record insert: good record succeeds & updates room watermark, bad record skipped.
        reset(db);
        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Object[] args = inv.getArguments();
            // Mockito flattens varargs: [sql, id, roomId, ...]; batch (2 records) has 1 + 24 = 25 args.
            if (args.length > 13) {
                throw new DataIntegrityViolationException("batch constraint");
            }
            if ("m_bad".equals(args[1])) {
                throw new DataIntegrityViolationException("single bad record");
            }
            return 1;
        });

        archive.pollOnce();
        verify(consumer, times(1)).poll(anyLong()); // Still no new poll while draining full buffer!
        verify(consumer, times(1)).commitSync();
        assertThat(archive.bufferedCount()).isZero();

        var roomBatch = ArgumentCaptor.forClass(List.class);
        verify(db).batchUpdate(contains("UPDATE room"), roomBatch.capture());
        List<Object[]> watermarks = roomBatch.getValue();
        assertThat(watermarks).hasSize(1);
        assertThat(watermarks.getFirst()[0]).isEqualTo(BigInteger.ONE); // Only m_good (seq=1) advanced watermark!
    }

    @SuppressWarnings("unchecked")
    @Test
    void tieredHistoryFallbackMergesDeduplicatesFiltersSenderClientIdAndSetsHistoryStartSeqNull() {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var window = mock(MessageWindow.class);
        var seq = mock(RoomSequence.class);
        var direct = new DirectRoomsController(db, sessions, outbox, mock(PlatformTransactionManager.class),
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, seq);

        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_alice", "WINDOWS", Instant.MAX, Map.of()));
        when(seq.effectiveLastSeq("r_1", BigInteger.valueOf(5))).thenReturn(BigInteger.valueOf(1005));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_alice"), eq("r_1"))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("5");
            when(rs.getString("membership_version")).thenReturn("1");
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
        when(db.queryForList(contains("FROM user_block"), eq(String.class), eq("u_alice"), eq("u_alice")))
                .thenReturn(List.of("u_blocked"));

        // Redis has a middle hole: [1005, 1003] (1004 missing in Redis while archived in MySQL).
        ObjectNode redis1005 = json.createObjectNode()
                .put("messageId", "m_1005").put("seq", "1005").put("senderId", "u_alice")
                .put("senderType", "HUMAN").put("kind", "TEXT").put("clientMessageId", "cid_1005")
                .put("committedAt", "2026-12-24T12:00:00Z");
        redis1005.putObject("body").put("text", "from redis 1005");
        ObjectNode redis1003 = json.createObjectNode()
                .put("messageId", "m_1003").put("seq", "1003").put("senderId", "u_alice")
                .put("senderType", "HUMAN").put("kind", "TEXT").put("clientMessageId", "cid_1003")
                .put("committedAt", "2026-12-24T11:58:00Z");
        redis1003.putObject("body").put("text", "from redis 1003");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(redis1005, redis1003));

        Map<String, Object> dbRowHole1004 = new LinkedHashMap<>();
        dbRowHole1004.put("id", "m_1004");
        dbRowHole1004.put("room_id", "r_1");
        dbRowHole1004.put("seq", BigInteger.valueOf(1004));
        dbRowHole1004.put("sender_id", "u_alice");
        dbRowHole1004.put("sender_type", "HUMAN");
        dbRowHole1004.put("kind", "TEXT");
        dbRowHole1004.put("body_json", "{\"text\":\"archived hole 1004\"}");
        dbRowHole1004.put("mentions_json", "[]");
        dbRowHole1004.put("in_reply_to", null);
        dbRowHole1004.put("source_run_id", null);
        dbRowHole1004.put("client_message_id", "cid_alice_1004");
        dbRowHole1004.put("committed_at", LocalDateTime.of(2026, 12, 24, 11, 59, 0));

        Map<String, Object> dbRowBob = new LinkedHashMap<>();
        dbRowBob.put("id", "m_4");
        dbRowBob.put("room_id", "r_1");
        dbRowBob.put("seq", BigInteger.valueOf(4));
        dbRowBob.put("sender_id", "u_bob");
        dbRowBob.put("sender_type", "HUMAN");
        dbRowBob.put("kind", "TEXT");
        dbRowBob.put("body_json", "{\"text\":\"archived bob\"}");
        dbRowBob.put("mentions_json", "[]");
        dbRowBob.put("in_reply_to", null);
        dbRowBob.put("source_run_id", null);
        dbRowBob.put("client_message_id", "cid_bob_secret");
        dbRowBob.put("committed_at", LocalDateTime.of(2026, 12, 24, 10, 0, 0));

        when(db.queryForList(contains("FROM chat_message"), any(Object[].class)))
                .thenReturn(List.of(dbRowHole1004, dbRowBob));

        var response = direct.messages("r_1", null, 3, req);
        assertThat(response.get("historyStartSeq")).isNull();
        assertThat(response.get("hasMore")).isEqualTo(true);
        var messages = (List<ObjectNode>) response.get("messages");
        assertThat(messages).hasSize(3);
        // Middle hole m_1004 recovered from MySQL and merged in ascending seq order: 1003, 1004, 1005.
        assertThat(messages.get(0).path("messageId").asText()).isEqualTo("m_1003");
        assertThat(messages.get(1).path("messageId").asText()).isEqualTo("m_1004");
        assertThat(messages.get(1).path("clientMessageId").asText()).isEqualTo("cid_alice_1004");
        assertThat(messages.get(2).path("messageId").asText()).isEqualTo("m_1005");

        // Verify fallback SQL uses upper+1 (1006), limit+1 (4), and NOT EXISTS user_block (no NOT IN).
        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        var argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db).queryForList(sqlCaptor.capture(), argsCaptor.capture());
        assertThat(sqlCaptor.getValue())
                .contains("NOT EXISTS (SELECT 1 FROM user_block")
                .doesNotContain("NOT IN");
        assertThat(argsCaptor.getValue()).containsExactly(
                "r_1", BigInteger.valueOf(1006), BigInteger.ZERO, "u_alice", "u_alice", 4);

        // Now ask with limit=4: m_4 (from Bob) MUST strip Bob's clientMessageId!
        var pageWithBob = direct.messages("r_1", null, 4, req);
        assertThat(pageWithBob.get("historyStartSeq")).isNull();
        var allFour = (List<ObjectNode>) pageWithBob.get("messages");
        assertThat(allFour).hasSize(4);
        assertThat(allFour.get(0).path("messageId").asText()).isEqualTo("m_4");
        assertThat(allFour.get(0).has("clientMessageId")).isFalse();

        // Redis unavailable still returns 503 MESSAGE_CACHE_UNAVAILABLE (never fabricates empty page).
        when(window.read(any(MessageWindow.Range.class)))
                .thenThrow(ChatApi.problem(503, "MESSAGE_CACHE_UNAVAILABLE"));
        assertThatThrownBy(() -> direct.messages("r_1", null, 2, req))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(503);
                    assertThat(problem.getMessage()).isEqualTo("MESSAGE_CACHE_UNAVAILABLE");
                });
        // Also verify Redis exception inside RoomSequence maps to 503.
        when(seq.effectiveLastSeq("r_1", BigInteger.valueOf(5)))
                .thenThrow(new RedisConnectionFailureException("down"));
        assertThatThrownBy(() -> direct.messages("r_1", null, 2, req))
                .isInstanceOf(RedisConnectionFailureException.class);
    }
}
