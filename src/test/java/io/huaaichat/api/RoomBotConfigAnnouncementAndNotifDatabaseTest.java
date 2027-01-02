package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Real MySQL 5.7.41 + Redis integration tests covering all 3 mandatory test groups for Issue #650 (#649-1):
 * 1) Flyway V9->V10 lossless migration + 3-tier room_bot_config overrides, cross-framework pollution barriers,
 *    PUT/GET /rooms/{id}/bot-configs (DIRECT main room 400, outsider 404 before room type, non-owner 403),
 *    monotonic 3-tier contextGeneration & clear-never-DELETE, BotTasks.enqueue() effective framework check,
 *    BotTasks.triggers() effective 4-field emission, GroupRoomsController.remove() cleanup (kick + owner revoke)
 *    & rejoin, and concurrent first-PUT serialization without DuplicateKeyException.
 * 2) Group & group-topic independent announcements (permissions, direct topic 400 / outsider 404, 500 code-point
 *    limit, clear, unjoined privacy guard) + group Bot nickname (owner/OWNER/ADMIN ok, member 403, human 400,
 *    inactive 404) + GET /bots/{botId}/runtime?roomId= effective values & strict redaction.
 * 3) NotificationsController default v2-enabled=true reverse order, kind=CONTACT_REQUEST&status=PENDING recall
 *    across >30 mixed historical notifications with n2. pagination, EXPLAIN idx_notif_recipient_filter, and 400 guards.
 */
