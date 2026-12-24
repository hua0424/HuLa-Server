package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnRole(AichatRole.CORE)
final class BotPolicy {
    private final BotMode mode;

    BotPolicy(@Value("${aichat.bot.mode}") String configured) {
        mode = BotMode.valueOf(configured);
    }

    BotMode mode() {
        return mode;
    }

    boolean allowsGroup() {
        return mode == BotMode.ALL;
    }

    boolean allowsDirect(boolean text) {
        return mode == BotMode.ALL || mode == BotMode.DIRECT_ONLY && text;
    }

    static ChatApi.Problem denied() {
        return ChatApi.problem(403, "BOT_POLICY_DENIED");
    }
}
