package io.huaaichat.ws;

import com.fasterxml.jackson.databind.JsonNode;

public interface CoreWsCallbackPort {
    JsonNode authenticateHuman(String actorId, String sessionId, String origin);

    JsonNode authenticateHost(HostIdentity identity);

    JsonNode onDeliveryAck(HostIdentity identity, JsonNode payload);

    void onRunHeartbeat(HostIdentity identity, JsonNode payload);

    void onRunProgress(HostIdentity identity, JsonNode payload);

    void onHostCatalogReport(String hostId, String connectionEpoch, JsonNode payload);
}
