package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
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

        // First flush fails -> MQ offset MUST NOT be committed and buffer stays intact.
        when(db.update(anyString(), any(Object[].class))).thenThrow(new DataIntegrityViolationException("transient"));
        assertThatThrownBy(archive::flushBufferedAndCommit).isInstanceOf(DataIntegrityViolationException.class);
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

        // Redis only has newest message seq=1005 (after +1000 jump), limit=2 -> falls back to MySQL chat_message.
        ObjectNode redisRow = json.createObjectNode()
                .put("messageId", "m_1005").put("seq", "1005").put("senderId", "u_alice")
                .put("senderType", "HUMAN").put("kind", "TEXT").put("clientMessageId", "cid_1005")
                .put("committedAt", "2026-12-24T12:00:00Z");
        redisRow.putObject("body").put("text", "from redis");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(redisRow));

        Map<String, Object> dbRowAlice = new LinkedHashMap<>();
        dbRowAlice.put("id", "m_5");
        dbRowAlice.put("room_id", "r_1");
        dbRowAlice.put("seq", BigInteger.valueOf(5));
        dbRowAlice.put("sender_id", "u_alice");
        dbRowAlice.put("sender_type", "HUMAN");
        dbRowAlice.put("kind", "TEXT");
        dbRowAlice.put("body_json", "{\"text\":\"archived self\"}");
        dbRowAlice.put("mentions_json", "[]");
        dbRowAlice.put("in_reply_to", null);
        dbRowAlice.put("source_run_id", null);
        dbRowAlice.put("client_message_id", "cid_alice_5");
        dbRowAlice.put("committed_at", LocalDateTime.of(2026, 12, 24, 11, 0, 0));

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
                .thenReturn(List.of(dbRowAlice, dbRowBob));

        var response = direct.messages("r_1", null, 2, req);
        assertThat(response.get("historyStartSeq")).isNull();
        assertThat(response.get("hasMore")).isEqualTo(true);
        var messages = (List<ObjectNode>) response.get("messages");
        assertThat(messages).hasSize(2);
        // Ascending seq order: m_5 (archived self, keeps clientMessageId) then m_1005 (redis self).
        assertThat(messages.get(0).path("messageId").asText()).isEqualTo("m_5");
        assertThat(messages.get(0).path("clientMessageId").asText()).isEqualTo("cid_alice_5");
        assertThat(messages.get(1).path("messageId").asText()).isEqualTo("m_1005");

        // Now ask with limit=3: m_4 (from Bob) MUST strip Bob's clientMessageId!
        var pageWithBob = direct.messages("r_1", null, 3, req);
        assertThat(pageWithBob.get("historyStartSeq")).isNull();
        var allThree = (List<ObjectNode>) pageWithBob.get("messages");
        assertThat(allThree).hasSize(3);
        assertThat(allThree.get(0).path("messageId").asText()).isEqualTo("m_4");
        assertThat(allThree.get(0).has("clientMessageId")).isFalse();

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
