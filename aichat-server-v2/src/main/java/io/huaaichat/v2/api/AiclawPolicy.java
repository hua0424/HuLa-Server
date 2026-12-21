package io.huaaichat.v2.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class AiclawPolicy {
    private final AiclawMode mode;

    AiclawPolicy(@Value("${aichat.aiclaw.mode}") String configured) {
        mode = AiclawMode.valueOf(configured);
    }

    AiclawMode mode() {
        return mode;
    }

    boolean allowsGroup() {
        return mode == AiclawMode.ALL;
    }

    boolean allowsDirect(boolean text) {
        return mode == AiclawMode.ALL || mode == AiclawMode.DIRECT_ONLY && text;
    }

    static ChatApi.Problem denied() {
        return ChatApi.problem(403, "AICLAW_POLICY_DENIED");
    }
}
