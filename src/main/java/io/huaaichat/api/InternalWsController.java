package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@ConditionalOnRole(AichatRole.GATEWAY)
class InternalWsController {
    private final ChatRoutes routes;

    InternalWsController(ChatRoutes routes) {
        this.routes = routes;
    }

    @PostMapping("/internal/v2/ws/deliver-batch")
    Map<String, Object> delivery(@RequestBody JsonNode input, HttpServletRequest request) {
        return routes.delivery(input, request);
    }

    @PostMapping("/internal/v2/ws/kick")
    Map<String, Object> kick(@RequestBody JsonNode input, HttpServletRequest request) {
        return routes.kick(input, request);
    }

    @PostMapping("/internal/v2/ws/host-rpc")
    Map<String, Object> hostRpc(@RequestBody JsonNode input, HttpServletRequest request) {
        return routes.hostRpc(input, request);
    }
}
