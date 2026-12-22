package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import static io.huaaichat.v2.api.ChatApi.*;

@RestController
@RequestMapping("/api/v2/aiclaw/{actor}/history/sessions")
class AiclawHistory {
    private final HumanSession humans;
    private final AiclawInstances instances;
    private final ChatRoutes routes;

    AiclawHistory(HumanSession humans, AiclawInstances instances, ChatRoutes routes) {
        this.humans = humans;
        this.instances = instances;
        this.routes = routes;
    }

    @GetMapping
    JsonNode sessions(@PathVariable String actor, @RequestParam(required = false) String cursor,
                      @RequestParam(defaultValue = "20") int limit, HttpServletRequest request) {
        return query(actor, "sessions", null, cursor, limit, request);
    }

    @GetMapping("/{sessionRef}/records")
    JsonNode records(@PathVariable String actor, @PathVariable String sessionRef,
                     @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit,
                     HttpServletRequest request) {
        if (sessionRef.isBlank() || sessionRef.length() > 512) throw problem(400, "INVALID_ARGUMENT");
        return query(actor, "records", sessionRef, cursor, limit, request);
    }

    private JsonNode query(String actor, String operation, String sessionRef, String cursor, int limit,
                           HttpServletRequest request) {
        String owner = humans.require(request).userId();
        if (!AiclawInstances.enabled(instances.owned(actor, owner, false))) throw problem(503, "AICLAW_OFFLINE");
        if (cursor != null && cursor.length() > 1024) throw problem(400, "INVALID_ARGUMENT");
        limit(limit, 100);
        String type = "history." + operation;
        var input = fields("limit", limit);
        if (sessionRef != null) input.put("sessionRef", sessionRef);
        if (cursor != null) input.put("cursor", cursor);
        var result = routes.pluginRpc(actor, type + ".query", input);
        var instance = instances.owned(actor, owner, false);
        if (!AiclawInstances.enabled(instance) || !result.epoch().equals(instance.get("active_connection_epoch"))) {
            throw problem(503, "HISTORY_CONNECTION_LOST");
        }
        if (!result.payload().path("items").isArray()) throw problem(503, "HISTORY_CONNECTION_LOST");
        return result.payload();
    }
}
