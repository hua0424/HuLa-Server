package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.huaaichat.AichatApplication;
import io.huaaichat.AichatRole;
import io.huaaichat.attachment.ObjectStoragePort;
import io.huaaichat.ws.CoreWsCallbackPort;
import io.huaaichat.ws.HttpCoreWsCallbackAdapter;
import io.huaaichat.ws.HttpWsDeliveryAdapter;
import io.huaaichat.ws.InProcessWsDeliveryAdapter;
import io.huaaichat.ws.PodLeaseHeartbeat;
import io.huaaichat.ws.WebSocketListener;
import io.huaaichat.ws.WsConnectionHub;
import io.huaaichat.ws.WsDeliveryPort;
import io.netty.channel.embedded.EmbeddedChannel;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.availability.ApplicationAvailabilityBean;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GatewayZeroDbStartupAndHealthTest {

    @Configuration(proxyBeanMethods = false)
    static class StubRedisConfig {
        static final AtomicReference<String> PING_RESPONSE = new AtomicReference<>("PONG");

        @Bean
        @Primary
        RedisConnectionFactory stubRedisConnectionFactory() {
            var factory = mock(RedisConnectionFactory.class);
            var connection = mock(RedisConnection.class);
            when(factory.getConnection()).thenReturn(connection);
            when(connection.ping()).thenAnswer(inv -> {
                String value = PING_RESPONSE.get();
                if (value == null) throw new RuntimeException("redis down");
                return value;
            });
            return factory;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class StubCoreDataSourceConfig {
        @Bean
        @Primary
        DataSource stubDataSource() throws Exception {
            var ds = mock(DataSource.class);
            var conn = mock(Connection.class);
            var stmt = mock(java.sql.Statement.class);
            var rs = mock(java.sql.ResultSet.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.isValid(1)).thenReturn(true);
            when(conn.createStatement()).thenReturn(stmt);
            when(stmt.executeQuery(anyString())).thenReturn(rs);
            when(rs.next()).thenReturn(false);
            return ds;
        }
    }

    @Test
    void gatewayStartsWithoutDatabaseAndHealthReadyMatchesEachRoleContract() throws Exception {
        // 1. Invalid aichat.role fails fast at startup.
        assertThatThrownBy(() -> new SpringApplicationBuilder(AichatApplication.class)
                .web(WebApplicationType.NONE)
                .run("--aichat.role=invalid-role"))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. Gateway starts cleanly with unreachable DB URL, missing MinIO keys, and MQ nameserver set;
        // zero DB/Flyway/MinIO/ChatMaintenance/OutboxRelayJob beans are created, while WS & PodLeaseHeartbeat run.
        StubRedisConfig.PING_RESPONSE.set("PONG");
        try (var ctx = new SpringApplicationBuilder(AichatApplication.class, StubRedisConfig.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--aichat.role=gateway",
                        "--aichat.ws.port=0",
                        "--aichat.ws.drain.pre-wait-ms=0",
                        "--aichat.ws.drain.max-ms=0",
                        "--aichat.instance.id=gw-test-1",
                        "--aichat.internal.endpoint=http://127.0.0.1:8080",
                        "--aichat.internal.secret=test-secret",
                        "--aichat.core.endpoint=http://127.0.0.1:18080",
                        "--aichat.mq.nameserver=127.0.0.1:9876",
                        "--spring.datasource.url=jdbc:mysql://127.0.0.1:1/unreachable",
                        "--spring.datasource.username=none",
                        "--spring.datasource.password=none"
                )) {
            assertThat(ctx.getBean(AichatRole.class)).isEqualTo(AichatRole.GATEWAY);
            assertThat(ctx.getBeanNamesForType(DataSource.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(JdbcTemplate.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(Flyway.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(ObjectStoragePort.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(ChatMaintenance.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(OutboxRelayJob.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(MessageArchiveConsumer.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(AccountController.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(InternalCoreController.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(RealtimeRouter.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(WsDeliveryPort.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(InProcessCoreWsCallbackAdapter.class)).isEmpty();

            assertThat(ctx.getBeanNamesForType(WsConnectionHub.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(CoreWsCallbackPort.class)).hasSize(1);
            assertThat(ctx.getBean(CoreWsCallbackPort.class)).isInstanceOf(HttpCoreWsCallbackAdapter.class);
            assertThat(ctx.getBeanNamesForType(WebSocketListener.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(PodLeaseHeartbeat.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(InternalWsController.class)).hasSize(1);
            assertThat(ctx.getBean(WebSocketListener.class).isRunning()).isTrue();
            assertThat(ctx.getBean(PodLeaseHeartbeat.class).isRenewing()).isTrue();

            var health = ctx.getBean(HealthController.class);
            assertThat(health.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
            StubRedisConfig.PING_RESPONSE.set(null);
            assertThat(health.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            StubRedisConfig.PING_RESPONSE.set("PONG");
            assertThat(health.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        // 2b. Core role starts without Netty WS, PodLeaseHeartbeat, or InternalWsController,
        //     and wires Core APIs, InternalCoreController, MinIO, ChatMaintenance, and OutboxRelayJob (phase = 2147482622).
        try (var ctx = new SpringApplicationBuilder(AichatApplication.class, StubRedisConfig.class, StubCoreDataSourceConfig.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--aichat.role=core",
                        "--aichat.instance.id=core-test-1",
                        "--aichat.internal.secret=test-secret",
                        "--aichat.storage.endpoint=http://127.0.0.1:9000",
                        "--aichat.storage.access-key=test-ak",
                        "--aichat.storage.secret-key=test-sk",
                        "--aichat.storage.bucket=test-bucket",
                        "--spring.flyway.enabled=false"
                )) {
            assertThat(ctx.getBean(AichatRole.class)).isEqualTo(AichatRole.CORE);
            assertThat(ctx.getBeanNamesForType(WebSocketListener.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(PodLeaseHeartbeat.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(InternalWsController.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(WsConnectionHub.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(CoreWsCallbackPort.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(InProcessWsDeliveryAdapter.class)).isEmpty();

            assertThat(ctx.getBeanNamesForType(RealtimeRouter.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(WsDeliveryPort.class)).hasSize(1);
            assertThat(ctx.getBean(WsDeliveryPort.class)).isInstanceOf(HttpWsDeliveryAdapter.class);
            assertThat(ctx.getBeanNamesForType(DataSource.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(JdbcTemplate.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(ObjectStoragePort.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(ChatMaintenance.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(AccountController.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(InternalCoreController.class)).hasSize(1);
            assertThat(ctx.getBean(HealthController.class).ready().getStatusCode()).isEqualTo(HttpStatus.OK);
            var relay = new OutboxRelayJob(ctx.getBean(JdbcTemplate.class), ctx.getBean(RealtimeRouter.class),
                    ctx.getBean(Outbox.class), ctx.getBean(RoomMembersCache.class), "127.0.0.1:9876", "events", "group", "core-test-1");
            assertThat(relay.getPhase()).isEqualTo(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 1);
        }

        // 2c. ALL role wires BOTH WsConnectionHub and RealtimeRouter with dual InProcess adapters,
        //     zero Http adapters, zero @Lazy, and zero circular dependency (case-insensitive role value too).
        try (var ctx = new SpringApplicationBuilder(AichatApplication.class, StubRedisConfig.class, StubCoreDataSourceConfig.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--aichat.role=ALL",
                        "--aichat.ws.port=0",
                        "--aichat.ws.drain.pre-wait-ms=0",
                        "--aichat.ws.drain.max-ms=0",
                        "--aichat.instance.id=all-test-1",
                        "--aichat.internal.endpoint=http://127.0.0.1:8080",
                        "--aichat.internal.secret=test-secret",
                        "--aichat.storage.endpoint=http://127.0.0.1:9000",
                        "--aichat.storage.access-key=test-ak",
                        "--aichat.storage.secret-key=test-sk",
                        "--aichat.storage.bucket=test-bucket",
                        "--spring.flyway.enabled=false"
                )) {
            assertThat(ctx.getBean(AichatRole.class)).isEqualTo(AichatRole.ALL);
            assertThat(ctx.getBeanNamesForType(WsConnectionHub.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(RealtimeRouter.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(WsDeliveryPort.class)).hasSize(1);
            assertThat(ctx.getBean(WsDeliveryPort.class)).isInstanceOf(InProcessWsDeliveryAdapter.class);
            assertThat(ctx.getBeanNamesForType(CoreWsCallbackPort.class)).hasSize(1);
            assertThat(ctx.getBean(CoreWsCallbackPort.class)).isInstanceOf(InProcessCoreWsCallbackAdapter.class);
            assertThat(ctx.getBeanNamesForType(HttpWsDeliveryAdapter.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(HttpCoreWsCallbackAdapter.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(WebSocketListener.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(InternalCoreController.class)).hasSize(1);
            assertThat(ctx.getBeanNamesForType(InternalWsController.class)).hasSize(1);
            assertThat(ctx.getBean(HealthController.class).ready().getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        // 3. HealthController role matrix: core (ACCEPTING_TRAFFIC && DB), gateway (ACCEPTING_TRAFFIC && WS && Redis),
        //    all (ACCEPTING_TRAFFIC && DB && WS && Redis).
        var availability = new ApplicationAvailabilityBean();
        availability.onApplicationEvent(new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));

        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.isValid(1)).thenReturn(true);

        var ws = mock(WebSocketListener.class);
        when(ws.acceptsConnections()).thenReturn(true);

        var redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class))).thenReturn("PONG");

        // core: UP with DB even when WS is absent and Redis is down
        var coreRedis = mock(StringRedisTemplate.class);
        when(coreRedis.execute(any(RedisCallback.class))).thenThrow(new RuntimeException("redis down"));
        var coreBeans = new StaticListableBeanFactory(Map.of("ds", ds, "redis", coreRedis));
        var coreHealth = new HealthController(availability, AichatRole.CORE,
                coreBeans.getBeanProvider(DataSource.class),
                coreBeans.getBeanProvider(WebSocketListener.class),
                coreBeans.getBeanProvider(StringRedisTemplate.class));
        assertThat(coreHealth.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
        when(conn.isValid(1)).thenReturn(false);
        assertThat(coreHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        when(conn.isValid(1)).thenReturn(true);

        // gateway: UP with WS + Redis even when DataSource is absent
        var gwBeans = new StaticListableBeanFactory(Map.of("ws", ws, "redis", redis));
        var gwHealth = new HealthController(availability, AichatRole.GATEWAY,
                gwBeans.getBeanProvider(DataSource.class),
                gwBeans.getBeanProvider(WebSocketListener.class),
                gwBeans.getBeanProvider(StringRedisTemplate.class));
        assertThat(gwHealth.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
        when(ws.acceptsConnections()).thenReturn(false);
        assertThat(gwHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        when(ws.acceptsConnections()).thenReturn(true);

        // all: requires DB && WS && Redis && ACCEPTING_TRAFFIC
        var allBeans = new StaticListableBeanFactory(Map.of("ds", ds, "ws", ws, "redis", redis));
        var allHealth = new HealthController(availability, AichatRole.ALL,
                allBeans.getBeanProvider(DataSource.class),
                allBeans.getBeanProvider(WebSocketListener.class),
                allBeans.getBeanProvider(StringRedisTemplate.class));
        assertThat(allHealth.ready().getStatusCode()).isEqualTo(HttpStatus.OK);
        when(redis.execute(any(RedisCallback.class))).thenReturn(null);
        assertThat(allHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        when(redis.execute(any(RedisCallback.class))).thenReturn("PONG");
        availability.onApplicationEvent(new AvailabilityChangeEvent<>(this, ReadinessState.REFUSING_TRAFFIC));
        assertThat(allHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(coreHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(gwHealth.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // 4. Verify Gateway -> Core 5 lightweight internal HTTP endpoints + pure-Redis ws.ping (no DB).
        verifyGatewayToCoreAndPureRedisPing();
    }

    @SuppressWarnings("unchecked")
    private void verifyGatewayToCoreAndPureRedisPing() throws Exception {
        var json = new ObjectMapper();
        var seenPaths = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v2/core/", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Aichat-Internal")).isEqualTo("s3cr3t");
            String path = exchange.getRequestURI().getPath();
            seenPaths.add(path);
            String body = switch (path) {
                case "/internal/v2/core/ws/chat-auth" ->
                        "{\"valid\":true,\"userId\":\"u_1\",\"sessionId\":\"s_1\",\"clientType\":\"WINDOWS\"}";
                case "/internal/v2/core/ws/host-auth" ->
                        "{\"valid\":true,\"routeVersion\":\"1\",\"prior\":null}";
                case "/internal/v2/core/host/delivery-ack" ->
                        "{\"deliveryId\":\"del_1\",\"botId\":\"bot_1\",\"status\":\"RECEIVED\",\"runId\":\"run_1\"}";
                case "/internal/v2/core/host/run-heartbeat" -> "{\"ok\":true}";
                case "/internal/v2/core/host/catalog-report" -> "{\"hostId\":\"h_1\",\"catalogVersion\":\"2\"}";
                default -> "{}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var chatChannel = new EmbeddedChannel();
        var hostChannel = new EmbeddedChannel();
        try {
            var redis = mock(StringRedisTemplate.class);
            var values = mock(ValueOperations.class);
            var sets = mock(SetOperations.class);
            when(redis.opsForValue()).thenReturn(values);
            when(redis.opsForSet()).thenReturn(sets);
            when(values.getAndDelete("aichat:v2:wsticket:t_chat")).thenReturn(
                    "{\"actorId\":\"u_1\",\"actorType\":\"HUMAN\",\"sessionId\":\"s_1\",\"channel\":\"chat\"}");
            when(values.getAndDelete("aichat:v2:wsticket:t_host")).thenReturn(
                    "{\"actorId\":\"h_1\",\"actorType\":\"HOST\",\"sessionId\":\"hs_1\",\"channel\":\"host\"}");
            when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            var hub = new WsConnectionHub(redis, json, "gw-1", "s3cr3t", true);
            var callback = new HttpCoreWsCallbackAdapter(json, "gw-1", "s3cr3t", endpoint, 2500L);

            var chatConn = hub.authenticate("t_chat", null, chatChannel, "chat", callback);
            assertThat(chatConn).isNotNull();
            assertThat(hub.heartbeat(chatConn)).isTrue();
            verify(values, times(2)).set(eq("aichat:v2:conn:u_1:" + chatConn.epoch()), anyString(), eq(Duration.ofSeconds(90)));

            var hostConn = hub.authenticate("t_host", null, hostChannel, "host", callback);
            assertThat(hostConn).isNotNull();
            when(values.get("aichat:v2:hconn:h_1")).thenReturn(
                    "{\"routeVersion\":\"1\",\"connectionEpoch\":\"" + hostConn.epoch() + "\",\"podUid\":\"gw-1\"}");
            assertThat(hub.isCurrentHost(hostConn)).isTrue();
            assertThat(hub.heartbeat(hostConn)).isTrue();

            assertThat(hub.hostFrame(hostConn, json.readTree(
                    "{\"v\":2,\"type\":\"delivery.ack\",\"requestId\":\"r1\",\"payload\":{\"deliveryId\":\"del_1\",\"botId\":\"bot_1\"}}"), callback)).isTrue();
            assertThat(hub.hostFrame(hostConn, json.readTree(
                    "{\"v\":2,\"type\":\"run.heartbeat\",\"payload\":{\"runId\":\"run_1\",\"botId\":\"bot_1\",\"state\":\"RUNNING\",\"progressSeq\":1}}"), callback)).isTrue();
            assertThat(hub.hostFrame(hostConn, json.readTree(
                    "{\"v\":2,\"type\":\"host.catalog.report\",\"payload\":{\"hostId\":\"h_1\",\"osPlatform\":\"linux\",\"osArch\":\"x64\",\"frameworks\":[]}}"), callback)).isTrue();

            assertThat(seenPaths).containsExactly(
                    "/internal/v2/core/ws/chat-auth",
                    "/internal/v2/core/ws/host-auth",
                    "/internal/v2/core/host/delivery-ack",
                    "/internal/v2/core/host/run-heartbeat",
                    "/internal/v2/core/host/catalog-report");
        } finally {
            server.stop(0);
            chatChannel.finishAndReleaseAll();
            hostChannel.finishAndReleaseAll();
        }
    }
}
