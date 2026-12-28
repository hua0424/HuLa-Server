package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnExactRole;
import io.huaaichat.ws.CoreWsCallbackPort;
import io.huaaichat.ws.HostIdentity;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExactRole(AichatRole.ALL)
class InProcessCoreWsCallbackAdapter implements CoreWsCallbackPort {
    private final HumanSession humans;
    private final Hosts hosts;
    private final BotTasks tasks;
    private final ObjectMapper json;

    InProcessCoreWsCallbackAdapter(HumanSession humans, Hosts hosts, BotTasks tasks, ObjectMapper json) {
        this.humans = humans;
        this.hosts = hosts;
        this.tasks = tasks;
        this.json = json;
    }

    @Override
    public JsonNode authenticateHuman(String actorId, String sessionId, String origin) {
        return json.valueToTree(humans.authorizeWs(actorId, sessionId, origin));
    }

    @Override
    public JsonNode authenticateHost(HostIdentity identity) {
        return json.valueToTree(hosts.authorizeConnection(
                identity.hostId(), identity.sessionId(), identity.connectionEpoch()));
    }

    @Override
    public JsonNode onDeliveryAck(HostIdentity identity, JsonNode payload) {
        return json.valueToTree(tasks.receipt(identity, payload));
    }

    @Override
    public void onRunHeartbeat(HostIdentity identity, JsonNode payload) {
        tasks.heartbeat(identity, payload);
    }

    @Override
    public void onRunProgress(HostIdentity identity, JsonNode payload) {
        tasks.progress(identity, payload);
    }

    @Override
    public void onHostCatalogReport(String hostId, String connectionEpoch, JsonNode payload) {
        hosts.report(hostId, connectionEpoch, payload);
    }
}
