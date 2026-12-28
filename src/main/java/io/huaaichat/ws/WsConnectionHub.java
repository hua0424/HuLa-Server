package io.huaaichat.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnRole(AichatRole.GATEWAY)
public class WsConnectionHub {
    private static final Logger LOG = LoggerFactory.getLogger(WsConnectionHub.class);
    private static final AttributeKey<Boolean> READY = AttributeKey.valueOf("aichat.v2.chat.ready");
    private static final DateTimeFormatter ISO_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    public static final int DRAIN_RETRY_MIN_MS = 250;
    public static final int DRAIN_RETRY_MAX_MS = 1500;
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
    private final String pod;
    private final String secret;
    private final boolean progressEnabled;
    private final Map<String, WsConnection> local = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> localByActor = new ConcurrentHashMap<>();
    private final Map<String, PendingRpc> pending = new ConcurrentHashMap<>();
    private final HttpClient peerClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private volatile boolean draining;

    private record PendingWrite(WsConnection conn, JsonNode frame, String eventId, String encoded) {}
    private record PendingRpc(WsConnection connection, String type, CompletableFuture<JsonNode> result) {}

    @Autowired
    public WsConnectionHub(StringRedisTemplate redis,
                           ObjectMapper json,
                           @Value("${aichat.instance.id}") String pod,
                           @Value("${aichat.internal.secret:}") String secret,
                           @Value("${aichat.bot.progress.enabled:true}") boolean progressEnabled) {
        this.redis = redis;
        this.json = json;
        this.pod = pod;
        this.secret = secret == null ? "" : secret;
        this.progressEnabled = progressEnabled;
    }

    public static boolean isHostFrameType(String type) {
        return type != null && HOST_FRAME_TYPES.contains(type);
    }

    public String podUid() {
        return pod;
    }

    public void registerLocal(WsConnection conn) {
        local.put(conn.epoch(), conn);
        localByActor.compute(conn.actor(), (actor, epochs) -> {
            Set<String> target = epochs != null ? epochs : ConcurrentHashMap.newKeySet();
            target.add(conn.epoch());
            return target;
        });
    }

    public Set<String> localEpochs(String actor) {
        Set<String> epochs = localByActor.get(actor);
        return epochs == null ? Set.of() : Set.copyOf(epochs);
    }

    private boolean hasLocalActor(String actor) {
        Set<String> epochs = localByActor.get(actor);
        return epochs != null && !epochs.isEmpty();
    }

    public WsConnection authenticate(String ticket, String origin, Channel channel,
                                     String targetChannel, CoreWsCallbackPort coreCallback) {
        if (draining || ticket == null || ticket.length() > 128) return null;
        String item = redis.opsForValue().getAndDelete(WsRedisKeys.wsTicketKey(ticket));
        if (item == null) return null;
        JsonNode data = parse(item);
        if (!targetChannel.equals(data.path("channel").asText())) return null;
        if ("host".equals(targetChannel)) return authenticateHost(data, channel, coreCallback);
        if (!"HUMAN".equals(data.path("actorType").asText())) return null;
        String actorId = data.path("actorId").asText();
        String sessionId = data.path("sessionId").asText();
        JsonNode verified = coreCallback.authenticateHuman(actorId, sessionId, origin);
        if (verified == null || !verified.path("valid").asBoolean()) return null;
        var conn = new WsConnection(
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

    private WsConnection authenticateHost(JsonNode ticket, Channel channel, CoreWsCallbackPort coreCallback) {
        String actor = ticket.path("actorId").asText();
        String sessionId = ticket.path("sessionId").asText();
        if (!"HOST".equals(ticket.path("actorType").asText())) return null;
        if (draining || !channel.isActive()) return null;
        var conn = new WsConnection(actor, sessionId, "HOST", id("ce_"), channel);
        JsonNode auth = coreCallback.authenticateHost(conn.toHostIdentity());
        if (auth == null || !auth.path("valid").asBoolean()) return null;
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
                if (pod.equals(target)) kickLocal(kick, pod);
                else postPeerKick(target, kick);
            } catch (RuntimeException failure) {
                LOG.warn("Host replacement kick failed for actorId={} targetPodUid={}", actor, target);
            }
        }
        return conn;
    }

    private void publishHost(WsConnection conn, String version) {
        redis.execute(PUBLISH_HOST, List.of(WsRedisKeys.hostConnKey(conn.actor())), version,
                encode(fields("routeVersion", version, "connectionEpoch", conn.epoch(), "podUid", pod)),
                Long.toString(WsRedisKeys.CONNECTION_TTL.toSeconds()));
    }

