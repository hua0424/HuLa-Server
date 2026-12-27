package io.huaaichat.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

import static io.huaaichat.api.ChatApi.*;

@Component
public class ChatRoutes {
    private static final Logger LOG = LoggerFactory.getLogger(ChatRoutes.class);
    private static final String PREFIX = "aichat:v2:";
    private static final AttributeKey<Boolean> READY = AttributeKey.valueOf("aichat.v2.chat.ready");
    private static final Duration CONNECTION_TTL = Duration.ofSeconds(90);
    static final Duration PROGRESS_FORWARD_TIMEOUT = Duration.ofSeconds(2);
    static final int DELIVER_BATCH_MAX_ITEMS = 1000;
    static final long DEFAULT_DELIVER_TIMEOUT_MS = 2500L;
    private static final Set<String> HOST_FRAME_TYPES = Set.of(
            "delivery.ack", "run.heartbeat", "run.progress",
            "run.snapshot", "history.response", "host.models.result", "host.catalog.report");
    private static final RedisScript<Long> RENEW_HOST = RedisScript.of("""
            local route = redis.call('GET', KEYS[1])
            if not route then return 0 end
            if cjson.decode(route).connectionEpoch ~= ARGV[1] then return 0 end
            return redis.call('EXPIRE', KEYS[1], ARGV[2])
            """, Long.class);
    private static final RedisScript<Long> PUBLISH_HOST = RedisScript.of("""
            local prior = redis.call('GET', KEYS[1])
            if prior then
                local old = cjson.decode(prior).routeVersion
                if type(old) == 'string' and (#old > #ARGV[1] or (#old == #ARGV[1] and old > ARGV[1])) then
                    return 0
                end
            end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            return 1
            """, Long.class);
    private static final RedisScript<Long> DELETE_HOST_IF_EPOCH = RedisScript.of("""
            local route = redis.call('GET', KEYS[1])
            if route and cjson.decode(route).connectionEpoch == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final AichatRole role;
    private final String pod;
    private final String secret;
    private final String coreEndpoint;
    private final Duration deliverTimeout;
    private final boolean progressEnabled;
    private final Map<String, Connection> local = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> localByActor = new ConcurrentHashMap<>();
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private volatile boolean draining;

    private HumanSession sessions;
    private ObjectProvider<Hosts> hostsProvider;
    private ObjectProvider<BotTasks> tasksProvider;
    private Hosts hostsOverride;
    private BotTasks tasksOverride;
    private JdbcTemplate db;
    private TransactionTemplate transactions;

    @Autowired
    ChatRoutes(StringRedisTemplate redis,
               ObjectMapper json,
               AichatRole role,
               ObjectProvider<HumanSession> sessions,
               ObjectProvider<Hosts> hosts,
               ObjectProvider<BotTasks> tasks,
               ObjectProvider<JdbcTemplate> db,
               ObjectProvider<PlatformTransactionManager> manager,
               @Value("${aichat.instance.id}") String pod,
               @Value("${aichat.internal.secret:}") String secret,
               @Value("${aichat.core.endpoint:}") String coreEndpoint,
               @Value("${aichat.internal.deliver-timeout-ms:2500}") long deliverTimeoutMs,
               @Value("${aichat.bot.progress.enabled:true}") boolean progressEnabled) {
        this.redis = redis;
        this.json = json;
        this.role = role;
        this.pod = pod;
        this.secret = secret;
        this.coreEndpoint = trimTrailingSlash(coreEndpoint);
        this.deliverTimeout = Duration.ofMillis(Math.max(100L, deliverTimeoutMs));
        this.progressEnabled = progressEnabled;
        if (role.isCore()) {
            this.sessions = sessions.getIfAvailable();
            this.hostsProvider = hosts;
            this.tasksProvider = tasks;
            this.db = db.getIfAvailable();
            PlatformTransactionManager tx = manager.getIfAvailable();
            this.transactions = tx == null ? null : new TransactionTemplate(tx);
        }
    }

    ChatRoutes(StringRedisTemplate redis, HumanSession sessions, Outbox ignoredOutbox, ObjectMapper json,
               String pod, String ignoredEndpoint, String secret) {
        this(redis, json, AichatRole.ALL, sessions, pod, secret, "", DEFAULT_DELIVER_TIMEOUT_MS);
    }

    ChatRoutes(StringRedisTemplate redis, ObjectMapper json, AichatRole role, HumanSession sessions,
               String pod, String secret, String coreEndpoint, long deliverTimeoutMs) {
        this(redis, json, role, sessions, pod, secret, coreEndpoint, deliverTimeoutMs, true);
    }

    ChatRoutes(StringRedisTemplate redis, ObjectMapper json, AichatRole role, HumanSession sessions,
               String pod, String secret, String coreEndpoint, long deliverTimeoutMs, boolean progressEnabled) {
        this.redis = redis;
        this.json = json;
        this.role = role;
        this.sessions = sessions;
        this.pod = pod;
        this.secret = secret;
        this.coreEndpoint = trimTrailingSlash(coreEndpoint);
        this.deliverTimeout = Duration.ofMillis(Math.max(100L, deliverTimeoutMs));
        this.progressEnabled = progressEnabled;
    }

    void configureHosts(Hosts hosts, JdbcTemplate db, PlatformTransactionManager manager) {
        this.hostsOverride = hosts;
        this.db = db;
        this.transactions = manager == null ? null : new TransactionTemplate(manager);
    }

    @PreDestroy
    void shutdown() {
        virtualExecutor.shutdown();
    }

    public static boolean isHostFrameType(String type) {
        return type != null && HOST_FRAME_TYPES.contains(type);
    }

    private void registerLocal(Connection conn) {
        local.put(conn.epoch(), conn);
        localByActor.compute(conn.actor(), (actor, epochs) -> {
            Set<String> target = epochs != null ? epochs : ConcurrentHashMap.newKeySet();
            target.add(conn.epoch());
            return target;
        });
    }

    private boolean hasLocalActor(String actor) {
        Set<String> epochs = localByActor.get(actor);
        return epochs != null && !epochs.isEmpty();
    }

    private Hosts hosts() {
        if (hostsOverride != null) return hostsOverride;
        return hostsProvider == null ? null : hostsProvider.getIfAvailable();
    }

    private BotTasks tasks() {
        if (tasksOverride != null) return tasksOverride;
        return tasksProvider == null ? null : tasksProvider.getIfAvailable();
    }

    Map<String, Object> ticket(JsonNode input, HttpServletRequest request) {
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
                var session = hosts().require(request);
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
            redis.opsForValue().set(PREFIX + "wsticket:" + ticket, encode(fields("actorId", actor,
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
        JsonNode data = parse(item);
        if (!targetChannel.equals(data.path("channel").asText())) return null;
        if ("host".equals(targetChannel)) return authenticateHost(data, channel);
        if (!"HUMAN".equals(data.path("actorType").asText())) return null;
        String actorId = data.path("actorId").asText();
        String sessionId = data.path("sessionId").asText();
        JsonNode verified = role.isCore() && sessions != null
                ? json.valueToTree(authorizeChatLocal(actorId, sessionId, origin))
                : postCore("ws/chat-auth", fields("actorId", actorId, "sessionId", sessionId, "origin", origin));
        if (!verified.path("valid").asBoolean()) return null;
        var conn = new Connection(
                verified.path("userId").asText(),
                verified.path("sessionId").asText(),
                verified.path("clientType").asText(),
                id("ce_"),
                channel);
        registerLocal(conn);
        try {
            renew(conn);
            if (draining || !channel.isActive()) {
                remove(conn);
                return null;
            }
        } catch (RuntimeException failure) {
            remove(conn);
            throw failure;
        }
        return conn;
    }

    Map<String, Object> authorizeChatLocal(String actorId, String sessionId, String origin) {
        var session = sessions.byId(sessionId);
        if (session == null || !session.userId().equals(actorId)) {
            return fields("valid", false);
        }
        if ("H5".equals(session.clientType())) {
            try {
                sessions.checkOrigin(origin);
            } catch (ChatApi.Problem failure) {
                return fields("valid", false);
            }
        }
        return fields("valid", true, "userId", session.userId(),
                "sessionId", session.id(), "clientType", session.clientType());
    }

    private Connection authenticateHost(JsonNode ticket, Channel channel) {
        String actor = ticket.path("actorId").asText();
        String sessionId = ticket.path("sessionId").asText();
        if (!"HOST".equals(ticket.path("actorType").asText())) return null;
        if (draining || !channel.isActive()) return null;
        var conn = new Connection(actor, sessionId, "HOST", id("ce_"), channel);
        JsonNode auth;
        if (role.isCore() && hosts() != null && transactions != null) {
            auth = json.valueToTree(authorizeHostLocal(actor, sessionId, conn.epoch()));
        } else {
            auth = postCore("ws/host-auth",
                    fields("hostId", actor, "sessionId", sessionId, "connectionEpoch", conn.epoch()));
        }
        if (!auth.path("valid").asBoolean()) return null;
        String routeVersion = auth.path("routeVersion").asText();
        JsonNode replaced = auth.path("prior");
        registerLocal(conn);
        try {
            renew(conn);
            publishHost(conn, routeVersion);
            if (draining || !channel.isActive()) {
                remove(conn);
                return null;
            }
        } catch (RuntimeException failure) {
            remove(conn);
            throw failure;
        }
        if (!replaced.isMissingNode() && !replaced.isNull()) {
            var kick = json.<JsonNode>valueToTree(fields("actorId", actor,
                    "connectionEpoch", replaced.path("connectionEpoch").asText(), "reason", "CONNECTION_REPLACED"));
            String target = replaced.path("podUid").asText();
            try {
                if (role.isGateway() && pod.equals(target)) kickLocal(kick, pod);
                else post(target, "kick", kick);
            } catch (RuntimeException failure) {
                LOG.warn("Host replacement kick failed for actorId={} targetPodUid={}", actor, target);
            }
        }
        return conn;
    }

    Map<String, Object> authorizeHostLocal(String hostId, String sessionId, String connectionEpoch) {
        return transactions.execute(status -> {
            Hosts hostService = hosts();
            hostService.route(hostId, true);
            var session = hostService.byId(sessionId);
            if (session == null || !hostId.equals(session.actor())) {
                return fields("valid", false);
            }
            JsonNode prior = hostRoute(hostId);
            db.update("""
                    UPDATE bot_host SET active_connection_epoch=?,last_seen_at=UTC_TIMESTAMP(3),route_version=route_version+1
                    WHERE host_id=?
                    """, connectionEpoch, hostId);
            String routeVersion = hostService.route(hostId, false).get("route_version").toString();
            return fields("valid", true, "routeVersion", routeVersion, "prior", prior);
        });
    }

    JsonNode hostRoute(String actor) {
        String raw = redis.opsForValue().get(PREFIX + "hconn:" + actor);
        return raw == null ? null : parse(raw);
    }

    private void publishHost(Connection conn, String version) {
        redis.execute(PUBLISH_HOST, List.of(PREFIX + "hconn:" + conn.actor()), version,
                encode(fields("routeVersion", version, "connectionEpoch", conn.epoch(), "podUid", pod)),
                Long.toString(CONNECTION_TTL.toSeconds()));
    }

    boolean currentHost(Connection conn) {
        JsonNode route = hostRoute(conn.actor());
        return route != null && conn.epoch().equals(route.path("connectionEpoch").textValue());
    }

    private static boolean isHost(Connection conn) {
        return "HOST".equals(conn.clientType());
    }

    public void renew(Connection conn) {
        if (local.get(conn.epoch()) != conn) return;
        redis.opsForValue().set(connectionKey(conn.actor(), conn.epoch()),
                encode(fields("sessionId", conn.session(), "podUid", pod, "clientType", conn.clientType())), CONNECTION_TTL);
        redis.opsForSet().add(PREFIX + "uconns:" + conn.actor(), conn.epoch());
    }

    public boolean heartbeat(Connection conn) {
        if (local.get(conn.epoch()) != conn) return false;
        if (isHost(conn)) {
            Long renewed = redis.execute(RENEW_HOST, List.of(PREFIX + "hconn:" + conn.actor()),
                    conn.epoch(), Long.toString(CONNECTION_TTL.toSeconds()));
            boolean current = Long.valueOf(1L).equals(renewed);
            if (!current) {
                reconnect(conn, "SESSION_REVOKED");
                return false;
            }
            renew(conn);
            return true;
        }
        renew(conn);
        return true;
    }

    public void remove(Connection conn) {
        if (conn != null && local.remove(conn.epoch(), conn)) {
            localByActor.computeIfPresent(conn.actor(), (actor, epochs) -> {
                epochs.remove(conn.epoch());
                return epochs.isEmpty() ? null : epochs;
            });
            pending.values().stream().filter(call -> call.connection() == conn)
                    .forEach(call -> call.result().completeExceptionally(new IllegalStateException("Connection closed")));
            try {
                redis.delete(connectionKey(conn.actor(), conn.epoch()));
                if (isHost(conn)) {
                    redis.execute(DELETE_HOST_IF_EPOCH, List.of(PREFIX + "hconn:" + conn.actor()), conn.epoch());
                }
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
        runOnEventLoop(channel, () -> {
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
        channel.writeAndFlush(new TextWebSocketFrame(encode(fields("v", 2, "type", type, "payload", payload))));
    }

    private void reconnect(Connection conn, String reason) {
        runOnEventLoop(conn.channel(), () -> {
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
        deliverToRoutes(eventId, actor, online(actor), skipSession, type, payload, batches);
    }

    void deliverToRoutes(String eventId, String actor, Map<String, JsonNode> actorRoutes,
                         String skipSession, String type, JsonNode payload,
                         Map<String, List<Map<String, Object>>> batches) {
        if (actorRoutes == null || actorRoutes.isEmpty()) return;
        for (var route : actorRoutes.entrySet()) {
            JsonNode target = route.getValue();
            if (skipSession != null && skipSession.equals(target.path("sessionId").asText())) continue;
            String targetPod = target.path("podUid").asText();
            var item = fields("eventId", eventId, "targetChannel", "chat", "actorId", actor,
                    "connectionEpoch", route.getKey(), "frame", fields("v", 2, "type", type, "payload", payload));
            batches.computeIfAbsent(targetPod, key -> new ArrayList<>()).add(item);
        }
    }

    void deliverBatch(String eventId, Collection<String> actors, String skipSession, String type, JsonNode payload,
                      Map<String, List<Map<String, Object>>> batches) {
        if (actors == null || actors.isEmpty()) return;
        Map<String, Map<String, JsonNode>> routesByActor = onlineBatch(actors);
        for (var entry : routesByActor.entrySet()) {
            deliverToRoutes(eventId, entry.getKey(), entry.getValue(), skipSession, type, payload, batches);
        }
    }

    void dispatch(Map<String, List<Map<String, Object>>> batches) {
        if (batches == null || batches.isEmpty()) return;
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (var batch : batches.entrySet()) {
            String target = batch.getKey();
            List<Map<String, Object>> items = batch.getValue();
            if (items == null || items.isEmpty()) continue;
            if (role.isGateway() && target.equals(pod)) {
                for (int start = 0; start < items.size(); start += DELIVER_BATCH_MAX_ITEMS) {
                    var chunk = items.subList(start, Math.min(start + DELIVER_BATCH_MAX_ITEMS, items.size()));
                    try {
                        deliverLocal(json.valueToTree(fields("items", chunk)), pod);
                    } catch (RuntimeException failure) {
                        LOG.warn("Local deliver-batch failed podUid={} chunkSize={} error={}",
                                pod, chunk.size(), failure.getClass().getSimpleName());
                    }
                }
            } else {
                String endpoint = resolvePodEndpoint(target);
                if (endpoint == null) continue;
                List<Map<String, Object>> snapshot = List.copyOf(items);
                futures.add(CompletableFuture.runAsync(() -> sendDeliverChunks(target, endpoint, snapshot), virtualExecutor));
            }
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }
    }

    private String resolvePodEndpoint(String target) {
        try {
            String raw = redis.opsForValue().get(PREFIX + "pod:" + target);
            if (raw == null) return null;
            return parse(raw).path("endpoint").asText();
        } catch (RuntimeException failure) {
            LOG.warn("Pod lease lookup failed targetPodUid={} error={}", target, failure.getClass().getSimpleName());
            return null;
        }
    }

    private void sendDeliverChunks(String target, String endpoint, List<Map<String, Object>> items) {
        URI address = URI.create(endpoint + "/internal/v2/ws/deliver-batch");
        for (int start = 0; start < items.size(); start += DELIVER_BATCH_MAX_ITEMS) {
            var chunk = items.subList(start, Math.min(start + DELIVER_BATCH_MAX_ITEMS, items.size()));
            try {
                var request = HttpRequest.newBuilder(address).timeout(deliverTimeout)
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .header("X-Aichat-Internal", secret)
                        .header("X-Aichat-Caller", pod)
                        .POST(HttpRequest.BodyPublishers.ofString(encode(fields("items", chunk))))
                        .build();
                var result = client.send(request, HttpResponse.BodyHandlers.discarding());
                if (result.statusCode() != 200) {
                    LOG.warn("Remote deliver-batch non-200 targetPodUid={} status={} chunkSize={} skippedRemaining={}",
                            target, result.statusCode(), chunk.size(), items.size() - start - chunk.size());
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                LOG.warn("Remote deliver-batch interrupted targetPodUid={} chunkSize={}", target, chunk.size());
                return;
            } catch (Exception failure) {
                LOG.warn("Remote deliver-batch failed targetPodUid={} chunkSize={} skippedRemaining={} error={}",
                        target, chunk.size(), items.size() - start - chunk.size(), failure.getClass().getSimpleName());
                return;
            }
        }
    }

    Map<String, Object> delivery(JsonNode input, HttpServletRequest request) {
        authorizeInternal(request);
        return deliverLocal(input, request.getHeader("X-Aichat-Caller"));
    }

    private record PendingWrite(Connection conn, JsonNode frame, String eventId, String encoded) {}

    Map<String, Object> deliverLocal(JsonNode input, String caller) {
        var results = new ArrayList<Map<String, Object>>();
        if (!input.path("items").isArray() || input.path("items").size() > DELIVER_BATCH_MAX_ITEMS) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        Map<Channel, List<PendingWrite>> writesByChannel = new LinkedHashMap<>();
        for (JsonNode item : input.path("items")) {
            String actor = item.path("actorId").asText();
            String epoch = item.path("connectionEpoch").asText();
            String eventId = item.path("eventId").asText();
            Connection conn = local.get(epoch);
            JsonNode frame = item.path("frame");
            String result;
            if (conn == null || !conn.channel().isActive()) {
                result = hasLocalActor(actor) ? "EPOCH_MISMATCH" : "CONN_NOT_FOUND";
            } else if (!conn.actor().equals(actor)
                    || !item.path("targetChannel").asText().equals(isHost(conn) ? "host" : "chat")
                    || isHost(conn) && !currentHost(conn)) {
                result = "EPOCH_MISMATCH";
            } else {
                Channel channel = conn.channel();
                if (!channel.isActive() || !Boolean.TRUE.equals(channel.attr(READY).get())) {
                    result = "CONN_NOT_FOUND";
                } else if (!channel.isWritable()) {
                    runOnEventLoop(channel, channel::close);
                    result = "BACKPRESSURE_CLOSED";
                } else {
                    writesByChannel.computeIfAbsent(channel, k -> new ArrayList<>())
                            .add(new PendingWrite(conn, frame, eventId, encode(frame)));
                    result = "DELIVERED";
                }
            }
            LOG.info("ws.delivery caller={} podUid={} eventId={} actorId={} connectionEpoch={} result={}",
                    caller, pod, eventId, actor, epoch, result);
            results.add(fields("eventId", eventId, "actorId", actor, "connectionEpoch", epoch, "status", result));
        }
        for (var entry : writesByChannel.entrySet()) {
            flushChannelWrites(entry.getKey(), entry.getValue());
        }
        return fields("items", results);
    }

    private void flushChannelWrites(Channel channel, List<PendingWrite> pendingWrites) {
        runOnEventLoop(channel, () -> {
            if (!channel.isActive() || !Boolean.TRUE.equals(channel.attr(READY).get())) return;
            int pendingFlush = 0;
            for (PendingWrite pendingWrite : pendingWrites) {
                if (!channel.isWritable()) {
                    if (pendingFlush > 0) {
                        channel.flush();
                        pendingFlush = 0;
                    }
                    if (!channel.isWritable()) {
                        channel.close();
                        return;
                    }
                }
                channel.write(new TextWebSocketFrame(pendingWrite.encoded()))
                        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                pendingFlush++;
                if (pendingFlush >= 16 || !channel.isWritable()) {
                    channel.flush();
                    pendingFlush = 0;
                }
                JsonNode payload = pendingWrite.frame().path("payload");
                LOG.info("ws.out podUid={} eventId={} frameType={} actorId={} clientType={} connectionEpoch={} roomId={} messageId={} seq={}",
                        pod, pendingWrite.eventId(), pendingWrite.frame().path("type").asText(),
                        pendingWrite.conn().actor(), pendingWrite.conn().clientType(), pendingWrite.conn().epoch(),
                        payload.path("roomId").textValue(), payload.path("message").path("messageId").textValue(),
                        payload.path("message").path("seq").textValue());
            }
            if (pendingFlush > 0) {
                channel.flush();
            }
        });
    }

    @TransactionalEventListener(fallbackExecution = true)
    void revoked(AccountController.SessionRevoked event) {
        Set<String> targets = new HashSet<>();
        if (role.isGateway()) {
            targets.add(pod);
        }
        try {
            online(event.userId()).values().stream()
                    .filter(route -> event.sessionId().equals(route.path("sessionId").asText()))
                    .forEach(route -> targets.add(route.path("podUid").asText()));
            if (event.userId().startsWith("h_")) {
                JsonNode hconn = hostRoute(event.userId());
                if (hconn != null) {
                    String hostPod = hconn.path("podUid").textValue();
                    if (hostPod != null && !hostPod.isBlank()) {
                        targets.add(hostPod);
                    }
                    redis.delete(PREFIX + "hconn:" + event.userId());
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn("Remote WS revocation lookup failed for actorId={}", event.userId());
        }
        var kick = json.valueToTree(fields("actorId", event.userId(), "sessionId", event.sessionId(),
                "reason", "SESSION_REVOKED"));
        for (String target : targets) {
            try {
                if (role.isGateway() && target.equals(pod)) kickLocal(kick, pod);
                else post(target, "kick", kick);
            } catch (RuntimeException failure) {
                LOG.warn("Remote WS kick failed for actorId={} targetPodUid={}", event.userId(), target);
            }
        }
    }

    Map<String, Object> kick(JsonNode input, HttpServletRequest request) {
        authorizeInternal(request);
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

    private record ActorEpoch(String actor, String epoch) {}

    Map<String, Map<String, JsonNode>> onlineBatch(Collection<String> actors) {
        if (actors == null || actors.isEmpty()) return Map.of();
        List<String> uniqueActors = new ArrayList<>(new LinkedHashSet<>(actors));
        // Round 1 (1 RTT): pipeline SMEMBERS uconns:{actor} for all actors.
        List<Object> memberSets = redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> Object execute(RedisOperations<K, V> operations) {
                var ops = (RedisOperations<String, String>) operations;
                for (String actor : uniqueActors) {
                    ops.opsForSet().members(PREFIX + "uconns:" + actor);
                }
                return null;
            }
        });
        if (memberSets == null || memberSets.isEmpty()) return Map.of();

        List<ActorEpoch> entries = new ArrayList<>();
        List<String> connKeys = new ArrayList<>();
        for (int i = 0; i < uniqueActors.size() && i < memberSets.size(); i++) {
            String actor = uniqueActors.get(i);
            Object rawSet = memberSets.get(i);
            if (!(rawSet instanceof Collection<?> epochs) || epochs.isEmpty()) continue;
            for (Object rawEpoch : epochs) {
                if (rawEpoch == null) continue;
                String epoch = rawEpoch instanceof byte[] bytes
                        ? new String(bytes, StandardCharsets.UTF_8) : rawEpoch.toString();
                entries.add(new ActorEpoch(actor, epoch));
                connKeys.add(connectionKey(actor, epoch));
            }
        }
        if (connKeys.isEmpty()) return Map.of();

        // Round 2 (1 RTT): single MGET conn:{actor}:{epoch} for all candidate connections.
        List<String> values = redis.opsForValue().multiGet(connKeys);
        if (values == null || values.isEmpty()) return Map.of();
        Map<String, Map<String, JsonNode>> routesByActor = new LinkedHashMap<>();
        Map<String, List<String>> staleByActor = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            if (i >= values.size()) break;
            ActorEpoch entry = entries.get(i);
            String value = values.get(i);
            if (value == null) {
                staleByActor.computeIfAbsent(entry.actor(), k -> new ArrayList<>()).add(entry.epoch());
            } else {
                routesByActor.computeIfAbsent(entry.actor(), k -> new LinkedHashMap<>())
                        .put(entry.epoch(), parse(value));
            }
        }
        if (!staleByActor.isEmpty()) {
            try {
                redis.executePipelined(new SessionCallback<Object>() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <K, V> Object execute(RedisOperations<K, V> operations) {
                        var ops = (RedisOperations<String, String>) operations;
                        for (var stale : staleByActor.entrySet()) {
                            ops.opsForSet().remove(PREFIX + "uconns:" + stale.getKey(),
                                    stale.getValue().toArray(Object[]::new));
                        }
                        return null;
                    }
                });
            } catch (RuntimeException failure) {
                LOG.debug("Deferred stale uconns cleanup count={} error={}",
                        staleByActor.size(), failure.getClass().getSimpleName());
            }
        }
        return routesByActor;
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
            else routes.put(epoch, parse(value));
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
                Object receipt = role.isCore() && tasks() != null
                        ? tasks().receipt(conn, payload)
                        : postCore("host/delivery-ack", fields("hostId", conn.actor(),
                                "sessionId", conn.session(), "connectionEpoch", conn.epoch(), "payload", payload));
                var response = fields("v", 2, "type", "delivery.receipt", "payload", receipt);
                if (requestId != null) response.put("requestId", requestId);
                conn.channel().writeAndFlush(new TextWebSocketFrame(encode(response)));
            }
            case "run.heartbeat" -> {
                if (role.isCore() && tasks() != null) {
                    tasks().heartbeat(conn, payload);
                } else {
                    postCore("host/run-heartbeat", fields("hostId", conn.actor(),
                            "sessionId", conn.session(), "connectionEpoch", conn.epoch(), "payload", payload));
                }
            }
            case "run.progress" -> {
                if (!progressEnabled) return true;
                if (role.isCore() && tasks() != null) {
                    tasks().progress(conn, payload);
                } else {
                    postCoreFireAndForget("host/run-progress", fields("hostId", conn.actor(),
                            "sessionId", conn.session(), "connectionEpoch", conn.epoch(), "payload", payload));
                }
            }
            case "run.snapshot", "history.response", "host.models.result", "host.catalog.report" -> {
                if ("host.catalog.report".equals(type) && requestId == null) {
                    if (role.isCore() && hosts() != null) {
                        hosts().report(conn.actor(), conn.epoch(), payload);
                    } else {
                        postCore("host/catalog-report", fields("hostId", conn.actor(),
                                "connectionEpoch", conn.epoch(), "payload", payload));
                    }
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
    private record PendingRpc(Connection connection, String type, CompletableFuture<JsonNode> result) {}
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
            var host = hosts().route(actor, false);
            if (!Hosts.enabled(host) || !epoch.equals(host.get("active_connection_epoch"))) throw problem(503, "HOST_OFFLINE");
            String target = route.path("podUid").asText();
            String requestId = id("rpc_");
            JsonNode input = json.valueToTree(fields("requestId", requestId, "hostId", actor, "connectionEpoch", epoch,
                    "timeoutMs", rpcSeconds(type) * 1000,
                    "frame", fields("v", 2, "type", type, "requestId", requestId, "payload", payload)));
            JsonNode response;
            if (role.isGateway() && pod.equals(target)) {
                response = json.valueToTree(hostRpcLocal(input));
            } else {
                String raw = redis.opsForValue().get(PREFIX + "pod:" + target);
                if (raw == null) throw problem(503, "HOST_OFFLINE");
                URI address = URI.create(parse(raw).path("endpoint").asText() + "/internal/v2/ws/host-rpc");
                var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(50))
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE).header("X-Aichat-Internal", secret)
                        .header("X-Aichat-Caller", pod).POST(HttpRequest.BodyPublishers.ofString(encode(input))).build();
                var result = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (result.statusCode() != 200) throw problem(503, interruptedCode);
                response = parse(result.body());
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

    Map<String, Object> hostRpc(JsonNode input, HttpServletRequest request) {
        authorizeInternal(request);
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
        var future = new CompletableFuture<JsonNode>();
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
            if (!"DELIVERED".equals(enqueueHostRpcWrite(conn, frame, requestId, future))) {
                return fields("status", "OFFLINE");
            }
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

    private String enqueueHostRpcWrite(Connection conn, JsonNode frame, String requestId,
                                       CompletableFuture<JsonNode> future) {
        Channel channel = conn.channel();
        if (!channel.isActive() || !Boolean.TRUE.equals(channel.attr(READY).get())) {
            return "CONN_NOT_FOUND";
        }
        if (!channel.isWritable()) {
            runOnEventLoop(channel, channel::close);
            return "BACKPRESSURE_CLOSED";
        }
        String encoded = encode(frame);
        runOnEventLoop(channel, () -> {
            if (!channel.isActive() || !Boolean.TRUE.equals(channel.attr(READY).get())) {
                future.completeExceptionally(new IllegalStateException("Connection not ready"));
                return;
            }
            if (!channel.isWritable()) {
                channel.close();
                future.completeExceptionally(new IllegalStateException("Backpressure closed"));
                return;
            }
            channel.writeAndFlush(new TextWebSocketFrame(encoded)).addListener(writeFuture -> {
                if (!writeFuture.isSuccess()) {
                    channel.close();
                    future.completeExceptionally(writeFuture.cause() != null
                            ? writeFuture.cause() : new IllegalStateException("WS RPC write failed"));
                }
            });
            LOG.info("ws.out podUid={} eventId={} frameType={} actorId={} clientType={} connectionEpoch={}",
                    pod, requestId, frame.path("type").asText(), conn.actor(), conn.clientType(), conn.epoch());
        });
        return "DELIVERED";
    }

    void authorizeInternal(HttpServletRequest request) {
        if (secret.isBlank() || !equal(secret, request.getHeader("X-Aichat-Internal"))) {
            throw problem(403, "INTERNAL_FORBIDDEN");
        }
    }

    private void postCoreFireAndForget(String path, Map<String, Object> body) {
        if (coreEndpoint.isBlank()) {
            LOG.debug("Skipping fire-and-forget Core RPC path={} because aichat.core.endpoint is blank", path);
            return;
        }
        try {
            URI address = URI.create(coreEndpoint + "/internal/v2/core/" + path);
            Duration timeout = deliverTimeout.compareTo(PROGRESS_FORWARD_TIMEOUT) < 0
                    ? deliverTimeout : PROGRESS_FORWARD_TIMEOUT;
            var request = HttpRequest.newBuilder(address).timeout(timeout)
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod)
                    .POST(HttpRequest.BodyPublishers.ofString(encode(body)))
                    .build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, failure) -> {
                        if (failure != null) {
                            LOG.debug("Ignoring failed async Core RPC path={} error={}",
                                    path, failure.getClass().getSimpleName());
                        } else if (response != null && response.statusCode() != 200) {
                            LOG.debug("Ignoring non-200 async Core RPC path={} status={}",
                                    path, response.statusCode());
                        }
                    });
        } catch (RuntimeException failure) {
            LOG.debug("Ignoring failed async Core RPC dispatch path={} error={}",
                    path, failure.getClass().getSimpleName());
        }
    }

    private JsonNode postCore(String path, Map<String, Object> body) {
        if (coreEndpoint.isBlank()) {
            throw new IllegalStateException("aichat.core.endpoint is not configured");
        }
        URI address = URI.create(coreEndpoint + "/internal/v2/core/" + path);
        try {
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod)
                    .POST(HttpRequest.BodyPublishers.ofString(encode(body)))
                    .build();
            var result = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() == 400) {
                throw new IllegalArgumentException("Internal Core RPC rejected payload");
            }
            if (result.statusCode() != 200) {
                throw new IllegalStateException("Internal Core RPC status " + result.statusCode());
            }
            return parse(result.body());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted internal Core RPC", failure);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Internal Core RPC failed", failure);
        }
    }

    private void post(String target, String operation, JsonNode input) {
        String raw = redis.opsForValue().get(PREFIX + "pod:" + target);
        if (raw == null) return; // Its connections disappeared with the pod lease.
        URI address = URI.create(parse(raw).path("endpoint").asText() + "/internal/v2/ws/" + operation);
        try {
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(3))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE).header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod).POST(HttpRequest.BodyPublishers.ofString(encode(input))).build();
            var result = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (result.statusCode() != 200) throw new IllegalStateException("Internal WS RPC status " + result.statusCode());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted internal WS RPC", failure);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Internal WS RPC failed", failure);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String connectionKey(String actor, String epoch) {
        return PREFIX + "conn:" + actor + ":" + epoch;
    }
}
