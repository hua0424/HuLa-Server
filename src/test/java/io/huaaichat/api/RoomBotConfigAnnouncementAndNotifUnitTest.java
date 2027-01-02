package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.EffectiveBotConfig.ConfigLayer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fast offline unit tests covering Issue #650 core pure-logic invariants and lock/query contracts:
 * 1) EffectiveBotConfig.resolve() full cross-framework / cross-model pollution barrier matrix & orthogonal customCwd.
 * 2) EffectiveBotConfig.synthesizeContextGeneration() backward compatibility & monotonic 3-tier tuples.
 * 3) GroupPolicy.normalizeAnnouncement() code-point / whitespace / type validation.
 * 4) RoomBotConfigs write lock order (LOCK IN SHARE MODE -> FOR UPDATE, never FOR SHARE) & BotTasks unlocked point lookup.
 * 5) NotificationsController default v2-enabled=true, kind/status validation, and filtered legacy bare cursor rejection.
 */
class RoomBotConfigAnnouncementAndNotifUnitTest {
    private final ObjectMapper json = new ObjectMapper();

    // =========================================================================
    // Group 1: EffectiveBotConfig resolution matrix & contextGeneration formula
    // =========================================================================

    @Test
    void effectiveBotConfigEnforcesCrossFrameworkAndCrossModelPollutionBarriers() {
        var global = new ConfigLayer(null, "claude", "claude-sonnet-4-5", "high", 1, 1);

        // 1. No overrides -> inherits global; customCwd is null.
        var r1 = EffectiveBotConfig.resolve(global, null, null);
        assertThat(r1).isEqualTo(new EffectiveBotConfig("claude", "claude-sonnet-4-5", "high", null));

        // 2. Topic overrides framework ONLY -> MUST block BOTH group AND global model/effort!
        var groupCodex = new ConfigLayer("/grp/cwd", "codex", "gpt-5", "medium", 2, 2);
        var topicOpenCode = new ConfigLayer(null, "opencode", null, null, 2, 1);
        var r2 = EffectiveBotConfig.resolve(global, groupCodex, topicOpenCode);
        assertThat(r2).isEqualTo(new EffectiveBotConfig("opencode", null, null, "/grp/cwd"));

        // 3. Topic overrides framework + model + effort -> takes topic values & topic customCwd.
        var topicOpenCodeFull = new ConfigLayer("/topic/cwd", "opencode", "qwen-coder", "low", 2, 2);
        var r3 = EffectiveBotConfig.resolve(global, groupCodex, topicOpenCodeFull);
        assertThat(r3).isEqualTo(new EffectiveBotConfig("opencode", "qwen-coder", "low", "/topic/cwd"));

        // 4. Group overrides framework ONLY (model=null, effort=null) -> MUST block global model/effort!
        var groupFwOnly = new ConfigLayer(null, "codex", null, null, 2, 1);
        var r4 = EffectiveBotConfig.resolve(global, groupFwOnly, null);
        assertThat(r4).isEqualTo(new EffectiveBotConfig("codex", null, null, null));

        // 5. Group overrides framework + model + effort; Topic inherits framework, overrides model ONLY
        //    -> MUST block group's effort for old model (and global's)!
        var topicModelOnly = new ConfigLayer(null, null, "o3-mini", null, 1, 1);
        var r5 = EffectiveBotConfig.resolve(global, groupCodex, topicModelOnly);
        assertThat(r5).isEqualTo(new EffectiveBotConfig("codex", "o3-mini", null, "/grp/cwd"));

        // 6. Group overrides framework + model + effort; Topic overrides effort ONLY -> keeps group's model!
        var topicEffortOnly = new ConfigLayer(null, null, null, "xhigh", 1, 1);
        var r6 = EffectiveBotConfig.resolve(global, groupCodex, topicEffortOnly);
        assertThat(r6).isEqualTo(new EffectiveBotConfig("codex", "gpt-5", "xhigh", "/grp/cwd"));

        // 7. Group overrides framework + model + effort; Topic sets nothing -> takes group's framework/model/effort.
        var r7 = EffectiveBotConfig.resolve(global, groupCodex, ConfigLayer.EMPTY);
        assertThat(r7).isEqualTo(new EffectiveBotConfig("codex", "gpt-5", "medium", "/grp/cwd"));

        // 8. Global framework kept; Group overrides model ONLY (no effort) -> MUST block global effort!
        var groupModelOnly = new ConfigLayer(null, null, "claude-opus-4-6", null, 1, 1);
        var r8 = EffectiveBotConfig.resolve(global, groupModelOnly, null);
        assertThat(r8).isEqualTo(new EffectiveBotConfig("claude", "claude-opus-4-6", null, null));

        // 9. Global framework kept; Group overrides model + effort; Topic overrides effort ONLY -> uses group's model + topic's effort.
        var groupModelEffort = new ConfigLayer(null, null, "claude-opus-4-6", "low", 1, 1);
        var r9 = EffectiveBotConfig.resolve(global, groupModelEffort, topicEffortOnly);
        assertThat(r9).isEqualTo(new EffectiveBotConfig("claude", "claude-opus-4-6", "xhigh", null));

        // 10. Global framework kept; Group overrides model + effort; Topic overrides model ONLY -> blocks BOTH group and global effort!
        var r10 = EffectiveBotConfig.resolve(global, groupModelEffort, topicModelOnly);
        assertThat(r10).isEqualTo(new EffectiveBotConfig("claude", "o3-mini", null, null));

        // 11. Global framework + model kept; Group overrides effort; Topic leaves effort null -> uses group's effort.
        var groupEffortOnly = new ConfigLayer(null, null, null, "low", 1, 1);
        var r11 = EffectiveBotConfig.resolve(global, groupEffortOnly, null);
        assertThat(r11).isEqualTo(new EffectiveBotConfig("claude", "claude-sonnet-4-5", "low", null));

        // 12. Global framework + model kept; Topic overrides effort over group effort -> uses topic's effort.
        var r12 = EffectiveBotConfig.resolve(global, groupEffortOnly, topicEffortOnly);
        assertThat(r12).isEqualTo(new EffectiveBotConfig("claude", "claude-sonnet-4-5", "xhigh", null));

        // 13. Bot global framework is NULL, rescued by group or topic framework override.
        var globalNoFw = new ConfigLayer(null, null, null, null, 1, 1);
        assertThat(EffectiveBotConfig.resolve(globalNoFw, null, null).frameworkId()).isNull();
        assertThat(EffectiveBotConfig.resolve(globalNoFw, groupCodex, null))
                .isEqualTo(new EffectiveBotConfig("codex", "gpt-5", "medium", "/grp/cwd"));
        assertThat(EffectiveBotConfig.resolve(globalNoFw, null, topicOpenCodeFull))
                .isEqualTo(new EffectiveBotConfig("opencode", "qwen-coder", "low", "/topic/cwd"));
    }

