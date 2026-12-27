package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@ConditionalOnRole(AichatRole.CORE)
final class BotPolicy {
    enum SharePolicy {
        PRIVATE, APPROVAL, PUBLIC;

        static SharePolicy parse(String raw) {
            if (raw == null) throw ChatApi.problem(400, "INVALID_ARGUMENT");
            return switch (raw) {
                case "PRIVATE" -> PRIVATE;
                case "APPROVAL" -> APPROVAL;
                case "PUBLIC" -> PUBLIC;
                default -> throw ChatApi.problem(400, "INVALID_ARGUMENT");
            };
        }

        static SharePolicy fromDb(Object raw) {
            if (raw == null) return PRIVATE;
            return switch (raw.toString()) {
                case "PUBLIC" -> PUBLIC;
                case "APPROVAL" -> APPROVAL;
                default -> PRIVATE;
            };
        }
    }

    enum Decision {
        DENY, AUTO_ACCEPT, REQUIRE_APPROVAL
    }

    record BotInfo(String botId, String ownerId, boolean enabled, SharePolicy sharePolicy) {
        boolean isOwner(String actorId) {
            return actorId != null && actorId.equals(ownerId);
        }

        static BotInfo fromRow(Map<String, Object> row) {
            return new BotInfo(
                    (String) row.get("bot_id"),
                    (String) row.get("owner_id"),
                    Hosts.enabled(row),
                    SharePolicy.fromDb(row.get("share_policy")));
        }
    }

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

    Decision decideContactAdd(String actorId, BotInfo bot) {
        if (bot == null || !bot.enabled()) return Decision.DENY;
        if (bot.isOwner(actorId)) return Decision.AUTO_ACCEPT;
        return switch (bot.sharePolicy()) {
            case PUBLIC -> Decision.AUTO_ACCEPT;
            case APPROVAL -> Decision.REQUIRE_APPROVAL;
            case PRIVATE -> Decision.DENY;
        };
    }

    Decision requireContactAdd(String actorId, BotInfo bot) {
        Decision decision = decideContactAdd(actorId, bot);
        if (decision == Decision.DENY) {
            if (bot == null || !bot.enabled()) throw ChatApi.problem(404, "USER_NOT_FOUND");
            throw privateDenied();
        }
        return decision;
    }

    Decision decideGroupInvite(String actorId, BotInfo bot) {
        if (!allowsGroup()) return Decision.DENY;
        if (bot == null || !bot.enabled()) return Decision.DENY;
        if (bot.isOwner(actorId)) return Decision.AUTO_ACCEPT;
        return switch (bot.sharePolicy()) {
            case PUBLIC -> Decision.AUTO_ACCEPT;
            case APPROVAL -> Decision.REQUIRE_APPROVAL;
            case PRIVATE -> Decision.DENY;
        };
    }

    Decision requireGroupInvite(String actorId, BotInfo bot) {
        Decision decision = decideGroupInvite(actorId, bot);
        if (decision == Decision.DENY) {
            if (!allowsGroup()) throw denied();
            if (bot == null || !bot.enabled()) throw ChatApi.problem(404, "USER_NOT_FOUND");
            throw privateDenied();
        }
        return decision;
    }

    ChatApi.Problem checkDirectTrigger(String actorId, BotInfo bot, boolean hasFriendship, boolean textOnly) {
        if (!allowsDirect(textOnly)) return denied();
        if (bot == null || !bot.enabled()) return ChatApi.problem(404, "USER_NOT_FOUND");
        if (bot.isOwner(actorId)) return null;
        if (bot.sharePolicy() == SharePolicy.PRIVATE) return privateDenied();
        if (!hasFriendship) return notFriend();
        return null;
    }

    void requireDirectTrigger(String actorId, BotInfo bot, boolean hasFriendship, boolean textOnly) {
        ChatApi.Problem problem = checkDirectTrigger(actorId, bot, hasFriendship, textOnly);
        if (problem != null) throw problem;
    }

    ChatApi.Problem checkGroupTrigger(String actorId, BotInfo bot) {
        return checkGroupTrigger(actorId, null, bot);
    }

    ChatApi.Problem checkGroupTrigger(String actorId, String actorOwnerId, BotInfo bot) {
        if (!allowsGroup()) return denied();
        if (bot == null || !bot.enabled()) return ChatApi.problem(404, "USER_NOT_FOUND");
        boolean ownerOrSibling = bot.isOwner(actorId)
                || (actorOwnerId != null && actorOwnerId.equals(bot.ownerId()));
        if (ownerOrSibling) return null;
        if (bot.sharePolicy() == SharePolicy.PRIVATE) return privateDenied();
        return null;
    }

    void requireGroupTrigger(String actorId, BotInfo bot) {
        requireGroupTrigger(actorId, null, bot);
    }

    void requireGroupTrigger(String actorId, String actorOwnerId, BotInfo bot) {
        ChatApi.Problem problem = checkGroupTrigger(actorId, actorOwnerId, bot);
        if (problem != null) throw problem;
    }

    static ChatApi.Problem denied() {
        return ChatApi.problem(403, "BOT_POLICY_DENIED");
    }

    static ChatApi.Problem privateDenied() {
        return ChatApi.problem(403, "BOT_PRIVATE");
    }

    static ChatApi.Problem notFriend() {
        return ChatApi.problem(403, "BOT_NOT_FRIEND");
    }
}
