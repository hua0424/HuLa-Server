package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsStringIgnoringCase;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #629 Core Test Group 2:
 * Permissions (same-owner PRIVATE exempt, cross-owner BOT_PRIVATE, BOT_MUTED),
 * strict sourceRunId validation (missing/invalid 400; wrong host/bot or non-RUNNING including QUEUED /
 * UNKNOWN_AFTER_RESTART -> 404 RUN_NOT_FOUND), global lock order (bot_host ASC -> bot ASC -> bot_task),
 * per-turn per-target dedup pre-check + uk_task_source_run_target DuplicateKeyException fallback,
 * same-turn different targets allowed, 30-min sliding window max_hops / max_tasks & outside-window reset,
 * and pre-V8 legacy NULL chain inheritance.
 */
class BotToBotGuardAndPolicyTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private Hosts hosts;
    private RealtimeRouter routes;
    private Outbox outbox;
    private MessageWindow window;
    private RoomSequence roomSequence;
    private PlatformTransactionManager txManager;
    private SystemConfigStore configStore;
    private BotTasks botTasks;
    private HostBotCapabilityController controller;
    private MockHttpServletRequest request;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        routes = mock(RealtimeRouter.class);
        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        window = mock(MessageWindow.class);
        roomSequence = mock(RoomSequence.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        configStore = mock(SystemConfigStore.class);
        when(configStore.botChainLimits()).thenReturn(new SystemConfigStore.BotChainLimits(5, 10, 1800));

        var attachmentService = new AttachmentService(db, mock(ObjectStoragePort.class), "259200", 900, 90);
        var messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        botTasks = new BotTasks(db, routes, sessions, hosts, outbox, mock(StringRedisTemplate.class), window,
                new BotPolicy("ALL"), mock(RoomMembersCache.class), roomSequence, messageSender, true);

        var accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class),
                mock(AvatarController.class), true);
        var contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        var historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        var directRooms = new DirectRoomsController(db, sessions, outbox, txManager,
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, roomSequence, messageSender, historyReader);
        var groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), null, roomSequence);
        var attachments = new AttachmentsController(db, sessions, mock(ObjectStoragePort.class),
                attachmentService, new BotPolicy("ALL"));
        controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, new BotPolicy("ALL"), roomSequence,
                messageSender, txManager, botTasks, configStore);

        now = Instant.parse("2026-12-27T06:00:00Z");
        request = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_a/rooms/r_grp/messages");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq("r_grp")).thenReturn(BigInteger.valueOf(50));
        when(roomSequence.effectiveLastSeq(eq("r_grp"), any())).thenReturn(BigInteger.valueOf(49));
    }

    @Test
    void sameOwnerPrivateExemptCrossOwnerPrivate403AndMutedBot403WithZeroSideEffects() {
        stubActiveBot("h_1", "bot_a", "u_owner_1", "PRIVATE");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner_1", "PRIVATE");

        // 1. Muted target bot -> 403 BOT_MUTED before transaction / window writes.
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq("bot_muted")))
                .thenReturn(List.of(mentionRow("BOT", Timestamp.from(now.plusSeconds(300)))));
        assertProblem(403, "BOT_MUTED", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@muted", "mentions", List.of("bot_muted"), "sourceRunId", "run_1")), request));
        verifyNoInteractions(window);
        verify(db, never()).update(contains("INSERT INTO bot_task"), any(Object[].class));

        // 2. Cross-owner PRIVATE bot -> 403 BOT_PRIVATE, transaction rolled back, zero side effects.
        stubTarget("bot_priv_other", "h_2", "u_owner_2", "PRIVATE", "claude");
        assertProblem(403, "BOT_PRIVATE", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@other", "mentions", List.of("bot_priv_other"), "sourceRunId", "run_1")), request));
        verify(txManager).rollback(any(TransactionStatus.class));
        verify(txManager, never()).commit(any(TransactionStatus.class));
        verifyNoInteractions(window);

        // 3. Same-owner PRIVATE sibling bot -> EXEMPT and allowed!
        clearInvocations(txManager, window, db);
        stubActiveBot("h_1", "bot_a", "u_owner_1", "PRIVATE");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner_1", "PRIVATE");
        stubTarget("bot_priv_sibling", "h_1", "u_owner_1", "PRIVATE", "claude");
        stubRunningSourceTask("run_1", "h_1", "bot_a", "del_root", "u_owner_1", 0);
        stubNoDuplicateAndWindow("del_root", 0L, null);

        var ok = controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@sibling", "mentions", List.of("bot_priv_sibling"), "sourceRunId", "run_1")), request);
        assertThat(ok.getStatusCode().value()).isEqualTo(201);
        verify(txManager).commit(any(TransactionStatus.class));
    }

    @Test
    void missingOrMalformedSourceRunIdReturns400AndWrongHostOrBotReturns404() {
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_b", "h_1", "u_owner", "PUBLIC", "claude");

        // Missing, explicit null, blank, or invalid format sourceRunId -> 400 INVALID_ARGUMENT.
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"))), request));
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", null)), request));
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "")), request));
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "bad/run")), request));

        // Non-existent sourceRunId -> 404 RUN_NOT_FOUND.
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_missing"))
                .thenReturn(List.of());
        assertProblem(404, "RUN_NOT_FOUND", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "run_missing")), request));

        // Wrong host_id -> 404 RUN_NOT_FOUND.
        stubSourceTask("run_other_host", "h_other", "bot_a", "RUNNING", "del_root", "u_root", 0);
        assertProblem(404, "RUN_NOT_FOUND", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "run_other_host")), request));

        // Wrong target_bot_id -> 404 RUN_NOT_FOUND.
        stubSourceTask("run_other_bot", "h_1", "bot_other", "RUNNING", "del_root", "u_root", 0);
        assertProblem(404, "RUN_NOT_FOUND", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "run_other_bot")), request));

        verifyNoInteractions(window);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "UNKNOWN_AFTER_RESTART", "PENDING_HANDOVER", "COMPLETED", "FAILED", "NO_REPLY", "CANCELLED"})
    void nonRunningSourceTaskStateStrictlyRejectedAs404RunNotFound(String nonRunningState) {
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_b", "h_1", "u_owner", "PUBLIC", "claude");
        stubSourceTask("run_state", "h_1", "bot_a", nonRunningState, "del_root", "u_root", 0);

        assertProblem(404, "RUN_NOT_FOUND", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "run_state")), request));
        verifyNoInteractions(window);
        verify(db, never()).update(contains("INSERT INTO bot_task"), any(Object[].class));
    }

    @Test
    void enforcesGlobalLockOrderBotHostAscThenBotAscThenSourceBotTaskForUpdate() {
        stubActiveBot("h_2", "bot_m", "u_owner", "PUBLIC");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_2", "h_2"));
        stubGroupAccess("bot_m", "r_grp");
        stubLockedBotRow("bot_m", "h_2", "u_owner", "PUBLIC");
        stubTarget("bot_z", "h_3", "u_owner", "PUBLIC", "claude");
        stubTarget("bot_a", "h_1", "u_owner", "PUBLIC", "claude");
        when(db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_2"))
                .thenReturn(List.of(Map.of("host_id", "h_2")));
        stubRunningSourceTask("run_m", "h_2", "bot_m", "del_root", "u_root", 0);
        stubNoDuplicateAndWindow("del_root", 0L, null);

        var resp = controller.sendMessage("bot_m", "r_grp",
                json.valueToTree(fields("text", "@z @a", "mentions", List.of("bot_z", "bot_a"), "sourceRunId", "run_m")), request);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);

        InOrder lockOrder = inOrder(db);
        lockOrder.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_1");
        lockOrder.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_2");
        lockOrder.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_3");
        lockOrder.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_a"));
        lockOrder.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_m"));
        lockOrder.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_z"));
        lockOrder.verify(db).queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_m");
    }

    @Test
    void perTurnDuplicateMentionBlockedByPreCheckAndUniqueKeyConcurrencyFallbackWhileDifferentTargetsAllowed() {
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_b", "h_1", "u_owner", "PUBLIC", "claude");
        stubTarget("bot_c", "h_1", "u_owner", "PUBLIC", "claude");
        stubRunningSourceTask("run_1", "h_1", "bot_a", "del_root", "u_root", 0);

        // 1. Pre-check finds existing (source_run_id=run_1, target_bot_id=bot_b) -> 403 BOT_DUPLICATE_MENTION_IN_TURN.
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class)))
                .thenReturn(List.of(Map.of("target_bot_id", "bot_b")));
        assertProblem(403, "BOT_DUPLICATE_MENTION_IN_TURN", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b again", "mentions", List.of("bot_b"), "sourceRunId", "run_1")), request));
        verifyNoInteractions(window);

        // 2. Concurrent race: pre-check misses, DB uk_task_source_run_target throws DuplicateKeyException ->
        // translated to 403 BOT_DUPLICATE_MENTION_IN_TURN, rolled back, window.stage NEVER called!
        stubNoDuplicateAndWindow("del_root", 1L, 1);
        when(db.update(contains("INSERT INTO bot_task"), any(Object[].class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry 'run_1-bot_b' for key 'uk_task_source_run_target'"));
        assertProblem(403, "BOT_DUPLICATE_MENTION_IN_TURN", () -> controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b race", "mentions", List.of("bot_b"), "sourceRunId", "run_1")), request));
        verify(txManager, atLeastOnce()).rollback(any(TransactionStatus.class));
        verifyNoInteractions(window);

        // 3. Different target bot_c in same turn run_1 -> ALLOWED!
        reset(db);
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_c", "h_1", "u_owner", "PUBLIC", "claude");
        stubRunningSourceTask("run_1", "h_1", "bot_a", "del_root", "u_root", 0);
        stubNoDuplicateAndWindow("del_root", 1L, 1);

        var okOtherTarget = controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@c in same turn", "mentions", List.of("bot_c"), "sourceRunId", "run_1")), request);
        assertThat(okOtherTarget.getStatusCode().value()).isEqualTo(201);
        verify(window, times(1)).stage(eq("r_grp"), eq(BigInteger.valueOf(50)), anyMap(), isNull(), eq(true));
    }

    @Test
    void slidingWindowDistinguishesHopAndTaskLimitMessagesAllowsAfterWindowExpiryAndInheritsLegacyNullChain() throws Exception {
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_b", "h_1", "u_owner", "PUBLIC", "claude");
        stubTarget("bot_c", "h_1", "u_owner", "PUBLIC", "claude");
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class)))
                .thenReturn(List.of());

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();

        // 1. Hop limit exceeded within window: source hop=5 -> nextHop=6, min_recent_hop=1 -> windowHop=(6-1)+1=6 > maxHops(5).
        stubRunningSourceTask("run_hop5", "h_1", "bot_a", "del_chain", "u_root", 5);
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_chain"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 5L, "min_recent_hop", 1)));

        mvc.perform(post("/api/v2/host/bots/bot_a/rooms/r_grp/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"@b\",\"mentions\":[\"bot_b\"],\"sourceRunId\":\"run_hop5\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("BOT_CHAIN_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.error.message", containsStringIgnoringCase("hop")));
        verifyNoInteractions(window);

        // 2. Task count limit exceeded within window: recent_bot_tasks=9 + 2 targets = 11 > maxTasks(10) (even though windowHop=2 <= 5).
        stubRunningSourceTask("run_fanout", "h_1", "bot_a", "del_chain", "u_root", 1);
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_chain"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 9L, "min_recent_hop", 1)));

        mvc.perform(post("/api/v2/host/bots/bot_a/rooms/r_grp/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"@b @c\",\"mentions\":[\"bot_b\",\"bot_c\"],\"sourceRunId\":\"run_fanout\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("BOT_CHAIN_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.error.message", containsStringIgnoringCase("task")));
        verifyNoInteractions(window);

        // 3. Outside 30-min window: recent_bot_tasks=0, min_recent_hop=null -> windowHop=1 <= maxHops(5) even with source hop=5!
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_chain"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 0L, "min_recent_hop", null)));

        mvc.perform(post("/api/v2/host/bots/bot_a/rooms/r_grp/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"@b after 30m\",\"mentions\":[\"bot_b\"],\"sourceRunId\":\"run_hop5\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.triggeredBots[0].botId").value("bot_b"));

        // Verify stored hop_count is cumulative nextHop = 6.
        var insertArgs = ArgumentCaptor.forClass(Object[].class);
        verify(db, times(1)).update(contains("INSERT INTO bot_task"), insertArgs.capture());
        assertThat(insertArgs.getValue()[9]).isEqualTo(6);

        // 4. Pre-V8 legacy NULL chain_id & root_trigger_user_id fallback to delivery_id & trigger_user_id.
        clearInvocations(db);
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        stubActiveBot("h_1", "bot_a", "u_owner", "PUBLIC");
        stubGroupAccess("bot_a", "r_grp");
        stubLockedBotRow("bot_a", "h_1", "u_owner", "PUBLIC");
        stubTarget("bot_b", "h_1", "u_owner", "PUBLIC", "claude");
        stubSourceTask("run_legacy", "h_1", "bot_a", "RUNNING", null, null, 0);
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class)))
                .thenReturn(List.of());
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_legacy_run_legacy"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 0L, "min_recent_hop", null)));

        var legacyResp = controller.sendMessage("bot_a", "r_grp",
                json.valueToTree(fields("text", "@b", "mentions", List.of("bot_b"), "sourceRunId", "run_legacy")), request);
        assertThat(legacyResp.getStatusCode().value()).isEqualTo(201);
        var legacyInsert = ArgumentCaptor.forClass(Object[].class);
        verify(db, times(1)).update(contains("INSERT INTO bot_task"), legacyInsert.capture());
        assertThat(legacyInsert.getValue()[6]).isEqualTo("del_legacy_run_legacy"); // inherited delivery_id
        assertThat(legacyInsert.getValue()[7]).isEqualTo("u_legacy_trigger");      // inherited trigger_user_id
        assertThat(legacyInsert.getValue()[8]).isEqualTo("run_legacy");
        assertThat(legacyInsert.getValue()[9]).isEqualTo(1);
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

    private void stubTarget(String botId, String hostId, String ownerId, String sharePolicy, String frameworkId) {
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq(botId)))
                .thenReturn(List.of(mentionRow("BOT", null)));
        when(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, botId))
                .thenReturn(List.of(hostId));
        when(db.queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", hostId))
                .thenReturn(List.of(Map.of("host_id", hostId)));
        stubLockedBotRow(botId, hostId, ownerId, sharePolicy);
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("bot_id", botId);
        full.put("host_id", hostId);
        full.put("owner_id", ownerId);
        full.put("enabled", 1);
        full.put("deleted_at", null);
        full.put("share_policy", sharePolicy);
        full.put("framework_id", frameworkId);
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", botId)).thenReturn(List.of(full));
        when(hosts.route(hostId, false)).thenReturn(fields("host_id", hostId, "enabled", 1, "active_connection_epoch", "ep_" + hostId));
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", "ep_" + hostId)));
        when(db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                BigInteger.class, "r_grp", botId)).thenReturn(BigInteger.ONE);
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

    private void stubRunningSourceTask(String runId, String hostId, String targetBotId,
                                       String chainId, String rootUserId, int hopCount) {
        stubSourceTask(runId, hostId, targetBotId, "RUNNING", chainId, rootUserId, hopCount);
    }

    private void stubSourceTask(String runId, String hostId, String targetBotId, String state,
                                String chainId, String rootUserId, int hopCount) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("delivery_id", "del_legacy_" + runId);
        row.put("run_id", runId);
        row.put("host_id", hostId);
        row.put("room_id", "r_grp");
        row.put("trigger_user_id", "u_legacy_trigger");
        row.put("chain_id", chainId);
        row.put("root_trigger_user_id", rootUserId);
        row.put("source_run_id", null);
        row.put("hop_count", hopCount);
        row.put("target_bot_id", targetBotId);
        row.put("state", state);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", runId))
                .thenReturn(List.of(row));
    }

    private void stubNoDuplicateAndWindow(String chainId, long recentTasks, Integer minHop) {
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class)))
                .thenReturn(List.of());
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq(chainId), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", recentTasks, "min_recent_hop", minHop)));
    }

    @SuppressWarnings("unchecked")
    private void stubGroupAccess(String actor, String room) {
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room)))
                .thenAnswer(inv -> {
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getBoolean("blocked")).thenReturn(false);
                    when(rs.getString("room_type")).thenReturn("GROUP");
                    when(rs.getString("role")).thenReturn("BOT");
                    when(rs.getBoolean("all_muted")).thenReturn(false);
                    when(rs.getObject("speak_muted_until")).thenReturn(null);
                    when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
                    when(rs.getString("member_epoch")).thenReturn("1");
                    when(rs.getString("join_after_seq")).thenReturn("0");
                    when(rs.getString("read_seq")).thenReturn("0");
                    when(rs.getString("last_seq")).thenReturn("49");
                    when(rs.getString("membership_version")).thenReturn("2");
                    when(rs.getString("direct_peer")).thenReturn(null);
                    when(rs.getBoolean("bot_peer")).thenReturn(false);
                    when(rs.getBoolean("bot_available")).thenReturn(false);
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
