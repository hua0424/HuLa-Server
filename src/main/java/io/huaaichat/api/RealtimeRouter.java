package io.huaaichat.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.ws.WsDeliveryPort;
import io.huaaichat.ws.WsRedisKeys;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
class RealtimeRouter {
    private static final Logger LOG = LoggerFactory.getLogger(RealtimeRouter.class);
    private static final DateTimeFormatter ISO_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final WsDeliveryPort wsDelivery;
    private final String secret;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private record ActorEpoch(String actor, String epoch) {}
    record HostResponse(String epoch, JsonNode payload) {}

    @Autowired
    RealtimeRouter(StringRedisTemplate redis,
                   ObjectMapper json,
                   WsDeliveryPort wsDelivery,
                   @Value("${aichat.internal.secret:}") String secret) {
        this.redis = redis;
        this.json = json;
        this.wsDelivery = wsDelivery;
        this.secret = secret == null ? "" : secret;
    }

    @PreDestroy
    void shutdown() {
        virtualExecutor.shutdown();
    }

    Map<String, Object> issueTicket(String actorId, String actorType, String sessionId, String channel) {
        if (wsDelivery.isLocalDraining()) throw problem(503, "ROUTE_UNCERTAIN");
        String ticket = id("") + id("");
        Instant expires = Instant.now().plusSeconds(30);
        try {
            redis.opsForValue().set(WsRedisKeys.wsTicketKey(ticket), encode(fields("actorId", actorId,
                    "actorType", actorType, "sessionId", sessionId, "channel", channel)), Duration.ofSeconds(30));
        } catch (DataAccessException unavailable) {
            throw problem(503, "ROUTE_UNCERTAIN");
        }
        return fields("ticket", ticket, "expiresAt", ISO_MILLIS.format(expires));
    }

    JsonNode hostRoute(String hostId) {
        String raw = redis.opsForValue().get(WsRedisKeys.hostConnKey(hostId));
        return raw == null ? null : parse(raw);
    }

    boolean isCurrentHost(String hostId, String epoch) {
        if (hostId == null || epoch == null) return false;
        JsonNode route = hostRoute(hostId);
        return route != null && epoch.equals(route.path("connectionEpoch").textValue());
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

    void deliverHost(String eventId, String actor, String expected, String type, Object payload,
                     Map<String, List<Map<String, Object>>> batches) {
        JsonNode route = hostRoute(actor);
        if (route == null || expected != null && !expected.equals(route.path("connectionEpoch").asText())) return;
        batches.computeIfAbsent(route.path("podUid").asText(), key -> new ArrayList<>()).add(
                fields("eventId", eventId, "targetChannel", "host", "actorId", actor,
                        "connectionEpoch", route.path("connectionEpoch").asText(),
                        "frame", fields("v", 2, "type", type, "payload", payload)));
    }

    void dispatch(Map<String, List<Map<String, Object>>> batches) {
        if (batches == null || batches.isEmpty()) return;
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (var batch : batches.entrySet()) {
            String target = batch.getKey();
            List<Map<String, Object>> items = batch.getValue();
            if (items == null || items.isEmpty()) continue;
            List<Map<String, Object>> snapshot = List.copyOf(items);
            futures.add(CompletableFuture.runAsync(() -> wsDelivery.deliverBatch(target, snapshot), virtualExecutor));
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    void revoked(AccountController.SessionRevoked event) {
        Set<String> targets = new HashSet<>();
        wsDelivery.localPodUid().ifPresent(targets::add);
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
                    redis.delete(WsRedisKeys.hostConnKey(event.userId()));
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn("Remote WS revocation lookup failed for actorId={}", event.userId());
        }
        var kick = json.<JsonNode>valueToTree(fields("actorId", event.userId(), "sessionId", event.sessionId(),
                "reason", "SESSION_REVOKED"));
        for (String target : targets) {
            try {
                wsDelivery.kick(target, kick);
            } catch (RuntimeException failure) {
                LOG.warn("Remote WS kick failed for actorId={} targetPodUid={}", event.userId(), target);
            }
        }
    }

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
                    ops.opsForSet().members(WsRedisKeys.userConnsKey(actor));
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
                connKeys.add(WsRedisKeys.connectionKey(actor, epoch));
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
                            ops.opsForSet().remove(WsRedisKeys.userConnsKey(stale.getKey()),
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

    Map<String, JsonNode> online(String actor) {
        String set = WsRedisKeys.userConnsKey(actor);
        var found = redis.opsForSet().members(set);
        if (found == null || found.isEmpty()) return Map.of();
        var epochs = new ArrayList<>(found);
        var values = redis.opsForValue().multiGet(epochs.stream().map(epoch -> WsRedisKeys.connectionKey(actor, epoch)).toList());
        if (values == null || values.isEmpty()) return Map.of();
        var routes = new HashMap<String, JsonNode>();
        for (int index = 0; index < epochs.size() && index < values.size(); index++) {
            String epoch = epochs.get(index);
            String value = values.get(index);
            if (value == null) redis.opsForSet().remove(set, epoch);
            else routes.put(epoch, parse(value));
        }
        return routes;
    }

    HostResponse hostRpc(String hostId, String activeEpoch, String type, Object payload) {
        boolean history = "history.query".equals(type);
        boolean scan = type.startsWith("host.");
        String interruptedCode = scan ? "HOST_OFFLINE" : history ? "HISTORY_CONNECTION_LOST" : "RUN_QUERY_INTERRUPTED";
        String timeoutCode = scan ? "HOST_SCAN_TIMEOUT" : history ? "HISTORY_QUERY_TIMEOUT" : "RUN_QUERY_TIMEOUT";
        try {
            if (activeEpoch == null || activeEpoch.isBlank()) throw problem(503, "HOST_OFFLINE");
            var route = hostRoute(hostId);
            if (route == null) throw problem(503, "HOST_OFFLINE");
            String epoch = route.path("connectionEpoch").asText();
            if (!activeEpoch.equals(epoch)) throw problem(503, "HOST_OFFLINE");
            String target = route.path("podUid").asText();
            String requestId = id("rpc_");
            JsonNode input = json.valueToTree(fields("requestId", requestId, "hostId", hostId, "connectionEpoch", epoch,
                    "timeoutMs", WsRedisKeys.rpcSeconds(type) * 1000,
                    "frame", fields("v", 2, "type", type, "requestId", requestId, "payload", payload)));
            JsonNode response = wsDelivery.hostRpc(target, input);
            if (response == null) throw problem(503, interruptedCode);
            return switch (response.path("status").asText()) {
                case "OK" -> new HostResponse(epoch, response.path("responseFrame").path("payload"));
                case "OFFLINE" -> throw problem(503, "HOST_OFFLINE");
                case "TIMEOUT" -> throw problem(504, timeoutCode);
                default -> throw problem(503, interruptedCode);
            };
        } catch (DataAccessException failure) {
            throw problem(503, interruptedCode);
        }
    }

    void authorizeInternal(HttpServletRequest request) {
        ChatApi.authorizeInternal(secret, request);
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
}
