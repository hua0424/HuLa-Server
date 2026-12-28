package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.huaaichat.ws.HostIdentity;
import io.huaaichat.ws.HttpCoreWsCallbackAdapter;
import io.huaaichat.ws.WsConnection;
import io.huaaichat.ws.WsConnectionHub;
import io.huaaichat.ws.WsDeliveryPort;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Issue #632 Group 3: Hot group fanout (onlineBatch 2 RTT, shared message view, localByActor O(1),
 * virtual-thread dispatch / WS auth / async run.progress) and BotTasks lock slimming + status batch query.
 */
class HotFanoutAndBotTasksTest {
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void chatRoutesOnlineBatchUsesTwoRttsCleansStaleMembersAndMaintainsO1LocalByActorIndex() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        Map<String, Set<String>> uconns = Map.of(
                "aichat:v2:uconns:u_1", Set.of("ce_1a", "ce_1stale"),
                "aichat:v2:uconns:u_2", Set.of("ce_2a"),
                "aichat:v2:uconns:u_3", Set.of());
        Map<String, String> connKv = Map.of(
                "aichat:v2:conn:u_1:ce_1a", "{\"sessionId\":\"s1\",\"podUid\":\"gw-1\"}",
                "aichat:v2:conn:u_2:ce_2a", "{\"sessionId\":\"s2\",\"podUid\":\"gw-2\"}");
        List<String> pruned = new ArrayList<>();

