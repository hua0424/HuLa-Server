package io.huaaichat.v2.api;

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

import static io.huaaichat.v2.api.ChatApi.*;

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
    private final String endpoint;
    private final String secret;
    private final Map<String, Connection> local = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private volatile boolean draining;

    ChatRoutes(StringRedisTemplate redis, HumanSession sessions, Outbox outbox, ObjectMapper json,
               @Value("${aichat.instance.id}") String pod,
               @Value("${aichat.internal.endpoint:http://127.0.0.1:8080}") String endpoint,
               @Value("${aichat.internal.secret:}") String secret) {
        this.redis = redis;
        this.sessions = sessions;
        this.outbox = outbox;
        this.json = json;
        this.pod = pod;
        this.endpoint = endpoint;
        this.secret = secret;
    }

    @PostMapping("/api/v2/realtime/tickets")
    Map<String, Object> ticket(@RequestBody JsonNode input, HttpServletRequest request) {
        var session = sessions.require(request);
        if (!"chat".equals(text(input, "channel", 16, true))) throw problem(400, "INVALID_ARGUMENT");
        if (draining) throw problem(503, "ROUTE_UNCERTAIN");
        String ticket = id("") + id("");
        Instant expires = Instant.now().plusSeconds(30);
        try {
            redis.opsForValue().set(PREFIX + "wsticket:" + ticket, outbox.encode(fields("actorId", session.userId(),
                    "actorType", "HUMAN", "sessionId", session.id(), "channel", "chat")), Duration.ofSeconds(30));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        return fields("ticket", ticket, "expiresAt", HumanSession.time(expires));
    }

    public record Connection(String actor, String session, String clientType, String epoch, Channel channel) {}

    public Connection authenticate(String ticket, String origin, Channel channel) {
        if (draining || ticket == null || ticket.length() > 128) return null;
        String item = redis.opsForValue().getAndDelete(PREFIX + "wsticket:" + ticket);
        if (item == null) return null;
        JsonNode data = outbox.parse(item);
        if (!data.path("channel").asText().equals("chat") || !data.path("actorType").asText().equals("HUMAN")) return null;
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

    public void renew(Connection conn) {
        if (local.get(conn.epoch()) != conn) return;
        redis.opsForValue().set(connectionKey(conn.actor(), conn.epoch()),
                outbox.encode(fields("sessionId", conn.session(), "podUid", pod, "clientType", conn.clientType())), CONNECTION_TTL);
        redis.opsForSet().add(PREFIX + "uconns:" + conn.actor(), conn.epoch());
    }

    public boolean heartbeat(Connection conn) {
        if (sessions.byId(conn.session()) == null) {
            reconnect(conn, "SESSION_REVOKED");
            return false;
        }
        renew(conn);
        return true;
    }

    public void remove(Connection conn) {
        if (conn != null && local.remove(conn.epoch(), conn)) {
            try {
                redis.delete(connectionKey(conn.actor(), conn.epoch()));
                redis.opsForSet().remove(PREFIX + "uconns:" + conn.actor(), conn.epoch());
            } catch (RuntimeException failure) {
                LOG.warn("WS route cleanup deferred to TTL, podUid={} connectionEpoch={}", pod, conn.epoch());
            }
        }
    }

    synchronized void publishPod() {
        if (!draining) redis.opsForValue().set(PREFIX + "pod:" + pod, outbox.encode(fields("endpoint", endpoint)),
                Duration.ofSeconds(30));
    }

    public void start() {
        draining = false;
    }

    public boolean isDraining() {
        return draining;
    }

    public synchronized void drain() {
        if (draining) return;
        draining = true;
        try {
            redis.delete(PREFIX + "pod:" + pod);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            LOG.warn("Pod route expired by TTL, podUid={}", pod);
        }
        local.values().forEach(conn -> reconnect(conn, "SERVER_DRAINING"));
    }

    public void ready(Connection conn) {
        Channel channel = conn.channel();
        channel.eventLoop().execute(() -> {
            if (!channel.isActive()) return;
            write(channel, "ws.ready", fields("actorId", conn.actor(), "actorType", "HUMAN",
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
            } else if (!conn.actor().equals(actor) || !item.path("targetChannel").asText().equals("chat")) {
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
