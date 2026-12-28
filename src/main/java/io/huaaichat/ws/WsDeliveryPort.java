package io.huaaichat.ws;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface WsDeliveryPort {
    void deliverBatch(String targetPod, List<Map<String, Object>> items);

    void kick(String targetPod, JsonNode kickPayload);

    JsonNode hostRpc(String targetPod, JsonNode rpcRequest);

    default boolean isLocalDraining() {
        return false;
    }

    default Optional<String> localPodUid() {
        return Optional.empty();
    }
}
