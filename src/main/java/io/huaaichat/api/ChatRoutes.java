package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import static io.huaaichat.api.ChatApi.*;

@RestController
public class ChatRoutes {
    private static final Logger LOG = LoggerFactory.getLogger(ChatRoutes.class);
    private static final String PREFIX = "aichat:v2:";
    private static final AttributeKey<Boolean> READY = AttributeKey.valueOf("aichat.v2.chat.ready");
    private static final Duration CONNECTION_TTL = Duration.ofSeconds(90);
    private final StringRedisTemplate redis;
    private final HumanSession sessions;
    private final Outbox outbox;
    private final ObjectMapper json;
    private final String pod;
    private final String secret;
    private final Map<String, Connection> local = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private volatile boolean draining;
    private Hosts hosts;

    @Autowired
    @org.springframework.context.annotation.Lazy
    private BotTasks tasks;
    private JdbcTemplate db;
    private TransactionTemplate transactions;

    @Autowired
    void configureHosts(Hosts hosts, JdbcTemplate db, PlatformTransactionManager manager) {
        this.hosts = hosts;
        this.db = db;
        this.transactions = new TransactionTemplate(manager);
    }

    @Autowired
    ChatRoutes(StringRedisTemplate redis, HumanSession sessions, Outbox outbox, ObjectMapper json,
               @Value("${aichat.instance.id}") String pod,
               @Value("${aichat.internal.secret:}") String secret) {
        this.redis = redis;
        this.sessions = sessions;
        this.outbox = outbox;
        this.json = json;
        this.pod = pod;
        this.secret = secret;
    }

    ChatRoutes(StringRedisTemplate redis, HumanSession sessions, Outbox outbox, ObjectMapper json,
               String pod, String ignoredEndpoint, String secret) {
        this(redis, sessions, outbox, json, pod, secret);
    }