        when(redis.executePipelined(any(SessionCallback.class))).thenAnswer(inv -> {
            SessionCallback<?> cb = inv.getArgument(0);
            List<Object> results = new ArrayList<>();
            RedisOperations<String, String> ops = mock(RedisOperations.class);
            SetOperations<String, String> pipeSets = mock(SetOperations.class);
            when(ops.opsForSet()).thenReturn(pipeSets);
            when(pipeSets.members(anyString())).thenAnswer(m -> {
                results.add(uconns.getOrDefault(m.getArgument(0), Set.of()));
                return null;
            });
            when(pipeSets.remove(anyString(), any())).thenAnswer(m -> {
                String k = m.getArgument(0);
                for (int idx = 1; idx < m.getArguments().length; idx++) {
                    pruned.add(k + ":" + m.getArgument(idx));
                }
                results.add(1L);
                return null;
            });
            cb.execute(ops);
            return results;
        });
        when(values.multiGet(anyCollection())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            for (String k : keys) out.add(connKv.get(k));
            return out;
        });

        var router = new RealtimeRouter(redis, json, mock(WsDeliveryPort.class), "secret");
        var hub = new WsConnectionHub(redis, json, "gw-1", "secret", true);
        var resolved = router.onlineBatch(List.of("u_1", "u_2", "u_3", "u_1"));

        // Exactly 1 pipeline SMEMBERS + 1 MGET + 1 pipeline SREM for stale member = 2 read RTTs + 1 cleanup RTT.
        verify(redis, times(2)).executePipelined(any(SessionCallback.class));
        verify(values, times(1)).multiGet(anyCollection());
        assertThat(resolved).containsOnlyKeys("u_1", "u_2");
        assertThat(resolved.get("u_1")).containsOnlyKeys("ce_1a");
        assertThat(pruned).containsExactly("aichat:v2:uconns:u_1:ce_1stale");

        // localByActor O(1) index: EPOCH_MISMATCH while actor has another local conn; CONN_NOT_FOUND once all removed.
        var sets = mock(SetOperations.class);
        when(redis.opsForSet()).thenReturn(sets);
        var ch1 = new EmbeddedChannel();
        var ch2 = new EmbeddedChannel();
        try {
            var c1 = new WsConnection("u_1", "s1", "WINDOWS", "ce_live1", ch1);
            var c2 = new WsConnection("u_1", "s2", "H5", "ce_live2", ch2);
            hub.registerLocal(c1);
            hub.registerLocal(c2);

            var missWhileActive = hub.deliverLocal(json.valueToTree(fields("items", List.of(
                    fields("eventId", "ev_1", "targetChannel", "chat", "actorId", "u_1",
                            "connectionEpoch", "ce_old", "frame", fields("v", 2, "type", "rooms.changed"))))), "core-1");
            assertThat(json.valueToTree(missWhileActive).at("/items/0/status").asText()).isEqualTo("EPOCH_MISMATCH");

            hub.remove(c1);
            var stillHasC2 = hub.deliverLocal(json.valueToTree(fields("items", List.of(
                    fields("eventId", "ev_2", "targetChannel", "chat", "actorId", "u_1",
                            "connectionEpoch", "ce_live1", "frame", fields("v", 2, "type", "rooms.changed"))))), "core-1");
            assertThat(json.valueToTree(stillHasC2).at("/items/0/status").asText()).isEqualTo("EPOCH_MISMATCH");

            hub.remove(c2);
            var allGone = hub.deliverLocal(json.valueToTree(fields("items", List.of(
                    fields("eventId", "ev_3", "targetChannel", "chat", "actorId", "u_1",
                            "connectionEpoch", "ce_live2", "frame", fields("v", 2, "type", "rooms.changed"))))), "core-1");
            assertThat(json.valueToTree(allGone).at("/items/0/status").asText()).isEqualTo("CONN_NOT_FOUND");
        } finally {
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
            router.shutdown();
        }
    }

    @Test
    void outboxRelayJobSharesSingleViewWithoutClientMessageIdForReceiversAndSpecializesSender() throws Exception {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var roomMembers = mock(RoomMembersCache.class);
        when(roomMembers.activeHumans("r_1")).thenReturn(List.of(
                new RoomMembersCache.Member("u_sender", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_r1", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_r2", "1", BigInteger.ZERO)));
        Map<String, JsonNode> rMap = Map.of("ce_1", json.valueToTree(fields("sessionId", "s", "podUid", "gw-1")));
        when(routes.onlineBatch(anyCollection())).thenReturn(Map.of("u_sender", rMap, "u_r1", rMap, "u_r2", rMap));

        var relay = new OutboxRelayJob(db, routes, outbox, roomMembers, "namesrv:9876", "events", "group", "core-1");
        JsonNode event = json.valueToTree(fields(
                "eventId", "ev_share",
                "roomId", "r_1",
                "deliverUntil", Long.MAX_VALUE,
                "message", fields("messageId", "m_1", "seq", "5", "senderId", "u_sender", "senderType", "HUMAN",
                        "kind", "TEXT", "body", fields("text", "hi"), "clientMessageId", "cid_only_sender")));

        relay.consume("chat.message.committed", event);

        var r1Captor = ArgumentCaptor.forClass(JsonNode.class);
        var r2Captor = ArgumentCaptor.forClass(JsonNode.class);
        var senderCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(routes).deliverToRoutes(eq("ev_share"), eq("u_r1"), anyMap(), isNull(), eq("chat.message"), r1Captor.capture(), anyMap());
        verify(routes).deliverToRoutes(eq("ev_share"), eq("u_r2"), anyMap(), isNull(), eq("chat.message"), r2Captor.capture(), anyMap());
        verify(routes).deliverToRoutes(eq("ev_share"), eq("u_sender"), anyMap(), isNull(), eq("chat.message"), senderCaptor.capture(), anyMap());

        // Receivers share the exact same message node instance without clientMessageId; sender gets clientMessageId.
        assertThat(r1Captor.getValue().path("message")).isSameAs(r2Captor.getValue().path("message"));
        assertThat(r1Captor.getValue().at("/message/clientMessageId").isMissingNode()).isTrue();
        assertThat(senderCaptor.getValue().at("/message/clientMessageId").asText()).isEqualTo("cid_only_sender");
    }

    @Test
    void virtualThreadsExecuteDispatchWsAuthHostFrameAndNonBlockingRunProgress() throws Exception {
        // 1. Gateway run.progress is async fire-and-forget: returns immediately even when Core blocks for 400ms.
        var coreReceived = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v2/core/host/run-progress", exchange -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
            coreReceived.countDown();
        });
        server.createContext("/internal/v2/ws/deliver-batch", exchange -> {
            byte[] resp = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        var channel = new EmbeddedChannel();
        var hub = new WsConnectionHub(mock(StringRedisTemplate.class), json, "gw-1", "s3cr3t", true);
        var callback = new HttpCoreWsCallbackAdapter(json, "gw-1", "s3cr3t",
                "http://127.0.0.1:" + server.getAddress().getPort(), 2500L);
        var dispatchedOnVirtual = new AtomicBoolean(false);
        var deliveryStub = new WsDeliveryPort() {
            @Override
            public void deliverBatch(String targetPod, List<Map<String, Object>> items) {
                dispatchedOnVirtual.set(Thread.currentThread().isVirtual());
            }

            @Override
            public void kick(String targetPod, JsonNode kickPayload) {}

            @Override
            public JsonNode hostRpc(String targetPod, JsonNode rpcRequest) {
                return json.createObjectNode().put("status", "OFFLINE");
            }
        };
        var router = new RealtimeRouter(mock(StringRedisTemplate.class), json, deliveryStub, "s3cr3t");
        try {
            var conn = new WsConnection("h_1", "hs_1", "HOST", "ce_1", channel);
            var progressFrame = json.valueToTree(fields("v", 2, "type", "run.progress",
                    "payload", fields("runId", "run_1", "chunkSeq", 1, "text", "streaming...")));
            long t0 = System.nanoTime();
            assertThat(hub.hostFrame(conn, progressFrame, callback)).isTrue();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(elapsedMs).isLessThan(150L);
            assertThat(coreReceived.await(3, TimeUnit.SECONDS)).isTrue();

            // 2. RealtimeRouter.dispatch() executes WsDeliveryPort.deliverBatch on a Java 21 virtual thread (behavioral assertion).
            router.dispatch(Map.of("gw-1", List.of(fields("eventId", "ev_vt", "targetChannel", "chat",
                    "actorId", "u_1", "connectionEpoch", "ce_1", "frame", fields("v", 2, "type", "rooms.changed")))));
            assertThat(dispatchedOnVirtual.get()).isTrue();
        } finally {
            router.shutdown();
            server.stop(0);
            channel.finishAndReleaseAll();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void botTasksRemovesThreeRoomLocksZeroWriteTxOnSteadyHeartbeatAndBatchesStatus() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var redis = mock(StringRedisTemplate.class);
        var window = mock(MessageWindow.class);
        var roomMembers = mock(RoomMembersCache.class);
        var roomSequence = mock(RoomSequence.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());

        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window,
                new BotPolicy("ALL"), roomMembers, roomSequence, true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        var conn = new HostIdentity("h_1", "hs_1", "ce_1");
        when(routes.isCurrentHost("h_1", "ce_1")).thenReturn(true);
        when(hosts.byId("hs_1")).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(hosts.route("h_1", true)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));

        // 1. Steady-state RUNNING heartbeat: ZERO MySQL write transaction, ZERO lockRoom(), invokes constant RENEW_RUN_HB!
        Map<String, Object> runningTask = new LinkedHashMap<>();
        runningTask.put("delivery_id", "del_1");
        runningTask.put("run_id", "run_1");
        runningTask.put("host_id", "h_1");
        runningTask.put("room_id", "r_1");
        runningTask.put("room_type", "GROUP");
        runningTask.put("message_id", "m_1");
        runningTask.put("message_seq", BigInteger.valueOf(5));
        runningTask.put("trigger_user_id", "u_1");
        runningTask.put("trigger_member_epoch", BigInteger.ONE);
        runningTask.put("target_bot_id", "bot_1");
        runningTask.put("target_member_epoch", BigInteger.ONE);
        runningTask.put("state", "RUNNING");
        runningTask.put("state_version", 2);
        runningTask.put("expected_connection_epoch", "ce_1");
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_1"))).thenReturn(List.of(runningTask));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        tasks.heartbeat(conn, json.valueToTree(fields("runId", "run_1", "botId", "bot_1", "state", "RUNNING", "progressSeq", 9)));
        verifyNoInteractions(txManager);
        verify(db, never()).update(anyString(), any(Object[].class));
        verify(db, never()).queryForObject(contains("FROM room WHERE id=? FOR UPDATE"), eq(BigInteger.class), anyString());
        verify(redis, times(1)).execute(eq(BotTasks.RENEW_RUN_HB), eq(List.of("aichat:v2:runhb:run_1")),
                eq("RUNNING"), anyString(), eq("9"));

        // 1b. Replaced old connection (epoch != active_connection_epoch) is rejected cleanly without touching Redis or txManager.
        clearInvocations(redis, txManager);
        var staleConn = new HostIdentity("h_1", "hs_1", "ce_old");
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(true);
        tasks.heartbeat(staleConn, json.valueToTree(fields("runId", "run_1", "botId", "bot_1", "state", "RUNNING", "progressSeq", 10)));
        verifyNoInteractions(txManager, redis);

        // 2. First QUEUED -> RUNNING heartbeat: runs short tx, still ZERO lockRoom(), renews RENEW_RUN_HB outside/after commit!
        Map<String, Object> queuedTask = new LinkedHashMap<>(runningTask);
        queuedTask.put("state", "QUEUED");
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_q")))
                .thenReturn(List.of(queuedTask), List.of(runningTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE"), eq("run_q")))
                .thenReturn(List.of(queuedTask));
        when(db.queryForList(eq("SELECT * FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1, "deleted_at", null)));

        tasks.heartbeat(conn, json.valueToTree(fields("runId", "run_q", "botId", "bot_1", "state", "RUNNING", "progressSeq", 1)));
        verify(txManager, times(1)).getTransaction(any(TransactionDefinition.class));
        verify(db, times(1)).update(contains("UPDATE bot_task SET state='RUNNING'"), eq("run_q"));
        verify(redis, times(1)).execute(eq(BotTasks.RENEW_RUN_HB), eq(List.of("aichat:v2:runhb:run_q")),
                eq("RUNNING"), anyString(), eq("1"));
        verify(db, never()).queryForObject(contains("FROM room WHERE id=? FOR UPDATE"), eq(BigInteger.class), anyString());

        // 3. receipt() and expire() also do NOT call lockRoom()!
        Map<String, Object> pendingTask = new LinkedHashMap<>(runningTask);
        pendingTask.put("state", "PENDING_HANDOVER");
        pendingTask.put("handover_deadline", Timestamp.from(Instant.now().plusSeconds(30)));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE delivery_id=?"), eq("del_1"))).thenReturn(List.of(pendingTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE delivery_id=? FOR UPDATE"), eq("del_1"))).thenReturn(List.of(pendingTask));
        tasks.receipt(conn, json.valueToTree(fields("deliveryId", "del_1", "botId", "bot_1")));

        when(db.queryForList(contains("WHERE state='PENDING_HANDOVER' AND handover_deadline<UTC_TIMESTAMP(3)")))
                .thenReturn(List.of(fields("delivery_id", "del_exp", "host_id", "h_1", "target_bot_id", "bot_1", "room_id", "r_1")));
        when(db.update(contains("SET state='DELIVERY_EXPIRED'"), eq("del_exp"))).thenReturn(1);
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE delivery_id=?"), eq("del_exp"))).thenReturn(List.of(pendingTask));
        tasks.expire();
        verify(db, never()).queryForObject(contains("FROM room WHERE id=? FOR UPDATE"), eq(BigInteger.class), anyString());

        // 4. status() with 5 messageIds: 1 room access query + 1 IN(...) batch SQL + 1 pipelined Redis heartbeat batch (zero N+1!).
        clearInvocations(db, redis);
        var req = new MockHttpServletRequest("POST", "/api/v2/rooms/r_1/tasks/status");
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_1", "u_root", "WINDOWS", Instant.MAX, Map.of()));
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.valueOf(20))).thenReturn(BigInteger.valueOf(20));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_root"), eq("r_1"))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("room_type")).thenReturn("GROUP");
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("2");
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("20");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("direct_peer")).thenReturn(null);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getBoolean("bot_available")).thenReturn(false);
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });

        Map<String, Object> b2bRow = new LinkedHashMap<>(runningTask);
        b2bRow.put("delivery_id", "del_b2b");
        b2bRow.put("run_id", "run_b2b");
        b2bRow.put("message_id", "m_2");
        b2bRow.put("trigger_user_id", "bot_a");
        b2bRow.put("root_trigger_user_id", "u_root");
        b2bRow.put("accepted_at", Timestamp.from(Instant.parse("2026-12-27T11:59:00Z")));
        when(db.queryForList(contains("t.message_id IN (?,?,?,?,?)"), any(Object[].class)))
                .thenReturn(List.of(runningTask, b2bRow));
        AtomicInteger pipeCount = new AtomicInteger();
        when(redis.executePipelined(any(SessionCallback.class))).thenAnswer(inv -> {
            pipeCount.incrementAndGet();
            SessionCallback<?> cb = inv.getArgument(0);
            RedisOperations<String, String> ops = mock(RedisOperations.class);
            when(ops.opsForHash()).thenReturn(mock(HashOperations.class));
            cb.execute(ops);
            return List.of("2026-12-27T12:00:00.000Z", "2026-12-27T12:00:05.000Z");
        });

        var statusResp = tasks.status("r_1", json.valueToTree(fields(
                "messageIds", List.of("m_1", "m_2", "m_3", "m_4", "m_5"))), req);
        var items = (List<Map<String, Object>>) statusResp.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("lastHeartbeatAt")).isEqualTo("2026-12-27T12:00:00.000Z");
        assertThat(items.get(1).get("deliveryId")).isEqualTo("del_b2b");
        assertThat(items.get(1).get("lastHeartbeatAt")).isEqualTo("2026-12-27T12:00:05.000Z");
        verify(db, times(1)).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_root"), eq("r_1"));
        verify(db, times(1)).queryForList(contains("t.message_id IN (?,?,?,?,?)"), any(Object[].class));
        assertThat(pipeCount.get()).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    void botTasksHeartbeatUsesActiveConnectionEpochInsteadOfExpectedAndSupportsHostReconnect() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var redis = mock(StringRedisTemplate.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());

        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, mock(MessageWindow.class),
                new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        // Host reconnected: bot_task still holds initial expected_connection_epoch="ce_old",
        // while bot_host.active_connection_epoch has advanced to "ce_new".
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_new"));
        when(hosts.route("h_1", true)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_new"));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);
        when(db.queryForList(eq("SELECT * FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1, "deleted_at", null)));

        Map<String, Object> runningTask = new LinkedHashMap<>();
        runningTask.put("delivery_id", "del_rc");
        runningTask.put("run_id", "run_rc");
        runningTask.put("host_id", "h_1");
        runningTask.put("room_id", "r_1");
        runningTask.put("message_id", "m_1");
        runningTask.put("message_seq", BigInteger.valueOf(5));
        runningTask.put("trigger_user_id", "u_1");
        runningTask.put("trigger_member_epoch", BigInteger.ONE);
        runningTask.put("target_bot_id", "bot_1");
        runningTask.put("target_member_epoch", BigInteger.ONE);
        runningTask.put("state", "RUNNING");
        runningTask.put("state_version", 2);
        runningTask.put("expected_connection_epoch", "ce_old");
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_rc"))).thenReturn(List.of(runningTask));

        // 1. Replaced old connection (epoch == expected_connection_epoch != active_connection_epoch) is REJECTED.
        var replacedConn = new HostIdentity("h_1", "hs_1", "ce_old");
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(true);
        tasks.heartbeat(replacedConn, json.valueToTree(fields("runId", "run_rc", "botId", "bot_1", "state", "RUNNING", "progressSeq", 2)));
        verifyNoInteractions(txManager, redis);

        // 2. Active epoch failing Redis currentHost fence is also REJECTED.
        var unfencedConn = new HostIdentity("h_1", "hs_1", "ce_new");
        when(routes.isCurrentHost("h_1", "ce_new")).thenReturn(false);
        tasks.heartbeat(unfencedConn, json.valueToTree(fields("runId", "run_rc", "botId", "bot_1", "state", "RUNNING", "progressSeq", 3)));
        verifyNoInteractions(txManager, redis);

        // 3. New connection (epoch == active_connection_epoch != expected_connection_epoch) + currentHost=true:
        //    steady RUNNING renews with ZERO write tx and reuses single hosts.route(..., false) lookup!
        clearInvocations(hosts);
        when(routes.isCurrentHost("h_1", "ce_new")).thenReturn(true);
        tasks.heartbeat(unfencedConn, json.valueToTree(fields("runId", "run_rc", "botId", "bot_1", "state", "RUNNING", "progressSeq", 4)));
        verify(hosts, times(1)).route("h_1", false);
        verifyNoInteractions(txManager);
        verify(redis, times(1)).execute(eq(BotTasks.RENEW_RUN_HB), eq(List.of("aichat:v2:runhb:run_rc")),
                eq("RUNNING"), anyString(), eq("4"));

        // 4. Reconnected new connection also transitions QUEUED -> RUNNING cleanly despite expected_connection_epoch="ce_old"!
        Map<String, Object> queuedTask = new LinkedHashMap<>(runningTask);
        queuedTask.put("run_id", "run_rc_q");
        queuedTask.put("state", "QUEUED");
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_rc_q")))
                .thenReturn(List.of(queuedTask), List.of(runningTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE"), eq("run_rc_q")))
                .thenReturn(List.of(queuedTask));
        tasks.heartbeat(unfencedConn, json.valueToTree(fields("runId", "run_rc_q", "botId", "bot_1", "state", "RUNNING", "progressSeq", 1)));
        verify(txManager, times(1)).getTransaction(any(TransactionDefinition.class));
        verify(db, times(1)).update(contains("UPDATE bot_task SET state='RUNNING'"), eq("run_rc_q"));
        verify(redis, times(1)).execute(eq(BotTasks.RENEW_RUN_HB), eq(List.of("aichat:v2:runhb:run_rc_q")),
                eq("RUNNING"), anyString(), eq("1"));
    }

    @Test
    void botTasksHeartbeatRejectsPermissionAndBroadcastsDoneOnLostPermissionWhileDisabledHostReturnsQuietly() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var hosts = mock(Hosts.class);
        var outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        var redis = mock(StringRedisTemplate.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());

        var tasks = new BotTasks(db, routes, mock(HumanSession.class), hosts, outbox, redis, mock(MessageWindow.class),
                new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        var conn = new HostIdentity("h_1", "hs_1", "ce_1");
        when(routes.isCurrentHost("h_1", "ce_1")).thenReturn(true);

        Map<String, Object> runningTask = new LinkedHashMap<>();
        runningTask.put("delivery_id", "del_perm");
        runningTask.put("run_id", "run_perm");
        runningTask.put("host_id", "h_1");
        runningTask.put("room_id", "r_1");
        runningTask.put("message_id", "m_1");
        runningTask.put("message_seq", BigInteger.valueOf(5));
        runningTask.put("trigger_user_id", "u_1");
        runningTask.put("trigger_member_epoch", BigInteger.ONE);
        runningTask.put("target_bot_id", "bot_1");
        runningTask.put("target_member_epoch", BigInteger.ONE);
        runningTask.put("state", "RUNNING");
        runningTask.put("state_version", 2);
        Map<String, Object> rejectedTask = new LinkedHashMap<>(runningTask);
        rejectedTask.put("state", "REJECTED_PERMISSION");
        rejectedTask.put("state_version", 3);

        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=?"), eq("run_perm"))).thenReturn(List.of(runningTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE"), eq("run_perm"))).thenReturn(List.of(runningTask));
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE delivery_id=?"), eq("del_perm"))).thenReturn(List.of(rejectedTask));
        when(db.queryForList(eq("SELECT * FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1, "deleted_at", null)));

        // 1. Disabled host returns directly with ZERO write tx, ZERO reject, ZERO Redis call.
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 0, "deleted_at", null, "active_connection_epoch", "ce_1"));
        tasks.heartbeat(conn, json.valueToTree(fields("runId", "run_perm", "botId", "bot_1", "state", "RUNNING", "progressSeq", 2)));
        verifyNoInteractions(txManager, redis);
        verify(db, never()).update(anyString(), any(Object[].class));
        verify(outbox, never()).append(anyString(), anyString(), anyMap());

        // 2. Active host + steady RUNNING loses execution permission (!canExecute):
        //    enters executeHeartbeatTransitionTx -> locks in order -> re-checks -> persists REJECTED_PERMISSION
        //    and emits bot.task.changed with status="DONE" to clear BUSY, without renewing heartbeat!
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(hosts.route("h_1", true)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(false);

        tasks.heartbeat(conn, json.valueToTree(fields("runId", "run_perm", "botId", "bot_1", "state", "RUNNING", "progressSeq", 3)));

        var lockOrder = inOrder(hosts, db, outbox);
        lockOrder.verify(hosts).route("h_1", true);
        lockOrder.verify(db).queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_1");
        lockOrder.verify(db).queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_perm");
        lockOrder.verify(db).update(contains("SET state='REJECTED_PERMISSION'"), eq("del_perm"));
        var eventCaptor = ArgumentCaptor.forClass(Map.class);
        lockOrder.verify(outbox).append(eq("bot.task.changed"), eq("r_1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().get("deliveryId")).isEqualTo("del_perm");
        assertThat(eventCaptor.getValue().get("status")).isEqualTo("DONE");
        assertThat(eventCaptor.getValue().get("version")).isEqualTo("3");
        verify(txManager, times(1)).getTransaction(any(TransactionDefinition.class));
        verifyNoInteractions(redis);
    }

    @SuppressWarnings("unchecked")
    @Test
    void wsConnectionHubRegisterLocalAtomicComputePreventsConcurrentRemoveFromDroppingNewIndex() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        var hub = new WsConnectionHub(redis, json, "gw-1", "secret", true);
        var channels = new ArrayList<EmbeddedChannel>();
        var pool = Executors.newFixedThreadPool(2);
        try {
            // Stress concurrent remove(old) + registerLocal(new) on the same actor so empty-set removal can never drop new epochs.
            for (int i = 0; i < 400; i++) {
                var chOld = new EmbeddedChannel();
                var chNew = new EmbeddedChannel();
                channels.add(chOld);
                channels.add(chNew);
                var oldConn = new WsConnection("u_race", "s_old", "WINDOWS", "ce_old_" + i, chOld);
                var newConn = new WsConnection("u_race", "s_new", "H5", "ce_new_" + i, chNew);
                hub.registerLocal(oldConn);

                var start = new CountDownLatch(1);
                var f1 = pool.submit(() -> {
                    start.await();
                    hub.remove(oldConn);
                    return null;
                });
                var f2 = pool.submit(() -> {
                    start.await();
                    hub.registerLocal(newConn);
                    return null;
                });
                start.countDown();
                f1.get(2, TimeUnit.SECONDS);
                f2.get(2, TimeUnit.SECONDS);

                // newConn MUST remain indexed in localByActor (never lost to concurrent empty-set deletion!).
                assertThat(hub.localEpochs("u_race")).contains(newConn.epoch());
                var probe = hub.deliverLocal(json.valueToTree(fields("items", List.of(
                        fields("eventId", "ev_r_" + i, "targetChannel", "chat", "actorId", "u_race",
                                "connectionEpoch", "ce_missing", "frame", fields("v", 2, "type", "rooms.changed"))))), "core-1");
                assertThat(json.valueToTree(probe).at("/items/0/status").asText()).isEqualTo("EPOCH_MISMATCH");

                hub.remove(newConn);
                assertThat(hub.localEpochs("u_race")).isEmpty();
            }
        } finally {
            pool.shutdownNow();
            for (var ch : channels) ch.finishAndReleaseAll();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void realtimeRouterOnlineBatchGuardsNullEmptyShortMultiGetAgainstFalseSrem() {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        // Two candidate connections for u_1 in fixed insertion order: ce_1a, ce_1b.
        Set<String> orderedEpochs = new LinkedHashSet<>(List.of("ce_1a", "ce_1b"));
        List<String> pruned = new ArrayList<>();
        when(redis.executePipelined(any(SessionCallback.class))).thenAnswer(inv -> {
            SessionCallback<?> cb = inv.getArgument(0);
            List<Object> results = new ArrayList<>();
            RedisOperations<String, String> ops = mock(RedisOperations.class);
            SetOperations<String, String> pipeSets = mock(SetOperations.class);
            when(ops.opsForSet()).thenReturn(pipeSets);
            when(pipeSets.members(anyString())).thenAnswer(m -> {
                results.add(orderedEpochs);
                return null;
            });
            when(pipeSets.remove(anyString(), any())).thenAnswer(m -> {
                String k = m.getArgument(0);
                for (int idx = 1; idx < m.getArguments().length; idx++) {
                    pruned.add(k + ":" + m.getArgument(idx));
                }
                results.add(1L);
                return null;
            });
            cb.execute(ops);
            return results;
        });

        var routes = new RealtimeRouter(redis, json, mock(WsDeliveryPort.class), "secret");
        try {
            // 1. multiGet returns null -> returns empty map, ZERO SREM.
            when(values.multiGet(anyCollection())).thenReturn(null);
            assertThat(routes.onlineBatch(List.of("u_1"))).isEmpty();
            assertThat(pruned).isEmpty();
            verify(redis, times(1)).executePipelined(any(SessionCallback.class));

            // 2. multiGet returns empty list -> returns empty map, ZERO SREM.
            clearInvocations(redis);
            when(values.multiGet(anyCollection())).thenReturn(List.of());
            assertThat(routes.onlineBatch(List.of("u_1"))).isEmpty();
            assertThat(pruned).isEmpty();
            verify(redis, times(1)).executePipelined(any(SessionCallback.class));

            // 3. multiGet returns short list (1 live entry for 2 keys) -> breaks cleanly, ZERO SREM for truncated entry!
            clearInvocations(redis);
            when(values.multiGet(anyCollection())).thenReturn(List.of("{\"sessionId\":\"s1\",\"podUid\":\"gw-1\"}"));
            var shortRes = routes.onlineBatch(List.of("u_1"));
            assertThat(shortRes).containsOnlyKeys("u_1");
            assertThat(shortRes.get("u_1")).containsOnlyKeys("ce_1a");
            assertThat(pruned).isEmpty();
            verify(redis, times(1)).executePipelined(any(SessionCallback.class));

            // 4. multiGet returns explicit null element -> SREM ONLY the explicitly null epoch!
            clearInvocations(redis);
            when(values.multiGet(anyCollection())).thenReturn(Arrays.asList("{\"sessionId\":\"s1\",\"podUid\":\"gw-1\"}", null));
            var staleRes = routes.onlineBatch(List.of("u_1"));
            assertThat(staleRes).containsOnlyKeys("u_1");
            assertThat(staleRes.get("u_1")).containsOnlyKeys("ce_1a");
            assertThat(pruned).containsExactly("aichat:v2:uconns:u_1:ce_1b");
            verify(redis, times(2)).executePipelined(any(SessionCallback.class));

            // 5. Normal all-live multiGet -> exact 2 RTTs (1 pipeline SMEMBERS + 1 MGET), ZERO SREM!
            clearInvocations(redis, values);
            pruned.clear();
            when(values.multiGet(anyCollection())).thenReturn(List.of(
                    "{\"sessionId\":\"s1\",\"podUid\":\"gw-1\"}",
                    "{\"sessionId\":\"s2\",\"podUid\":\"gw-2\"}"));
            var fullRes = routes.onlineBatch(List.of("u_1"));
            assertThat(fullRes.get("u_1")).containsOnlyKeys("ce_1a", "ce_1b");
            assertThat(pruned).isEmpty();
            verify(redis, times(1)).executePipelined(any(SessionCallback.class));
            verify(values, times(1)).multiGet(anyCollection());
        } finally {
            routes.shutdown();
        }
    }
}
