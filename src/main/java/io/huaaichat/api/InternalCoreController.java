package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.ws.HostIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class InternalCoreController {
    private final RealtimeRouter routes;
    private final HumanSession humans;
    private final BotTasks tasks;
    private final Hosts hosts;

    InternalCoreController(RealtimeRouter routes, HumanSession humans, BotTasks tasks, Hosts hosts) {
        this.routes = routes;
        this.humans = humans;
        this.tasks = tasks;
        this.hosts = hosts;
    }

    @PostMapping("/api/v2/realtime/tickets")
    Map<String, Object> ticket(@RequestBody JsonNode input, HttpServletRequest request) {
        String channel = text(input, "channel", 16, true);
        return switch (channel) {
            case "chat" -> {
                var session = humans.require(request);
                yield routes.issueTicket(session.userId(), "HUMAN", session.id(), channel);
            }
            case "host" -> {
                var session = hosts.require(request);
                yield routes.issueTicket(session.actor(), "HOST", session.id(), channel);
            }
            default -> throw problem(400, "INVALID_ARGUMENT");
        };
    }

    @PostMapping("/internal/v2/core/ws/chat-auth")
    Map<String, Object> chatAuth(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String actorId = identifier(input, "actorId");
        String sessionId = identifier(input, "sessionId");
        String origin = input.hasNonNull("origin") ? text(input, "origin", 512, true) : null;
        return humans.authorizeWs(actorId, sessionId, origin);
    }

    @PostMapping("/internal/v2/core/ws/host-auth")
    Map<String, Object> hostAuth(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String hostId = identifier(input, "hostId");
        String sessionId = identifier(input, "sessionId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return hosts.authorizeConnection(hostId, sessionId, connectionEpoch);
    }

    @PostMapping("/internal/v2/core/host/delivery-ack")
    Map<String, Object> deliveryAck(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        return tasks.receipt(hostIdentity(input), input.path("payload"));
    }

    @PostMapping("/internal/v2/core/host/run-heartbeat")
    Map<String, Object> runHeartbeat(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        tasks.heartbeat(hostIdentity(input), input.path("payload"));
        return fields("ok", true);
    }

    @PostMapping("/internal/v2/core/host/run-progress")
    Map<String, Object> runProgress(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        tasks.progress(hostIdentity(input), input.path("payload"));
        return fields("ok", true);
    }

    @PostMapping("/internal/v2/core/host/catalog-report")
    Map<String, Object> catalogReport(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String hostId = identifier(input, "hostId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return hosts.report(hostId, connectionEpoch, input.path("payload"));
    }

    private static HostIdentity hostIdentity(JsonNode input) {
        String hostId = identifier(input, "hostId");
        String sessionId = identifier(input, "sessionId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return new HostIdentity(hostId, sessionId, connectionEpoch);
    }
}
