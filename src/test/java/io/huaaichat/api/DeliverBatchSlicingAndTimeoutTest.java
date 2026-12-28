package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.huaaichat.ws.HttpWsDeliveryAdapter;
import io.huaaichat.ws.WsConnection;
import io.huaaichat.ws.WsConnectionHub;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DeliverBatchSlicingAndTimeoutTest {

    @SuppressWarnings("unchecked")
    @Test
    void slicesOver1000ItemsRunsParallelWithShortTimeoutNoRetryAndDeliverLocalWritesNonBlocking() throws Exception {
        var json = new ObjectMapper();
        var fastChunkSizes = new CopyOnWriteArrayList<Integer>();
        var fastReceivedNanos = new AtomicLong();
        var fastLatch = new CountDownLatch(1);
        var slowHits = new AtomicInteger();

        var fastGw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fastGw.createContext("/internal/v2/ws/deliver-batch", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Aichat-Internal")).isEqualTo("shared-secret");
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            var body = json.readTree(new String(reqBytes, StandardCharsets.UTF_8));
            int size = body.path("items").size();
            fastChunkSizes.add(size);
            fastReceivedNanos.set(System.nanoTime());
            fastLatch.countDown();
            int status = size > 1000 ? 400 : 200;
            byte[] resp = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        fastGw.start();

        var slowGw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowGw.createContext("/internal/v2/ws/deliver-batch", exchange -> {
            slowHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(1_500L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            try {
                byte[] resp = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } catch (Exception ignored) {
                // Expected when client already timed out and closed connection.
            } finally {
                exchange.close();
            }
        });
        slowGw.start();

        try {
            var redis = mock(StringRedisTemplate.class);
            var values = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(values);
            when(values.get("aichat:v2:pod:gw-fast")).thenReturn(
                    "{\"endpoint\":\"http://127.0.0.1:" + fastGw.getAddress().getPort() + "\"}");
            when(values.get("aichat:v2:pod:gw-slow")).thenReturn(
                    "{\"endpoint\":\"http://127.0.0.1:" + slowGw.getAddress().getPort() + "\"}");

            // Core router + HTTP delivery adapter with 250ms short deliver-batch timeout
            var delivery = new HttpWsDeliveryAdapter(redis, json, "core-a", "shared-secret", 250L);
            var coreRouter = new RealtimeRouter(redis, json, delivery, "shared-secret");

            // 1. Slicing: 2500 items for gw-fast must split into [1000, 1000, 500] and never trigger 400.
            List<Map<String, Object>> largeBatch = new ArrayList<>(2500);
            for (int i = 0; i < 2500; i++) {
                largeBatch.add(fields("eventId", "ev_" + i, "targetChannel", "chat", "actorId", "u_" + i,
                        "connectionEpoch", "ce_" + i, "frame", fields("v", 2, "type", "chat.message", "payload", fields("roomId", "r_1"))));
            }
            coreRouter.dispatch(Map.of("gw-fast", largeBatch));
            assertThat(fastChunkSizes).containsExactly(1000, 1000, 500);

            // 2. Parallel fanout + short timeout + no retry: slowGw times out without blocking fastGw or throwing.
            fastChunkSizes.clear();
            long startNanos = System.nanoTime();
            Map<String, List<Map<String, Object>>> multiGw = new LinkedHashMap<>();
            multiGw.put("gw-slow", List.of(fields("eventId", "ev_s", "targetChannel", "chat", "actorId", "u_s",
                    "connectionEpoch", "ce_s", "frame", fields("v", 2, "type", "chat.message", "payload", fields("roomId", "r_1")))));
            multiGw.put("gw-fast", List.of(fields("eventId", "ev_f", "targetChannel", "chat", "actorId", "u_f",
                    "connectionEpoch", "ce_f", "frame", fields("v", 2, "type", "chat.message", "payload", fields("roomId", "r_1")))));

            coreRouter.dispatch(multiGw);
            coreRouter.shutdown();
            long totalElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            long fastElapsedMs = TimeUnit.NANOSECONDS.toMillis(fastReceivedNanos.get() - startNanos);

            assertThat(fastChunkSizes).containsExactly(1);
            assertThat(fastElapsedMs).isLessThan(200L);
            assertThat(totalElapsedMs).isLessThan(1_000L);
            assertThat(slowHits.get()).isEqualTo(1); // No fanout retry on timeout!

            // 3. Gateway deliverLocal: non-blocking batch write of 1000 items, rejects 1001 with IllegalArgumentException
            //    (mapped to 400 INVALID_ARGUMENT by InternalWsController), and validates host epoch purely via Redis hconn (zero DB).
            var gwHub = new WsConnectionHub(redis, json, "gw-fast", "shared-secret", true);
            var wsController = new InternalWsController(gwHub, "shared-secret");
            var chatChannel = new EmbeddedChannel();
            var hostChannel = new EmbeddedChannel();
            try {
                var chatConn = new WsConnection("u_1", "s_1", "WINDOWS", "ce_chat", chatChannel);
                var hostConn = new WsConnection("h_1", "hs_1", "HOST", "ce_host", hostChannel);
                gwHub.registerLocal(chatConn);
                gwHub.registerLocal(hostConn);
                gwHub.ready(chatConn);
                gwHub.ready(hostConn);
                // Drain ws.ready frames.
                ((TextWebSocketFrame) chatChannel.readOutbound()).release();
                ((TextWebSocketFrame) hostChannel.readOutbound()).release();

                when(values.get("aichat:v2:hconn:h_1")).thenReturn(
                        "{\"routeVersion\":\"1\",\"connectionEpoch\":\"ce_host\",\"podUid\":\"gw-fast\"}");

                List<Map<String, Object>> thousandItems = new ArrayList<>(1000);
                for (int i = 0; i < 999; i++) {
                    thousandItems.add(fields("eventId", "ev_c_" + i, "targetChannel", "chat", "actorId", "u_1",
                            "connectionEpoch", "ce_chat", "frame", fields("v", 2, "type", "chat.message", "payload", fields("roomId", "r_1"))));
                }
                thousandItems.add(fields("eventId", "ev_h_1", "targetChannel", "host", "actorId", "h_1",
                        "connectionEpoch", "ce_host", "frame", fields("v", 2, "type", "bot.trigger", "payload", fields("roomId", "r_1"))));

                var result = gwHub.deliverLocal(json.valueToTree(fields("items", thousandItems)), "core-a");
                var statuses = (List<Map<String, Object>>) result.get("items");
                assertThat(statuses).hasSize(1000);
                assertThat(statuses).allSatisfy(item -> assertThat(item.get("status")).isEqualTo("DELIVERED"));

                int chatFrames = 0;
                TextWebSocketFrame frame;
                while ((frame = chatChannel.readOutbound()) != null) {
                    chatFrames++;
                    frame.release();
                }
                assertThat(chatFrames).isEqualTo(999);
                TextWebSocketFrame hostFrame = hostChannel.readOutbound();
                assertThat(hostFrame).isNotNull();
                hostFrame.release();

                // Over 1000 items is rejected with IllegalArgumentException in WsConnectionHub and 400 INVALID_ARGUMENT in InternalWsController.
                List<Map<String, Object>> tooMany = new ArrayList<>(thousandItems);
                tooMany.add(thousandItems.getFirst());
                var tooManyNode = json.valueToTree(fields("items", tooMany));
                assertThatThrownBy(() -> gwHub.deliverLocal(tooManyNode, "core-a"))
                        .isInstanceOf(IllegalArgumentException.class);
                var req = new MockHttpServletRequest("POST", "/internal/v2/ws/deliver-batch");
                req.addHeader("X-Aichat-Internal", "shared-secret");
                req.addHeader("X-Aichat-Caller", "core-a");
                assertThatThrownBy(() -> wsController.delivery(tooManyNode, req))
                        .isInstanceOf(ChatApi.Problem.class)
                        .satisfies(error -> {
                            assertThat(((ChatApi.Problem) error).status).isEqualTo(400);
                            assertThat(error.getMessage()).isEqualTo("INVALID_ARGUMENT");
                        });
            } finally {
                chatChannel.finishAndReleaseAll();
                hostChannel.finishAndReleaseAll();
            }
        } finally {
            fastGw.stop(0);
            slowGw.stop(0);
        }
    }
}
