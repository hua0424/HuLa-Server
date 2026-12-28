package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ws.CoreWsCallbackPort;
import io.huaaichat.ws.InProcessWsDeliveryAdapter;
import io.huaaichat.ws.PodLeaseHeartbeat;
import io.huaaichat.ws.WebSocketListener;
import io.huaaichat.ws.WsConnection;
import io.huaaichat.ws.WsConnectionHub;
import io.huaaichat.ws.WsRedisKeys;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.availability.ApplicationAvailabilityBean;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketGracefulDrainTest {
    private static final int SPRING_BOOT_34_TOMCAT_GRACEFUL_PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE;

    @SuppressWarnings("unchecked")
    @Test
    void drainsInOrderAfterPreWaitWithJitterEarlyExitTimeoutForceCloseAndIdempotentStop() throws Exception {
        var json = new ObjectMapper();

        // Part 1: phase check, REFUSING_TRAFFIC + draining rejection (/health/ready 503, ticket 503, WS upgrade 503),
        // pre-wait, jittered ws.reconnect without immediate 1001, early exit when /ws/chat and /ws/host disconnect,
        // delayed DEL pod:{podUid}, and idempotent stop.
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        when(redis.delete("aichat:v2:pod:pod-early")).thenReturn(true);
        when(redis.execute(any(RedisCallback.class))).thenReturn("PONG");

        var sessions = mock(HumanSession.class);
        var humanSession = new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of());
        when(sessions.require(any())).thenReturn(humanSession);
        var outbox = new Outbox(mock(JdbcTemplate.class), json, mock(ApplicationEventPublisher.class), "events");
        var hub = new WsConnectionHub(redis, json, "pod-early", "shared", true);
        var wsDelivery = new InProcessWsDeliveryAdapter(hub, redis, json, "pod-early", "shared", WsRedisKeys.DEFAULT_DELIVER_TIMEOUT_MS);
        var router = new RealtimeRouter(redis, json, wsDelivery, "shared");
        var coreController = new InternalCoreController(router, sessions, mock(BotTasks.class), mock(Hosts.class));
        var heartbeat = new PodLeaseHeartbeat(redis, json, "pod-early", "http://replica-a:8080");

        var availability = new ApplicationAvailabilityBean();
        availability.onApplicationEvent(new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));
        var dataSource = mock(DataSource.class);
        var sqlConnection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(sqlConnection);
        when(sqlConnection.isValid(1)).thenReturn(true);

        var readinessEvents = new CopyOnWriteArrayList<ReadinessState>();
        var refusingLatch = new CountDownLatch(1);
        ApplicationEventPublisher publisher = event -> {
            if (event instanceof AvailabilityChangeEvent<?> change) {
                availability.onApplicationEvent(change);
                if (change.getState() instanceof ReadinessState state) {
                    readinessEvents.add(state);
                    if (state == ReadinessState.REFUSING_TRAFFIC) {
                        refusingLatch.countDown();
                    }
                }
            }
        };

        var listener = new WebSocketListener(0, hub, mock(CoreWsCallbackPort.class), json, heartbeat, publisher, 250L, 2_000L, 20L);
        var relay = new OutboxRelayJob(mock(JdbcTemplate.class), router, outbox, "namesrv:9876", "events", "group", "pod-early");
        var beans = new StaticListableBeanFactory(Map.of("ds", dataSource, "ws", listener, "redis", redis));
        var health = new HealthController(availability, AichatRole.ALL,
                beans.getBeanProvider(DataSource.class),
                beans.getBeanProvider(WebSocketListener.class),
                beans.getBeanProvider(StringRedisTemplate.class));
        assertThat(listener.getPhase()).isGreaterThan(SPRING_BOOT_34_TOMCAT_GRACEFUL_PHASE);
        assertThat(relay.getPhase()).isLessThan(SPRING_BOOT_34_TOMCAT_GRACEFUL_PHASE).isGreaterThan(0);

        var chatChannel = new EmbeddedChannel();
        var hostChannel = new EmbeddedChannel();
        var executor = Executors.newSingleThreadExecutor();
        try {
            listener.start();
            assertThat(listener.isRunning()).isTrue();
            assertThat(listener.acceptsConnections()).isTrue();
            assertThat(health.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(values, times(1)).set(eq("aichat:v2:pod:pod-early"),
                    eq("{\"endpoint\":\"http://replica-a:8080\"}"), eq(Duration.ofSeconds(30)));

            var chatConn = new WsConnection("u_1", "s_1", "WINDOWS", "ce_chat_1", chatChannel);
            var hostConn = new WsConnection("h_1", "hs_1", "HOST", "ce_host_1", hostChannel);
            hub.registerLocal(chatConn);
            hub.registerLocal(hostConn);

            int wsPort = listener.boundPort();
            assertThat(wsPort).isGreaterThan(0);

            var stopFuture = executor.submit(() -> listener.stop());
            assertThat(refusingLatch.await(1, TimeUnit.SECONDS)).isTrue();

            // During pre-wait: REFUSING_TRAFFIC published, /health/ready returns 503, draining=true, renewal stopped,
            // pod key NOT deleted yet, new tickets and new WS upgrades rejected with 503, and no ws.reconnect sent yet.
            assertThat(readinessEvents).containsExactly(ReadinessState.REFUSING_TRAFFIC);
            assertThat(health.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(hub.isDraining()).isTrue();
            assertThat(listener.acceptsConnections()).isFalse();
            assertThat(heartbeat.isRenewing()).isFalse();
            verify(redis, never()).delete("aichat:v2:pod:pod-early");

            var ticketInput = json.readTree("{\"channel\":\"chat\"}");
            assertThatThrownBy(() -> coreController.ticket(ticketInput, new MockHttpServletRequest()))
                    .isInstanceOf(ChatApi.Problem.class)
                    .satisfies(error -> {
                        var problem = (ChatApi.Problem) error;
                        assertThat(problem.status).isEqualTo(503);
                        assertThat(problem.getMessage()).isEqualTo("ROUTE_UNCERTAIN");
                    });
            assertThat(sendWsUpgradeStatus(wsPort, "/ws/chat")).startsWith("HTTP/1.1 503");
            assertThat((Object) chatChannel.readOutbound()).isNull();
            assertThat((Object) hostChannel.readOutbound()).isNull();

            // After pre-wait: both /ws/chat and /ws/host receive ws.reconnect(SERVER_DRAINING, retryAfterMs=250..1500)
            // and must NOT immediately receive CloseWebSocketFrame(1001).
            TextWebSocketFrame chatReconnect = pollOutboundText(chatChannel, 2_000L);
            TextWebSocketFrame hostReconnect = pollOutboundText(hostChannel, 2_000L);
            try {
                assertDrainingReconnectFrame(json, chatReconnect);
                assertDrainingReconnectFrame(json, hostReconnect);
            } finally {
                if (chatReconnect != null) chatReconnect.release();
                if (hostReconnect != null) hostReconnect.release();
            }
            assertThat((Object) chatChannel.readOutbound()).isNull();
            assertThat((Object) hostChannel.readOutbound()).isNull();
            assertThat(chatChannel.isActive()).isTrue();
            assertThat(hostChannel.isActive()).isTrue();
            verify(redis, never()).delete("aichat:v2:pod:pod-early");

            // Clients disconnect -> drain exits early well before drainMaxMs (2000ms), then deletes pod key.
            long disconnectNanos = System.nanoTime();
            hub.remove(chatConn);
            chatChannel.close();
            hub.remove(hostConn);
            hostChannel.close();

            stopFuture.get(1_500L, TimeUnit.MILLISECONDS);
            long exitAfterDisconnectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - disconnectNanos);
            assertThat(exitAfterDisconnectMs).isLessThan(1_200L);
            assertThat(listener.isRunning()).isFalse();
            verify(redis, times(1)).delete("aichat:v2:pod:pod-early");

            // Idempotent second stop does not re-delete pod key or fail.
            listener.stop();
            verify(redis, times(1)).delete("aichat:v2:pod:pod-early");
        } finally {
            listener.stop();
            router.shutdown();
            chatChannel.finishAndReleaseAll();
            hostChannel.finishAndReleaseAll();
            executor.shutdownNow();
        }

        // Part 2: lingering connection times out -> force-closed with CloseWebSocketFrame(1001, "SERVER_DRAINING"),
        // then DEL pod:{podUid} runs AFTER the 1001 close.
        var timeoutRedis = mock(StringRedisTemplate.class);
        var timeoutValues = mock(ValueOperations.class);
        when(timeoutRedis.opsForValue()).thenReturn(timeoutValues);
        when(timeoutRedis.opsForSet()).thenReturn(mock(SetOperations.class));
        var closeIssuedBeforeDelete = new AtomicBoolean(false);
        var lingeringChannel = new EmbeddedChannel();
        when(timeoutRedis.delete("aichat:v2:pod:pod-timeout")).thenAnswer(invocation -> {
            closeIssuedBeforeDelete.set(!lingeringChannel.isActive());
            return true;
        });

        var timeoutHub = new WsConnectionHub(timeoutRedis, json, "pod-timeout", "shared", true);
        var timeoutHeartbeat = new PodLeaseHeartbeat(timeoutRedis, json, "pod-timeout", "http://replica-b:8080");
        var timeoutListener = new WebSocketListener(0, timeoutHub, mock(CoreWsCallbackPort.class), json, timeoutHeartbeat, publisher, 30L, 120L, 20L);
        try {
            timeoutListener.start();
            var lingering = new WsConnection("u_2", "s_2", "WINDOWS", "ce_linger_1", lingeringChannel);
            timeoutHub.registerLocal(lingering);

            timeoutListener.stop();

            TextWebSocketFrame reconnectFrame = lingeringChannel.readOutbound();
            CloseWebSocketFrame closeFrame = lingeringChannel.readOutbound();
            try {
                assertDrainingReconnectFrame(json, reconnectFrame);
                assertThat(closeFrame).isNotNull();
                assertThat(closeFrame.statusCode()).isEqualTo(1001);
                assertThat(closeFrame.reasonText()).isEqualTo("SERVER_DRAINING");
            } finally {
                if (reconnectFrame != null) reconnectFrame.release();
                if (closeFrame != null) closeFrame.release();
            }
            assertThat(closeIssuedBeforeDelete.get()).isTrue();
            verify(timeoutRedis, times(1)).delete("aichat:v2:pod:pod-timeout");

            timeoutListener.stop();
            verify(timeoutRedis, times(1)).delete("aichat:v2:pod:pod-timeout");
        } finally {
            timeoutListener.stop();
            lingeringChannel.finishAndReleaseAll();
        }
    }

    private static void assertDrainingReconnectFrame(ObjectMapper json, TextWebSocketFrame frame) throws Exception {
        assertThat(frame).isNotNull();
        var root = json.readTree(frame.text());
        assertThat(root.path("v").asInt()).isEqualTo(2);
        assertThat(root.path("type").asText()).isEqualTo("ws.reconnect");
        assertThat(root.path("payload").path("reason").asText()).isEqualTo("SERVER_DRAINING");
        int retryAfterMs = root.path("payload").path("retryAfterMs").asInt(-1);
        assertThat(retryAfterMs).isBetween(250, 1500);
    }

    private static TextWebSocketFrame pollOutboundText(EmbeddedChannel channel, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            Object msg = channel.readOutbound();
            if (msg instanceof TextWebSocketFrame text) {
                return text;
            }
            Thread.sleep(10L);
        }
        return null;
    }

    private static String sendWsUpgradeStatus(int port, String path) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2_000);
            OutputStream out = socket.getOutputStream();
            String request = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return reader.readLine();
        }
    }
}
