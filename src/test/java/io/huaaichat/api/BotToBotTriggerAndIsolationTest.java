package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.ChatApi.hash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.isA;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #629 Core Test Group 1:
 * Dual-track isolation, basic proactive Bot-to-Bot trigger, triggeredBots state/failureCode contract,
 * self-mention 400, Bot-to-Bot direct chat 403, cross-turn ensureNoInFlightLegacy bypass vs keyless legacy human,
 * human first-hop chain metadata, and uniform FAILED handling for HOST_QUEUE_FULL & RUN_TIMEOUT.
 */
class BotToBotTriggerAndIsolationTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession sessions;
    private Hosts hosts;
    private RealtimeRouter routes;
    private Outbox outbox;
    private StringRedisTemplate redis;
    private MessageWindow window;
    private RoomMembersCache roomMembers;
    private RoomSequence roomSequence;
    private MessageSender messageSender;
    private PlatformTransactionManager txManager;
    private SystemConfigStore configStore;
    private BotTasks botTasks;
    private DirectRoomsController directRooms;
    private HostBotCapabilityController controller;
    private MockHttpServletRequest request;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        sessions = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        routes = mock(RealtimeRouter.class);
        outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        redis = mock(StringRedisTemplate.class);
        window = mock(MessageWindow.class);
        roomMembers = mock(RoomMembersCache.class);
        roomSequence = mock(RoomSequence.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        configStore = mock(SystemConfigStore.class);
        when(configStore.botChainLimits()).thenReturn(new SystemConfigStore.BotChainLimits(5, 10, 1800));

        var attachmentService = new AttachmentService(db, mock(ObjectStoragePort.class), "259200", 900, 90);
        messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        botTasks = new BotTasks(db, routes, sessions, hosts, outbox, redis, window,
                new BotPolicy("ALL"), roomMembers, roomSequence, messageSender, true);

        var accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class),
                mock(AvatarController.class), true);
        var contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        var historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        directRooms = new DirectRoomsController(db, sessions, outbox, txManager,
                window, mock(SendReceipts.class), new BotPolicy("ALL"), roomMembers, roomSequence, messageSender, historyReader);
        var groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), roomMembers, roomSequence);
        var attachments = new AttachmentsController(db, sessions, mock(ObjectStoragePort.class),
                attachmentService, new BotPolicy("ALL"));
        controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, new BotPolicy("ALL"), roomSequence,
                messageSender, txManager, botTasks, configStore);

        now = Instant.parse("2026-12-27T06:00:00Z");
        request = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_a/rooms/r_grp/messages");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq("r_grp")).thenReturn(BigInteger.valueOf(101));
        when(roomSequence.effectiveLastSeq(eq("r_grp"), any())).thenReturn(BigInteger.valueOf(100));
    }

    @Test
    void proactiveGroupMentionTriggersAllFourStatesWithOmittedOrPresentFailureCodeAndOptionAArchiveSourceRunIdNull() throws Exception {
        stubActiveBot("h_1", "bot_a", "u_owner_a", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp", 1L, 100L);

        // 4 target bots covering all 4 initial enqueue states:
        // bot_1 -> PENDING_HANDOVER (omits failureCode)
        // bot_2 -> OFFLINE (omits failureCode)
        // bot_3 -> ROUTE_UNCERTAIN (omits failureCode)
        // bot_4 -> FAILED (framework_id=null -> failureCode="FRAMEWORK_NOT_CONFIGURED" present)
        for (String target : List.of("bot_1", "bot_2", "bot_3", "bot_4")) {
            when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq(target)))
                    .thenReturn(List.of(mentionRow("BOT", null)));
            when(db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                    BigInteger.class, "r_grp", target)).thenReturn(BigInteger.ONE);
        }
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq("u_alice")))
                .thenReturn(List.of(mentionRow("HUMAN", null)));

        stubTargetHostAndBot("bot_1", "h_1", "u_owner_b", "PUBLIC", "claude");
        stubTargetHostAndBot("bot_2", "h_2", "u_owner_b", "APPROVAL", "codex");
        stubTargetHostAndBot("bot_3", "h_3", "u_owner_b", "PUBLIC", "opencode");
        stubTargetHostAndBot("bot_4", "h_4", "u_owner_b", "PUBLIC", null);
        stubLockedBotRow("bot_a", "h_1", "u_owner_a", "PUBLIC");

        // Host routes for enqueue():
        when(hosts.route("h_1", false)).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ep_1"));
        when(routes.hostRoute("h_1")).thenReturn(json.valueToTree(fields("connectionEpoch", "ep_1")));
        when(hosts.route("h_2", false)).thenReturn(fields("host_id", "h_2", "enabled", 1, "active_connection_epoch", "ep_2"));
        when(routes.hostRoute("h_2")).thenReturn(null); // OFFLINE
        when(hosts.route("h_3", false)).thenReturn(fields("host_id", "h_3", "enabled", 1, "active_connection_epoch", "ep_3"));
        when(routes.hostRoute("h_3")).thenThrow(new DataAccessResourceFailureException("redis hiccup")); // ROUTE_UNCERTAIN

        // Source RUNNING task for bot_a on h_1:
        Map<String, Object> sourceTask = new LinkedHashMap<>();
        sourceTask.put("delivery_id", "del_root");
        sourceTask.put("run_id", "run_a_1");
        sourceTask.put("host_id", "h_1");
        sourceTask.put("room_id", "r_grp");
        sourceTask.put("trigger_user_id", "u_root");
        sourceTask.put("chain_id", "del_root");
        sourceTask.put("root_trigger_user_id", "u_root");
        sourceTask.put("source_run_id", null);
        sourceTask.put("hop_count", 0);
        sourceTask.put("target_bot_id", "bot_a");
        sourceTask.put("state", "RUNNING");
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_a_1"))
                .thenReturn(List.of(sourceTask));

        // No prior duplicate in turn; sliding window empty (0 recent bot tasks).
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class)))
                .thenReturn(List.of());
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_root"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 0L, "min_recent_hop", null)));

        // findDelivery for bot_4 fast-fail outbox notification.
        when(db.queryForList(eq("SELECT * FROM bot_task WHERE delivery_id=?"), anyString()))
                .thenAnswer(inv -> List.of(fields(
                        "delivery_id", inv.getArgument(1), "room_id", "r_grp", "state_version", 1L)));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();

        mvc.perform(post("/api/v2/host/bots/bot_a/rooms/r_grp/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "@Alice @Bot1 @Bot2 @Bot3 @Bot4 请接力",
                                  "mentions": ["u_alice", "bot_1", "bot_2", "bot_3", "bot_4"],
                                  "sourceRunId": "run_a_1"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roomId").value("r_grp"))
                .andExpect(jsonPath("$.messageId", isA(String.class)))
                .andExpect(jsonPath("$.seq").value("101"))
                .andExpect(jsonPath("$.triggeredBots.length()").value(4))
                .andExpect(jsonPath("$.triggeredBots[0].botId").value("bot_1"))
                .andExpect(jsonPath("$.triggeredBots[0].state").value("PENDING_HANDOVER"))
                .andExpect(jsonPath("$.triggeredBots[0].failureCode").doesNotExist())
                .andExpect(jsonPath("$.triggeredBots[1].botId").value("bot_2"))
                .andExpect(jsonPath("$.triggeredBots[1].state").value("OFFLINE"))
                .andExpect(jsonPath("$.triggeredBots[1].failureCode").doesNotExist())
                .andExpect(jsonPath("$.triggeredBots[2].botId").value("bot_3"))
                .andExpect(jsonPath("$.triggeredBots[2].state").value("ROUTE_UNCERTAIN"))
                .andExpect(jsonPath("$.triggeredBots[2].failureCode").doesNotExist())
                .andExpect(jsonPath("$.triggeredBots[3].botId").value("bot_4"))
                .andExpect(jsonPath("$.triggeredBots[3].state").value("FAILED"))
                .andExpect(jsonPath("$.triggeredBots[3].failureCode").value("FRAMEWORK_NOT_CONFIGURED"));

        // Option A ruling: commitMessage passes archive sourceRunId = null AND hasTasks = true.
        verify(window).stage(eq("r_grp"), eq(BigInteger.valueOf(101)), anyMap(), isNull(), eq(true));

        // 4 bot_task rows inserted with chain_id="del_root", root_trigger_user_id="u_root", source_run_id="run_a_1", hop_count=1.
        var insertArgs = ArgumentCaptor.forClass(Object[].class);
        verify(db, times(4)).update(contains("INSERT INTO bot_task"), insertArgs.capture());
        for (Object[] args : insertArgs.getAllValues()) {
            assertThat(args[5]).isEqualTo("bot_a");      // trigger_user_id
            assertThat(args[6]).isEqualTo("del_root");   // chain_id
            assertThat(args[7]).isEqualTo("u_root");     // root_trigger_user_id
            assertThat(args[8]).isEqualTo("run_a_1");    // source_run_id
            assertThat(args[9]).isEqualTo(1);            // hop_count
            assertThat(args[17]).isNull();               // trigger_client_message_id
        }

        // Fast-fail bot_4 emitted bot.task.changed outbox event.
        verify(outbox, times(1)).append(eq("bot.task.changed"), eq("r_grp"), anyMap());
    }

    @Test
    void selfMentionRejectedWith400AndBotToBotDirectBlockedWith403AtBothEndpoints() {
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp", 1L, 100L);

        // 1. Self-mention -> 400 INVALID_ARGUMENT, zero DB writes / window writes.
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@self", "mentions", List.of("bot_a"), "sourceRunId", "run_1")), request));
        verifyNoInteractions(window);
        verify(db, never()).update(contains("INSERT INTO bot_task"), any(Object[].class));

        // 2. Bot-to-Bot direct room opening -> 403 BOT_POLICY_DENIED (even if PUBLIC & friends).
        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq("bot_b")))
                .thenReturn(List.of(Map.of("account_type", "BOT", "status", "ACTIVE")));
        assertProblem(403, "BOT_POLICY_DENIED", () -> controller.openDirectRoom("bot_a",
                json.valueToTree(fields("peerUserId", "bot_b")), request));

        // 3. Bot-to-Bot direct send -> 403 BOT_POLICY_DENIED (even for existing room).
        stubDirectAccess("bot_a", "r_dm_bots", "bot_b");
        assertProblem(403, "BOT_POLICY_DENIED", () -> controller.sendMessage("bot_a", "r_dm_bots",
                json.valueToTree(fields("text", "hi bot")), request));

        // 4. Missing or disabled peer -> 404 ROOM_FORBIDDEN.
        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq("u_gone"))).thenReturn(List.of());
        var pairGone = ContactsController.Pair.of("bot_a", "u_gone");
        when(db.queryForObject(contains("FROM friendship"), eq(Boolean.class), eq(pairGone.low()), eq(pairGone.high())))
                .thenReturn(true);
        assertProblem(404, "ROOM_FORBIDDEN", () -> controller.openDirectRoom("bot_a",
                json.valueToTree(fields("peerUserId", "u_gone")), request));
    }

    @Test
    void crossTurnBotTriggerSkipsEnsureNoInFlightLegacyWhileKeylessLegacyHumanStillChecksItAndHumanFirstHopSetsChainRoot() {
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", "bot_b")).thenReturn(List.of(
                fields("bot_id", "bot_b", "host_id", "h_1", "enabled", 1, "deleted_at", null, "framework_id", "claude")));
        when(hosts.route("h_1", false)).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ep_1"));
        when(routes.hostRoute("h_1")).thenReturn(json.valueToTree(fields("connectionEpoch", "ep_1")));
        when(db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                BigInteger.class, "r_grp", "bot_b")).thenReturn(BigInteger.ONE);

        // Even if DB would return an in-flight row, Bot-to-Bot trigger (clientId=null, sourceRunId="run_2") MUST skip ensureNoInFlightLegacy!
        when(db.queryForList(contains("trigger_client_message_id IS NULL"), any(Object[].class)))
                .thenReturn(List.of(fields("delivery_id", "del_prev")));

        var botChain = new BotTasks.ChainContext("del_root", "u_root", "run_2", 2);
        var enqueued = botTasks.enqueue("r_grp", "bot_a", BigInteger.ONE, "m_2", BigInteger.TEN,
                List.of("bot_b"), null, null, Timestamp.from(now), botChain);
        assertThat(enqueued).containsExactly(new BotTasks.EnqueuedBotTask("bot_b", "PENDING_HANDOVER", null));
        verify(db, never()).queryForList(contains("trigger_client_message_id IS NULL"), any(Object[].class));

        // Keyless legacy human (clientId=null, chain=null -> sourceRunId=null) STILL runs ensureNoInFlightLegacy -> 503 SEND_IN_PROGRESS!
        assertProblem(503, "SEND_IN_PROGRESS", () -> botTasks.enqueue("r_grp", "u_legacy", BigInteger.ONE,
                "m_legacy", BigInteger.valueOf(11), List.of("bot_b"), null, null, Timestamp.from(now), null));
        verify(db, times(1)).queryForList(
                argThat(sql -> sql != null && sql.contains("trigger_client_message_id IS NULL")
                        && sql.contains("source_run_id IS NULL")),
                any(Object[].class));

        // Human first hop (clientId != null, chain = null) writes chain_id = delivery_id, root = trigger_user_id, source_run_id = null, hop_count = 0.
        clearInvocations(db);
        botTasks.enqueue("r_grp", "u_human", BigInteger.ONE, "m_human", BigInteger.valueOf(12),
                List.of("bot_b"), "cid_1", "dig_1", Timestamp.from(now));
        var humanInsertArgs = ArgumentCaptor.forClass(Object[].class);
        verify(db, times(1)).update(contains("INSERT INTO bot_task"), humanInsertArgs.capture());
        Object[] args = humanInsertArgs.getValue();
        String deliveryId = (String) args[0];
        assertThat(args[5]).isEqualTo("u_human");   // trigger_user_id
        assertThat(args[6]).isEqualTo(deliveryId);  // chain_id == delivery_id
        assertThat(args[7]).isEqualTo("u_human");   // root_trigger_user_id == trigger_user_id
        assertThat(args[8]).isNull();               // source_run_id == null
        assertThat(args[9]).isEqualTo(0);           // hop_count == 0
    }

    @Test
    void passiveFinishCreatesZeroTasksNeverTriggersAndAcceptsHostQueueFullFromQueuedAndRunTimeoutFromRunningIdentically() {
        var hostSession = new Hosts.Session("hs_1", "h_1");
        var hostReq = new MockHttpServletRequest("POST", "/api/v2/host/runs/run_q/result");
        when(hosts.require(hostReq)).thenReturn(hostSession);
        when(hosts.byId("hs_1")).thenReturn(hostSession);
        when(hosts.routeForShare("h_1")).thenReturn(fields("host_id", "h_1", "enabled", 1));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_b"))
                .thenReturn(List.of(fields("bot_id", "bot_b", "host_id", "h_1", "enabled", 1)));
        when(db.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        // 1. Passive COMPLETED finish: hasTasks=false, mentions=[], sourceRunId=run_done, ZERO bot_task inserts.
        Map<String, Object> runningDone = taskRow("del_done", "run_done", "RUNNING", "bot_b");
        Map<String, Object> completedDone = new LinkedHashMap<>(runningDone);
        completedDone.put("state", "COMPLETED");
        completedDone.put("state_version", 3L);
        completedDone.put("reply_message_id", "m_fin");
        completedDone.put("reply_seq", BigInteger.valueOf(101));
        completedDone.put("result_digest", hash("COMPLETED\nfinal answer"));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_done"))
                .thenReturn(List.of(runningDone), List.of(completedDone));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_done"))
                .thenReturn(List.of(runningDone));

        botTasks.result("run_done", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "final answer")))), hostReq);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_grp"), eq(BigInteger.valueOf(101)), msgCaptor.capture(), eq("run_done"), eq(false));
        assertThat(msgCaptor.getValue().get("mentions")).isEqualTo(List.of());
        assertThat(msgCaptor.getValue().get("inReplyTo")).isEqualTo("m_trigger");
        verify(db, never()).update(contains("INSERT INTO bot_task"), any(Object[].class));

        // 2. FAILED with HOST_QUEUE_FULL from QUEUED state (no bubble, digest=SHA256("FAILED\nHOST_QUEUE_FULL")).
        clearInvocations(window, outbox);
        Map<String, Object> queuedTask = taskRow("del_q", "run_q", "QUEUED", "bot_b");
        Map<String, Object> failedQ = new LinkedHashMap<>(queuedTask);
        failedQ.put("state", "FAILED");
        failedQ.put("state_version", 3L);
        failedQ.put("failure_code", "HOST_QUEUE_FULL");
        failedQ.put("failure_summary", "宿主当前房间排队已满，请稍后重试");
        failedQ.put("result_digest", hash("FAILED\nHOST_QUEUE_FULL"));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_q"))
                .thenReturn(List.of(queuedTask), List.of(failedQ), List.of(failedQ), List.of(failedQ));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_q"))
                .thenReturn(List.of(queuedTask));

        var resQ = botTasks.result("run_q", json.valueToTree(fields(
                "state", "FAILED",
                "failureCode", "HOST_QUEUE_FULL",
                "failureSummary", "宿主当前房间排队已满，请稍后重试")), hostReq);
        assertThat(resQ.get("state")).isEqualTo("FAILED");
        assertThat(resQ.get("terminal")).isEqualTo(true);
        assertThat(resQ.get("failureCode")).isEqualTo("HOST_QUEUE_FULL");
        assertThat(resQ.get("replyMessageId")).isNull();
        verifyNoInteractions(window);
        verify(outbox).append(eq("bot.task.changed"), eq("r_grp"), argThat(m -> "DONE".equals(m.get("status"))));

        // Idempotent replay with same HOST_QUEUE_FULL -> 200; conflicting failureCode -> 409 RUN_RESULT_CONFLICT.
        var replayQ = botTasks.result("run_q", json.valueToTree(fields(
                "state", "FAILED", "failureCode", "HOST_QUEUE_FULL")), hostReq);
        assertThat(replayQ.get("failureCode")).isEqualTo("HOST_QUEUE_FULL");
        assertProblem(409, "RUN_RESULT_CONFLICT", () -> botTasks.result("run_q", json.valueToTree(fields(
                "state", "FAILED", "failureCode", "RUN_TIMEOUT")), hostReq));

        // 3. FAILED with RUN_TIMEOUT from RUNNING state -> identical validation, zero bubble, DONE status.
        clearInvocations(window, outbox);
        Map<String, Object> runningTimeout = taskRow("del_t", "run_t", "RUNNING", "bot_b");
        Map<String, Object> failedT = new LinkedHashMap<>(runningTimeout);
        failedT.put("state", "FAILED");
        failedT.put("state_version", 3L);
        failedT.put("failure_code", "RUN_TIMEOUT");
        failedT.put("failure_summary", "单轮执行超过最大时长限制，已自动中止");
        failedT.put("result_digest", hash("FAILED\nRUN_TIMEOUT"));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_t"))
                .thenReturn(List.of(runningTimeout), List.of(failedT));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_t"))
                .thenReturn(List.of(runningTimeout));

        var resT = botTasks.result("run_t", json.valueToTree(fields(
                "state", "FAILED",
                "failureCode", "RUN_TIMEOUT",
                "failureSummary", "单轮执行超过最大时长限制，已自动中止")), hostReq);
        assertThat(resT.get("state")).isEqualTo("FAILED");
        assertThat(resT.get("terminal")).isEqualTo(true);
        assertThat(resT.get("failureCode")).isEqualTo("RUN_TIMEOUT");
        assertThat(resT.get("replyMessageId")).isNull();
        verifyNoInteractions(window);
        verify(outbox).append(eq("bot.task.changed"), eq("r_grp"), argThat(m -> "DONE".equals(m.get("status"))));
    }

    private Map<String, Object> taskRow(String deliveryId, String runId, String state, String targetBot) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("delivery_id", deliveryId);
        row.put("run_id", runId);
        row.put("host_id", "h_1");
        row.put("room_id", "r_grp");
        row.put("message_id", "m_trigger");
        row.put("message_seq", BigInteger.TEN);
        row.put("trigger_user_id", "bot_a");
        row.put("chain_id", "del_root");
        row.put("root_trigger_user_id", "u_root");
        row.put("source_run_id", "run_a_1");
        row.put("hop_count", 1);
        row.put("trigger_member_epoch", BigInteger.ONE);
        row.put("target_bot_id", targetBot);
        row.put("target_member_epoch", BigInteger.ONE);
        row.put("state", state);
        row.put("state_version", 2L);
        return row;
    }

    private void stubActiveBot(String hostId, String botId, String ownerId, String sharePolicy) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", botId);
        row.put("username", botId);
        row.put("display_name", "Bot " + botId);
        row.put("avatar_url", null);
        row.put("description", null);
        row.put("account_type", "BOT");
        row.put("owner_id", ownerId);
        row.put("share_policy", sharePolicy);
        row.put("enabled", 1);
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq(botId), eq(hostId)))
                .thenReturn(List.of(row));
    }

    private void stubTargetHostAndBot(String botId, String hostId, String ownerId, String sharePolicy, String frameworkId) {
        when(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, botId))
                .thenReturn(List.of(hostId));
        when(db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", hostId))
                .thenReturn(List.of(Map.of("host_id", hostId)));
        stubLockedBotRow(botId, hostId, ownerId, sharePolicy);
        Map<String, Object> fullBot = new LinkedHashMap<>();
        fullBot.put("bot_id", botId);
        fullBot.put("host_id", hostId);
        fullBot.put("owner_id", ownerId);
        fullBot.put("enabled", 1);
        fullBot.put("deleted_at", null);
        fullBot.put("share_policy", sharePolicy);
        fullBot.put("framework_id", frameworkId);
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", botId)).thenReturn(List.of(fullBot));
    }

    private void stubLockedBotRow(String botId, String hostId, String ownerId, String sharePolicy) {
        Map<String, Object> locked = new LinkedHashMap<>();
        locked.put("bot_id", botId);
        locked.put("host_id", hostId);
        locked.put("owner_id", ownerId);
        locked.put("enabled", 1);
        locked.put("deleted_at", null);
        locked.put("share_policy", sharePolicy);
        when(db.queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq(botId)))
                .thenReturn(List.of(locked));
    }

    @SuppressWarnings("unchecked")
    private void stubGroupAccess(String actor, String room, long epoch, long lastSeq) {
        when(roomSequence.effectiveLastSeq(eq(room), any())).thenReturn(BigInteger.valueOf(lastSeq));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room)))
                .thenAnswer(inv -> {
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getBoolean("blocked")).thenReturn(false);
                    when(rs.getString("room_type")).thenReturn("GROUP");
                    when(rs.getString("role")).thenReturn("BOT");
                    when(rs.getBoolean("all_muted")).thenReturn(false);
                    when(rs.getObject("speak_muted_until")).thenReturn(null);
                    when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
                    when(rs.getString("member_epoch")).thenReturn(Long.toString(epoch));
                    when(rs.getString("join_after_seq")).thenReturn("0");
                    when(rs.getString("read_seq")).thenReturn("0");
                    when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
                    when(rs.getString("membership_version")).thenReturn("2");
                    when(rs.getString("direct_peer")).thenReturn(null);
                    when(rs.getBoolean("bot_peer")).thenReturn(false);
                    when(rs.getBoolean("bot_available")).thenReturn(false);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });
    }

    @SuppressWarnings("unchecked")
    private void stubDirectAccess(String actor, String room, String peer) {
        when(roomSequence.effectiveLastSeq(eq(room), any())).thenReturn(BigInteger.TEN);
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room)))
                .thenAnswer(inv -> {
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getBoolean("blocked")).thenReturn(false);
                    when(rs.getString("room_type")).thenReturn("DIRECT");
                    when(rs.getString("role")).thenReturn("BOT");
                    when(rs.getBoolean("all_muted")).thenReturn(false);
                    when(rs.getObject("speak_muted_until")).thenReturn(null);
                    when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
                    when(rs.getString("member_epoch")).thenReturn("1");
                    when(rs.getString("join_after_seq")).thenReturn("0");
                    when(rs.getString("read_seq")).thenReturn("0");
                    when(rs.getString("last_seq")).thenReturn("10");
                    when(rs.getString("membership_version")).thenReturn("1");
                    when(rs.getString("direct_peer")).thenReturn(peer);
                    when(rs.getBoolean("bot_peer")).thenReturn(peer.startsWith("bot_"));
                    when(rs.getBoolean("bot_available")).thenReturn(true);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });
    }

    private Map<String, Object> mentionRow(String accountType, Timestamp speakMutedUntil) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("account_type", accountType);
        row.put("speak_muted_until", speakMutedUntil);
        row.put("db_now", Timestamp.from(now));
        return row;
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