    @PostMapping("/api/v2/realtime/tickets")
    Map<String, Object> ticket(@RequestBody JsonNode input, HttpServletRequest request) {
        String channel = text(input, "channel", 16, true);
        String actor;
        String sessionId;
        String actorType;
        switch (channel) {
            case "chat" -> {
                var session = sessions.require(request);
                actor = session.userId();
                sessionId = session.id();
                actorType = "HUMAN";
            }
            case "host" -> {
                var session = hosts.require(request);
                actor = session.actor();
                sessionId = session.id();
                actorType = "HOST";
            }
            default -> throw problem(400, "INVALID_ARGUMENT");
        }
        if (draining) throw problem(503, "ROUTE_UNCERTAIN");
        String ticket = id("") + id("");
        Instant expires = Instant.now().plusSeconds(30);
        try {
            redis.opsForValue().set(PREFIX + "wsticket:" + ticket, outbox.encode(fields("actorId", actor,
                    "actorType", actorType, "sessionId", sessionId, "channel", channel)), Duration.ofSeconds(30));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        return fields("ticket", ticket, "expiresAt", HumanSession.time(expires));
    }

    public record Connection(String actor, String session, String clientType, String epoch, Channel channel) {}

    public Connection authenticate(String ticket, String origin, Channel channel) {
        return authenticate(ticket, origin, channel, "chat");
    }

    public Connection authenticate(String ticket, String origin, Channel channel, String targetChannel) {
        if (draining || ticket == null || ticket.length() > 128) return null;
        String item = redis.opsForValue().getAndDelete(PREFIX + "wsticket:" + ticket);
        if (item == null) return null;
        JsonNode data = outbox.parse(item);
        if (!targetChannel.equals(data.path("channel").asText())) return null;
        if ("host".equals(targetChannel)) return authenticateHost(data, channel);
        if (!"HUMAN".equals(data.path("actorType").asText())) return null;
        var session = sessions.byId(data.path("sessionId").asText());
        if (session == null || !session.userId().equals(data.path("actorId").asText())) return null;
        if (session.clientType().equals("H5")) {
            try {
                sessions.checkOrigin(origin);
            } catch (ChatApi.Problem failure) {
                return null;
            }
        }
        var conn = new Connection(session.userId(), session.id(), session.clientType(), id("ce_"), channel);
        local.put(conn.epoch(), conn);
        try {
            renew(conn);
            if (draining || sessions.byId(conn.session()) == null || !channel.isActive()) {
                remove(conn);
                return null;
            }
        } catch (RuntimeException failure) {
            remove(conn);
            throw failure;
        }
        return conn;
    }

    private Connection authenticateHost(JsonNode ticket, Channel channel) {
        String actor = ticket.path("actorId").asText();
        String sessionId = ticket.path("sessionId").asText();
        if (!"HOST".equals(ticket.path("actorType").asText())) return null;
        var conn = new Connection(actor, sessionId, "HOST", id("ce_"), channel);
        JsonNode replaced;
        try {
            replaced = transactions.execute(status -> {
                hosts.route(actor, true);
                var session = hosts.byId(sessionId);
                if (session == null || !actor.equals(session.actor()) || draining || !channel.isActive()) return null;
                JsonNode prior = hostRoute(actor);
                db.update("""
                        UPDATE bot_host SET active_connection_epoch=?,last_seen_at=UTC_TIMESTAMP(3),route_version=route_version+1
                        WHERE host_id=?
                        """, conn.epoch(), actor);
                local.put(conn.epoch(), conn);
                renew(conn);
                publishHost(conn, hosts.route(actor, false).get("route_version").toString());
                return prior == null ? json.nullNode() : prior;
            });
        } catch (RuntimeException failure) {
            remove(conn);
            throw failure;
        }
        if (replaced == null) return null;
        if (!replaced.isNull()) {
            var kick = json.<JsonNode>valueToTree(fields("actorId", actor,
                    "connectionEpoch", replaced.path("connectionEpoch").asText(), "reason", "CONNECTION_REPLACED"));
            String target = replaced.path("podUid").asText();
            try {
                if (pod.equals(target)) kickLocal(kick, pod);
                else post(target, "kick", kick);
            } catch (RuntimeException failure) {
                LOG.warn("Host replacement kick failed for actorId={} targetPodUid={}", actor, target);
            }
        }
        return conn;
    }

    JsonNode hostRoute(String actor) {
        String raw = redis.opsForValue().get(PREFIX + "hconn:" + actor);
        return raw == null ? null : outbox.parse(raw);
    }

    private void publishHost(Connection conn, String version) {
        redis.execute(org.springframework.data.redis.core.script.RedisScript.of("""
                local prior = redis.call('GET', KEYS[1])
                if prior then
                    local old = cjson.decode(prior).routeVersion
                    if type(old) == 'string' and (#old > #ARGV[1] or (#old == #ARGV[1] and old > ARGV[1])) then
                        return 0
                    end
                end
                redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
                return 1
                """, Long.class), List.of(PREFIX + "hconn:" + conn.actor()), version,
                outbox.encode(fields("routeVersion", version, "connectionEpoch", conn.epoch(), "podUid", pod)),
                Long.toString(CONNECTION_TTL.toSeconds()));
    }

    boolean currentHost(Connection conn) {
        var row = hosts.route(conn.actor(), false);
        return Hosts.enabled(row) && conn.epoch().equals(row.get("active_connection_epoch"))
                && hosts.byId(conn.session()) != null;
    }

    private static boolean isHost(Connection conn) {
        return "HOST".equals(conn.clientType());
    }

    public void renew(Connection conn) {
        if (local.get(conn.epoch()) != conn) return;
        redis.opsForValue().set(connectionKey(conn.actor(), conn.epoch()),
                outbox.encode(fields("sessionId", conn.session(), "podUid", pod, "clientType", conn.clientType())), CONNECTION_TTL);
        redis.opsForSet().add(PREFIX + "uconns:" + conn.actor(), conn.epoch());
    }

    public boolean heartbeat(Connection conn) {
        if (isHost(conn)) {
            boolean current = Boolean.TRUE.equals(transactions.execute(status -> {
                var row = hosts.route(conn.actor(), true);
                if (!Hosts.enabled(row) || !conn.epoch().equals(row.get("active_connection_epoch"))
                        || hosts.byId(conn.session()) == null) return false;
                db.update("UPDATE bot_host SET last_seen_at=UTC_TIMESTAMP(3) WHERE host_id=?", conn.actor());
                renew(conn);
                publishHost(conn, row.get("route_version").toString());
                return true;
            }));
            if (!current) reconnect(conn, "SESSION_REVOKED");
            return current;
        }
        if (sessions.byId(conn.session()) == null) {
            reconnect(conn, "SESSION_REVOKED");
            return false;
        }
        renew(conn);
        return true;
    }

    public void remove(Connection conn) {
        if (conn != null && local.remove(conn.epoch(), conn)) {
            pending.values().stream().filter(call -> call.connection() == conn)
                    .forEach(call -> call.result().completeExceptionally(new IllegalStateException("Connection closed")));
            try {
                redis.delete(connectionKey(conn.actor(), conn.epoch()));
                if (isHost(conn)) redis.execute(org.springframework.data.redis.core.script.RedisScript.of("""
                        local route = redis.call('GET', KEYS[1])
                        if route and cjson.decode(route).connectionEpoch == ARGV[1] then
                            return redis.call('DEL', KEYS[1])
                        end
                        return 0
                        """, Long.class), List.of(PREFIX + "hconn:" + conn.actor()), conn.epoch());
                redis.opsForSet().remove(PREFIX + "uconns:" + conn.actor(), conn.epoch());
            } catch (RuntimeException failure) {
                LOG.warn("WS route cleanup deferred to TTL, podUid={} connectionEpoch={}", pod, conn.epoch());
            }
        }
    }

    public static final int DRAIN_RETRY_MIN_MS = 250;
    public static final int DRAIN_RETRY_MAX_MS = 1500;

    public void start() {
        draining = false;
    }

    public boolean isDraining() {
        return draining;
    }

    public synchronized void beginDrain() {
        draining = true;
    }

    public int activeConnectionCount() {
        int count = 0;
        for (Connection conn : local.values()) {
            if (conn.channel().isActive()) {
                count++;
            }
        }
        return count;
    }

    public int broadcastDrainingReconnect() {
        int notified = 0;
        for (Connection conn : List.copyOf(local.values())) {
            Channel channel = conn.channel();
            if (!channel.isActive()) continue;
            int retryAfterMs = ThreadLocalRandom.current().nextInt(DRAIN_RETRY_MIN_MS, DRAIN_RETRY_MAX_MS + 1);
            notified++;
            runOnEventLoop(channel, () -> {
                if (!channel.isActive()) return;
                if (channel.isWritable()) {
                    write(channel, "ws.reconnect", fields("reason", "SERVER_DRAINING", "retryAfterMs", retryAfterMs));
                }
                LOG.info("ws.reconnect podUid={} actorId={} clientType={} connectionEpoch={} reason=SERVER_DRAINING retryAfterMs={}",
                        pod, conn.actor(), conn.clientType(), conn.epoch(), retryAfterMs);
            });
        }
        return notified;
    }

    public int forceCloseRemainingConnections() {
        int closed = 0;
        for (Connection conn : List.copyOf(local.values())) {
            Channel channel = conn.channel();
            if (!channel.isActive()) continue;
            closed++;
            runOnEventLoop(channel, () -> {
                if (!channel.isActive()) return;
                LOG.info("ws.force_close podUid={} actorId={} clientType={} connectionEpoch={} reason=SERVER_DRAINING closeCode=1001",
                        pod, conn.actor(), conn.clientType(), conn.epoch());
                channel.writeAndFlush(new CloseWebSocketFrame(1001, "SERVER_DRAINING"))
                        .addListener(ChannelFutureListener.CLOSE);
            });
        }
        return closed;
    }

    private static void runOnEventLoop(Channel channel, Runnable task) {
        if (channel.eventLoop().inEventLoop()) {
            task.run();
        } else {
            channel.eventLoop().execute(task);
        }
    }

    public void ready(Connection conn) {
        Channel channel = conn.channel();
        channel.eventLoop().execute(() -> {
            if (!channel.isActive()) return;
            write(channel, "ws.ready", fields("actorId", conn.actor(), "actorType", isHost(conn) ? "HOST" : "HUMAN",
                    "connectionEpoch", conn.epoch(), "serverTime", HumanSession.time(Instant.now()),
                    "heartbeatIntervalMs", 25_000));
            channel.attr(READY).set(true);
            LOG.info("ws.ready podUid={} actorId={} clientType={} connectionEpoch={}",
                    pod, conn.actor(), conn.clientType(), conn.epoch());
        });
    }

    public void write(Channel channel, String type, Object payload) {
        channel.writeAndFlush(new TextWebSocketFrame(outbox.encode(fields("v", 2, "type", type, "payload", payload))));
    }

    private void reconnect(Connection conn, String reason) {
        conn.channel().eventLoop().execute(() -> {
            if (!conn.channel().isActive()) return;
            if (conn.channel().isWritable()) write(conn.channel(), "ws.reconnect",
                    fields("reason", reason, "retryAfterMs", reason.equals("SERVER_DRAINING") ? 250 : 0));
            int code = reason.equals("SERVER_DRAINING") ? 1001 : 1008;
            LOG.info("ws.reconnect podUid={} actorId={} connectionEpoch={} reason={} closeCode={}",
                    pod, conn.actor(), conn.epoch(), reason, code);
            conn.channel().writeAndFlush(new CloseWebSocketFrame(code, reason)).addListener(ChannelFutureListener.CLOSE);
        });
    }

    void deliver(String eventId, String actor, String skipSession, String type, JsonNode payload,
                 Map<String, List<Map<String, Object>>> batches) {
        for (var route : online(actor).entrySet()) {
            JsonNode target = route.getValue();
            if (skipSession != null && skipSession.equals(target.path("sessionId").asText())) continue;
            var session = sessions.byId(target.path("sessionId").asText());
            if (session == null || !actor.equals(session.userId())) continue;
            String targetPod = target.path("podUid").asText();
            var item = fields("eventId", eventId, "targetChannel", "chat", "actorId", actor,
                    "connectionEpoch", route.getKey(), "frame", fields("v", 2, "type", type, "payload", payload));
            batches.computeIfAbsent(targetPod, key -> new ArrayList<>()).add(item);
        }
    }

    void dispatch(Map<String, List<Map<String, Object>>> batches) {
        for (var batch : batches.entrySet()) {
            String target = batch.getKey();
            JsonNode input = json.valueToTree(fields("items", batch.getValue()));
            if (target.equals(pod)) {
                deliverLocal(input, pod);
            } else {
                post(target, "deliver-batch", input);
            }
        }
    }

    @PostMapping("/internal/v2/ws/deliver-batch")
    Map<String, Object> delivery(@RequestBody JsonNode input, HttpServletRequest request) {
        authorize(request);
        return deliverLocal(input, request.getHeader("X-Aichat-Caller"));
    }

    private Map<String, Object> deliverLocal(JsonNode input, String caller) {
        var results = new ArrayList<Map<String, Object>>();
        if (!input.path("items").isArray() || input.path("items").size() > 1000) throw problem(400, "INVALID_ARGUMENT");
        for (JsonNode item : input.path("items")) {
            String actor = item.path("actorId").asText();
            String epoch = item.path("connectionEpoch").asText();
            String eventId = item.path("eventId").asText();
            Connection conn = local.get(epoch);
            JsonNode frame = item.path("frame");
            String result;
            if (conn == null || !conn.channel().isActive()) {
                result = local.values().stream().anyMatch(value -> value.actor().equals(actor))
                        ? "EPOCH_MISMATCH" : "CONN_NOT_FOUND";
            } else if (!conn.actor().equals(actor) || !item.path("targetChannel").asText().equals(isHost(conn) ? "host" : "chat")
                    || isHost(conn) && !currentHost(conn)) {
                result = "EPOCH_MISMATCH";
            } else {
                result = writeEvent(conn, frame, eventId);
            }
            LOG.info("ws.delivery caller={} podUid={} eventId={} actorId={} connectionEpoch={} result={}",
                    caller, pod, eventId, actor, epoch, result);
            results.add(fields("eventId", eventId, "actorId", actor, "connectionEpoch", epoch, "status", result));
        }
        return fields("items", results);
    }

    private String writeEvent(Connection conn, JsonNode frame, String eventId) {
        Channel channel = conn.channel();
        var outcome = channel.eventLoop().submit(() -> {
            if (!channel.isActive() || !Boolean.TRUE.equals(channel.attr(READY).get())) return "CONN_NOT_FOUND";
            if (!channel.isWritable()) {
                channel.close();
                return "BACKPRESSURE_CLOSED";
            }
            channel.writeAndFlush(new TextWebSocketFrame(outbox.encode(frame))).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            JsonNode payload = frame.path("payload");
            LOG.info("ws.out podUid={} eventId={} frameType={} actorId={} clientType={} connectionEpoch={} roomId={} messageId={} seq={}",
                    pod, eventId, frame.path("type").asText(), conn.actor(), conn.clientType(), conn.epoch(),
                    payload.path("roomId").textValue(), payload.path("message").path("messageId").textValue(),
                    payload.path("message").path("seq").textValue());
            return "DELIVERED";
        });
        outcome.awaitUninterruptibly();
        if (!outcome.isSuccess()) throw new IllegalStateException("WS delivery failed", outcome.cause());
        return outcome.getNow();
    }

    @TransactionalEventListener(fallbackExecution = true)
    void revoked(AccountController.SessionRevoked event) {
        Set<String> targets = new HashSet<>();
        targets.add(pod);
        try {
            online(event.userId()).values().stream()
                    .filter(route -> event.sessionId().equals(route.path("sessionId").asText()))
                    .forEach(route -> targets.add(route.path("podUid").asText()));
        } catch (RuntimeException failure) {
            LOG.warn("Remote WS revocation lookup failed for actorId={}", event.userId());
        }
        var kick = json.valueToTree(fields("actorId", event.userId(), "sessionId", event.sessionId(),
                "reason", "SESSION_REVOKED"));
        for (String target : targets) {
            try {
                if (target.equals(pod)) kickLocal(kick, pod);
                else post(target, "kick", kick);
            } catch (RuntimeException failure) {
                LOG.warn("Remote WS kick failed for actorId={} targetPodUid={}", event.userId(), target);
            }
        }
    }

    @PostMapping("/internal/v2/ws/kick")
    Map<String, Object> kick(@RequestBody JsonNode input, HttpServletRequest request) {
        authorize(request);
        return kickLocal(input, request.getHeader("X-Aichat-Caller"));
    }

    private Map<String, Object> kickLocal(JsonNode input, String caller) {
        String actor = identifier(input, "actorId");
        String session = text(input, "sessionId", 64, false);
        String epoch = text(input, "connectionEpoch", 64, false);
        String reason = text(input, "reason", 32, true);
        if (!Set.of("SESSION_REVOKED", "CONNECTION_REPLACED").contains(reason)) throw problem(400, "INVALID_ARGUMENT");
        var matches = local.values().stream().filter(conn -> conn.actor().equals(actor)
                && (session == null || conn.session().equals(session)) && (epoch == null || conn.epoch().equals(epoch))).toList();
        matches.forEach(conn -> reconnect(conn, reason));
        LOG.info("ws.kick caller={} podUid={} actorId={} sessionRef={} connectionEpoch={} reason={} closed={}",
                caller, pod, actor, session == null ? null : hash(session).substring(0, 12), epoch, reason, matches.size());
        return fields("closed", matches.size());
    }

    private Map<String, JsonNode> online(String actor) {
        String set = PREFIX + "uconns:" + actor;
        var found = redis.opsForSet().members(set);
        if (found == null || found.isEmpty()) return Map.of();
        var epochs = new ArrayList<>(found);
        var values = redis.opsForValue().multiGet(epochs.stream().map(epoch -> connectionKey(actor, epoch)).toList());
        var routes = new HashMap<String, JsonNode>();
        for (int index = 0; index < epochs.size(); index++) {
            String epoch = epochs.get(index);
            String value = Objects.requireNonNull(values).get(index);
            if (value == null) redis.opsForSet().remove(set, epoch);
            else routes.put(epoch, outbox.parse(value));
        }
        return routes;
    }

    void deliverHost(String eventId, String actor, String expected, String type, Object payload,
                       Map<String, List<Map<String, Object>>> batches) {
        JsonNode route = hostRoute(actor);
        if (route == null || expected != null && !expected.equals(route.path("connectionEpoch").asText())) return;
        batches.computeIfAbsent(route.path("podUid").asText(), key -> new ArrayList<>()).add(
                fields("eventId", eventId, "targetChannel", "host", "actorId", actor,
                        "connectionEpoch", route.path("connectionEpoch").asText(),
                        "frame", fields("v", 2, "type", type, "payload", payload)));
    }

    public boolean hostFrame(Connection conn, JsonNode frame) {
        if (!isHost(conn)) return false;
        JsonNode payload = frame.path("payload");
        String requestId = frame.path("requestId").textValue();
        String type = frame.path("type").asText();
        switch (type) {
            case "delivery.ack" -> {
                var response = fields("v", 2, "type", "delivery.receipt",
                        "payload", tasks.receipt(conn, payload));
                if (requestId != null) response.put("requestId", requestId);
                conn.channel().writeAndFlush(new TextWebSocketFrame(outbox.encode(response)));
            }
            case "run.heartbeat" -> tasks.heartbeat(conn, payload);
            case "run.snapshot", "history.response", "host.models.result", "host.catalog.report" -> {
                if ("host.catalog.report".equals(type) && requestId == null) {
                    hosts.report(conn.actor(), conn.epoch(), payload);
                    return true;
                }
                var waiter = requestId == null ? null : pending.get(requestId);
                if (waiter != null && waiter.connection() == conn && waiter.type().equals(type)) {
                    waiter.result().complete(frame);
                }
            }
            default -> { return false; }
        }
        return true;
    }

    record HostResponse(String epoch, JsonNode payload) {}
    private record PendingRpc(Connection connection, String type, java.util.concurrent.CompletableFuture<JsonNode> result) {}
    private final Map<String, PendingRpc> pending = new ConcurrentHashMap<>();

    static int rpcSeconds(String type) {
        return type.equals("host.scan.request") || type.equals("host.models.request") ? 45 : 8;
    }

    HostResponse hostRpc(String actor, String type, Object payload) {
        boolean history = type.equals("history.query");
        boolean scan = type.startsWith("host.");
        String interruptedCode = scan ? "HOST_OFFLINE" : history ? "HISTORY_CONNECTION_LOST" : "RUN_QUERY_INTERRUPTED";
        String timeoutCode = scan ? "HOST_SCAN_TIMEOUT" : history ? "HISTORY_QUERY_TIMEOUT" : "RUN_QUERY_TIMEOUT";
        try {
            var route = hostRoute(actor);
            if (route == null) throw problem(503, "HOST_OFFLINE");
            String epoch = route.path("connectionEpoch").asText();
            var host = hosts.route(actor, false);
            if (!Hosts.enabled(host) || !epoch.equals(host.get("active_connection_epoch"))) throw problem(503, "HOST_OFFLINE");
            String target = route.path("podUid").asText();
            String requestId = id("rpc_");
            JsonNode input = json.valueToTree(fields("requestId", requestId, "hostId", actor, "connectionEpoch", epoch,
                    "timeoutMs", rpcSeconds(type) * 1000,
                    "frame", fields("v", 2, "type", type, "requestId", requestId, "payload", payload)));
            JsonNode response;
            if (pod.equals(target)) {
                response = json.valueToTree(hostRpcLocal(input));
            } else {
                String raw = redis.opsForValue().get(PREFIX + "pod:" + target);
                if (raw == null) throw problem(503, "HOST_OFFLINE");
                URI address = URI.create(outbox.parse(raw).path("endpoint").asText() + "/internal/v2/ws/host-rpc");
                var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(50))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE).header("X-Aichat-Internal", secret)
                        .header("X-Aichat-Caller", pod).POST(HttpRequest.BodyPublishers.ofString(outbox.encode(input))).build();
                var result = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (result.statusCode() != 200) throw problem(503, interruptedCode);
                response = outbox.parse(result.body());
            }
            return switch (response.path("status").asText()) {
                case "OK" -> new HostResponse(epoch, response.path("responseFrame").path("payload"));
                case "OFFLINE" -> throw problem(503, "HOST_OFFLINE");
                case "TIMEOUT" -> throw problem(504, timeoutCode);
                default -> throw problem(503, interruptedCode);
            };
        } catch (java.net.http.HttpTimeoutException timeout) {
            throw problem(504, timeoutCode);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw problem(503, interruptedCode);
        } catch (java.io.IOException | org.springframework.dao.DataAccessException failure) {
            throw problem(503, interruptedCode);
        }
    }

    @PostMapping("/internal/v2/ws/host-rpc")
    Map<String, Object> hostRpc(@RequestBody JsonNode input, HttpServletRequest request) {
        authorize(request);
        return hostRpcLocal(input);
    }

    private Map<String, Object> hostRpcLocal(JsonNode input) {
        String epoch = identifier(input, "connectionEpoch");
        String actor = identifier(input, "hostId");
        Connection conn = local.get(epoch);
        if (conn == null || !actor.equals(conn.actor()) || !isHost(conn) || !currentHost(conn)) {
            return fields("status", "OFFLINE");
        }
        String requestId = identifier(input, "requestId");
        var future = new java.util.concurrent.CompletableFuture<JsonNode>();
        JsonNode frame = input.path("frame");
        String responseType = switch (frame.path("type").asText()) {
            case "run.query" -> "run.snapshot";
            case "history.query" -> "history.response";
            case "host.scan.request" -> "host.catalog.report";
            case "host.models.request" -> "host.models.result";
            default -> throw problem(400, "INVALID_ARGUMENT");
        };
        var entry = new PendingRpc(conn, responseType, future);
        if (pending.putIfAbsent(requestId, entry) != null) return fields("status", "INTERRUPTED");
        try {
            if (!"DELIVERED".equals(writeEvent(conn, frame, requestId))) return fields("status", "OFFLINE");
            var response = future.get(rpcSeconds(frame.path("type").asText()), java.util.concurrent.TimeUnit.SECONDS);
            return currentHost(conn) ? fields("status", "OK", "responseFrame", response) : fields("status", "INTERRUPTED");
        } catch (java.util.concurrent.TimeoutException timeout) {
            return fields("status", "TIMEOUT");
        } catch (java.util.concurrent.ExecutionException stopped) {
            return fields("status", "INTERRUPTED");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return fields("status", "INTERRUPTED");
        } finally {
            pending.remove(requestId, entry);
        }
    }

    private void authorize(HttpServletRequest request) {
        if (secret.isBlank() || !equal(secret, request.getHeader("X-Aichat-Internal"))) throw problem(403, "INTERNAL_FORBIDDEN");
    }

    private void post(String target, String operation, JsonNode input) {
        String raw = redis.opsForValue().get(PREFIX + "pod:" + target);
        if (raw == null) return; // Its connections disappeared with the pod lease.
        URI address = URI.create(outbox.parse(raw).path("endpoint").asText() + "/internal/v2/ws/" + operation);
        try {
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(3))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE).header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod).POST(HttpRequest.BodyPublishers.ofString(outbox.encode(input))).build();
            var result = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (result.statusCode() != 200) throw new IllegalStateException("Internal WS RPC status " + result.statusCode());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted internal WS RPC", failure);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Internal WS RPC failed", failure);
        }
    }

    private static String connectionKey(String actor, String epoch) {
        return PREFIX + "conn:" + actor + ":" + epoch;
    }
}
