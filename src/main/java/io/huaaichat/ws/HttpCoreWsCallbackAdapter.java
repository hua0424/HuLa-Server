package io.huaaichat.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnExactRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@ConditionalOnExactRole(AichatRole.GATEWAY)
public class HttpCoreWsCallbackAdapter implements CoreWsCallbackPort {
    private static final Logger LOG = LoggerFactory.getLogger(HttpCoreWsCallbackAdapter.class);

    private final ObjectMapper json;
    private final String pod;
    private final String secret;
    private final String coreEndpoint;
    private final Duration deliverTimeout;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    @Autowired
    public HttpCoreWsCallbackAdapter(ObjectMapper json,
                                     @Value("${aichat.instance.id}") String pod,
                                     @Value("${aichat.internal.secret:}") String secret,
                                     @Value("${aichat.core.endpoint:}") String coreEndpoint,
                                     @Value("${aichat.internal.deliver-timeout-ms:2500}") long deliverTimeoutMs) {
        this.json = json;
        this.pod = pod;
        this.secret = secret == null ? "" : secret;
        this.coreEndpoint = trimTrailingSlash(coreEndpoint);
        this.deliverTimeout = Duration.ofMillis(Math.max(100L, deliverTimeoutMs));
    }

    @Override
    public JsonNode authenticateHuman(String actorId, String sessionId, String origin) {
        return postCore("ws/chat-auth", fields("actorId", actorId, "sessionId", sessionId, "origin", origin));
    }

    @Override
    public JsonNode authenticateHost(HostIdentity identity) {
        return postCore("ws/host-auth", fields("hostId", identity.hostId(),
                "sessionId", identity.sessionId(), "connectionEpoch", identity.connectionEpoch()));
    }

    @Override
    public JsonNode onDeliveryAck(HostIdentity identity, JsonNode payload) {
        return postCore("host/delivery-ack", fields("hostId", identity.hostId(),
                "sessionId", identity.sessionId(), "connectionEpoch", identity.connectionEpoch(), "payload", payload));
    }

    @Override
    public void onRunHeartbeat(HostIdentity identity, JsonNode payload) {
        postCore("host/run-heartbeat", fields("hostId", identity.hostId(),
                "sessionId", identity.sessionId(), "connectionEpoch", identity.connectionEpoch(), "payload", payload));
    }

    @Override
    public void onRunProgress(HostIdentity identity, JsonNode payload) {
        postCoreFireAndForget("host/run-progress", fields("hostId", identity.hostId(),
                "sessionId", identity.sessionId(), "connectionEpoch", identity.connectionEpoch(), "payload", payload));
    }

    @Override
    public void onHostCatalogReport(String hostId, String connectionEpoch, JsonNode payload) {
        postCore("host/catalog-report", fields("hostId", hostId,
                "connectionEpoch", connectionEpoch, "payload", payload));
    }

    private void postCoreFireAndForget(String path, Map<String, Object> body) {
        if (coreEndpoint.isBlank()) {
            LOG.debug("Skipping fire-and-forget Core RPC path={} because aichat.core.endpoint is blank", path);
            return;
        }
        try {
            URI address = URI.create(coreEndpoint + "/internal/v2/core/" + path);
            Duration timeout = deliverTimeout.compareTo(WsRedisKeys.PROGRESS_FORWARD_TIMEOUT) < 0
                    ? deliverTimeout : WsRedisKeys.PROGRESS_FORWARD_TIMEOUT;
            var request = HttpRequest.newBuilder(address).timeout(timeout)
                    .header("Content-Type", "application/json")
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
                    .header("Content-Type", "application/json")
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

    private static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put((String) pairs[index], pairs[index + 1]);
        }
        return result;
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
