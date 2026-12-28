package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/hosts/{hostId}")
record HostCatalog(Hosts hosts, HumanSession humans, RealtimeRouter routes, Outbox outbox) {
    @PostMapping("/scan")
    Map<String, Object> scan(@PathVariable String hostId, HttpServletRequest request) {
        var host = hosts.owned(hostId, humans.require(request).userId(), false);
        String activeEpoch = hosts.requireActiveEpoch(host);
        var response = routes.hostRpc(hostId, activeEpoch, "host.scan.request", fields("reason", "MANUAL_REFRESH"));
        return hosts.report(hostId, response.epoch(), response.payload());
    }

    @GetMapping("/frameworks/{frameworkId}/models")
    Map<String, Object> models(@PathVariable String hostId, @PathVariable String frameworkId,
                              @RequestParam(defaultValue = "false") boolean refresh, HttpServletRequest request) {
        identifier(frameworkId);
        var host = hosts.owned(hostId, humans.require(request).userId(), false);
        var cache = (String) host.get("models_cache_json");
        if (!refresh && cache != null) {
            var item = outbox.parse(cache).path(frameworkId);
            if (item.isObject()) return fields("hostId", hostId, "frameworkId", frameworkId, "cached", true,
                    "models", item.get("models"), "fetchedAt", item.path("fetchedAt").asText());
        }
        String activeEpoch = hosts.requireActiveEpoch(host);
        var response = routes.hostRpc(hostId, activeEpoch, "host.models.request", fields("frameworkId", frameworkId));
        var data = response.payload();
        if (data.hasNonNull("error")) {
            String code = data.path("error").path("code").asText("");
            throw problem(503, code.matches("[A-Z0-9_]{1,64}") ? code : "FRAMEWORK_UNAVAILABLE");
        }
        if (!frameworkId.equals(data.path("frameworkId").textValue()) || !data.path("models").isArray()) {
            throw problem(503, "FRAMEWORK_UNAVAILABLE");
        }
        var item = fields("hostId", hostId, "frameworkId", frameworkId, "models", data.get("models"),
                "cached", false, "fetchedAt", HumanSession.time(Instant.now()));
        hosts.cache(hostId, response.epoch(), host.get("catalog_version"), frameworkId, item);
        return item;
    }
}