    public boolean isCurrentHost(WsConnection conn) {
        String raw = redis.opsForValue().get(WsRedisKeys.hostConnKey(conn.actor()));
        if (raw == null) return false;
        JsonNode route = parse(raw);
        return conn.epoch().equals(route.path("connectionEpoch").textValue());
    }

    public void renew(WsConnection conn) {
        if (local.get(conn.epoch()) != conn) return;
        redis.opsForValue().set(WsRedisKeys.connectionKey(conn.actor(), conn.epoch()),
                encode(fields("sessionId", conn.session(), "podUid", pod, "clientType", conn.clientType())),
                WsRedisKeys.CONNECTION_TTL);
        redis.opsForSet().add(WsRedisKeys.userConnsKey(conn.actor()), conn.epoch());
    }

    public boolean heartbeat(WsConnection conn) {
        if (local.get(conn.epoch()) != conn) return false;
        if (conn.isHost()) {
            Long renewed = redis.execute(RENEW_HOST, List.of(WsRedisKeys.hostConnKey(conn.actor())),
                    conn.epoch(), Long.toString(WsRedisKeys.CONNECTION_TTL.toSeconds()));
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

    public void remove(WsConnection conn) {
        if (conn != null && local.remove(conn.epoch(), conn)) {
            localByActor.computeIfPresent(conn.actor(), (actor, epochs) -> {
                epochs.remove(conn.epoch());
                return epochs.isEmpty() ? null : epochs;
            });
            pending.values().stream().filter(call -> call.connection() == conn)
                    .forEach(call -> call.result().completeExceptionally(new IllegalStateException("Connection closed")));
            try {
                redis.delete(WsRedisKeys.connectionKey(conn.actor(), conn.epoch()));
                if (conn.isHost()) {
                    redis.execute(DELETE_HOST_IF_EPOCH, List.of(WsRedisKeys.hostConnKey(conn.actor())), conn.epoch());
                }
                redis.opsForSet().remove(WsRedisKeys.userConnsKey(conn.actor()), conn.epoch());
            } catch (RuntimeException failure) {
                LOG.warn("WS route cleanup deferred to TTL, podUid={} connectionEpoch={}", pod, conn.epoch());
            }
        }
    }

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
        for (WsConnection conn : local.values()) {
            if (conn.channel().isActive()) {
                count++;
            }
        }
        return count;
    }

    public int broadcastDrainingReconnect() {
        int notified = 0;
        for (WsConnection conn : List.copyOf(local.values())) {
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
        for (WsConnection conn : List.copyOf(local.values())) {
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

    public void ready(WsConnection conn) {
        Channel channel = conn.channel();
        runOnEventLoop(channel, () -> {
            if (!channel.isActive()) return;
            write(channel, "ws.ready", fields("actorId", conn.actor(), "actorType", conn.isHost() ? "HOST" : "HUMAN",
                    "connectionEpoch", conn.epoch(), "serverTime", ISO_MILLIS.format(Instant.now()),
                    "heartbeatIntervalMs", 25_000));
            channel.attr(READY).set(true);
            LOG.info("ws.ready podUid={} actorId={} clientType={} connectionEpoch={}",
                    pod, conn.actor(), conn.clientType(), conn.epoch());
        });
    }

    public void write(Channel channel, String type, Object payload) {
        channel.writeAndFlush(new TextWebSocketFrame(encode(fields("v", 2, "type", type, "payload", payload))));
    }

    private void reconnect(WsConnection conn, String reason) {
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

    public Map<String, Object> deliverLocal(JsonNode input, String caller) {
        var results = new ArrayList<Map<String, Object>>();
        if (input == null || !input.path("items").isArray()
                || input.path("items").size() > WsRedisKeys.DELIVER_BATCH_MAX_ITEMS) {
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        }
        Map<Channel, List<PendingWrite>> writesByChannel = new LinkedHashMap<>();
        for (JsonNode item : input.path("items")) {
            String actor = item.path("actorId").asText();
            String epoch = item.path("connectionEpoch").asText();
            String eventId = item.path("eventId").asText();
            WsConnection conn = local.get(epoch);
            JsonNode frame = item.path("frame");
            String result;
            if (conn == null || !conn.channel().isActive()) {
                result = hasLocalActor(actor) ? "EPOCH_MISMATCH" : "CONN_NOT_FOUND";
            } else if (!conn.actor().equals(actor)
                    || !item.path("targetChannel").asText().equals(conn.isHost() ? "host" : "chat")
                    || conn.isHost() && !isCurrentHost(conn)) {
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

    public Map<String, Object> kickLocal(JsonNode input, String caller) {
        if (input == null) throw new IllegalArgumentException("INVALID_ARGUMENT");
        String actor = identifier(input, "actorId");
        String session = text(input, "sessionId", 64, false);
        String epoch = text(input, "connectionEpoch", 64, false);
        String reason = text(input, "reason", 32, true);
        if (!Set.of("SESSION_REVOKED", "CONNECTION_REPLACED").contains(reason)) {
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        }
        var matches = local.values().stream().filter(conn -> conn.actor().equals(actor)
                && (session == null || conn.session().equals(session))
                && (epoch == null || conn.epoch().equals(epoch))).toList();
        matches.forEach(conn -> reconnect(conn, reason));
        LOG.info("ws.kick caller={} podUid={} actorId={} sessionRef={} connectionEpoch={} reason={} closed={}",
                caller, pod, actor, session == null ? null : sha256Prefix12(session), epoch, reason, matches.size());
        return fields("closed", matches.size());
    }

    public boolean hostFrame(WsConnection conn, JsonNode frame, CoreWsCallbackPort coreCallback) {
        if (!conn.isHost()) return false;
        JsonNode payload = frame.path("payload");
        String requestId = frame.path("requestId").textValue();
        String type = frame.path("type").asText();
        switch (type) {
            case "delivery.ack" -> {
                JsonNode receipt = coreCallback.onDeliveryAck(conn.toHostIdentity(), payload);
                var response = fields("v", 2, "type", "delivery.receipt", "payload", receipt);
                if (requestId != null) response.put("requestId", requestId);
                conn.channel().writeAndFlush(new TextWebSocketFrame(encode(response)));
            }
            case "run.heartbeat" -> coreCallback.onRunHeartbeat(conn.toHostIdentity(), payload);
            case "run.progress" -> {
                if (!progressEnabled) return true;
                coreCallback.onRunProgress(conn.toHostIdentity(), payload);
            }
            case "run.snapshot", "history.response", "host.models.result", "host.catalog.report" -> {
                if ("host.catalog.report".equals(type) && requestId == null) {
                    coreCallback.onHostCatalogReport(conn.actor(), conn.epoch(), payload);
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

    public Map<String, Object> hostRpcLocal(JsonNode input) {
        if (input == null) throw new IllegalArgumentException("INVALID_ARGUMENT");
        String epoch = identifier(input, "connectionEpoch");
        String actor = identifier(input, "hostId");
        WsConnection conn = local.get(epoch);
        if (conn == null || !actor.equals(conn.actor()) || !conn.isHost() || !isCurrentHost(conn)) {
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
            default -> throw new IllegalArgumentException("INVALID_ARGUMENT");
        };
        var entry = new PendingRpc(conn, responseType, future);
        if (pending.putIfAbsent(requestId, entry) != null) return fields("status", "INTERRUPTED");
        try {
            if (!"DELIVERED".equals(enqueueHostRpcWrite(conn, frame, requestId, future))) {
                return fields("status", "OFFLINE");
            }
            var response = future.get(WsRedisKeys.rpcSeconds(frame.path("type").asText()), TimeUnit.SECONDS);
            return isCurrentHost(conn) ? fields("status", "OK", "responseFrame", response) : fields("status", "INTERRUPTED");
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

    private String enqueueHostRpcWrite(WsConnection conn, JsonNode frame, String requestId,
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

    private void postPeerKick(String target, JsonNode input) {
        String raw = redis.opsForValue().get(WsRedisKeys.podKey(target));
        if (raw == null) return; // Its connections disappeared with the pod lease.
        URI address = URI.create(parse(raw).path("endpoint").asText() + "/internal/v2/ws/kick");
        try {
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod)
                    .POST(HttpRequest.BodyPublishers.ofString(encode(input)))
                    .build();
            var result = peerClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (result.statusCode() != 200) {
                throw new IllegalStateException("Internal WS RPC status " + result.statusCode());
            }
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

    private static String id(String prefix) {
        return prefix + UUID.randomUUID();
    }

    private static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put((String) pairs[index], pairs[index + 1]);
        }
        return result;
    }

    private static String text(JsonNode body, String field, int max, boolean required) {
        JsonNode node = body.path(field);
        if (node.isMissingNode() && !required) return null;
        if (!node.isTextual() || node.textValue().codePointCount(0, node.textValue().length()) > max) {
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        }
        return node.textValue();
    }

    private static String identifier(JsonNode body, String field) {
        String value = text(body, field, 64, true);
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        }
        return value;
    }

    private static String sha256Prefix12(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 12);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