    @Test
    void synthesizeContextGenerationPreservesLegacyFormatAndPreventsCollisionsAcross3Tiers() {
        // Legacy #645 compatibility when gCfg<=1 && gWs<=1 && tCfg<=1
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("1", false, null, null)).isEqualTo("1");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("3", true, null, null)).isEqualTo("3");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("3", true, null,
                new ConfigLayer("/init", null, null, null, 1, 1))).isEqualTo("3");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("3", true, null,
                new ConfigLayer("/a", null, null, null, 1, 2))).isEqualTo("3:w2");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("3", true, null,
                new ConfigLayer(null, null, null, null, 1, 3))).isEqualTo("3:w3");

        // Group main room overrides
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("2", false,
                new ConfigLayer(null, "codex", null, null, 2, 1), null)).isEqualTo("2:g2.1");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("2", false,
                new ConfigLayer("/grp", "codex", null, null, 2, 2), null)).isEqualTo("2:g2.2");
        // Group cleared -> gen becomes 3, never reverts to "2"
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("2", false,
                new ConfigLayer(null, null, null, null, 3, 3), null)).isEqualTo("2:g3.3");

        // Group topic with parent group override
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("1", true,
                new ConfigLayer("/grp", "codex", null, null, 2, 2),
                new ConfigLayer(null, null, null, null, 1, 1))).isEqualTo("1:g2.2:t1.1");
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("1", true,
                new ConfigLayer("/grp", "codex", null, null, 2, 2),
                new ConfigLayer("/top", "opencode", null, null, 2, 2))).isEqualTo("1:g2.2:t2.2");

        // Direct topic (no parent group) with topic framework override -> g1.1:t2.1
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("1", true,
                null, new ConfigLayer(null, "codex", null, null, 2, 1))).isEqualTo("1:g1.1:t2.1");
        // Cleared -> g1.1:t3.1 (never reverts to "1")
        assertThat(EffectiveBotConfig.synthesizeContextGeneration("1", true,
                null, new ConfigLayer(null, null, null, null, 3, 1))).isEqualTo("1:g1.1:t3.1");
    }

    @SuppressWarnings("unchecked")
    @Test
    void botTasksEnqueueAndTriggersUseUnlockedPointLookupsAndEffectiveConfig() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var redis = mock(StringRedisTemplate.class);
        var window = mock(MessageWindow.class);
        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, new BotPolicy("ALL"));

        // 1. enqueue(): global framework_id=null, but parent group overrides framework_id="codex" -> NOT FRAMEWORK_NOT_CONFIGURED!
        when(db.queryForList(contains("FROM room r"), eq("r_topic_1"))).thenReturn(List.of(
                fields("id", "r_topic_1", "room_type", "TOPIC", "parent_room_id", "r_grp_1", "parent_room_type", "GROUP")));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", "bot_1")).thenReturn(List.of(
                fields("bot_id", "bot_1", "host_id", "h_1", "owner_id", "u_owner", "framework_id", null,
                        "model_id", null, "reasoning_effort", null, "persona", null,
                        "context_generation", BigInteger.ONE, "enabled", 1, "deleted_at", null)));
        when(db.queryForList(contains("FROM room_bot_config"), eq("bot_1"), eq("r_grp_1"), eq("r_topic_1")))
                .thenReturn(List.of(fields("room_id", "r_grp_1", "custom_cwd", "/grp", "framework_id", "codex",
                        "model_id", "gpt-5", "reasoning_effort", "medium",
                        "config_generation", 2L, "workspace_generation", 2L)));
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(routes.hostRoute("h_1")).thenReturn(json.valueToTree(fields("connectionEpoch", "ce_1")));
        when(db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                BigInteger.class, "r_topic_1", "bot_1")).thenReturn(BigInteger.ONE);

        var enqueued = tasks.enqueue("r_topic_1", "u_owner", BigInteger.ONE, "m_1", BigInteger.ONE,
                List.of("bot_1"), "cid_1", "dig_1", Timestamp.from(Instant.parse("2027-01-02T10:00:00Z")));
        assertThat(enqueued).containsExactly(new BotTasks.EnqueuedBotTask("bot_1", "PENDING_HANDOVER", null));
        // Assert ZERO row locks on room_bot_config during enqueue().
        verify(db, never()).queryForList(argThat((String sql) ->
                sql != null && sql.contains("room_bot_config")
                        && (sql.contains("FOR UPDATE") || sql.contains("LOCK IN SHARE MODE") || sql.contains("FOR SHARE"))),
                any(Object[].class));

        // 2. triggers(): emits effective group+topic config and 3-tier contextGeneration with zero locks.
        Map<String, Object> topicTask = new LinkedHashMap<>();
        topicTask.put("delivery_id", "del_1");
        topicTask.put("host_id", "h_1");
        topicTask.put("room_id", "r_topic_1");
        topicTask.put("room_type", "TOPIC");
        topicTask.put("parent_room_id", "r_grp_1");
        topicTask.put("parent_room_type", "GROUP");
        topicTask.put("parent_custom_cwd", "/grp");
        topicTask.put("parent_framework_id", "codex");
        topicTask.put("parent_model_id", "gpt-5");
        topicTask.put("parent_reasoning_effort", "medium");
        topicTask.put("parent_config_generation", 2L);
        topicTask.put("parent_workspace_generation", 2L);
        topicTask.put("custom_cwd", null);
        topicTask.put("room_framework_id", null);
        topicTask.put("room_model_id", "o3");
        topicTask.put("room_reasoning_effort", null);
        topicTask.put("config_generation", 1L);
        topicTask.put("workspace_generation", 1L);
        topicTask.put("message_id", "m_1");
        topicTask.put("message_seq", BigInteger.ONE);
        topicTask.put("trigger_user_id", "u_owner");
        topicTask.put("trigger_member_epoch", BigInteger.ONE);
        topicTask.put("target_bot_id", "bot_1");
        topicTask.put("target_member_epoch", BigInteger.ONE);
        topicTask.put("expected_connection_epoch", "ce_1");
        topicTask.put("handover_deadline", Timestamp.from(Instant.parse("2027-01-02T12:00:00Z")));

        when(db.queryForList(contains("FROM bot_task t"), eq("m_1"))).thenReturn(List.of(topicTask));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        ObjectNode msg = json.createObjectNode()
                .put("messageId", "m_1").put("seq", "1").put("senderId", "u_owner")
                .put("senderType", "HUMAN").put("kind", "TEXT").putNull("inReplyTo")
                .put("committedAt", "2027-01-02T10:00:00.000Z");
        msg.putObject("body").put("text", "@bot_1 go");
        msg.putArray("mentions").add("bot_1");

        tasks.triggers("ev_1", msg, new HashMap<>());
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(routes).deliverHost(eq("ev_1"), eq("h_1"), eq("ce_1"), eq("bot.trigger"), captor.capture(), anyMap());
        var payload = (Map<String, Object>) captor.getValue();
        assertThat(payload.get("frameworkId")).isEqualTo("codex");
        assertThat(payload.get("modelId")).isEqualTo("o3");
        // Cross-model barrier: topic overrode modelId without reasoningEffort -> parent effort ("medium") MUST NOT leak!
        assertThat(payload.get("reasoningEffort")).isNull();
        assertThat(payload.get("customCwd")).isEqualTo("/grp");
        assertThat(payload.get("contextGeneration")).isEqualTo("1:g2.2:t1.1");
    }

    @Test
    void roomBotConfigsTopicWriteUsesMySql57LockInShareModeThenForUpdate() {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var accessPolicy = mock(RoomAccessPolicy.class);
        var controller = new RoomBotConfigs(db, sessions, accessPolicy);

        var req = new MockHttpServletRequest("PUT", "/api/v2/rooms/r_t1/bot-configs/bot_1");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_owner", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList(contains("SELECT id, room_type, parent_room_id, dissolved_at FROM room"), eq("r_t1")))
                .thenReturn(List.of(fields("id", "r_t1", "room_type", "TOPIC", "parent_room_id", "r_grp", "dissolved_at", null)));
        when(db.queryForList(contains("LOCK IN SHARE MODE"), eq("r_grp")))
                .thenReturn(List.of(fields("id", "r_grp", "room_type", "GROUP")));
        when(db.queryForList(contains("FOR UPDATE"), eq("r_t1")))
                .thenReturn(List.of(fields("id", "r_t1", "parent_room_id", "r_grp")));
        when(accessPolicy.access("r_t1", "u_owner", false, false))
                .thenReturn(new RoomAccess("r_t1", "r_grp", "TOPIC", "GROUP", "r_t1",
                        BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO, "1", null, false, false));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "status", "ACTIVE")));
        when(db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1", "r_t1", "bot_1"))
                .thenReturn(List.of(fields("user_id", "bot_1")));
        when(db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1", "r_grp", "bot_1"))
                .thenReturn(List.of(fields("user_id", "bot_1")));
        when(db.queryForList(contains("FROM room_bot_config"), eq("r_t1"), eq("bot_1")))
                .thenReturn(List.of());
        when(db.queryForMap(contains("FROM room_bot_config"), eq("r_t1"), eq("bot_1")))
                .thenReturn(fields("custom_cwd", null, "framework_id", "codex", "model_id", null, "reasoning_effort", null,
                        "config_generation", 2L, "workspace_generation", 1L,
                        "updated_at", Timestamp.from(Instant.parse("2027-01-02T10:00:00Z"))));

        var resp = controller.put("r_t1", "bot_1", json.valueToTree(fields("frameworkId", "codex")), req);
        assertThat(resp.get("frameworkId")).isEqualTo("codex");
        assertThat(resp.get("configGeneration")).isEqualTo("2");
        assertThat(resp.get("workspaceGeneration")).isEqualTo("1");

        var inOrder = inOrder(db);
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("LOCK IN SHARE MODE") && !sql.contains("FOR SHARE")), eq("r_grp"));
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("room_type = 'TOPIC'") && sql.contains("FOR UPDATE")), eq("r_t1"));
    }

    // =========================================================================
    // Group 2: Announcement normalization
    // =========================================================================

    @Test
    void normalizeAnnouncementHandlesNullBlankMultilineAnd500CodePointLimit() {
        assertThat(GroupPolicy.normalizeAnnouncement(null)).isNull();
        assertThat(GroupPolicy.normalizeAnnouncement(json.nullNode())).isNull();
        assertThat(GroupPolicy.normalizeAnnouncement(json.valueToTree(""))).isNull();
        assertThat(GroupPolicy.normalizeAnnouncement(json.valueToTree("   \n\t  "))).isNull();
        assertThat(GroupPolicy.normalizeAnnouncement(json.valueToTree("\u3000\u3000"))).isNull();
        assertThat(GroupPolicy.normalizeAnnouncement(json.valueToTree("  第一行\n第二行  ")))
                .isEqualTo("第一行\n第二行");

        // Exact 500 code points including surrogate pairs -> allowed
        String exact500Emoji = "\uD83D\uDE80".repeat(500);
        assertThat(GroupPolicy.normalizeAnnouncement(json.valueToTree(exact500Emoji))).isEqualTo(exact500Emoji);

        // 501 code points -> 400 INVALID_ARGUMENT
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.normalizeAnnouncement(json.valueToTree("\uD83D\uDE80".repeat(501))));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.normalizeAnnouncement(json.valueToTree("a".repeat(501))));
        // Non-textual JSON value -> 400 INVALID_ARGUMENT
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.normalizeAnnouncement(json.valueToTree(123)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.normalizeAnnouncement(json.valueToTree(true)));
    }

    // =========================================================================
    // Group 3: NotificationsController default v2-enabled & filter validation
    // =========================================================================

    @Test
    void notificationsDefaultV2EnabledIsTrueAndRejectsInvalidEnumsOrLegacyCursorWhenFiltered() throws Exception {
        // Verify @Value annotation default on constructor parameter is true (not false).
        var ctor = NotificationsController.class.getDeclaredConstructor(
                JdbcTemplate.class, HumanSession.class, GroupChanges.class, boolean.class);
        var valueAnn = ctor.getParameters()[3].getAnnotation(Value.class);
        assertThat(valueAnn).isNotNull();
        assertThat(valueAnn.value()).isEqualTo("${aichat.notifications.v2-enabled:true}");

        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var changes = mock(GroupChanges.class);
        var controller = new NotificationsController(db, sessions, changes, true);
        var req = new MockHttpServletRequest("GET", "/api/v2/notifications");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));

        // Invalid kind -> 400 INVALID_ARGUMENT
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.notifications("", 30, "UNKNOWN_KIND", null, req));
        // Invalid status -> 400 INVALID_ARGUMENT
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.notifications("", 30, null, "BAD_STATUS", req));
        // Filtered + legacy bare notification cursor -> 400 INVALID_ARGUMENT
        String bareCursor = "n_00000000-0000-4000-8000-000000000001";
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.notifications(bareCursor, 30, "CONTACT_REQUEST", "PENDING", req));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.notifications(bareCursor, 30, "CONTACT_REQUEST", null, req));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.notifications(bareCursor, 30, null, "PENDING", req));

        // 3-arg Java overload remains backward compatible and delegates cleanly.
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        var empty = controller.notifications("", 30, req);
        assertThat((List<?>) empty.get("items")).isEmpty();
        assertThat(empty.get("nextCursor")).isNull();
    }

    // =========================================================================
    // PR #167 Must-Fix 1 & Must-Fix 2 targeted unit regressions
    // =========================================================================

    @Test
    void mf1BotNicknameLocksOnlySingleRoomMemberTableAndReadsAccountAndBotUnlocked() {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var changes = mock(GroupChanges.class);
        var avatars = mock(AvatarController.class);
        var controller = new GroupRoomsController(db, sessions, changes, avatars, new BotPolicy("ALL"));

        var req = new MockHttpServletRequest("PATCH", "/api/v2/rooms/r_grp/members/bot_1/nickname");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_bot_owner", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList("SELECT * FROM room WHERE id=? AND room_type='GROUP' AND dissolved_at IS NULL", "r_grp"))
                .thenReturn(List.of(fields("id", "r_grp", "room_type", "GROUP")));
        when(db.queryForList("SELECT role FROM room_member WHERE room_id=? AND user_id=? AND active=1",
                String.class, "r_grp", "u_bot_owner"))
                .thenReturn(List.of("MEMBER"));
        when(db.queryForList(contains("FROM room_member"), eq("r_grp"), eq("bot_1")))
                .thenReturn(List.of(fields("nickname_in_room", null)));
        when(db.queryForList("SELECT account_type FROM account WHERE id = ?", String.class, "bot_1"))
                .thenReturn(List.of("BOT"));
        when(db.queryForList("SELECT owner_id FROM bot WHERE bot_id = ?", String.class, "bot_1"))
                .thenReturn(List.of("u_bot_owner"));

        var resp = controller.botNickname("r_grp", "bot_1",
                json.valueToTree(fields("nicknameInRoom", "小助手")), req);
        assertThat(resp).isEqualTo(fields("roomId", "r_grp", "userId", "bot_1", "nicknameInRoom", "小助手"));

        var inOrder = inOrder(db);
        // Only single-table room_member carries FOR UPDATE (no JOIN with account/bot).
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("FROM room_member")
                        && sql.contains("FOR UPDATE")
                        && !sql.toUpperCase(Locale.ROOT).contains("JOIN")
                        && !sql.contains("account")
                        && !sql.contains("bot")), eq("r_grp"), eq("bot_1"));
        // account.account_type and bot.owner_id are separate plain unlocked queries.
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.equals("SELECT account_type FROM account WHERE id = ?")
                        && !sql.contains("FOR UPDATE")
                        && !sql.contains("LOCK IN SHARE MODE")
                        && !sql.contains("FOR SHARE")), eq(String.class), eq("bot_1"));
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.equals("SELECT owner_id FROM bot WHERE bot_id = ?")
                        && !sql.contains("FOR UPDATE")
                        && !sql.contains("LOCK IN SHARE MODE")
                        && !sql.contains("FOR SHARE")), eq(String.class), eq("bot_1"));
        inOrder.verify(db).update(contains("UPDATE room_member SET nickname_in_room=?"),
                eq("小助手"), eq("r_grp"), eq("bot_1"));
        verify(changes).roomEvent("r_grp", "MEMBER_PROFILE_CHANGED", null, (String) null);
    }

    @Test
    void mf2UpdateBotWorkspaceRejectsInvalidInputBeforeAnyDbQueryOrLockAndAvoidsDuplicateAuth() {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var changes = mock(GroupChanges.class);
        var roomMembers = mock(RoomMembersCache.class);
        var roomSequence = mock(RoomSequence.class);
        var accessPolicy = mock(RoomAccessPolicy.class);
        var roomBotConfigs = new RoomBotConfigs(db, sessions, accessPolicy);
        var topics = new TopicsController(db, sessions, changes, roomMembers, roomSequence, accessPolicy, roomBotConfigs);

        var req = new MockHttpServletRequest("PUT", "/api/v2/topics/r_t1/bot-workspaces/bot_1");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_owner", "WINDOWS", Instant.MAX, Map.of()));

        // 1. Non-object / missing field / non-string customCwd -> 400 INVALID_ARGUMENT with ZERO DB queries and ZERO locks.
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1", null, req));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1", json.createArrayNode(), req));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1", json.createObjectNode(), req));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", 123)), req));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", true)), req));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", List.of("/a"))), req));
        // 2. Invalid path content (control char incl. U+0085, >1024 code points) -> 400 WORKSPACE_PATH_INVALID with ZERO DB queries.
        assertProblem(400, "WORKSPACE_PATH_INVALID", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", "/bad\0path")), req));
        assertProblem(400, "WORKSPACE_PATH_INVALID", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", "/bad\u0085path")), req));
        assertProblem(400, "WORKSPACE_PATH_INVALID", () -> topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", "/" + "a".repeat(1024))), req));
        verifyNoInteractions(db, accessPolicy);

        // 3. Missing topic returns unified 404 ROOM_FORBIDDEN (not TOPIC_NOT_FOUND).
        when(db.queryForList(contains("SELECT parent_room_id FROM room"), eq("r_missing"))).thenReturn(List.of());
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace("r_missing", "bot_1",
                json.valueToTree(fields("customCwd", "/valid")), req));

        // 4. Valid path: parent LOCK IN SHARE MODE -> topic FOR UPDATE -> SINGLE accessPolicy.access() -> upsertResolved.
        when(db.queryForList(contains("SELECT parent_room_id FROM room"), eq("r_t1")))
                .thenReturn(List.of(fields("parent_room_id", "r_grp")));
        when(db.queryForList(contains("LOCK IN SHARE MODE"), eq("r_grp")))
                .thenReturn(List.of(fields("id", "r_grp", "room_type", "GROUP")));
        when(db.queryForList(contains("room_type = 'TOPIC'"), eq("r_t1")))
                .thenReturn(List.of(fields("id", "r_t1", "parent_room_id", "r_grp")));
        when(accessPolicy.access("r_t1", "u_owner", false, false))
                .thenReturn(new RoomAccess("r_t1", "r_grp", "TOPIC", "GROUP", "r_t1",
                        BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO, "1", null, false, false));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "status", "ACTIVE")));
        when(db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1", "r_t1", "bot_1"))
                .thenReturn(List.of(fields("user_id", "bot_1")));
        when(db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1", "r_grp", "bot_1"))
                .thenReturn(List.of(fields("user_id", "bot_1")));
        when(db.queryForList(contains("FROM room_bot_config"), eq("r_t1"), eq("bot_1")))
                .thenReturn(List.of());
        when(db.queryForMap(contains("FROM room_bot_config"), eq("r_t1"), eq("bot_1")))
                .thenReturn(fields("custom_cwd", "/valid/dir", "framework_id", null, "model_id", null, "reasoning_effort", null,
                        "config_generation", 1L, "workspace_generation", 2L,
                        "updated_at", Timestamp.from(Instant.parse("2027-01-02T10:00:00Z"))));

        var resp = topics.updateBotWorkspace("r_t1", "bot_1",
                json.valueToTree(fields("customCwd", "  /valid/dir  ")), req);
        assertThat(resp.get("topicId")).isEqualTo("r_t1");
        assertThat(resp.get("customCwd")).isEqualTo("/valid/dir");
        assertThat(resp.get("workspaceGeneration")).isEqualTo("2");
        verify(accessPolicy, times(1)).access("r_t1", "u_owner", false, false);
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
