package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MessagePipelineSendTest {
    private static final String CLIENT_ID = "11111111-2222-4333-8444-555555555555";
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void mqFailureDeletesSlotIndexAndReceiptWithThreePlainRedisCommandsAndReturns503() throws Exception {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var transactions = mock(PlatformTransactionManager.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var zsets = mock(ZSetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForZSet()).thenReturn(zsets);

        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var relay = mock(OutboxRelayJob.class);
        when(relay.publish(eq("r_1"), anyMap(), isNull(), eq(false))).thenReturn(false);

        var window = new MessageWindow(redis, outbox,
                new StaticListableBeanFactory(Map.of("relay", relay)).getBeanProvider(OutboxRelayJob.class),
                14400, 150, 100, 50);
        var receipts = new SendReceipts(redis, outbox, 86400);
        var roomSequence = mock(RoomSequence.class);
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.valueOf(7));

        var controller = new DirectRoomsController(db, sessions, outbox, transactions, window, receipts,
                new BotPolicy("ALL"), null, roomSequence);
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        stubDirectHumanAccess(db, "u_1", "r_1", "u_2");
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());

        // CLAIM succeeds -> returns PENDING; WRITE succeeds -> returns ZCARD+1 = 1.
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            if (keys.size() == 1 && keys.getFirst().startsWith("aichat:v2:send:")) {
                return inv.getArgument(2, String.class);
            }
            return 1L;
        });

        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello mq failure");

        assertThatThrownBy(() -> controller.send("r_1", body, req))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(503);
                    assertThat(problem.getMessage()).isEqualTo("MESSAGE_DELIVERY_UNAVAILABLE");
                });

        // Plain text human message never opens a MySQL write transaction or updates room.
        verifyNoInteractions(transactions);
        verify(db, never()).update(anyString(), any(Object[].class));
        // Q1: exactly 3 plain Redis DEL/ZREM calls (no rollback Lua script).
        verify(redis).delete("aichat:v2:msg:r_1:7");
        verify(zsets).remove("aichat:v2:recent:r_1", "00000000000000000007");
        verify(redis).delete("aichat:v2:send:u_1:" + CLIENT_ID);
        // Only 2 Lua scripts ran: CLAIM + WRITE (no rollback Lua, no FINISH upgrade to COMMITTED).
        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @SuppressWarnings("unchecked")
    @Test
    void mqSendOkUpgradesReceiptToCommittedAndReturns201WithZeroMysqlWriteTx() throws Exception {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var transactions = mock(PlatformTransactionManager.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var zsets = mock(ZSetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForZSet()).thenReturn(zsets);

        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var relay = mock(OutboxRelayJob.class);
        when(relay.publish(eq("r_1"), anyMap(), isNull(), eq(false))).thenReturn(true);

        var window = new MessageWindow(redis, outbox,
                new StaticListableBeanFactory(Map.of("relay", relay)).getBeanProvider(OutboxRelayJob.class),
                14400, 150, 100, 50);
        var receipts = spy(new SendReceipts(redis, outbox, 86400));
        var roomSequence = mock(RoomSequence.class);
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.valueOf(8));

        var controller = new DirectRoomsController(db, sessions, outbox, transactions, window, receipts,
                new BotPolicy("ALL"), null, roomSequence);
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        stubDirectHumanAccess(db, "u_1", "r_1", "u_2");
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());

        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            Object[] args = inv.getArguments();
            if (keys.size() == 1 && keys.getFirst().startsWith("aichat:v2:send:") && args.length == 3) {
                return inv.getArgument(2, String.class);
            }
            return 1L;
        });

        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello mq ok");

        var response = controller.send("r_1", body, req);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        var payload = json.valueToTree(response.getBody());
        assertThat(payload.at("/receipt/seq").asText()).isEqualTo("8");
        assertThat(payload.at("/receipt/clientMessageId").asText()).isEqualTo(CLIENT_ID);

        verifyNoInteractions(transactions);
        verify(db, never()).update(anyString(), any(Object[].class));
        verify(relay).publish(eq("r_1"), argThat(m -> CLIENT_ID.equals(m.get("clientMessageId"))), isNull(), eq(false));
        verify(receipts).complete(any(), eq("r_1"), eq("1"), anyString(), eq("8"), anyString());
        verify(redis, never()).delete(anyString());
    }

    @SuppressWarnings("unchecked")
    @Test
    void noMqModeStillSucceedsAndBotResultPublishesSourceRunIdWithoutRoomLock() throws Exception {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var transactions = mock(PlatformTransactionManager.class);
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.opsForZSet()).thenReturn(mock(ZSetOperations.class));
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");

        // Empty bean factory simulates aichat.mq.nameserver unset (no OutboxRelayJob bean).
        var noMqWindow = new MessageWindow(redis, outbox,
                new StaticListableBeanFactory().getBeanProvider(OutboxRelayJob.class),
                14400, 150, 100, 50);
        var receipts = new SendReceipts(redis, outbox, 86400);
        var roomSequence = mock(RoomSequence.class);
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.ONE);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            if (keys.size() == 1 && keys.getFirst().startsWith("aichat:v2:send:") && inv.getArguments().length == 3) {
                return inv.getArgument(2, String.class);
            }
            return 1L;
        });

        var controller = new DirectRoomsController(db, sessions, outbox, transactions, noMqWindow, receipts,
                new BotPolicy("ALL"), null, roomSequence);
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        stubDirectHumanAccess(db, "u_1", "r_1", "u_2");
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());

        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "local dev no mq");
        assertThat(controller.send("r_1", body, req).getStatusCode().value()).isEqualTo(201);
        verifyNoInteractions(transactions);

        // BotTasks.result COMPLETED publishes chat.message.committed carrying sourceRunId and never locks/updates room.
        var relay = mock(OutboxRelayJob.class);
        when(relay.publish(eq("r_bot"), anyMap(), eq("run_42"), eq(false))).thenReturn(true);
        var mqWindow = new MessageWindow(redis, outbox,
                new StaticListableBeanFactory(Map.of("relay", relay)).getBeanProvider(OutboxRelayJob.class),
                14400, 150, 100, 50);
        var hosts = mock(Hosts.class);
        var routes = mock(RealtimeRouter.class);
        var botSeq = mock(RoomSequence.class);
        when(botSeq.nextSeq("r_bot")).thenReturn(BigInteger.valueOf(22));
        var tasks = new BotTasks(db, routes, sessions, hosts, outbox, redis, mqWindow,
                new BotPolicy("ALL"), mock(RoomMembersCache.class), botSeq, true);

        var hostReq = new MockHttpServletRequest();
        when(hosts.require(hostReq)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(hosts.byId("hs_1")).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(hosts.routeForShare("h_1")).thenReturn(Map.of("enabled", 1));
        when(db.queryForList(contains("SELECT * FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1")))
                .thenReturn(List.of(Map.of("bot_id", "bot_1", "host_id", "h_1")));
        Map<String, Object> runningTask = new java.util.LinkedHashMap<>();
        runningTask.put("delivery_id", "del_42");
        runningTask.put("run_id", "run_42");
        runningTask.put("room_id", "r_bot");
        runningTask.put("message_id", "m_trig");
        runningTask.put("message_seq", BigInteger.valueOf(21));
        runningTask.put("trigger_user_id", "u_1");
        runningTask.put("trigger_member_epoch", BigInteger.ONE);
        runningTask.put("target_bot_id", "bot_1");
        runningTask.put("target_member_epoch", BigInteger.ONE);
        runningTask.put("host_id", "h_1");
        runningTask.put("state", "RUNNING");
        runningTask.put("state_version", 2);
        Map<String, Object> doneTask = new java.util.LinkedHashMap<>(runningTask);
        doneTask.put("state", "COMPLETED");
        doneTask.put("state_version", 3);
        doneTask.put("reply_message_id", "m_rep");
        doneTask.put("reply_seq", BigInteger.valueOf(22));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_42")))
                .thenReturn(List.of(runningTask), List.of(doneTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE"), eq("run_42")))
                .thenReturn(List.of(runningTask));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class))
                .thenReturn(Timestamp.from(Instant.parse("2026-12-24T12:00:00Z")));

        var resultBody = json.valueToTree(fields("state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "final bot answer"))));
        var outcome = tasks.result("run_42", resultBody, hostReq);
        assertThat(outcome.get("state")).isEqualTo("COMPLETED");
        verify(botSeq).nextSeq("r_bot");
        verify(relay).publish(eq("r_bot"), argThat(m -> "final bot answer".equals(((Map<?, ?>) m.get("body")).get("text"))),
                eq("run_42"), eq(false));
        verify(db, never()).queryForObject(contains("SELECT last_seq FROM room"), eq(BigInteger.class), any());
        verify(db, never()).update(contains("UPDATE room SET last_seq"), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private static void stubDirectHumanAccess(JdbcTemplate db, String actor, String room, String peer) {
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(call -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("direct_peer")).thenReturn(peer);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("last_seq")).thenReturn("0");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            return List.of(call.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }
}