@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RoomBotConfigAnnouncementAndNotifDatabaseTest {
    private final ObjectMapper json = new ObjectMapper();
    private DriverManagerDataSource ds;
    private JdbcTemplate db;
    private DataSourceTransactionManager txManager;
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redis;
    private Outbox outbox;
    private RoomMembersCache roomMembers;
    private RoomSequence roomSequence;
    private MessageWindow window;
    private SendReceipts receipts;
    private BotPolicy policy;
    private RoomAccessPolicy accessPolicy;
    private RoomHistoryReader historyReader;
    private MessageSender messageSender;
    private HumanSession humans;
    private Hosts hosts;
    private RealtimeRouter routes;
    private GroupChanges groupChanges;
    private GroupRoomsController groups;
    private DirectRoomsController directRooms;
    private RoomBotConfigs roomBotConfigs;
    private TopicsController topics;
    private BotTasks botTasks;
    private Bots bots;
    private NotificationsController notifications;

    @BeforeAll
    void setUpInfrastructure() {
        ds = new DriverManagerDataSource(
                System.getenv("V2_M2_DISPOSABLE_JDBC_URL"),
                System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
                System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD"));
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        db = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);
        redisFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(
                "127.0.0.1", Integer.parseInt(System.getenv("V2_DISPOSABLE_REDIS_PORT"))));
        redisFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();

        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        roomMembers = new RoomMembersCache(db, redis, json);
        roomSequence = new RoomSequence(redis, db);
        @SuppressWarnings("unchecked")
        ObjectProvider<OutboxRelayJob> noRelay = mock(ObjectProvider.class);
        window = new MessageWindow(redis, outbox, noRelay, 14400, 150, 100, 50);
        receipts = new SendReceipts(redis, outbox, 86400);
        policy = new BotPolicy("ALL");
        accessPolicy = new RoomAccessPolicy(db, roomSequence, policy);
        historyReader = new RoomHistoryReader(db, outbox, window, roomSequence, accessPolicy);
        var storage = mock(ObjectStoragePort.class);
        var attachmentService = new AttachmentService(db, storage, 3600);
        messageSender = new MessageSender(db, attachmentService, window, roomSequence);

        humans = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        routes = mock(RealtimeRouter.class);
        groupChanges = new GroupChanges(db, outbox);

        var avatars = mock(AvatarController.class);
        groups = new GroupRoomsController(db, humans, groupChanges, avatars, policy, roomMembers, roomSequence);
        directRooms = new DirectRoomsController(db, humans, outbox, txManager, window, receipts, policy,
                roomMembers, roomSequence, messageSender, historyReader, accessPolicy);
        roomBotConfigs = new RoomBotConfigs(db, humans, accessPolicy);
        topics = new TopicsController(db, humans, groupChanges, roomMembers, roomSequence, accessPolicy, roomBotConfigs);
        botTasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, policy,
                roomMembers, roomSequence, messageSender, true);
        injectField(botTasks, "transactions", txManager);
        injectField(directRooms, "tasks", botTasks);
        bots = new Bots(db, humans, avatars, hosts, groups);
        notifications = new NotificationsController(db, humans, groupChanges, true);
    }

    @AfterAll
    void tearDown() {
        if (redisFactory != null) {
            redisFactory.destroy();
        }
    }

    @BeforeEach
    void resetState() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        db.update("DELETE FROM room_bot_config");
        db.update("DELETE FROM attachment");
        db.update("DELETE FROM bot_task");
        db.update("DELETE FROM chat_message");
        db.update("DELETE FROM outbox_event");
        db.update("DELETE FROM notification");
        db.update("DELETE FROM room_invite");
        db.update("DELETE FROM room_member");
        db.update("DELETE FROM room");
        db.update("DELETE FROM user_block");
        db.update("DELETE FROM friendship");
        db.update("DELETE FROM contact_request");
        db.update("DELETE FROM bot");
        db.update("DELETE FROM bot_host");
        db.update("DELETE FROM account");
        reset(humans, hosts, routes);
    }

    // =========================================================================
    // Flyway V9 -> V10 incremental upgrade verification (lossless rename)
    // =========================================================================

    @Test
    void flywayV9ToV10IncrementalUpgradePreservesExistingTopicBotWorkspaceRowsLosslessly() {
        String baseJdbcUrl = System.getenv("V2_M2_DISPOSABLE_JDBC_URL");
        String user = System.getenv("V2_M2_DISPOSABLE_JDBC_USER");
        String password = System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD");
        String upgradeSchema = "aichat_v10_upgrade_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        db.execute("CREATE DATABASE `" + upgradeSchema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        try {
            String schemaUrl = replaceDatabaseName(baseJdbcUrl, upgradeSchema);
            var upgradeDs = new DriverManagerDataSource(schemaUrl, user, password);
            var upgradeDb = new JdbcTemplate(upgradeDs);

            // Migrate only up to V9 first.
            Flyway.configure().dataSource(upgradeDs).locations("classpath:db/migration").target("9").load().migrate();

            // Seed existing V9 topic_bot_workspace row.
            upgradeDb.update("""
                    INSERT INTO topic_bot_workspace(topic_room_id,bot_id,custom_cwd,workspace_generation,updated_by,updated_at)
                    VALUES ('r_legacy_t1','bot_legacy','/legacy/repo',3,'u_owner',UTC_TIMESTAMP(3))
                    """);

            // Upgrade from V9 -> V10.
            Flyway.configure().dataSource(upgradeDs).locations("classpath:db/migration").load().migrate();

            // Verify topic_bot_workspace is gone and room_bot_config preserved row losslessly.
            assertThat(upgradeDb.queryForList(
                    "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME='topic_bot_workspace'",
                    upgradeSchema)).isEmpty();
            var migrated = upgradeDb.queryForMap(
                    "SELECT * FROM room_bot_config WHERE room_id='r_legacy_t1' AND bot_id='bot_legacy'");
            assertThat(migrated.get("custom_cwd")).isEqualTo("/legacy/repo");
            assertThat(((Number) migrated.get("workspace_generation")).longValue()).isEqualTo(3L);
            assertThat(((Number) migrated.get("config_generation")).longValue()).isEqualTo(1L);
            assertThat(migrated.get("framework_id")).isNull();
            assertThat(migrated.get("model_id")).isNull();
            assertThat(migrated.get("reasoning_effort")).isNull();
            assertThat(migrated.get("updated_by")).isEqualTo("u_owner");

            // Verify room_id kept ascii_bin charset/collation and notification index exists.
            var colInfo = upgradeDb.queryForMap("""
                    SELECT CHARACTER_SET_NAME, COLLATION_NAME
                    FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA=? AND TABLE_NAME='room_bot_config' AND COLUMN_NAME='room_id'
                    """, upgradeSchema);
            assertThat(colInfo.get("CHARACTER_SET_NAME")).isEqualTo("ascii");
            assertThat(colInfo.get("COLLATION_NAME")).isEqualTo("ascii_bin");

            var notifIdx = upgradeDb.queryForList("""
                    SELECT COLUMN_NAME FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA=? AND TABLE_NAME='notification' AND INDEX_NAME='idx_notif_recipient_filter'
                    ORDER BY SEQ_IN_INDEX
                    """, String.class, upgradeSchema);
            assertThat(notifIdx).containsExactly("recipient_id", "kind", "status", "created_at", "id");
        } finally {
            db.execute("DROP DATABASE IF EXISTS `" + upgradeSchema + "`");
        }
    }

    // =========================================================================
    // Group 1: 3-tier Bot overrides, contextGeneration, enqueue/triggers, cleanup & concurrency
    // =========================================================================

    @SuppressWarnings("unchecked")
    @Test
    void group1ThreeTierBotConfigsPollutionBarrierEnqueueTriggersRemoveCleanupAndConcurrency() throws Exception {
        seedHuman("u_owner", "Owner");
        seedHuman("u_other", "Other");
        seedHuman("u_outsider", "Outsider");
        seedHostAndBot("h_1", "u_owner", "bot_1", "OwnerBot", "PUBLIC", "claude", "claude-sonnet-4-5", "high");
        seedHostAndBot("h_1", "u_owner", "bot_nofw", "NoFwBot", "PUBLIC", null, null, null);
        seedHostAndBot("h_2", "u_other", "bot_2", "OtherBot", "PUBLIC", "claude", "claude-sonnet-4-5", "low");

        when(hosts.route("h_1", false)).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ce_h1"));
        when(hosts.routeForShare("h_1")).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ce_h1"));
        when(routes.hostRoute("h_1")).thenReturn(json.valueToTree(fields("connectionEpoch", "ce_h1")));
        when(routes.isCurrentHost("h_1", "ce_h1")).thenReturn(true);

        String groupId = seedGroup("r_grp_650", "研发大群", "u_owner");
        addRoomMember(groupId, "u_other", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);
        addRoomMember(groupId, "bot_nofw", "BOT", 0, 0);
        addRoomMember(groupId, "bot_2", "BOT", 0, 0);

        // Create direct room between u_owner and bot_1.
        seedFriendship("u_owner", "bot_1");
        String dmId = (String) directRooms.openDirectRoom("u_owner", "bot_1").getBody().get("roomId");

        // Auth-before-roomType: outsider on DIRECT room -> 404 ROOM_FORBIDDEN; member on DIRECT main room -> 400 INVALID_ARGUMENT.
        assertProblem(404, "ROOM_FORBIDDEN", () -> roomBotConfigs.list(dmId, humanReq("u_outsider")));
        assertProblem(400, "INVALID_ARGUMENT", () -> roomBotConfigs.list(dmId, humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> roomBotConfigs.put(dmId, "bot_1",
                json.valueToTree(fields("frameworkId", "codex")), humanReq("u_outsider")));
        assertProblem(400, "INVALID_ARGUMENT", () -> roomBotConfigs.put(dmId, "bot_1",
                json.valueToTree(fields("frameworkId", "codex")), humanReq("u_owner")));

        // Owner isolation on GET /rooms/{groupId}/bot-configs & non-owner 403 on PUT.
        var ownerList = (List<Map<String, Object>>) roomBotConfigs.list(groupId, humanReq("u_owner")).get("items");
        assertThat(ownerList).extracting(i -> i.get("botId")).containsExactly("bot_1", "bot_nofw");
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> roomBotConfigs.put(groupId, "bot_1",
                json.valueToTree(fields("frameworkId", "codex")), humanReq("u_other")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> roomBotConfigs.put(groupId, "bot_1",
                json.valueToTree(fields("frameworkId", "codex")), humanReq("u_outsider")));

        // Create group topic & direct topic.
        String grpTopicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "后端架构", "memberIds", List.of("u_other", "bot_1", "bot_nofw"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");
        String dmTopicId = (String) ((Map<String, Object>) topics.create(dmId,
                json.valueToTree(fields("name", "单聊子话题")),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");

        // 1. Group main room PUT: set framework="codex" + model="gpt-5" + effort="medium" + customCwd="/grp/repo"
        //    -> first save sets cfgGen=2, wsGen=2; bot.config_version and bot.context_generation MUST stay 1!
        var grpPut1 = roomBotConfigs.put(groupId, "bot_1", json.valueToTree(fields(
                "frameworkId", "codex", "modelId", "gpt-5", "reasoningEffort", "medium", "customCwd", "/grp/repo")),
                humanReq("u_owner"));
        assertThat(grpPut1.get("configGeneration")).isEqualTo("2");
        assertThat(grpPut1.get("workspaceGeneration")).isEqualTo("2");
        assertThat(db.queryForObject("SELECT config_version FROM bot WHERE bot_id='bot_1'", Long.class)).isEqualTo(1L);
        assertThat(db.queryForObject("SELECT context_generation FROM bot WHERE bot_id='bot_1'", Long.class)).isEqualTo(1L);

        // Trigger on group main room -> emits group effective config + contextGeneration="1:g2.2".
        var trigGrp1 = sendAndCaptureTrigger(groupId, "u_owner", "@bot_1 grp round 1", List.of("bot_1"));
        assertThat(trigGrp1.get("frameworkId")).isEqualTo("codex");
        assertThat(trigGrp1.get("modelId")).isEqualTo("gpt-5");
        assertThat(trigGrp1.get("reasoningEffort")).isEqualTo("medium");
        assertThat(trigGrp1.get("customCwd")).isEqualTo("/grp/repo");
        assertThat(trigGrp1.get("contextGeneration")).isEqualTo("1:g2.2");

        // 2. Group topic inherits group override when unconfigured -> contextGeneration="1:g2.2:t1.1".
        var trigTopicInherit = sendAndCaptureTrigger(grpTopicId, "u_owner", "@bot_1 topic inherit", List.of("bot_1"));
        assertThat(trigTopicInherit.get("frameworkId")).isEqualTo("codex");
        assertThat(trigTopicInherit.get("modelId")).isEqualTo("gpt-5");
        assertThat(trigTopicInherit.get("reasoningEffort")).isEqualTo("medium");
        assertThat(trigTopicInherit.get("customCwd")).isEqualTo("/grp/repo");
        assertThat(trigTopicInherit.get("contextGeneration")).isEqualTo("1:g2.2:t1.1");

        // 3. Topic overrides ONLY modelId="o3" (no frameworkId, no effort) -> cfgGen=1, wsGen=1;
        //    effective framework="codex", model="o3", effort=null (parent "medium" blocked!).
        var topPutModel = roomBotConfigs.put(grpTopicId, "bot_1",
                json.valueToTree(fields("modelId", "o3")), humanReq("u_owner"));
        assertThat(topPutModel.get("configGeneration")).isEqualTo("1");
        assertThat(topPutModel.get("workspaceGeneration")).isEqualTo("1");

        var trigTopicModel = sendAndCaptureTrigger(grpTopicId, "u_owner", "@bot_1 topic model", List.of("bot_1"));
        assertThat(trigTopicModel.get("frameworkId")).isEqualTo("codex");
        assertThat(trigTopicModel.get("modelId")).isEqualTo("o3");
        assertThat(trigTopicModel.get("reasoningEffort")).isNull();
        assertThat(trigTopicModel.get("customCwd")).isEqualTo("/grp/repo");
        assertThat(trigTopicModel.get("contextGeneration")).isEqualTo("1:g2.2:t1.1");

        // 4. Topic overrides frameworkId="opencode" without passing modelId -> cfgGen=2, same-layer model/effort auto-cleared!
        var topPutFw = roomBotConfigs.put(grpTopicId, "bot_1",
                json.valueToTree(fields("frameworkId", "opencode")), humanReq("u_owner"));
        assertThat(topPutFw.get("configGeneration")).isEqualTo("2");
        assertThat(topPutFw.get("modelId")).isNull();
        assertThat(topPutFw.get("reasoningEffort")).isNull();

        var trigTopicFw = sendAndCaptureTrigger(grpTopicId, "u_owner", "@bot_1 topic fw", List.of("bot_1"));
        assertThat(trigTopicFw.get("frameworkId")).isEqualTo("opencode");
        assertThat(trigTopicFw.get("modelId")).isNull();
        assertThat(trigTopicFw.get("reasoningEffort")).isNull();
        assertThat(trigTopicFw.get("customCwd")).isEqualTo("/grp/repo");
        assertThat(trigTopicFw.get("contextGeneration")).isEqualTo("1:g2.2:t2.1");

        // 5. Clear ALL 4 fields on group main room -> MUST UPDATE (never DELETE!), cfgGen=3, wsGen=3 -> "1:g3.3"!
        var grpClear = roomBotConfigs.put(groupId, "bot_1", json.valueToTree(fields(
                "frameworkId", null, "modelId", null, "reasoningEffort", null, "customCwd", "")),
                humanReq("u_owner"));
        assertThat(grpClear.get("frameworkId")).isNull();
        assertThat(grpClear.get("customCwd")).isNull();
        assertThat(grpClear.get("configGeneration")).isEqualTo("3");
        assertThat(grpClear.get("workspaceGeneration")).isEqualTo("3");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE room_id=? AND bot_id='bot_1'",
                Integer.class, groupId)).isEqualTo(1);

        var trigGrpCleared = sendAndCaptureTrigger(groupId, "u_owner", "@bot_1 grp cleared", List.of("bot_1"));
        // Falls back to bot global ("claude", "claude-sonnet-4-5", "high"), no customCwd, monotonic gen "1:g3.3".
        assertThat(trigGrpCleared.get("frameworkId")).isEqualTo("claude");
        assertThat(trigGrpCleared.get("modelId")).isEqualTo("claude-sonnet-4-5");
        assertThat(trigGrpCleared.get("reasoningEffort")).isEqualTo("high");
        assertThat(trigGrpCleared).doesNotContainKey("customCwd");
        assertThat(trigGrpCleared.get("contextGeneration")).isEqualTo("1:g3.3");

        // 6. Direct topic 4-field override -> g1.1:t2.2, clear -> g1.1:t3.3 (never reverts to "1").
        var dmTopPut = roomBotConfigs.put(dmTopicId, "bot_1", json.valueToTree(fields(
                "frameworkId", "codex", "modelId", "gpt-5", "customCwd", "/dm/topic")), humanReq("u_owner"));
        assertThat(dmTopPut.get("configGeneration")).isEqualTo("2");
        assertThat(dmTopPut.get("workspaceGeneration")).isEqualTo("2");
        var trigDmTop = sendAndCaptureTrigger(dmTopicId, "u_owner", "hello dm topic", null);
        assertThat(trigDmTop.get("frameworkId")).isEqualTo("codex");
        assertThat(trigDmTop.get("modelId")).isEqualTo("gpt-5");
        assertThat(trigDmTop.get("reasoningEffort")).isNull();
        assertThat(trigDmTop.get("customCwd")).isEqualTo("/dm/topic");
        assertThat(trigDmTop.get("contextGeneration")).isEqualTo("1:g1.1:t2.2");

        // 7. BotTasks.enqueue() effective frameworkId check:
        //    bot_nofw has global framework_id=NULL -> fails FRAMEWORK_NOT_CONFIGURED before override,
        //    succeeds (PENDING_HANDOVER) once parent group sets frameworkId="claude"!
        var failResp = (Map<String, Object>) sendHumanText(grpTopicId, "u_owner", "@bot_nofw test1",
                List.of("bot_nofw")).getBody();
        var failDeliveries = (List<Map<String, Object>>) failResp.get("deliveries");
        assertThat(failDeliveries).hasSize(1);
        assertThat(failDeliveries.getFirst().get("state")).isEqualTo("FAILED");
        assertThat(failDeliveries.getFirst().get("failureCode")).isEqualTo("FRAMEWORK_NOT_CONFIGURED");

        roomBotConfigs.put(groupId, "bot_nofw", json.valueToTree(fields("frameworkId", "claude")), humanReq("u_owner"));
        var okResp = (Map<String, Object>) sendHumanText(grpTopicId, "u_owner", "@bot_nofw test2",
                List.of("bot_nofw")).getBody();
        var okDeliveries = (List<Map<String, Object>>) okResp.get("deliveries");
        assertThat(okDeliveries).hasSize(1);
        assertThat(okDeliveries.getFirst().get("state")).isEqualTo("PENDING_HANDOVER");
        assertThat(okDeliveries.getFirst().get("failureCode")).isNull();

        // 8. GroupRoomsController.remove() single-point cleanup:
        //    (a) Bot kicked from group -> deletes room_bot_config for BOTH group AND all child topics (even one bot left earlier!).
        String grpTopic2 = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "已退子话题", "memberIds", List.of("bot_1"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");
        roomBotConfigs.put(grpTopic2, "bot_1", json.valueToTree(fields("customCwd", "/left/topic")), humanReq("u_owner"));
        // Remove bot_1 from grpTopic2 first (now active=0 in grpTopic2, row still exists).
        topics.removeMember(grpTopic2, "bot_1", humanReq("u_owner"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE bot_id='bot_1' AND room_id IN (?,?,?)",
                Integer.class, groupId, grpTopicId, grpTopic2)).isEqualTo(3);

        // Kick bot_1 from parent group -> ALL 3 rows cleaned in same tx, while direct topic row is untouched!
        groups.kick(groupId, "bot_1", humanReq("u_owner"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE bot_id='bot_1' AND room_id IN (?,?,?)",
                Integer.class, groupId, grpTopicId, grpTopic2)).isEqualTo(0);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE bot_id='bot_1' AND room_id=?",
                Integer.class, dmTopicId)).isEqualTo(1);

        // Rejoin group -> member_epoch increments to 2, clean config state.
        var rejoin = groups.invite(groupId, json.valueToTree(fields("targetUserId", "bot_1")), humanReq("u_owner"));
        assertThat(((Map<String, Object>) rejoin.getBody()).get("memberEpoch")).isEqualTo("2");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE bot_id='bot_1' AND room_id=?",
                Integer.class, groupId)).isEqualTo(0);

        // (b) Owner revoke via DELETE /api/v2/bots/{botId}/groups/{roomId} -> also cleans group + child topic rows!
        roomBotConfigs.put(groupId, "bot_1", json.valueToTree(fields("frameworkId", "codex")), humanReq("u_owner"));
        bots.removeGroup("bot_1", groupId, humanReq("u_owner"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_bot_config WHERE bot_id='bot_1' AND room_id=?",
                Integer.class, groupId)).isEqualTo(0);

        // 9. Concurrent first PUT on GROUP room (6 threads) -> zero DuplicateKeyException, deterministic gen.
        String grpConc = seedGroup("r_grp_conc", "并发群", "u_owner");
        addRoomMember(grpConc, "bot_1", "BOT", 0, 0);
        int threads = 6;
        List<MockHttpServletRequest> reqs = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) reqs.add(humanReq("u_owner"));
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var ready = new CountDownLatch(threads);
            var start = new CountDownLatch(1);
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String fw = "fw_" + i;
                final var r = reqs.get(i);
                futures.add(pool.submit(() -> {
                    var tx = new TransactionTemplate(txManager);
                    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return tx.execute(s -> roomBotConfigs.put(grpConc, "bot_1",
                            json.valueToTree(fields("frameworkId", fw)), r));
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            Set<String> cfgGens = new HashSet<>();
            for (var f : futures) {
                cfgGens.add((String) f.get(15, TimeUnit.SECONDS).get("configGeneration"));
            }
            assertThat(cfgGens).containsExactlyInAnyOrder("2", "3", "4", "5", "6", "7");
            assertThat(db.queryForObject("SELECT config_generation FROM room_bot_config WHERE room_id=? AND bot_id='bot_1'",
                    Long.class, grpConc)).isEqualTo(7L);
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // Group 2: Announcements, group Bot nickname & /bots/{botId}/runtime redaction
    // =========================================================================

    @SuppressWarnings("unchecked")
    @Test
    void group2AnnouncementsBotGroupNicknameAndNonOwnerRuntimeRedaction() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_admin", "Admin");
        seedHuman("u_creator", "Creator");
        seedHuman("u_member", "Member");
        seedHuman("u_bot_owner", "BotOwner");
        seedHuman("u_friend", "Friend");
        seedHuman("u_stranger", "Stranger");
        seedHostAndBot("h_1", "u_bot_owner", "bot_shared", "SharedBot", "PUBLIC", "claude", "claude-sonnet-4-5", "high");
        db.update("UPDATE bot SET persona='SECRET_SYSTEM_PROMPT' WHERE bot_id='bot_shared'");

        seedFriendship("u_friend", "bot_shared");
        seedFriendship("u_owner", "u_member");

        String groupId = seedGroup("r_grp_ann", "公告测试群", "u_owner");
        addRoomMember(groupId, "u_admin", "ADMIN", 0, 0);
        addRoomMember(groupId, "u_creator", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_member", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_bot_owner", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_shared", "BOT", 0, 0);

        // --- A. Group announcement ---
        // Ordinary member rejected 403; >500 code points rejected 400.
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> groups.update(groupId,
                json.valueToTree(fields("announcement", "不允许")), humanReq("u_member")));
        assertProblem(400, "INVALID_ARGUMENT", () -> groups.update(groupId,
                json.valueToTree(fields("announcement", "a".repeat(501))), humanReq("u_owner")));

        // OWNER sets group announcement -> bumps membershipVersion, emits ROOM_UPDATED, projected in GET /rooms.
        var upd1 = groups.update(groupId, json.valueToTree(fields("announcement", "  群公告内容\n请遵守规范  ")), humanReq("u_owner"));
        assertThat(upd1.get("announcement")).isEqualTo("群公告内容\n请遵守规范");
        assertThat(upd1.get("membershipVersion")).isEqualTo("2");
        assertThat(db.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE tag='rooms.changed' AND sharding_key=? AND payload_json LIKE '%ROOM_UPDATED%'",
                Integer.class, groupId)).isGreaterThanOrEqualTo(1);

        var roomItems = (List<Map<String, Object>>) directRooms.rooms(50, "", humanReq("u_member")).get("items");
        var grpSummary = roomItems.stream().filter(i -> groupId.equals(i.get("roomId"))).findFirst().orElseThrow();
        assertThat(grpSummary.get("announcement")).isEqualTo("群公告内容\n请遵守规范");

        // ADMIN clears group announcement with blank string -> NULL.
        var upd2 = groups.update(groupId, json.valueToTree(fields("announcement", "   ")), humanReq("u_admin"));
        assertThat(upd2.get("announcement")).isNull();
        assertThat(upd2.get("membershipVersion")).isEqualTo("3");

        // --- B. Group topic independent announcement & privacy guard ---
        // Create group topic WITHOUT u_member initially joined.
        String grpTopicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "发布专题", "memberIds", List.of("u_admin", "u_bot_owner", "bot_shared"))),
                humanReq("u_creator")).getBody().get("topic")).get("topicId");

        // Empty PATCH {} -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.rename(grpTopicId, json.createObjectNode(), humanReq("u_creator")));
        // Ordinary non-creator member -> 403 TOPIC_PERMISSION_DENIED.
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.rename(grpTopicId,
                json.valueToTree(fields("announcement", "无权")), humanReq("u_member")));

        // Creator sets topic announcement -> independent of parent group (which is NULL!).
        var topAnn = topics.rename(grpTopicId, json.valueToTree(fields("announcement", "子话题专属公告")), humanReq("u_creator"));
        assertThat(topAnn.get("name")).isEqualTo("发布专题");
        assertThat(topAnn.get("announcement")).isEqualTo("子话题专属公告");

        // Privacy guard: joined u_admin sees announcement; UNJOINED u_member MUST NOT see announcement!
        var joinedList = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_admin")).get("items");
        assertThat(joinedList.getFirst().get("joined")).isEqualTo(true);
        assertThat(joinedList.getFirst().get("announcement")).isEqualTo("子话题专属公告");

        var unjoinedList = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_member")).get("items");
        assertThat(unjoinedList.getFirst().get("joined")).isEqualTo(false);
        assertThat(unjoinedList.getFirst()).doesNotContainKey("announcement");

        // Parent ADMIN can clear topic announcement.
        var topClear = topics.rename(grpTopicId, json.valueToTree(fields("announcement", null)), humanReq("u_admin"));
        assertThat(topClear.get("announcement")).isNull();

        // Direct topic announcement MUST be rejected 400 for member, and 404 ROOM_FORBIDDEN for outsider (auth first!).
        String dmId = (String) directRooms.openDirectRoom("u_owner", "u_member").getBody().get("roomId");
        String dmTopicId = (String) ((Map<String, Object>) topics.create(dmId,
                json.valueToTree(fields("name", "私聊话题")), humanReq("u_owner")).getBody().get("topic")).get("topicId");
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.rename(dmTopicId,
                json.valueToTree(fields("announcement", "探针")), humanReq("u_stranger")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.rename(dmTopicId,
                json.valueToTree(fields("announcement", "私聊不能设公告")), humanReq("u_owner")));

        // --- C. Group Bot nickname ---
        String verBefore = db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, groupId);
        // Ordinary non-owner member -> 403 GROUP_PERMISSION_DENIED.
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> groups.botNickname(groupId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", "越权名")), humanReq("u_member")));
        // Target human -> 400 INVALID_ARGUMENT (even by OWNER!).
        assertProblem(400, "INVALID_ARGUMENT", () -> groups.botNickname(groupId, "u_member",
                json.valueToTree(fields("nicknameInRoom", "不能改真人")), humanReq("u_owner")));
        // Non-member target -> 404 MEMBER_NOT_FOUND.
        assertProblem(404, "MEMBER_NOT_FOUND", () -> groups.botNickname(groupId, "u_stranger",
                json.valueToTree(fields("nicknameInRoom", "不在群")), humanReq("u_owner")));
        // Outsider caller -> 404 ROOM_FORBIDDEN.
        assertProblem(404, "ROOM_FORBIDDEN", () -> groups.botNickname(groupId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", "外人")), humanReq("u_stranger")));
        // Non-GROUP room -> 404 ROOM_FORBIDDEN.
        assertProblem(404, "ROOM_FORBIDDEN", () -> groups.botNickname(grpTopicId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", "话题房")), humanReq("u_owner")));

        // Bot owner (ordinary MEMBER in group) can set bot group nickname!
        var nickByBotOwner = groups.botNickname(groupId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", "架构小助手")), humanReq("u_bot_owner"));
        assertThat(nickByBotOwner).isEqualTo(fields("roomId", groupId, "userId", "bot_shared", "nicknameInRoom", "架构小助手"));
        // Group ADMIN can update it too; OWNER can clear with null; membership_version MUST NOT change!
        var nickByAdmin = groups.botNickname(groupId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", "值班助手")), humanReq("u_admin"));
        assertThat(nickByAdmin.get("nicknameInRoom")).isEqualTo("值班助手");
        // Verify topic member list inherits parent group bot nickname.
        var topicMembers = (List<Map<String, Object>>) groups.members(grpTopicId, "", 100, humanReq("u_admin")).get("items");
        var botMember = topicMembers.stream().filter(m -> "bot_shared".equals(m.get("userId"))).findFirst().orElseThrow();
        assertThat(botMember.get("nicknameInRoom")).isEqualTo("值班助手");

        var nickCleared = groups.botNickname(groupId, "bot_shared",
                json.valueToTree(fields("nicknameInRoom", null)), humanReq("u_owner"));
        assertThat(nickCleared.get("nicknameInRoom")).isNull();
        assertThat(db.queryForObject("SELECT membership_version FROM room WHERE id=?", String.class, groupId))
                .isEqualTo(verBefore);

        // --- D. Non-owner read-only GET /api/v2/bots/{botId}/runtime?roomId= ---
        roomBotConfigs.put(groupId, "bot_shared", json.valueToTree(fields(
                "frameworkId", "codex", "modelId", "gpt-5", "reasoningEffort", "medium", "customCwd", "/secret/host/dir")),
                humanReq("u_bot_owner"));
        roomBotConfigs.put(grpTopicId, "bot_shared", json.valueToTree(fields(
                "modelId", "o3", "customCwd", "/secret/topic/dir")),
                humanReq("u_bot_owner"));

        // Non-owner active member queries with groupId -> effective group config, strictly redacted!
        var rtGroup = bots.runtime("bot_shared", groupId, humanReq("u_member"));
        assertThat(rtGroup).containsOnlyKeys("botId", "roomId", "frameworkId", "modelId", "reasoningEffort");
        assertThat(rtGroup).doesNotContainKeys("customCwd", "persona", "hostId", "hostOnline", "ownerId");
        assertThat(rtGroup.get("frameworkId")).isEqualTo("codex");
        assertThat(rtGroup.get("modelId")).isEqualTo("gpt-5");
        assertThat(rtGroup.get("reasoningEffort")).isEqualTo("medium");

        // Non-owner joined member queries with grpTopicId -> effective topic+group config (cross-model effort blocked!)
        var rtTopic = bots.runtime("bot_shared", grpTopicId, humanReq("u_admin"));
        assertThat(rtTopic).containsOnlyKeys("botId", "roomId", "frameworkId", "modelId", "reasoningEffort");
        assertThat(rtTopic.get("frameworkId")).isEqualTo("codex");
        assertThat(rtTopic.get("modelId")).isEqualTo("o3");
        assertThat(rtTopic.get("reasoningEffort")).isNull();

        // Bot not active in room -> 404 MEMBER_NOT_FOUND; outsider caller -> 404 ROOM_FORBIDDEN.
        assertProblem(404, "MEMBER_NOT_FOUND", () -> bots.runtime("bot_shared", dmId, humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> bots.runtime("bot_shared", groupId, humanReq("u_stranger")));

        // Without roomId: visible to owner, friend, and shared-group member (returns global, no roomId); stranger -> 404 BOT_NOT_FOUND.
        for (String allowedViewer : List.of("u_bot_owner", "u_friend", "u_member")) {
            var rtGlobal = bots.runtime("bot_shared", null, humanReq(allowedViewer));
            assertThat(rtGlobal).containsOnlyKeys("botId", "frameworkId", "modelId", "reasoningEffort");
            assertThat(rtGlobal).doesNotContainKeys("roomId", "customCwd", "persona", "hostId", "hostOnline", "ownerId");
            assertThat(rtGlobal.get("frameworkId")).isEqualTo("claude");
            assertThat(rtGlobal.get("modelId")).isEqualTo("claude-sonnet-4-5");
            assertThat(rtGlobal.get("reasoningEffort")).isEqualTo("high");
        }
        assertProblem(404, "BOT_NOT_FOUND", () -> bots.runtime("bot_shared", null, humanReq("u_stranger")));
    }

    // =========================================================================
    // Group 3: Notifications filtering, default reverse order & index usage
    // =========================================================================

    @SuppressWarnings("unchecked")
    @Test
    void group3NotificationsDefaultReverseOrderKindStatusFilterRecallAndIndexVerification() {
        seedHuman("u_target", "Target");
        seedHuman("u_sender", "Sender");

        Instant base = Instant.parse("2027-01-01T00:00:00Z");
        List<String> expectedPendingContactIdsDesc = new ArrayList<>();

        // Seed 5 OLD PENDING CONTACT_REQUEST notifications (oldest -> would be buried past page 1 of 30!)
        for (int i = 0; i < 5; i++) {
            String id = "n_00000000-0000-4000-8000-00000000010" + i;
            insertNotification(id, "u_target", "CONTACT_REQUEST", "cr_old_" + i, "u_sender", null,
                    "PENDING", base.plusSeconds(i));
            expectedPendingContactIdsDesc.add(id);
        }
        // Seed 32 newer mixed notifications (ROOM_INVITE + non-PENDING CONTACT_REQUEST)
        for (int i = 0; i < 25; i++) {
            String id = String.format("n_00000000-0000-4000-8000-0000000002%02d", i);
            insertNotification(id, "u_target", "ROOM_INVITE", "ri_" + i, "u_sender", "r_some",
                    i % 2 == 0 ? "PENDING" : "ACCEPTED", base.plusSeconds(100 + i));
        }
        for (int i = 0; i < 7; i++) {
            String id = String.format("n_00000000-0000-4000-8000-0000000003%02d", i);
            insertNotification(id, "u_target", "CONTACT_REQUEST", "cr_done_" + i, "u_sender", null,
                    i % 2 == 0 ? "ACCEPTED" : "DECLINED", base.plusSeconds(200 + i));
        }
        // Seed 2 newest PENDING CONTACT_REQUEST notifications (total 7 PENDING CONTACT_REQUEST across 39 rows)
        for (int i = 0; i < 2; i++) {
            String id = "n_00000000-0000-4000-8000-00000000040" + i;
            insertNotification(id, "u_target", "CONTACT_REQUEST", "cr_new_" + i, "u_sender", null,
                    "PENDING", base.plusSeconds(300 + i));
            expectedPendingContactIdsDesc.add(id);
        }
        Collections.reverse(expectedPendingContactIdsDesc);

        // 1. Default unfiltered GET returns descending order (newest first) with n2. cursor.
        var page1 = notifications.notifications("", 30, humanReq("u_target"));
        var items1 = (List<Map<String, Object>>) page1.get("items");
        assertThat(items1).hasSize(30);
        assertThat(items1.getFirst().get("notificationId")).isEqualTo("n_00000000-0000-4000-8000-000000000401");
        assertThat((String) page1.get("nextCursor")).startsWith("n2.");

        // 2. Filtered GET kind=CONTACT_REQUEST&status=PENDING recalls ALL 7 buried + recent items with pagination!
        List<String> recalled = new ArrayList<>();
        String cursor = "";
        int pages = 0;
        while (true) {
            var resp = notifications.notifications(cursor, 3, "CONTACT_REQUEST", "PENDING", humanReq("u_target"));
            var items = (List<Map<String, Object>>) resp.get("items");
            for (var item : items) {
                assertThat(item.get("kind")).isEqualTo("CONTACT_REQUEST");
                assertThat(item.get("status")).isEqualTo("PENDING");
                recalled.add((String) item.get("notificationId"));
            }
            pages++;
            String next = (String) resp.get("nextCursor");
            if (next == null) {
                break;
            }
            assertThat(next).startsWith("n2.");
            cursor = next;
        }
        assertThat(pages).isEqualTo(3); // 3 + 3 + 1 = 7
        assertThat(recalled).containsExactlyElementsOf(expectedPendingContactIdsDesc);

        // 3. Invalid enum & filtered bare cursor -> 400 INVALID_ARGUMENT.
        assertProblem(400, "INVALID_ARGUMENT",
                () -> notifications.notifications("", 30, "INVALID", "PENDING", humanReq("u_target")));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> notifications.notifications("", 30, "CONTACT_REQUEST", "INVALID", humanReq("u_target")));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> notifications.notifications("n_00000000-0000-4000-8000-000000000100", 30,
                        "CONTACT_REQUEST", "PENDING", humanReq("u_target")));

        // 4. Verify EXPLAIN on MySQL 5.7.41 uses idx_notif_recipient_filter.
        var explain = db.queryForList("""
                EXPLAIN SELECT * FROM notification
                WHERE recipient_id=? AND kind=? AND status=?
                ORDER BY created_at DESC, id DESC LIMIT 31
                """, "u_target", "CONTACT_REQUEST", "PENDING");
        assertThat(explain).isNotEmpty();
        assertThat(String.valueOf(explain.getFirst().get("key"))).isEqualTo("idx_notif_recipient_filter");
    }

    // =========================================================================
    // PR #167 Must-Fix 1: Real MySQL 5.7.41 single-table room_member lock verification
    // =========================================================================

    @Test
    void mf1BotNicknameOnlyLocksRoomMemberAndIsNotBlockedByAccountOrBotExclusiveLocks() throws Exception {
        seedHuman("u_owner", "Owner");
        seedHuman("u_admin", "Admin");
        seedHuman("u_member", "Member");
        seedHuman("u_bot_owner", "BotOwner");
        seedHuman("u_outsider", "Outsider");
        seedHostAndBot("h_mf1", "u_bot_owner", "bot_mf1", "LockTestBot", "PUBLIC", "claude", "claude-sonnet-4-5", "medium");

        String groupId = seedGroup("r_grp_mf1", "单表锁验证群", "u_owner");
        addRoomMember(groupId, "u_admin", "ADMIN", 0, 0);
        addRoomMember(groupId, "u_member", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_bot_owner", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_mf1", "BOT", 0, 0);

        // Hold uncommitted FOR UPDATE exclusive locks on BOTH account(id='bot_mf1') AND bot(bot_id='bot_mf1')
        // in an independent MySQL connection. If botNickname joined account/bot under FOR UPDATE, it would block/timeout!
        try (var lockConn = ds.getConnection()) {
            lockConn.setAutoCommit(false);
            try (var psAcc = lockConn.prepareStatement("SELECT id FROM account WHERE id = ? FOR UPDATE");
                 var psBot = lockConn.prepareStatement("SELECT bot_id FROM bot WHERE bot_id = ? FOR UPDATE")) {
                psAcc.setString(1, "bot_mf1");
                try (var rs = psAcc.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }
                psBot.setString(1, "bot_mf1");
                try (var rs = psBot.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }

                // Run botNickname inside a real READ_COMMITTED transaction with short lock wait timeout.
                var tx = new TransactionTemplate(txManager);
                tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
                tx.setTimeout(5);

                // Bot owner update succeeds without blocking on held account/bot X locks!
                var updated = tx.execute(s -> {
                    db.execute("SET SESSION innodb_lock_wait_timeout = 2");
                    return groups.botNickname(groupId, "bot_mf1",
                            json.valueToTree(fields("nicknameInRoom", "无锁读验昵称")), humanReq("u_bot_owner"));
                });
                assertThat(updated).isEqualTo(fields("roomId", groupId, "userId", "bot_mf1", "nicknameInRoom", "无锁读验昵称"));

                // Admin clear succeeds without blocking on held account/bot X locks!
                var cleared = tx.execute(s -> {
                    db.execute("SET SESSION innodb_lock_wait_timeout = 2");
                    return groups.botNickname(groupId, "bot_mf1",
                            json.valueToTree(fields("nicknameInRoom", "")), humanReq("u_admin"));
                });
                assertThat(cleared).isEqualTo(fields("roomId", groupId, "userId", "bot_mf1", "nicknameInRoom", null));

                // Error-code matrix preserved while account/bot X locks are held.
                assertProblem(404, "ROOM_FORBIDDEN", () -> tx.execute(s -> groups.botNickname(groupId, "bot_mf1",
                        json.valueToTree(fields("nicknameInRoom", "x")), humanReq("u_outsider"))));
                assertProblem(404, "MEMBER_NOT_FOUND", () -> tx.execute(s -> groups.botNickname(groupId, "u_outsider",
                        json.valueToTree(fields("nicknameInRoom", "x")), humanReq("u_owner"))));
                assertProblem(400, "INVALID_ARGUMENT", () -> tx.execute(s -> groups.botNickname(groupId, "u_member",
                        json.valueToTree(fields("nicknameInRoom", "x")), humanReq("u_owner"))));
                assertProblem(403, "GROUP_PERMISSION_DENIED", () -> tx.execute(s -> groups.botNickname(groupId, "bot_mf1",
                        json.valueToTree(fields("nicknameInRoom", "x")), humanReq("u_member"))));
            } finally {
                lockConn.rollback();
            }
        }
    }

    // =========================================================================
    // PR #167 Must-Fix 2: Real MySQL 5.7.41 legacy updateBotWorkspace validation, unified 404 & resolved patch
    // =========================================================================

    @SuppressWarnings("unchecked")
    @Test
    void mf2LegacyUpdateBotWorkspaceUnifies404RoomForbiddenAndPreservesFrameworkOverrideOnResolvedPatch() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_other", "Other");
        seedHuman("u_unjoined", "Unjoined");
        seedHuman("u_outsider", "Outsider");
        seedHostAndBot("h_mf2", "u_owner", "bot_mf2", "WsBot", "PUBLIC", "claude", "claude-sonnet-4-5", "high");
        seedFriendship("u_owner", "bot_mf2");

        String groupId = seedGroup("r_grp_mf2", "话题目录重构群", "u_owner");
        addRoomMember(groupId, "u_other", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_unjoined", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_mf2", "BOT", 0, 0);
        String dmId = (String) directRooms.openDirectRoom("u_owner", "bot_mf2").getBody().get("roomId");

        String topicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "活跃话题", "memberIds", List.of("u_other", "bot_mf2"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");
        String dissolvedTopicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "已删话题", "memberIds", List.of("bot_mf2"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");
        topics.delete(dissolvedTopicId, humanReq("u_owner"));

        // 1. Malformed input -> 400 INVALID_ARGUMENT; invalid path -> 400 WORKSPACE_PATH_INVALID.
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", 123)), humanReq("u_owner")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.createObjectNode(), humanReq("u_owner")));
        assertProblem(400, "WORKSPACE_PATH_INVALID", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/bad\u0085path")), humanReq("u_owner")));

        // 2. Unified 404 ROOM_FORBIDDEN across nonexistent topic, dissolved topic, non-topic rooms, and non-members.
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace("r_nonexistent_topic", "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(dissolvedTopicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(groupId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(dmId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_owner")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_outsider")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/ok")), humanReq("u_unjoined")));

        // 3. Active topic member who is NOT bot owner still returns 403 TOPIC_PERMISSION_DENIED.
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/evil")), humanReq("u_other")));

        // 4. Resolved workspace-only patch preserves existing frameworkId/modelId/config_generation untouched.
        var cfgPut = roomBotConfigs.put(topicId, "bot_mf2",
                json.valueToTree(fields("frameworkId", "codex", "modelId", "gpt-5")), humanReq("u_owner"));
        assertThat(cfgPut.get("configGeneration")).isEqualTo("2");
        assertThat(cfgPut.get("workspaceGeneration")).isEqualTo("1");

        var wsPut1 = topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "  /ws/resolved-a  ")), humanReq("u_owner"));
        assertThat(wsPut1.get("customCwd")).isEqualTo("/ws/resolved-a");
        assertThat(wsPut1.get("workspaceGeneration")).isEqualTo("2");

        var wsClear = topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "")), humanReq("u_owner"));
        assertThat(wsClear.get("customCwd")).isNull();
        assertThat(wsClear.get("workspaceGeneration")).isEqualTo("3");

        var row = db.queryForMap("SELECT * FROM room_bot_config WHERE room_id=? AND bot_id='bot_mf2'", topicId);
        assertThat(row.get("framework_id")).isEqualTo("codex");
        assertThat(row.get("model_id")).isEqualTo("gpt-5");
        assertThat(((Number) row.get("config_generation")).longValue()).isEqualTo(2L);
        assertThat(((Number) row.get("workspace_generation")).longValue()).isEqualTo(3L);

        // 5. Parent-dissolved topic also unifies on 404 ROOM_FORBIDDEN.
        groups.dissolve(groupId, humanReq("u_owner"));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.updateBotWorkspace(topicId, "bot_mf2",
                json.valueToTree(fields("customCwd", "/ws/after-dissolve")), humanReq("u_owner")));
    }

    // ---- helpers ----

    @SuppressWarnings("unchecked")
    private Map<String, Object> sendAndCaptureTrigger(String roomId, String senderId, String text, List<String> mentions) {
        clearInvocations(routes);
        var resp = sendHumanText(roomId, senderId, text, mentions);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);
        var body = (Map<String, Object>) resp.getBody();
        JsonNode msgNode = json.valueToTree(body.get("message"));
        botTasks.triggers("ev_" + UUID.randomUUID(), msgNode, new HashMap<>());
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(routes).deliverHost(anyString(), eq("h_1"), eq("ce_h1"), eq("bot.trigger"), captor.capture(), anyMap());
        return (Map<String, Object>) captor.getValue();
    }

    private org.springframework.http.ResponseEntity<?> sendHumanText(String roomId, String actorId, String text,
                                                                     List<String> mentions) {
        var payload = fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", currentEpoch(roomId, actorId),
                "kind", "TEXT",
                "body", fields("text", text));
        if (mentions != null) payload.put("mentions", mentions);
        return directRooms.send(roomId, json.valueToTree(payload), humanReq(actorId));
    }

    private String currentEpoch(String roomId, String userId) {
        var rows = db.queryForList("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                String.class, roomId, userId);
        return rows.isEmpty() ? "1" : rows.getFirst();
    }

    private MockHttpServletRequest humanReq(String userId) {
        var req = new MockHttpServletRequest();
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_" + userId, userId, "WINDOWS", Instant.MAX, Map.of()));
        return req;
    }

    private void seedHuman(String id, String displayName) {
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'HUMAN','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, id, displayName);
    }

    private void seedHostAndBot(String hostId, String ownerId, String botId, String displayName,
                                String sharePolicy, String frameworkId, String modelId, String reasoningEffort) {
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,enabled,created_at,updated_at)
                VALUES (?,?,?,'hash',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """, hostId, ownerId, "Host " + hostId);
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, botId, displayName);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,model_id,reasoning_effort,enabled,share_policy,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,1,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, hostId, ownerId, displayName, frameworkId, modelId, reasoningEffort, sharePolicy);
    }

    private String seedGroup(String id, String name, String ownerId) {
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,membership_version,created_at,updated_at)
                VALUES (?,'GROUP',?,?,0,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, name, ownerId);
        addRoomMember(id, ownerId, "OWNER", 0, 0);
        return id;
    }

    private void addRoomMember(String roomId, String userId, String role, long joinAfter, long readSeq) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,read_seq,joined_at,updated_at)
                VALUES (?,?,?,1,1,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, userId, role, joinAfter, readSeq);
    }

    private void seedFriendship(String a, String b) {
        var pair = ContactsController.Pair.of(a, b);
        db.update("""
                INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, pair.low(), pair.high(), a);
    }

    private void insertNotification(String id, String recipientId, String kind, String subjectId,
                                    String actorId, String roomId, String status, Instant createdAt) {
        Timestamp ts = Timestamp.from(createdAt);
        db.update("""
                INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,room_id,status,version,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,1,?,?)
                """, id, recipientId, kind, subjectId, actorId, roomId, status, ts, ts);
    }

    private static String replaceDatabaseName(String jdbcUrl, String newDbName) {
        int queryIdx = jdbcUrl.indexOf('?');
        String base = queryIdx >= 0 ? jdbcUrl.substring(0, queryIdx) : jdbcUrl;
        String query = queryIdx >= 0 ? jdbcUrl.substring(queryIdx) : "";
        int lastSlash = base.lastIndexOf('/');
        return base.substring(0, lastSlash + 1) + newDbName + query;
    }

    private static void injectField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
