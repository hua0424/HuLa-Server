package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fast unit tests for Issue #645 core invariants:
 * 1) TopicsController customCwd normalization & control-char/length validation.
 * 2) RoomAccess topic helpers (isTopic, effectiveRoomType, isGroupScoped, governanceRoomId).
 * 3) BotTasks.triggers() group/direct topic scope, customCwd, and synthesized contextGeneration (wsGen=1 vs >1),
 *    plus FAILED(WORKSPACE_UNAVAILABLE) terminal reporting without whitelist restriction.
 * 4) BotContextAssembler topic context (roomType=TOPIC, parentRoomId, parentRoomType, roomName, parent group nicknames).
 * 5) OutboxRelayJob.consume() attaches parentRoomId on topic chat.message frames and omits it on normal rooms.
 */
class TopicsAnd7dHistoryUnitTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void normalizeCustomCwdTrimsNullsAndRejectsControlCharsOrTooLongPaths() {
        assertThat(TopicsController.normalizeCustomCwd(null)).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.nullNode())).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree(""))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("   "))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("  /workspace/repo-a  ")))
                .isEqualTo("/workspace/repo-a");
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("/" + "a".repeat(1023))))
                .hasSize(1024);

        // MF-2: ECMAScript trim() Unicode whitespace (U+3000, U+00A0, U+FEFF, U+2028, U+2029)
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("\u3000"))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("\u00A0"))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("\uFEFF"))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("\u3000\u00A0\uFEFF \u2028\u2029"))).isNull();
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree("\uFEFF\u3000\u00A0/workspace/repo-b\u00A0\u3000\uFEFF")))
                .isEqualTo("/workspace/repo-b");

        // MF-2: U+0085 (NEL) is Unicode CONTROL (Cc) and must NEVER be trimmed away (leading, middle, trailing, standalone)
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("\u0085")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("\u0085/workspace/a")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/workspace/\u0085/a")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/workspace/a\u0085")));
        // Other C1 / C0 / DEL control code points
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\u0080path")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\u009Fpath")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\u007Fpath")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\0path")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\npath")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/bad\rpath")));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("\t")));

        // MF-2: code-point length boundary including surrogate pairs (1024 ok, 1025 rejected)
        String exact1024Supplementary = "\uD83D\uDE00".repeat(1024);
        assertThat(TopicsController.normalizeCustomCwd(json.valueToTree(exact1024Supplementary)))
                .isEqualTo(exact1024Supplementary);
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("\uD83D\uDE00".repeat(1025))));
        assertProblem(400, "WORKSPACE_PATH_INVALID",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree("/" + "a".repeat(1024))));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> TopicsController.normalizeCustomCwd(json.valueToTree(123)));
    }

    @Test
    void mf1RequireTopicWritePathLocksParentWithLockInShareModeThenTopicWithForUpdate() {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var changes = mock(GroupChanges.class);
        var roomMembers = mock(RoomMembersCache.class);
        var roomSequence = mock(RoomSequence.class);
        var accessPolicy = mock(RoomAccessPolicy.class);
        var controller = new TopicsController(db, sessions, changes, roomMembers, roomSequence, accessPolicy);

        var req = new MockHttpServletRequest("PATCH", "/api/v2/topics/r_topic_1");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_creator", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList(contains("SELECT parent_room_id FROM room"), eq("r_topic_1")))
                .thenReturn(List.of(fields("parent_room_id", "r_parent_1")));
        when(db.queryForList(contains("LOCK IN SHARE MODE"), eq("r_parent_1")))
                .thenReturn(List.of(fields("id", "r_parent_1", "room_type", "GROUP")));
        when(db.queryForList(contains("FOR UPDATE"), eq("r_topic_1")))
                .thenReturn(List.of(fields("id", "r_topic_1", "parent_room_id", "r_parent_1",
                        "name", "Old", "creator_id", "u_creator", "last_seq", BigInteger.ZERO,
                        "membership_version", 1, "dissolved_at", null)));
        when(db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, "r_topic_1"))
                .thenReturn("2");
        when(db.queryForObject("SELECT updated_at FROM room WHERE id=?", Object.class, "r_topic_1"))
                .thenReturn(Timestamp.from(Instant.parse("2026-12-30T12:00:00Z")));

        var resp = controller.rename("r_topic_1", json.valueToTree(fields("name", "NewName")), req);
        assertThat(resp.get("name")).isEqualTo("NewName");

        var inOrder = inOrder(db);
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("SELECT parent_room_id FROM room")
                        && !sql.contains("FOR UPDATE")
                        && !sql.contains("LOCK IN SHARE MODE")
                        && !sql.contains("FOR SHARE")), eq("r_topic_1"));
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("LOCK IN SHARE MODE")
                        && !sql.contains("FOR SHARE")
                        && sql.contains("dissolved_at IS NULL")), eq("r_parent_1"));
        inOrder.verify(db).queryForList(argThat((String sql) ->
                sql.contains("FOR UPDATE")
                        && sql.contains("room_type = 'TOPIC'")
                        && sql.contains("dissolved_at IS NULL")), eq("r_topic_1"));
    }

    @Test
    void roomAccessTopicHelpersDistinguishGroupScopedAndDirectScopedTopics() {
        var groupTopic = new RoomAccess("r_t1", "r_grp", "TOPIC", "GROUP", "r_t1",
                BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO, BigInteger.TEN, "1", null, false, false);
        assertThat(groupTopic.isTopic()).isTrue();
        assertThat(groupTopic.effectiveRoomType()).isEqualTo("GROUP");
        assertThat(groupTopic.isGroupScoped()).isTrue();
        assertThat(groupTopic.governanceRoomId()).isEqualTo("r_grp");
        assertThat(groupTopic.topicId()).isEqualTo("r_t1");

        var directTopic = new RoomAccess("r_t2", "r_dm", "TOPIC", "DIRECT", "r_t2",
                BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO, BigInteger.TEN, "1", "bot_1", true, true);
        assertThat(directTopic.isTopic()).isTrue();
        assertThat(directTopic.effectiveRoomType()).isEqualTo("DIRECT");
        assertThat(directTopic.isGroupScoped()).isFalse();
        assertThat(directTopic.governanceRoomId()).isEqualTo("r_dm");
        assertThat(directTopic.peer()).isEqualTo("bot_1");
    }

    @SuppressWarnings("unchecked")
    @Test
    void botTasksTriggersEmitsGroupAndDirectTopicScopeCustomCwdAndSynthesizedContextGeneration() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var redis = mock(StringRedisTemplate.class);
        var window = mock(MessageWindow.class);
        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, new BotPolicy("ALL"));

        // 1. Group topic with customCwd and wsGen=2 -> contextGeneration="3:w2", customCwd present.
        Map<String, Object> groupTopicTask = new LinkedHashMap<>();
        groupTopicTask.put("delivery_id", "del_gt");
        groupTopicTask.put("host_id", "h_1");
        groupTopicTask.put("room_id", "r_topic_g");
        groupTopicTask.put("room_type", "TOPIC");
        groupTopicTask.put("parent_room_id", "r_group_1");
        groupTopicTask.put("parent_room_type", "GROUP");
        groupTopicTask.put("custom_cwd", "/repo/service-a");
        groupTopicTask.put("workspace_generation", BigInteger.TWO);
        groupTopicTask.put("message_id", "m_10");
        groupTopicTask.put("message_seq", BigInteger.TEN);
        groupTopicTask.put("trigger_user_id", "u_member");
        groupTopicTask.put("trigger_member_epoch", BigInteger.ONE);
        groupTopicTask.put("target_bot_id", "bot_1");
        groupTopicTask.put("target_member_epoch", BigInteger.ONE);
        groupTopicTask.put("expected_connection_epoch", "ce_1");
        groupTopicTask.put("handover_deadline", Timestamp.from(Instant.parse("2026-12-30T12:00:00Z")));

        // 2. Direct topic with cleared path (custom_cwd=NULL, wsGen=3) -> contextGeneration="3:w3", customCwd omitted.
        Map<String, Object> directTopicTask = new LinkedHashMap<>(groupTopicTask);
        directTopicTask.put("delivery_id", "del_dt");
        directTopicTask.put("room_id", "r_topic_d");
        directTopicTask.put("parent_room_id", "r_dm_1");
        directTopicTask.put("parent_room_type", "DIRECT");
        directTopicTask.put("custom_cwd", null);
        directTopicTask.put("workspace_generation", BigInteger.valueOf(3));
        directTopicTask.put("trigger_user_id", "u_owner");

        // 3. Direct topic created with botWorkspaces (custom_cwd="/repo/init", wsGen=1) -> contextGeneration="3", customCwd present.
        Map<String, Object> directInitTask = new LinkedHashMap<>(directTopicTask);
        directInitTask.put("delivery_id", "del_dt_init");
        directInitTask.put("room_id", "r_topic_d2");
        directInitTask.put("custom_cwd", "/repo/init");
        directInitTask.put("workspace_generation", BigInteger.ONE);
        directInitTask.put("trigger_user_id", "u_friend");

        when(db.queryForList(contains("FROM bot_task t"), eq("m_10")))
                .thenReturn(List.of(groupTopicTask, directTopicTask, directInitTask));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", "bot_1")).thenReturn(List.of(
                fields("bot_id", "bot_1", "host_id", "h_1", "owner_id", "u_owner", "framework_id", "claude",
                        "model_id", "claude-sonnet-4-5", "reasoning_effort", "medium", "persona", null,
                        "context_generation", BigInteger.valueOf(3), "enabled", 1, "deleted_at", null)));
        when(hosts.route("h_1", false))
                .thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        ObjectNode msg = json.createObjectNode()
                .put("messageId", "m_10").put("seq", "10").put("senderId", "u_member")
                .put("senderType", "HUMAN").put("kind", "TEXT").putNull("inReplyTo")
                .put("committedAt", "2026-12-30T11:00:00.000Z");
        msg.putObject("body").put("text", "hi");
        msg.putArray("mentions").add("bot_1");

        tasks.triggers("ev_t", msg, new HashMap<>());

        var payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(routes, times(3)).deliverHost(eq("ev_t"), eq("h_1"), eq("ce_1"), eq("bot.trigger"),
                payloadCaptor.capture(), anyMap());

        var gt = (Map<String, Object>) payloadCaptor.getAllValues().get(0);
        assertThat(gt.get("roomId")).isEqualTo("r_topic_g");
        assertThat(gt.get("scope")).isEqualTo(fields("kind", "group", "groupId", "r_group_1", "topicId", "r_topic_g"));
        assertThat(gt.get("customCwd")).isEqualTo("/repo/service-a");
        assertThat(gt.get("contextGeneration")).isEqualTo("3:w2");
        assertThat(gt).doesNotContainKey("parentRoomId");

        var dt = (Map<String, Object>) payloadCaptor.getAllValues().get(1);
        assertThat(dt.get("roomId")).isEqualTo("r_topic_d");
        assertThat(dt.get("scope")).isEqualTo(fields("kind", "direct", "peerAccountId", "u_owner", "topicId", "r_topic_d"));
        assertThat(dt).doesNotContainKey("customCwd");
        assertThat(dt.get("contextGeneration")).isEqualTo("3:w3");

        var dtInit = (Map<String, Object>) payloadCaptor.getAllValues().get(2);
        assertThat(dtInit.get("scope")).isEqualTo(fields("kind", "direct", "peerAccountId", "u_friend", "topicId", "r_topic_d2"));
        assertThat(dtInit.get("customCwd")).isEqualTo("/repo/init");
        assertThat(dtInit.get("contextGeneration")).isEqualTo("3");
    }

    @SuppressWarnings("unchecked")
    @Test
    void botContextAssemblerSupportsGroupTopicAndDirectTopicWithParentGovernanceNicknames() {
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var window = mock(MessageWindow.class);
        var configStore = mock(SystemConfigStore.class);
        var fixedClock = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
        var assembler = new BotContextAssembler(db, hosts, tasks, window, configStore, json, fixedClock);

        var req = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_gt/context");
        when(hosts.require(req)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(configStore.promptTemplate(true)).thenReturn("GROUP_TPL");
        when(configStore.promptTemplate(false)).thenReturn("DIRECT_TPL");
        when(configStore.maxContextChars()).thenReturn(65536);
        when(configStore.replyInlineMaxBytes()).thenReturn(65536);

        // 1. Group topic: effectiveGroup=true, roomName=topic name, nicknames resolved from parent r_group_1.
        Map<String, Object> gtTask = fields("delivery_id", "del_gt", "host_id", "h_1", "room_id", "r_topic_g",
                "message_id", "m_2", "message_seq", BigInteger.TWO, "trigger_user_id", "u_alice",
                "target_bot_id", "bot_1", "target_member_epoch", BigInteger.ONE);
        when(tasks.findDelivery("del_gt")).thenReturn(gtTask);
        when(tasks.canReadInput(gtTask)).thenReturn(true);
        when(db.queryForList(contains("FROM room r"), eq("bot_1"), eq(BigInteger.ONE), eq("r_topic_g")))
                .thenReturn(List.of(fields("room_type", "TOPIC", "room_name", "CI 排查",
                        "parent_room_id", "r_group_1", "parent_room_type", "GROUP")));
        ObjectNode m2 = json.createObjectNode().put("messageId", "m_2").put("seq", "2")
                .put("senderId", "u_alice").put("senderType", "HUMAN").put("kind", "TEXT")
                .putNull("inReplyTo").put("committedAt", "2026-12-30T11:59:00.000Z");
        m2.putObject("body").put("text", "@bot_1 check");
        ObjectNode m1 = json.createObjectNode().put("messageId", "m_1").put("seq", "1")
                .put("senderId", "u_bob").put("senderType", "HUMAN").put("kind", "TEXT")
                .putNull("inReplyTo").put("committedAt", "2026-12-30T11:58:00.000Z");
        m1.putObject("body").put("text", "log line");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m2, m1));
        when(db.queryForList(startsWith("SELECT id, display_name, account_type FROM account"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "bot_1", "display_name", "Bot", "account_type", "BOT"),
                        Map.of("id", "u_alice", "display_name", "Alice", "account_type", "HUMAN"),
                        Map.of("id", "u_bob", "display_name", "Bob", "account_type", "HUMAN")));
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), any(Object[].class)))
                .thenReturn(List.of(Map.of("user_id", "u_alice", "nickname_in_room", "爱丽丝群昵称")));

        var gtResp = assembler.context("del_gt", "0", req);
        assertThat(gtResp.get("roomId")).isEqualTo("r_topic_g");
        assertThat(gtResp.get("roomType")).isEqualTo("TOPIC");
        assertThat(gtResp.get("parentRoomId")).isEqualTo("r_group_1");
        assertThat(gtResp.get("parentRoomType")).isEqualTo("GROUP");
        assertThat(gtResp.get("roomName")).isEqualTo("CI 排查");
        assertThat(gtResp.get("triggerSenderDisplayName")).isEqualTo("爱丽丝群昵称");
        assertThat(gtResp.get("promptTemplate")).isEqualTo("GROUP_TPL");
        assertThat((List<?>) gtResp.get("contextMessages")).hasSize(1);
        assertThat(gtResp).doesNotContainKeys("contextGeneration", "customCwd");

        // Verify nickname lookup queried parent governanceRoomId = r_group_1 (NOT r_topic_g)!
        var nickArgs = ArgumentCaptor.forClass(Object[].class);
        verify(db).queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), nickArgs.capture());
        assertThat(nickArgs.getValue()[0]).isEqualTo("r_group_1");

        // 2. Direct topic: effectiveGroup=false, contextMessages=[], roomName=topic name, parentRoomType=DIRECT.
        Map<String, Object> dtTask = fields("delivery_id", "del_dt", "host_id", "h_1", "room_id", "r_topic_d",
                "message_id", "m_1", "message_seq", BigInteger.ONE, "trigger_user_id", "u_alice",
                "target_bot_id", "bot_1", "target_member_epoch", BigInteger.ONE);
        when(tasks.findDelivery("del_dt")).thenReturn(dtTask);
        when(tasks.canReadInput(dtTask)).thenReturn(true);
        when(db.queryForList(contains("FROM room r"), eq("bot_1"), eq(BigInteger.ONE), eq("r_topic_d")))
                .thenReturn(List.of(fields("room_type", "TOPIC", "room_name", "私聊专题",
                        "parent_room_id", "r_dm_1", "parent_room_type", "DIRECT")));
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(m1));

        var dtResp = assembler.context("del_dt", "0", req);
        assertThat(dtResp.get("roomType")).isEqualTo("TOPIC");
        assertThat(dtResp.get("parentRoomId")).isEqualTo("r_dm_1");
        assertThat(dtResp.get("parentRoomType")).isEqualTo("DIRECT");
        assertThat(dtResp.get("roomName")).isEqualTo("私聊专题");
        assertThat(dtResp.get("promptTemplate")).isEqualTo("DIRECT_TPL");
        assertThat((List<?>) dtResp.get("contextMessages")).isEmpty();
    }

    @SuppressWarnings("unchecked")
    @Test
    void outboxRelayConsumeAddsParentRoomIdOnlyForTopicChatMessagesAndIgnoresJoinAfterSeq() throws Exception {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var roomMembers = mock(RoomMembersCache.class);
        var relay = new OutboxRelayJob(db, routes, outbox, roomMembers, "127.0.0.1:9876", "events", "g", "pod-1");

        // Even with legacy joinAfterSeq=10 >= messageSeq=5, member still receives WS chat.message under unified 7d rule.
        when(roomMembers.activeHumans("r_topic_1")).thenReturn(List.of(
                new RoomMembersCache.Member("u_1", "1", BigInteger.TEN)));
        when(roomMembers.activeHumans("r_group_1")).thenReturn(List.of(
                new RoomMembersCache.Member("u_1", "1", BigInteger.ZERO)));
        when(routes.onlineBatch(anyCollection())).thenReturn(Map.of(
                "u_1", Map.of("ce_1", json.valueToTree(fields("sessionId", "s_1", "podUid", "gw-1")))));

        ObjectNode msg = json.createObjectNode().put("messageId", "m_5").put("seq", "5")
                .put("senderId", "u_2").put("senderType", "HUMAN").put("kind", "TEXT")
                .putNull("inReplyTo").put("committedAt", "2026-12-30T11:00:00.000Z");
        msg.putObject("body").put("text", "hello topic");
        msg.putArray("mentions");

        // Topic event carries parentRoomId -> chat.message payload includes parentRoomId.
        JsonNode topicEvent = json.valueToTree(fields(
                "eventId", "ev_1", "roomId", "r_topic_1", "parentRoomId", "r_group_1",
                "message", msg, "hasTasks", false, "deliverUntil", System.currentTimeMillis() + 60_000));
        relay.consume("chat.message.committed", topicEvent);

        var payloadCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(routes).deliverToRoutes(eq("ev_1"), eq("u_1"), anyMap(), isNull(), eq("chat.message"),
                payloadCaptor.capture(), anyMap());
        assertThat(payloadCaptor.getValue().path("roomId").asText()).isEqualTo("r_topic_1");
        assertThat(payloadCaptor.getValue().path("parentRoomId").asText()).isEqualTo("r_group_1");

        // Normal room event has no parentRoomId -> chat.message payload omits parentRoomId.
        JsonNode normalEvent = json.valueToTree(fields(
                "eventId", "ev_2", "roomId", "r_group_1",
                "message", msg, "hasTasks", false, "deliverUntil", System.currentTimeMillis() + 60_000));
        relay.consume("chat.message.committed", normalEvent);

        var normalCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(routes).deliverToRoutes(eq("ev_2"), eq("u_1"), anyMap(), isNull(), eq("chat.message"),
                normalCaptor.capture(), anyMap());
        assertThat(normalCaptor.getValue().path("roomId").asText()).isEqualTo("r_group_1");
        assertThat(normalCaptor.getValue().has("parentRoomId")).isFalse();
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
