package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class InternalCoreController {
    private final ChatRoutes routes;
    private final BotTasks tasks;
    private final Hosts hosts;

    InternalCoreController(ChatRoutes routes, BotTasks tasks, Hosts hosts) {
        this.routes = routes;
        this.tasks = tasks;
        this.hosts = hosts;
    }

    @PostMapping("/api/v2/realtime/tickets")
    Map<String, Object> ticket(@RequestBody JsonNode input, HttpServletRequest request) {
        return routes.ticket(input, request);
    }

    @PostMapping("/internal/v2/core/ws/chat-auth")
    Map<String, Object> chatAuth(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String actorId = identifier(input, "actorId");
        String sessionId = identifier(input, "sessionId");
        String origin = input.hasNonNull("origin") ? text(input, "origin", 512, true) : null;
        return routes.authorizeChatLocal(actorId, sessionId, origin);
    }

    @PostMapping("/internal/v2/core/ws/host-auth")
    Map<String, Object> hostAuth(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String hostId = identifier(input, "hostId");
        String sessionId = identifier(input, "sessionId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return routes.authorizeHostLocal(hostId, sessionId, connectionEpoch);
    }

    @PostMapping("/internal/v2/core/host/delivery-ack")
    Map<String, Object> deliveryAck(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        var conn = hostConnection(input);
        return tasks.receipt(conn, input.path("payload"));
    }

    @PostMapping("/internal/v2/core/host/run-heartbeat")
    Map<String, Object> runHeartbeat(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        var conn = hostConnection(input);
        tasks.heartbeat(conn, input.path("payload"));
        return fields("ok", true);
    }

    @PostMapping("/internal/v2/core/host/run-progress")
    Map<String, Object> runProgress(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        var conn = hostConnection(input);
        tasks.progress(conn, input.path("payload"));
        return fields("ok", true);
    }

    @PostMapping("/internal/v2/core/host/catalog-report")
    Map<String, Object> catalogReport(@RequestBody JsonNode input, HttpServletRequest request) {
        routes.authorizeInternal(request);
        String hostId = identifier(input, "hostId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return hosts.report(hostId, connectionEpoch, input.path("payload"));
    }

    private static ChatRoutes.Connection hostConnection(JsonNode input) {
        String hostId = identifier(input, "hostId");
        String sessionId = identifier(input, "sessionId");
        String connectionEpoch = identifier(input, "connectionEpoch");
        return new ChatRoutes.Connection(hostId, sessionId, "HOST", connectionEpoch, null);
    }
}
