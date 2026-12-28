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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnExactRole(AichatRole.CORE)
public class HttpWsDeliveryAdapter implements WsDeliveryPort {
    private static final Logger LOG = LoggerFactory.getLogger(HttpWsDeliveryAdapter.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String pod;
    private final String secret;
    private final Duration deliverTimeout;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    @Autowired
    public HttpWsDeliveryAdapter(StringRedisTemplate redis,
                                 ObjectMapper json,
                                 @Value("${aichat.instance.id}") String pod,
                                 @Value("${aichat.internal.secret:}") String secret,
                                 @Value("${aichat.internal.deliver-timeout-ms:2500}") long deliverTimeoutMs) {
        this.redis = redis;
        this.json = json;
        this.pod = pod;
        this.secret = secret == null ? "" : secret;
        this.deliverTimeout = Duration.ofMillis(Math.max(100L, deliverTimeoutMs));
    }

    @Override
    public void deliverBatch(String targetPod, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        String endpoint = resolvePodEndpoint(targetPod);
        if (endpoint == null) return;
        URI address = URI.create(endpoint + "/internal/v2/ws/deliver-batch");
        for (int start = 0; start < items.size(); start += WsRedisKeys.DELIVER_BATCH_MAX_ITEMS) {
            var chunk = items.subList(start, Math.min(start + WsRedisKeys.DELIVER_BATCH_MAX_ITEMS, items.size()));
            try {
                var request = HttpRequest.newBuilder(address).timeout(deliverTimeout)
                        .header("Content-Type", "application/json")
                        .header("X-Aichat-Internal", secret)
                        .header("X-Aichat-Caller", pod)
                        .POST(HttpRequest.BodyPublishers.ofString(encode(Map.of("items", chunk))))
                        .build();
                var result = client.send(request, HttpResponse.BodyHandlers.discarding());
                if (result.statusCode() != 200) {
                    LOG.warn("Remote deliver-batch non-200 targetPodUid={} status={} chunkSize={} skippedRemaining={}",
                            targetPod, result.statusCode(), chunk.size(), items.size() - start - chunk.size());
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                LOG.warn("Remote deliver-batch interrupted targetPodUid={} chunkSize={}", targetPod, chunk.size());
                return;
            } catch (Exception failure) {
                LOG.warn("Remote deliver-batch failed targetPodUid={} chunkSize={} skippedRemaining={} error={}",
                        targetPod, chunk.size(), items.size() - start - chunk.size(), failure.getClass().getSimpleName());
                return;
            }
        }
    }

    @Override
    public void kick(String targetPod, JsonNode kickPayload) {
        String raw = redis.opsForValue().get(WsRedisKeys.podKey(targetPod));
        if (raw == null) return; // Its connections disappeared with the pod lease.
        URI address = URI.create(parse(raw).path("endpoint").asText() + "/internal/v2/ws/kick");
        try {
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod)
                    .POST(HttpRequest.BodyPublishers.ofString(encode(kickPayload)))
                    .build();
            var result = client.send(request, HttpResponse.BodyHandlers.discarding());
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

    @Override
    public JsonNode hostRpc(String targetPod, JsonNode rpcRequest) {
        try {
            String raw = redis.opsForValue().get(WsRedisKeys.podKey(targetPod));
            if (raw == null) {
                return statusNode("OFFLINE");
            }
            URI address = URI.create(parse(raw).path("endpoint").asText() + "/internal/v2/ws/host-rpc");
            var request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(50))
                    .header("Content-Type", "application/json")
                    .header("X-Aichat-Internal", secret)
                    .header("X-Aichat-Caller", pod)
                    .POST(HttpRequest.BodyPublishers.ofString(encode(rpcRequest)))
                    .build();
            var result = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() != 200) {
                return statusNode("INTERRUPTED");
            }
            return parse(result.body());
        } catch (HttpTimeoutException timeout) {
            return statusNode("TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return statusNode("INTERRUPTED");
        } catch (java.io.IOException | RuntimeException failure) {
            return statusNode("INTERRUPTED");
        }
    }

    private String resolvePodEndpoint(String target) {
        try {
            String raw = redis.opsForValue().get(WsRedisKeys.podKey(target));
            if (raw == null) return null;
            return parse(raw).path("endpoint").asText();
        } catch (RuntimeException failure) {
            LOG.warn("Pod lease lookup failed targetPodUid={} error={}", target, failure.getClass().getSimpleName());
            return null;
        }
    }

    private JsonNode statusNode(String status) {
        return json.createObjectNode().put("status", status);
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
