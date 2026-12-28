package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.ws.WsConnectionHub;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@ConditionalOnRole(AichatRole.GATEWAY)
class InternalWsController {
    private final WsConnectionHub hub;
    private final String secret;

    InternalWsController(WsConnectionHub hub,
                         @Value("${aichat.internal.secret:}") String secret) {
        this.hub = hub;
        this.secret = secret == null ? "" : secret;
    }

    @PostMapping("/internal/v2/ws/deliver-batch")
    Map<String, Object> delivery(@RequestBody JsonNode input, HttpServletRequest request) {
        ChatApi.authorizeInternal(secret, request);
        try {
            return hub.deliverLocal(input, request.getHeader("X-Aichat-Caller"));
        } catch (IllegalArgumentException invalid) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
    }

    @PostMapping("/internal/v2/ws/kick")
    Map<String, Object> kick(@RequestBody JsonNode input, HttpServletRequest request) {
        ChatApi.authorizeInternal(secret, request);
        try {
            return hub.kickLocal(input, request.getHeader("X-Aichat-Caller"));
        } catch (IllegalArgumentException invalid) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
    }

    @PostMapping("/internal/v2/ws/host-rpc")
    Map<String, Object> hostRpc(@RequestBody JsonNode input, HttpServletRequest request) {
        ChatApi.authorizeInternal(secret, request);
        try {
            return hub.hostRpcLocal(input);
        } catch (IllegalArgumentException invalid) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
    }
}
