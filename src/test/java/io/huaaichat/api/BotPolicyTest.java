package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BotPolicyTest {
    private static final String OWNER = "u_owner";
    private static final String OTHER = "u_other";
    private final ObjectMapper json = new ObjectMapper();
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(BotPolicy.class);

    private static BotPolicy.BotInfo bot(boolean enabled, BotPolicy.SharePolicy sharePolicy) {
        return new BotPolicy.BotInfo("bot_1", OWNER, enabled, sharePolicy);
    }

    private static void assertProblem(int status, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(ChatApi.Problem.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test void defaultsToDirectOnly() throws IOException {
        assertEquals("${AICHAT_BOT_MODE:DIRECT_ONLY}",
                PropertiesLoaderUtils.loadAllProperties("application.properties").getProperty("aichat.bot.mode"));
    }

    @ParameterizedTest @EnumSource(BotMode.class)
    void acceptsConfiguredMode(BotMode mode) {
        context.withPropertyValues("aichat.bot.mode=" + mode)
                .run(app -> assertEquals(mode, app.getBean(BotPolicy.class).mode()));
    }

    @Test void unknownModeFailsAtStartup() {
        context.withPropertyValues("aichat.bot.mode=UNKNOWN")
                .run(app -> assertThat(app).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test void redisOutageIsNotAMiss() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("unavailable"));
        var receipts = new SendReceipts(redis, null, 86400);
        var error = assertThrows(ChatApi.Problem.class, () -> receipts.probe("actor", "id", "digest"));
        assertEquals(503, error.status);
        assertEquals("MESSAGE_CACHE_UNAVAILABLE", error.getMessage());
    }

    @Test void platformBotModeShortCircuitsBeforeEnabledOwnerAndSharePolicy() {
        var off = new BotPolicy("OFF");
        var directOnly = new BotPolicy("DIRECT_ONLY");
        var ownerDisabledPrivate = bot(false, BotPolicy.SharePolicy.PRIVATE);
        var publicEnabled = bot(true, BotPolicy.SharePolicy.PUBLIC);

        // OFF blocks direct text, direct attachment, group invite, and group trigger even for owner / disabled bot.
        assertEquals(BotPolicy.Decision.DENY, off.decideGroupInvite(OWNER, publicEnabled));
        assertProblem(403, "BOT_POLICY_DENIED", () -> off.requireGroupInvite(OWNER, ownerDisabledPrivate));
        assertProblem(403, "BOT_POLICY_DENIED", () -> off.requireDirectTrigger(OWNER, ownerDisabledPrivate, true, true));
        assertProblem(403, "BOT_POLICY_DENIED", () -> off.requireDirectTrigger(OTHER, publicEnabled, true, false));
        assertProblem(403, "BOT_POLICY_DENIED", () -> off.requireGroupTrigger(OWNER, publicEnabled));

        // OFF still preserves contact add admission according to enabled / owner / sharePolicy.
        assertEquals(BotPolicy.Decision.AUTO_ACCEPT, off.decideContactAdd(OWNER, bot(true, BotPolicy.SharePolicy.PRIVATE)));
        assertEquals(BotPolicy.Decision.REQUIRE_APPROVAL, off.decideContactAdd(OTHER, bot(true, BotPolicy.SharePolicy.APPROVAL)));

        // DIRECT_ONLY allows direct text, denies direct attachment and group invite/trigger.
        assertDoesNotThrow(() -> directOnly.requireDirectTrigger(OTHER, publicEnabled, true, true));
        assertProblem(403, "BOT_POLICY_DENIED", () -> directOnly.requireDirectTrigger(OWNER, publicEnabled, true, false));
        assertProblem(403, "BOT_POLICY_DENIED", () -> directOnly.requireGroupInvite(OWNER, publicEnabled));
        assertProblem(403, "BOT_POLICY_DENIED", () -> directOnly.requireGroupTrigger(OWNER, publicEnabled));
    }

    @Test void disabledBotShortCircuitsBeforeOwnerExemption() {
        var all = new BotPolicy("ALL");
        var disabledPublic = bot(false, BotPolicy.SharePolicy.PUBLIC);

        assertEquals(BotPolicy.Decision.DENY, all.decideContactAdd(OWNER, disabledPublic));
        assertEquals(BotPolicy.Decision.DENY, all.decideGroupInvite(OWNER, disabledPublic));
        assertProblem(404, "USER_NOT_FOUND", () -> all.requireContactAdd(OWNER, disabledPublic));
        assertProblem(404, "USER_NOT_FOUND", () -> all.requireGroupInvite(OWNER, disabledPublic));
        assertProblem(404, "USER_NOT_FOUND", () -> all.requireDirectTrigger(OWNER, disabledPublic, true, true));
        assertProblem(404, "USER_NOT_FOUND", () -> all.requireGroupTrigger(OWNER, disabledPublic));
    }

    @Test void ownerExemptFromPrivatePolicyAndFriendshipRequirement() {
        var all = new BotPolicy("ALL");
        var privateBot = bot(true, BotPolicy.SharePolicy.PRIVATE);

        assertEquals(BotPolicy.Decision.AUTO_ACCEPT, all.decideContactAdd(OWNER, privateBot));
        assertEquals(BotPolicy.Decision.AUTO_ACCEPT, all.decideGroupInvite(OWNER, privateBot));
        assertDoesNotThrow(() -> all.requireDirectTrigger(OWNER, privateBot, false, true));
        assertDoesNotThrow(() -> all.requireDirectTrigger(OWNER, privateBot, false, false));
        assertDoesNotThrow(() -> all.requireGroupTrigger(OWNER, privateBot));
    }

    @Test void nonOwnerDecisionsAndTriggerErrorCodesBySharePolicyAndFriendship() {
        var all = new BotPolicy("ALL");
        var priv = bot(true, BotPolicy.SharePolicy.PRIVATE);
        var appr = bot(true, BotPolicy.SharePolicy.APPROVAL);
        var pub = bot(true, BotPolicy.SharePolicy.PUBLIC);

        // PRIVATE: denied with 403 BOT_PRIVATE everywhere (even if friendship exists).
        assertEquals(BotPolicy.Decision.DENY, all.decideContactAdd(OTHER, priv));
        assertEquals(BotPolicy.Decision.DENY, all.decideGroupInvite(OTHER, priv));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireContactAdd(OTHER, priv));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireGroupInvite(OTHER, priv));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireDirectTrigger(OTHER, priv, true, true));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireDirectTrigger(OTHER, priv, true, false));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireGroupTrigger(OTHER, priv));

        // APPROVAL: contact add & group invite require owner approval; direct trigger requires friendship.
        assertEquals(BotPolicy.Decision.REQUIRE_APPROVAL, all.decideContactAdd(OTHER, appr));
        assertEquals(BotPolicy.Decision.REQUIRE_APPROVAL, all.decideGroupInvite(OTHER, appr));
        assertDoesNotThrow(() -> all.requireDirectTrigger(OTHER, appr, true, true));
        assertDoesNotThrow(() -> all.requireDirectTrigger(OTHER, appr, true, false));
        assertProblem(403, "BOT_NOT_FRIEND", () -> all.requireDirectTrigger(OTHER, appr, false, true));
        assertProblem(403, "BOT_NOT_FRIEND", () -> all.requireDirectTrigger(OTHER, appr, false, false));
        assertDoesNotThrow(() -> all.requireGroupTrigger(OTHER, appr));

        // PUBLIC: auto-accept contact add & group invite; direct trigger still requires friendship.
        assertEquals(BotPolicy.Decision.AUTO_ACCEPT, all.decideContactAdd(OTHER, pub));
        assertEquals(BotPolicy.Decision.AUTO_ACCEPT, all.decideGroupInvite(OTHER, pub));
        assertDoesNotThrow(() -> all.requireDirectTrigger(OTHER, pub, true, false));
        assertProblem(403, "BOT_NOT_FRIEND", () -> all.requireDirectTrigger(OTHER, pub, false, true));
        assertDoesNotThrow(() -> all.requireGroupTrigger(OTHER, pub));
    }

    @Test void groupTriggerSupportsSameOwnerPrivateExemptionAndBlocksCrossOwnerPrivate() {
        var all = new BotPolicy("ALL");
        var directOnly = new BotPolicy("DIRECT_ONLY");
        var priv = bot(true, BotPolicy.SharePolicy.PRIVATE);
        var appr = bot(true, BotPolicy.SharePolicy.APPROVAL);
        var pub = bot(true, BotPolicy.SharePolicy.PUBLIC);

        // Same-owner sibling Bot triggers PRIVATE Bot -> exempt & allowed.
        assertDoesNotThrow(() -> all.requireGroupTrigger("bot_sender", OWNER, priv));
        // Cross-owner Bot triggers PRIVATE Bot -> 403 BOT_PRIVATE.
        assertProblem(403, "BOT_PRIVATE", () -> all.requireGroupTrigger("bot_other", OTHER, priv));
        // Cross-owner Bot triggers APPROVAL / PUBLIC Bot -> allowed.
        assertDoesNotThrow(() -> all.requireGroupTrigger("bot_other", OTHER, appr));
        assertDoesNotThrow(() -> all.requireGroupTrigger("bot_other", OTHER, pub));
        // Human side passes null actorOwnerId: owner allowed, non-owner denied.
        assertDoesNotThrow(() -> all.requireGroupTrigger(OWNER, null, priv));
        assertProblem(403, "BOT_PRIVATE", () -> all.requireGroupTrigger(OTHER, null, priv));
        // Non-ALL mode still short-circuits even for sibling PRIVATE Bots.
        assertProblem(403, "BOT_POLICY_DENIED", () -> directOnly.requireGroupTrigger("bot_sender", OWNER, priv));
    }

    @Test void sharePolicyParsingAndDescriptionNormalizationBoundaries() {
        assertEquals(BotPolicy.SharePolicy.PRIVATE, BotPolicy.SharePolicy.parse("PRIVATE"));
        assertEquals(BotPolicy.SharePolicy.APPROVAL, BotPolicy.SharePolicy.parse("APPROVAL"));
        assertEquals(BotPolicy.SharePolicy.PUBLIC, BotPolicy.SharePolicy.parse("PUBLIC"));
        assertProblem(400, "INVALID_ARGUMENT", () -> BotPolicy.SharePolicy.parse(null));
        assertProblem(400, "INVALID_ARGUMENT", () -> BotPolicy.SharePolicy.parse("private"));
        assertProblem(400, "INVALID_ARGUMENT", () -> BotPolicy.SharePolicy.parse("FRIENDS_ONLY"));

        assertNull(AccountController.description(json.createObjectNode()));
        assertNull(AccountController.description(json.createObjectNode().putNull("description")));
        assertNull(AccountController.description(json.createObjectNode().put("description", "")));
        assertNull(AccountController.description(json.createObjectNode().put("description", "  \t\n  ")));
        assertEquals("hello", AccountController.description(json.createObjectNode().put("description", "  hello  ")));
        String maxLen = "中".repeat(256);
        assertEquals(maxLen, AccountController.description(json.createObjectNode().put("description", maxLen)));
        assertProblem(400, "INVALID_ARGUMENT", () -> AccountController.description(json.createObjectNode().put("description", "a".repeat(257))));
        assertProblem(400, "INVALID_ARGUMENT", () -> AccountController.description(json.createObjectNode().put("description", 123)));
    }
}
