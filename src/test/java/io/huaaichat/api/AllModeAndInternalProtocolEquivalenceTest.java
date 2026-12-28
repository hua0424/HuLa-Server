package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.huaaichat.ws.HostIdentity;
import io.huaaichat.ws.HttpCoreWsCallbackAdapter;
import io.huaaichat.ws.HttpWsDeliveryAdapter;
import io.huaaichat.ws.InProcessWsDeliveryAdapter;
import io.huaaichat.ws.WsConnection;
import io.huaaichat.ws.WsConnectionHub;
import io.huaaichat.ws.WsRedisKeys;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AllModeAndInternalProtocolEquivalenceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void allModeDrainingTicketReturns503RevokedStillKicksLocalOnRedisFailureAndProgressRunsSynchronously() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        var hub = new WsConnectionHub(redis, json, "all-pod-1", "s3cr3t", true);
        var wsDelivery = new InProcessWsDeliveryAdapter(
                hub, redis, json, "all-pod-1", "s3cr3t", WsRedisKeys.DEFAULT_DELIVER_TIMEOUT_MS);
        var router = new RealtimeRouter(redis, json, wsDelivery, "s3cr3t");

        var humans = mock(HumanSession.class);
        when(humans.require(any())).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var coreController = new InternalCoreController(router, humans, tasks, hosts);
        var callback = new InProcessCoreWsCallbackAdapter(humans, hosts, tasks, json);

        var channel = new EmbeddedChannel();
        try {
            // 1. ALL mode draining: ticket() returns 503 ROUTE_UNCERTAIN via InProcessWsDeliveryAdapter.isLocalDraining().
            hub.beginDrain();
            assertThat(wsDelivery.isLocalDraining()).isTrue();
            assertThatThrownBy(() -> coreController.ticket(json.readTree("{\"channel\":\"chat\"}"), new MockHttpServletRequest()))
                    .isInstanceOf(ChatApi.Problem.class)
                    .satisfies(error -> {
                        var problem = (ChatApi.Problem) error;
                        assertThat(problem.status).isEqualTo(503);
                        assertThat(problem.getMessage()).isEqualTo("ROUTE_UNCERTAIN");
                    });
            hub.start();

            // 2. ALL mode revoked(): even when Redis fails during lookup, localPodUid() guarantees local connection is kicked.
            var conn = new WsConnection("u_1", "s_1", "WINDOWS", "ce_local_1", channel);
            hub.registerLocal(conn);
            when(redis.opsForSet()).thenThrow(new RedisConnectionFailureException("redis down"));

            router.revoked(new AccountController.SessionRevoked("u_1", "s_1"));

            TextWebSocketFrame reconnect = channel.readOutbound();
            CloseWebSocketFrame close = channel.readOutbound();
            try {
                assertThat(reconnect).isNotNull();
                var frame = json.readTree(reconnect.text());
                assertThat(frame.path("type").asText()).isEqualTo("ws.reconnect");
                assertThat(frame.path("payload").path("reason").asText()).isEqualTo("SESSION_REVOKED");
                assertThat(close).isNotNull();
                assertThat(close.statusCode()).isEqualTo(1008);
            } finally {
                if (reconnect != null) reconnect.release();
                if (close != null) close.release();
            }

            // 3. ALL mode InProcessCoreWsCallbackAdapter invokes BotTasks.progress synchronously on the caller thread.
            var progressThread = new AtomicReference<Thread>();
            doAnswer(inv -> {
                progressThread.set(Thread.currentThread());
                return null;
            }).when(tasks).progress(any(HostIdentity.class), any(JsonNode.class));

            Thread callerThread = Thread.currentThread();
            var identity = new HostIdentity("h_1", "hs_1", "ce_h1");
            JsonNode payload = json.valueToTree(fields("runId", "run_1", "chunkSeq", 1, "text", "working"));
            callback.onRunProgress(identity, payload);

            assertThat(progressThread.get()).isSameAs(callerThread);
            verify(tasks, times(1)).progress(identity, payload);
        } finally {
            router.shutdown();
            channel.finishAndReleaseAll();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void internalWsAndCoreHttpContractsPreservePathsHeadersJsonAndStatusCodes() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        var hub = new WsConnectionHub(redis, json, "gw-1", "shared-secret", true);
        var wsController = new InternalWsController(hub, "shared-secret");

        var router = new RealtimeRouter(redis, json, new HttpWsDeliveryAdapter(redis, json, "core-1", "shared-secret", 2500L), "shared-secret");
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var coreController = new InternalCoreController(router, humans, tasks, hosts);

        when(humans.authorizeWs("u_1", "s_1", "https://chat.test"))
                .thenReturn(fields("valid", true, "userId", "u_1", "sessionId", "s_1", "clientType", "H5"));
        when(hosts.authorizeConnection("h_1", "hs_1", "ce_1"))
                .thenReturn(fields("valid", true, "routeVersion", "2", "prior", null));
        when(tasks.receipt(new HostIdentity("h_1", "hs_1", "ce_1"), json.valueToTree(fields("deliveryId", "del_1", "botId", "bot_1"))))
                .thenReturn(fields("deliveryId", "del_1", "botId", "bot_1", "status", "RECEIVED", "runId", "run_1"));
        when(hosts.report(eq("h_1"), eq("ce_1"), any()))
                .thenReturn(fields("hostId", "h_1", "catalogVersion", "3"));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(wsController, coreController)
                .setControllerAdvice(new ChatErrors())
                .build();

        try {
            // 1. Missing/wrong X-Aichat-Internal returns 403 INTERNAL_FORBIDDEN on both WS and Core internal endpoints.
            mvc.perform(post("/internal/v2/ws/deliver-batch")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "wrong")
                            .content("{\"items\":[]}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("INTERNAL_FORBIDDEN"));

            mvc.perform(post("/internal/v2/core/ws/chat-auth")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"actorId\":\"u_1\",\"sessionId\":\"s_1\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("INTERNAL_FORBIDDEN"));

            // 2. /internal/v2/ws/* endpoints: 200 JSON contracts & 400 INVALID_ARGUMENT mapping.
            mvc.perform(post("/internal/v2/ws/deliver-batch")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "core-1")
                            .content("{\"items\":[{\"eventId\":\"ev_1\",\"targetChannel\":\"chat\",\"actorId\":\"u_1\",\"connectionEpoch\":\"ce_1\",\"frame\":{\"v\":2,\"type\":\"rooms.changed\"}}]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].eventId").value("ev_1"))
                    .andExpect(jsonPath("$.items[0].status").value("CONN_NOT_FOUND"));

            mvc.perform(post("/internal/v2/ws/kick")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "core-1")
                            .content("{\"actorId\":\"u_1\",\"sessionId\":\"s_1\",\"reason\":\"SESSION_REVOKED\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.closed").value(0));

            mvc.perform(post("/internal/v2/ws/kick")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "core-1")
                            .content("{\"actorId\":\"u_1\",\"reason\":\"BAD_REASON\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

            mvc.perform(post("/internal/v2/ws/host-rpc")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "core-1")
                            .content("{\"requestId\":\"rpc_1\",\"hostId\":\"h_1\",\"connectionEpoch\":\"ce_1\",\"timeoutMs\":8000,\"frame\":{\"v\":2,\"type\":\"run.query\",\"requestId\":\"rpc_1\",\"payload\":{}}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("OFFLINE"));

            // 3. /internal/v2/core/* all 6 endpoints preserve paths, headers, JSON & status codes.
            mvc.perform(post("/internal/v2/core/ws/chat-auth")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"actorId\":\"u_1\",\"sessionId\":\"s_1\",\"origin\":\"https://chat.test\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.valid").value(true))
                    .andExpect(jsonPath("$.userId").value("u_1"))
                    .andExpect(jsonPath("$.clientType").value("H5"));

            mvc.perform(post("/internal/v2/core/ws/host-auth")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"hostId\":\"h_1\",\"sessionId\":\"hs_1\",\"connectionEpoch\":\"ce_1\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.valid").value(true))
                    .andExpect(jsonPath("$.routeVersion").value("2"));

            mvc.perform(post("/internal/v2/core/host/delivery-ack")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"hostId\":\"h_1\",\"sessionId\":\"hs_1\",\"connectionEpoch\":\"ce_1\",\"payload\":{\"deliveryId\":\"del_1\",\"botId\":\"bot_1\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RECEIVED"))
                    .andExpect(jsonPath("$.runId").value("run_1"));

            mvc.perform(post("/internal/v2/core/host/run-heartbeat")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"hostId\":\"h_1\",\"sessionId\":\"hs_1\",\"connectionEpoch\":\"ce_1\",\"payload\":{\"runId\":\"run_1\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));

            mvc.perform(post("/internal/v2/core/host/run-progress")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"hostId\":\"h_1\",\"sessionId\":\"hs_1\",\"connectionEpoch\":\"ce_1\",\"payload\":{\"runId\":\"run_1\",\"chunkSeq\":1,\"text\":\"hi\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));

            mvc.perform(post("/internal/v2/core/host/catalog-report")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Aichat-Internal", "shared-secret")
                            .header("X-Aichat-Caller", "gw-1")
                            .content("{\"hostId\":\"h_1\",\"connectionEpoch\":\"ce_1\",\"payload\":{\"hostId\":\"h_1\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.catalogVersion").value("3"));

            // 4. Verify HttpWsDeliveryAdapter & HttpCoreWsCallbackAdapter emit exact X-Aichat-Internal & X-Aichat-Caller headers.
            var observed = new CopyOnWriteArrayList<String>();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/v2/", exchange -> {
                observed.add(exchange.getRequestURI().getPath()
                        + "|" + exchange.getRequestHeaders().getFirst("X-Aichat-Internal")
                        + "|" + exchange.getRequestHeaders().getFirst("X-Aichat-Caller"));
                exchange.getRequestBody().readAllBytes();
                byte[] resp = "{\"status\":\"OK\",\"responseFrame\":{\"payload\":{\"ok\":true}}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();
            try {
                String ep = "http://127.0.0.1:" + server.getAddress().getPort();
                when(values.get("aichat:v2:pod:gw-1")).thenReturn("{\"endpoint\":\"" + ep + "\"}");
                when(values.get("aichat:v2:hconn:h_1")).thenReturn("{\"connectionEpoch\":\"ce_1\",\"podUid\":\"gw-1\"}");

                var wsAdapter = new HttpWsDeliveryAdapter(redis, json, "core-1", "shared-secret", 2500L);
                var rpcRouter = new RealtimeRouter(redis, json, wsAdapter, "shared-secret");
                try {
                    var res = rpcRouter.hostRpc("h_1", "ce_1", "run.query", fields("runId", "run_1"));
                    assertThat(res.epoch()).isEqualTo("ce_1");
                    assertThat(res.payload().path("ok").asBoolean()).isTrue();

                    // Mismatched activeEpoch fails fast with 503 HOST_OFFLINE without issuing HTTP.
                    assertThatThrownBy(() -> rpcRouter.hostRpc("h_1", "ce_stale", "run.query", fields("runId", "run_1")))
                            .isInstanceOf(ChatApi.Problem.class)
                            .satisfies(error -> {
                                assertThat(((ChatApi.Problem) error).status).isEqualTo(503);
                                assertThat(error.getMessage()).isEqualTo("HOST_OFFLINE");
                            });

                    wsAdapter.kick("gw-1", json.valueToTree(fields("actorId", "u_1", "reason", "SESSION_REVOKED")));
                } finally {
                    rpcRouter.shutdown();
                }

                var coreAdapter = new HttpCoreWsCallbackAdapter(json, "gw-1", "shared-secret", ep, 2500L);
                coreAdapter.authenticateHuman("u_1", "s_1", null);
                coreAdapter.authenticateHost(new HostIdentity("h_1", "hs_1", "ce_1"));
                coreAdapter.onDeliveryAck(new HostIdentity("h_1", "hs_1", "ce_1"), json.createObjectNode());
                coreAdapter.onRunHeartbeat(new HostIdentity("h_1", "hs_1", "ce_1"), json.createObjectNode());
                coreAdapter.onHostCatalogReport("h_1", "ce_1", json.createObjectNode());

                assertThat(observed).containsExactly(
                        "/internal/v2/ws/host-rpc|shared-secret|core-1",
                        "/internal/v2/ws/kick|shared-secret|core-1",
                        "/internal/v2/core/ws/chat-auth|shared-secret|gw-1",
                        "/internal/v2/core/ws/host-auth|shared-secret|gw-1",
                        "/internal/v2/core/host/delivery-ack|shared-secret|gw-1",
                        "/internal/v2/core/host/run-heartbeat|shared-secret|gw-1",
                        "/internal/v2/core/host/catalog-report|shared-secret|gw-1"
                );
            } finally {
                server.stop(0);
            }
        } finally {
            router.shutdown();
        }
    }

    @Test
    void allThreeHostRpcCallersValidateHostEnabledAndPassActiveEpoch() {
        var humans = mock(HumanSession.class);
        var req = new MockHttpServletRequest();
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_1", "u_owner", "WINDOWS", Instant.MAX, Map.of()));

        var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var outbox = new Outbox(db, json, mock(org.springframework.context.ApplicationEventPublisher.class), "events");
        var routes = mock(RealtimeRouter.class);
        var hosts = spy(new Hosts(db, humans, routes, mock(org.springframework.context.ApplicationEventPublisher.class), outbox));
        var bots = mock(Bots.class);

        // Enabled host with active_connection_epoch="ce_live" passes activeEpoch to RealtimeRouter.hostRpc.
        Map<String, Object> enabledHost = new java.util.LinkedHashMap<>();
        enabledHost.put("host_id", "h_1");
        enabledHost.put("owner_id", "u_owner");
        enabledHost.put("enabled", 1);
        enabledHost.put("deleted_at", null);
        enabledHost.put("active_connection_epoch", "ce_live");
        enabledHost.put("catalog_version", 1);
        enabledHost.put("models_cache_json", null);
        doReturn(enabledHost).when(hosts).route("h_1", false);
        doReturn(enabledHost).when(hosts).owned("h_1", "u_owner", false);
        when(bots.owned("bot_1", "u_owner", false)).thenReturn(fields("bot_id", "bot_1", "host_id", "h_1"));

        // 1. BotHistory
        when(routes.hostRpc(eq("h_1"), eq("ce_live"), eq("history.query"), any()))
                .thenReturn(new RealtimeRouter.HostResponse("ce_live", json.valueToTree(fields("botId", "bot_1", "items", List.of()))));
        var history = new BotHistory(humans, bots, hosts, routes);
        assertThat(history.sessions("bot_1", null, 20, req).path("botId").asText()).isEqualTo("bot_1");
        verify(routes).hostRpc(eq("h_1"), eq("ce_live"), eq("history.query"), any());

        // 2. HostCatalog (scan + models)
        var catalog = new HostCatalog(hosts, humans, routes, outbox);
        when(routes.hostRpc(eq("h_1"), eq("ce_live"), eq("host.scan.request"), any()))
                .thenReturn(new RealtimeRouter.HostResponse("ce_live", json.createObjectNode()));
        doReturn(fields("catalogVersion", "2")).when(hosts).report(eq("h_1"), eq("ce_live"), any());
        assertThat(catalog.scan("h_1", req).get("catalogVersion")).isEqualTo("2");
        verify(routes).hostRpc(eq("h_1"), eq("ce_live"), eq("host.scan.request"), any());

        when(routes.hostRpc(eq("h_1"), eq("ce_live"), eq("host.models.request"), any()))
                .thenReturn(new RealtimeRouter.HostResponse("ce_live", json.valueToTree(fields("frameworkId", "codex", "models", List.of()))));
        doNothing().when(hosts).cache(eq("h_1"), eq("ce_live"), eq(1), eq("codex"), any());
        assertThat(catalog.models("h_1", "codex", false, req).get("cached")).isEqualTo(false);
        verify(routes).hostRpc(eq("h_1"), eq("ce_live"), eq("host.models.request"), any());

        // 3. Disabled host fails with 503 HOST_OFFLINE before invoking RealtimeRouter.hostRpc.
        clearInvocations(routes);
        Map<String, Object> disabledHost = new java.util.LinkedHashMap<>(enabledHost);
        disabledHost.put("enabled", 0);
        doReturn(disabledHost).when(hosts).route("h_1", false);
        doReturn(disabledHost).when(hosts).owned("h_1", "u_owner", false);

        assertThatThrownBy(() -> history.sessions("bot_1", null, 20, req))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(error -> {
                    assertThat(((ChatApi.Problem) error).status).isEqualTo(503);
                    assertThat(error.getMessage()).isEqualTo("HOST_OFFLINE");
                });
        assertThatThrownBy(() -> catalog.scan("h_1", req))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(error -> {
                    assertThat(((ChatApi.Problem) error).status).isEqualTo(503);
                    assertThat(error.getMessage()).isEqualTo("HOST_OFFLINE");
                });
        verifyNoInteractions(routes);
    }
}
