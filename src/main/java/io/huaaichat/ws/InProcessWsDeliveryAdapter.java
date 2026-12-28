package io.huaaichat.ws;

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

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
@ConditionalOnExactRole(AichatRole.ALL)
public class InProcessWsDeliveryAdapter implements WsDeliveryPort {
    private static final Logger LOG = LoggerFactory.getLogger(InProcessWsDeliveryAdapter.class);

    private final WsConnectionHub hub;
    private final ObjectMapper json;
    private final String pod;
    private final HttpWsDeliveryAdapter remote;

    @Autowired
    public InProcessWsDeliveryAdapter(WsConnectionHub hub,
                                      StringRedisTemplate redis,
                                      ObjectMapper json,
                                      @Value("${aichat.instance.id}") String pod,
                                      @Value("${aichat.internal.secret:}") String secret,
                                      @Value("${aichat.internal.deliver-timeout-ms:2500}") long deliverTimeoutMs) {
        this.hub = hub;
        this.json = json;
        this.pod = pod;
        this.remote = new HttpWsDeliveryAdapter(redis, json, pod, secret, deliverTimeoutMs);
    }

    @Override
    public void deliverBatch(String targetPod, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        if (!pod.equals(targetPod)) {
            remote.deliverBatch(targetPod, items);
            return;
        }
        for (int start = 0; start < items.size(); start += WsRedisKeys.DELIVER_BATCH_MAX_ITEMS) {
            var chunk = items.subList(start, Math.min(start + WsRedisKeys.DELIVER_BATCH_MAX_ITEMS, items.size()));
            try {
                hub.deliverLocal(json.valueToTree(Map.of("items", chunk)), pod);
            } catch (RuntimeException failure) {
                LOG.warn("Local deliver-batch failed podUid={} chunkSize={} error={}",
                        pod, chunk.size(), failure.getClass().getSimpleName());
            }
        }
    }

    @Override
    public void kick(String targetPod, JsonNode kickPayload) {
        if (pod.equals(targetPod)) {
            hub.kickLocal(kickPayload, pod);
        } else {
            remote.kick(targetPod, kickPayload);
        }
    }

    @Override
    public JsonNode hostRpc(String targetPod, JsonNode rpcRequest) {
        if (pod.equals(targetPod)) {
            return json.valueToTree(hub.hostRpcLocal(rpcRequest));
        }
        return remote.hostRpc(targetPod, rpcRequest);
    }

    @Override
    public boolean isLocalDraining() {
        return hub.isDraining();
    }

    @Override
    public Optional<String> localPodUid() {
        return Optional.of(pod);
    }
}
