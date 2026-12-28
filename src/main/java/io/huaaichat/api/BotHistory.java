package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/bots/{botId}/history")
class BotHistory {
    private final HumanSession humans;
    private final Bots bots;
    private final Hosts hosts;
    private final RealtimeRouter routes;

    BotHistory(HumanSession humans, Bots bots, Hosts hosts, RealtimeRouter routes) {
        this.humans = humans;
        this.bots = bots;
        this.hosts = hosts;
        this.routes = routes;
    }

    @GetMapping("/sessions")
    JsonNode sessions(@PathVariable String botId, @RequestParam(required = false) String cursor,
                      @RequestParam(defaultValue = "30") int limit, HttpServletRequest request) {
        return query(botId, "SESSIONS", null, cursor, limit, request);
    }

    @GetMapping("/turns")
    JsonNode turns(@PathVariable String botId, @RequestParam String roomKey,
                     @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "30") int limit,
                     HttpServletRequest request) {
        if (roomKey.isBlank() || roomKey.length() > 512) throw problem(400, "INVALID_ARGUMENT");
        return query(botId, "TURNS", roomKey, cursor, limit, request);
    }

    private JsonNode query(String botId, String operation, String roomKey, String cursor, int limit,
                           HttpServletRequest request) {
        String owner = humans.require(request).userId();
        var bot = bots.owned(botId, owner, false);
        if (cursor != null && cursor.length() > 1024) throw problem(400, "INVALID_ARGUMENT");
        var input = fields("botId", botId, "view", operation, "limit", limit(limit, 100));
        if (roomKey != null) input.put("roomKey", roomKey);
        if (cursor != null) input.put("cursor", cursor);
        String hostId = (String) bot.get("host_id");
        String activeEpoch = hosts.requireActiveEpoch(hostId);
        var result = routes.hostRpc(hostId, activeEpoch, "history.query", input);
        bots.owned(botId, owner, false);
        if (!botId.equals(result.payload().path("botId").textValue()) || !result.payload().path("items").isArray()) {
            throw problem(503, "HISTORY_CONNECTION_LOST");
        }
        return result.payload();
    }
}
