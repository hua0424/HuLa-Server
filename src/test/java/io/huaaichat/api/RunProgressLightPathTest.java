package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.huaaichat.AichatRole;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RunProgressLightPathTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void disabledToggleIgnoresRunProgressWithZeroDbRedisOrBroadcast() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(ChatRoutes.class);
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var outbox = mock(Outbox.class);
        var redis = mock(StringRedisTemplate.class);
        var window = mock(MessageWindow.class);
        var roomMembers = mock(RoomMembersCache.class);
        var roomSequence = mock(RoomSequence.class);

        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window,
                new BotPolicy("ALL"), roomMembers, roomSequence, false);
        var conn = new ChatRoutes.Connection("h_1", "hs_1", "HOST", "ce_1", null);
        var payload = json.valueToTree(fields("runId", "run_1", "chunkSeq", 1, "text", "partial output"));

        tasks.progress(conn, payload);

        verifyNoInteractions(db, routes, humans, hosts, outbox, redis, window, roomMembers, roomSequence);
    }

    @SuppressWarnings("unchecked")
    @Test
    void enabledLightPathBroadcastsStrictFiveFieldsTruncates16KiBAndObeysFourNoPrinciple() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var sets = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);

        var outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        var routes = spy(new ChatRoutes(redis, json, AichatRole.CORE, mock(HumanSession.class),
                "core-1", "secret", "", 2500L, true));
        doNothing().when(routes).dispatch(anyMap());
        var window = mock(MessageWindow.class);
        var roomSequence = mock(RoomSequence.class);
        var roomMembers = mock(RoomMembersCache.class);
        var tasks = new BotTasks(db, routes, mock(HumanSession.class), mock(Hosts.class),
                outbox, redis, window, new BotPolicy("ALL"), roomMembers, roomSequence, true);

        var hostConn = new ChatRoutes.Connection("h_1", "hs_1", "HOST", "ce_host", null);
        when(values.get("aichat:v2:hconn:h_1")).thenReturn(
                "{\"routeVersion\":\"1\",\"connectionEpoch\":\"ce_host\",\"podUid\":\"gw-1\"}");

        Map<String, Object> activeTask = new LinkedHashMap<>();
        activeTask.put("room_id", "r_grp");
        activeTask.put("message_id", "m_trig_1");
        activeTask.put("message_seq", BigInteger.valueOf(5));
        activeTask.put("trigger_user_id", "u_trigger");
        activeTask.put("target_bot_id", "bot_1");
        activeTask.put("host_id", "h_1");
        activeTask.put("state", "RUNNING");
        when(db.queryForList(contains("FROM bot_task t"), eq("run_1"))).thenReturn(List.of(activeTask));

        when(roomMembers.activeHumans("r_grp")).thenReturn(List.of(
                new RoomMembersCache.Member("u_trigger", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_member", "2", BigInteger.ZERO),
                new RoomMembersCache.Member("u_blocked", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_late", "1", BigInteger.valueOf(5))));
        when(roomMembers.blockedWithEither("u_trigger", "bot_1")).thenReturn(Set.of("u_blocked"));

        for (String u : List.of("u_trigger", "u_member")) {
            when(sets.members("aichat:v2:uconns:" + u)).thenReturn(Set.of("ce_" + u));
            when(values.multiGet(List.of("aichat:v2:conn:" + u + ":ce_" + u))).thenReturn(List.of(
                    "{\"sessionId\":\"s_" + u + "\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}"));
        }

        // Oversized multi-byte UTF-8 text (> 16 KiB) to verify tail truncation + "..." prefix <= 16384 UTF-8 bytes.
        String longUtf8 = "中".repeat(6000) + "TAIL_MARKER_END";
        assertThat(longUtf8.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(BotTasks.PROGRESS_MAX_UTF8_BYTES);

        tasks.progress(hostConn, json.valueToTree(fields("runId", "run_1", "chunkSeq", 3, "text", longUtf8)));

        var batchesCaptor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(routes).dispatch(batchesCaptor.capture());
        List<Map<String, Object>> gwBatch = (List<Map<String, Object>>) batchesCaptor.getValue().get("gw-1");
        assertThat(gwBatch).hasSize(2);
        assertThat(gwBatch).extracting(item -> item.get("actorId"))
                .containsExactlyInAnyOrder("u_trigger", "u_member");

        JsonNode frame = json.valueToTree(gwBatch.getFirst().get("frame"));
        assertThat(frame.path("v").asInt()).isEqualTo(2);
        assertThat(frame.path("type").asText()).isEqualTo("chat.run.progress");
        JsonNode payload = frame.path("payload");
        Set<String> fieldNames = new HashSet<>();
        payload.fieldNames().forEachRemaining(fieldNames::add);
        assertThat(fieldNames).containsExactlyInAnyOrder("roomId", "triggerMessageId", "botId", "chunkSeq", "text");
        assertThat(payload.has("runId")).isFalse();
        assertThat(payload.has("deliveryId")).isFalse();
        assertThat(payload.path("roomId").asText()).isEqualTo("r_grp");
        assertThat(payload.path("triggerMessageId").asText()).isEqualTo("m_trig_1");
        assertThat(payload.path("botId").asText()).isEqualTo("bot_1");
        assertThat(payload.path("chunkSeq").asLong()).isEqualTo(3L);
        String deliveredText = payload.path("text").asText();
        assertThat(deliveredText).startsWith("...").endsWith("TAIL_MARKER_END");
        assertThat(deliveredText.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(16_384);

        // Four-No principle, zero write transaction, and single read-only query checks account.status + room_member + user_block:
        // 1. No seq allocation; 2. No MessageWindow write; 3. No SQL writes / FOR UPDATE / Outbox append; 4. No Bot-Bot deliverHost.
        verifyNoInteractions(roomSequence, window);
        verify(db, never()).update(anyString(), any(Object[].class));
        verify(outbox, never()).append(anyString(), anyString(), anyMap());
        verify(routes, never()).deliverHost(any(), any(), any(), any(), any(), any());
        var sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(db, times(1)).queryForList(sqlCaptor.capture(), eq("run_1"));
        assertThat(sqlCaptor.getValue())
                .contains("JOIN account pa")
                .contains("pa.status = 'ACTIVE'")
                .contains("JOIN room_member pm")
                .contains("pm.active = 1")
                .contains("pm.member_epoch = t.target_member_epoch")
                .contains("pm.join_after_seq < t.message_seq")
                .contains("NOT EXISTS")
                .contains("FROM user_block")
                .doesNotContainIgnoringCase("FOR UPDATE");

        // Kicked / disabled / blocked bot (empty query result) or terminal task is ignored without broadcasting.
        clearInvocations(routes);
        when(db.queryForList(contains("FROM bot_task t"), eq("run_1"))).thenReturn(List.of());
        tasks.progress(hostConn, json.valueToTree(fields("runId", "run_1", "chunkSeq", 4, "text", "blocked bot")));
        verify(routes, never()).dispatch(anyMap());

        when(db.queryForList(contains("FROM bot_task t"), eq("run_1"))).thenReturn(List.of(activeTask));
        activeTask.put("state", "COMPLETED");
        tasks.progress(hostConn, json.valueToTree(fields("runId", "run_1", "chunkSeq", 5, "text", "late")));
        verify(routes, never()).dispatch(anyMap());
    }

    @Test
    void gatewayForwardsRunProgressToCoreInternalEndpointWithoutDatabase() throws Exception {
        var seen = new CopyOnWriteArrayList<String>();
        var seenBodies = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v2/core/host/run-progress", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Aichat-Internal")).isEqualTo("s3cr3t");
            seen.add(exchange.getRequestURI().getPath());
            seenBodies.add(json.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        var channel = new EmbeddedChannel();
        try {
            var endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            var routes = new ChatRoutes(mock(StringRedisTemplate.class), json, AichatRole.GATEWAY,
                    null, "gw-1", "s3cr3t", endpoint, 2500L, true);
            var conn = new ChatRoutes.Connection("h_1", "hs_1", "HOST", "ce_1", channel);
            var frame = json.readTree("""
                    {"v":2,"type":"run.progress","payload":{"runId":"run_7","chunkSeq":2,"text":"step 2"}}
                    """);
            assertThat(routes.hostFrame(conn, frame)).isTrue();
            assertThat(seen).containsExactly("/internal/v2/core/host/run-progress");
            assertThat(seenBodies.getFirst().at("/hostId").asText()).isEqualTo("h_1");
            assertThat(seenBodies.getFirst().at("/payload/runId").asText()).isEqualTo("run_7");
            assertThat(seenBodies.getFirst().at("/payload/chunkSeq").asInt()).isEqualTo(2);
            assertThat(seenBodies.getFirst().at("/payload/text").asText()).isEqualTo("step 2");

            // When disabled on gateway, run.progress is accepted and ignored with zero HTTP call.
            seen.clear();
            var disabledRoutes = new ChatRoutes(mock(StringRedisTemplate.class), json, AichatRole.GATEWAY,
                    null, "gw-1", "s3cr3t", endpoint, 2500L, false);
            assertThat(disabledRoutes.hostFrame(conn, frame)).isTrue();
            assertThat(seen).isEmpty();
        } finally {
            server.stop(0);
            channel.finishAndReleaseAll();
        }
    }
}
