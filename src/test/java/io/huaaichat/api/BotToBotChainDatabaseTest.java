package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.huaaichat.attachment.ObjectStoragePort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Isolated MySQL 5.7.41 integration verification for #629:
 * 1) Pre-V8 legacy rows survive Flyway V8 migration with exact 4 columns, 2 indexes, and 3 bot_chain seeds.
 * 2) Same-turn multi-message archive regression (Option A ruling on aichatoverview#629):
 *    single RUNNING run_a proactively sends msg1 (@bot_b) and msg2 (@bot_c), rejects duplicate @bot_b
 *    with 403 BOT_DUPLICATE_MENTION_IN_TURN, then completes passive finish (msg3). All 3 distinct messageIds
 *    archive cleanly into chat_message and remain readable, while finish replay is idempotent and uk_msg_source_run
 *    continues guarding against duplicate terminal reply archiving.
 * 3) Real MySQL 5.7.41 uk_task_source_run_target concurrency fallback & 30-min sliding window (in-window block
 *    vs out-of-window auto-release + EXPLAIN index check).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BotToBotChainDatabaseTest {
    private final ObjectMapper json = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTemplate db;
    private PlatformTransactionManager txManager;

    @BeforeAll
    void initDb() {
        String url = System.getenv("AICHAT_TEST_MYSQL_URL");
        String user = System.getenv("AICHAT_TEST_MYSQL_USER");
        String pass = System.getenv("AICHAT_TEST_MYSQL_PASSWORD");
        assumeTrue(url != null && !url.isBlank(), "Requires isolated AICHAT_TEST_MYSQL_URL");

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user != null ? user : "root");
        cfg.setPassword(pass != null ? pass : "root");
        cfg.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(cfg);
        db = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);

        // Migrate V1..V7 first, seed pre-V8 legacy bot_task row, then apply V8 to prove zero-backfill upgrade safety!
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .target("7").load().migrate();

        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES ('u_legacy','u_legacy','Legacy Human','HUMAN','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                       ('bot_legacy','bot_legacy','Legacy Bot','BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """);
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,enabled,created_at,updated_at)
                VALUES ('h_legacy','u_legacy','Legacy Host','hash',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,enabled,share_policy,created_at,updated_at)
                VALUES ('bot_legacy','h_legacy','u_legacy','Legacy Bot','claude',1,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """);
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,created_at,updated_at)
                VALUES ('r_legacy','GROUP','Legacy Group','u_legacy',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """);
        db.update("""
                INSERT IGNORE INTO bot_task(delivery_id,run_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                  trigger_member_epoch,target_bot_id,target_member_epoch,state,created_at,updated_at)
                VALUES ('del_pre_v8','run_pre_v8','h_legacy','r_legacy','m_pre_v8',1,'u_legacy',1,'bot_legacy',1,
                  'COMPLETED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);

        // Now apply V8 on top of existing V7 schema + pre-V8 legacy data!
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
    }

    @AfterAll
    void tearDownDb() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @BeforeEach
    void resetTestFixtures() {
        db.update("DELETE FROM bot_task WHERE room_id='r_629'");
        db.update("DELETE FROM chat_message WHERE room_id='r_629'");
        db.update("DELETE FROM room_member WHERE room_id='r_629'");
        db.update("DELETE FROM room WHERE id='r_629'");
        db.update("DELETE FROM bot WHERE bot_id IN ('bot_a','bot_b','bot_c')");
        db.update("DELETE FROM bot_host WHERE host_id IN ('h_629')");
        db.update("DELETE FROM account WHERE id IN ('u_root','bot_a','bot_b','bot_c')");
        db.update("UPDATE system_config SET config_value='5' WHERE config_key='bot.chain.max_hops'");
        db.update("UPDATE system_config SET config_value='10' WHERE config_key='bot.chain.max_tasks'");
        db.update("UPDATE system_config SET config_value='1800' WHERE config_key='bot.chain.window_seconds'");
    }

    @Test
    void v8SchemaLegacyCompatibilityIndexesAndConfigSeedsVerifiedOnMysql5741() {
        // 1. Legacy pre-V8 row survived with NULL chain_id/root_trigger_user_id/source_run_id and default hop_count=0.
        var legacy = db.queryForMap(
                "SELECT chain_id,root_trigger_user_id,source_run_id,hop_count FROM bot_task WHERE delivery_id='del_pre_v8'");
        assertThat(legacy.get("chain_id")).isNull();
        assertThat(legacy.get("root_trigger_user_id")).isNull();
        assertThat(legacy.get("source_run_id")).isNull();
        assertThat(((Number) legacy.get("hop_count")).intValue()).isEqualTo(0);

        // 2. Verify exact indexes on bot_task and untouched uk_msg_source_run on chat_message.
        var taskIndexes = db.queryForList("""
                SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS cols
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'bot_task'
                  AND INDEX_NAME IN ('uk_task_source_run_target', 'idx_task_chain_created')
                GROUP BY INDEX_NAME, NON_UNIQUE
                """);
        assertThat(taskIndexes).hasSize(2);
        Map<String, Map<String, Object>> byName = new HashMap<>();
        for (var idx : taskIndexes) {
            byName.put(idx.get("INDEX_NAME").toString(), idx);
        }
        assertThat(((Number) byName.get("uk_task_source_run_target").get("NON_UNIQUE")).intValue()).isEqualTo(0);
        assertThat(byName.get("uk_task_source_run_target").get("cols")).isEqualTo("source_run_id,target_bot_id");
        assertThat(((Number) byName.get("idx_task_chain_created").get("NON_UNIQUE")).intValue()).isEqualTo(1);
        assertThat(byName.get("idx_task_chain_created").get("cols")).isEqualTo("chain_id,created_at,source_run_id,hop_count");

        var msgIdx = db.queryForList("""
                SELECT INDEX_NAME, NON_UNIQUE FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'chat_message' AND INDEX_NAME = 'uk_msg_source_run'
                """);
        assertThat(msgIdx).hasSize(1);
        assertThat(((Number) msgIdx.getFirst().get("NON_UNIQUE")).intValue()).isEqualTo(0);

        // 3. Verify 3 bot_chain seeds via real SystemConfigStore (without Redis).
        var store = new SystemConfigStore(db, null, json);
        assertThat(store.botChainLimits()).isEqualTo(new SystemConfigStore.BotChainLimits(5, 10, 1800));
    }

    @Test
    void sameTurnMultipleProactiveMentionsAndFinishAllArchiveReadBackAndEnforceDedupAndSlidingWindow() throws Exception {
        seedGroupScenario();

        var hosts = mock(Hosts.class);
        var hostSession = new Hosts.Session("hs_629", "h_629");
        when(hosts.require(any())).thenReturn(hostSession);
        when(hosts.byId("hs_629")).thenReturn(hostSession);
        when(hosts.route(eq("h_629"), anyBoolean())).thenReturn(
                fields("host_id", "h_629", "enabled", 1, "deleted_at", null, "active_connection_epoch", "ep_1"));
        when(hosts.routeForShare("h_629")).thenReturn(
                fields("host_id", "h_629", "enabled", 1, "deleted_at", null, "active_connection_epoch", "ep_1"));

        var routes = mock(RealtimeRouter.class);
        when(routes.hostRoute("h_629")).thenReturn(json.valueToTree(fields("connectionEpoch", "ep_1")));

        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var window = mock(MessageWindow.class);
        var capturedStages = new ArrayList<Map<String, Object>>();
        doAnswer(inv -> {
            capturedStages.add(fields(
                    "roomId", inv.getArgument(0),
                    "seq", inv.getArgument(1),
                    "message", inv.getArgument(2),
                    "sourceRunId", inv.getArgument(3),
                    "hasTasks", inv.getArgument(4)));
            return null;
        }).when(window).stage(anyString(), any(BigInteger.class), anyMap(), any(), anyBoolean());

        var seqCounter = new java.util.concurrent.atomic.AtomicLong(10L);
        var roomSequence = mock(RoomSequence.class);
        when(roomSequence.nextSeq("r_629")).thenAnswer(inv -> BigInteger.valueOf(seqCounter.incrementAndGet()));
        when(roomSequence.effectiveLastSeq(eq("r_629"), any())).thenAnswer(inv -> BigInteger.valueOf(seqCounter.get()));

        var configStore = new SystemConfigStore(db, null, json);
        var sessions = mock(HumanSession.class);
        var attachmentService = new AttachmentService(db, mock(ObjectStoragePort.class), "259200", 900, 90);
        var messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        var botTasks = new BotTasks(db, routes, sessions, hosts, outbox, mock(StringRedisTemplate.class), window,
                new BotPolicy("ALL"), mock(RoomMembersCache.class), roomSequence, messageSender, true);
        org.springframework.test.util.ReflectionTestUtils.setField(botTasks, "transactions", txManager);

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
        var controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, new BotPolicy("ALL"), roomSequence,
                messageSender, txManager, botTasks, configStore);

        var req = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_a/rooms/r_629/messages");

        // 1. Same RUNNING run_a proactively mentions @bot_b -> 201 (archive sourceRunId=null, hasTasks=true).
        var respB = controller.sendMessage("bot_a", "r_629",
                json.valueToTree(fields("text", "@BotB 第一条主动协作", "mentions", List.of("bot_b"), "sourceRunId", "run_a")), req);
        assertThat(respB.getStatusCode().value()).isEqualTo(201);
        String msgIdB = (String) respB.getBody().get("messageId");

        // 2. Same RUNNING run_a proactively mentions @bot_c -> 201 (archive sourceRunId=null, hasTasks=true).
        var respC = controller.sendMessage("bot_a", "r_629",
                json.valueToTree(fields("text", "@BotC 第二条主动协作", "mentions", List.of("bot_c"), "sourceRunId", "run_a")), req);
        assertThat(respC.getStatusCode().value()).isEqualTo(201);
        String msgIdC = (String) respC.getBody().get("messageId");

        // 3. Same RUNNING run_a tries duplicate @bot_b -> rejected 403 BOT_DUPLICATE_MENTION_IN_TURN.
        assertThatThrownBy(() -> controller.sendMessage("bot_a", "r_629",
                json.valueToTree(fields("text", "@BotB 重复", "mentions", List.of("bot_b"), "sourceRunId", "run_a")), req))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("BOT_DUPLICATE_MENTION_IN_TURN");
                });

        // 4. Verify real MySQL uk_task_source_run_target concurrency fallback directly via BotTasks.enqueue():
        assertThatThrownBy(() -> botTasks.enqueue("r_629", "bot_a", BigInteger.ONE, "m_race", BigInteger.valueOf(99),
                List.of("bot_b"), null, null, Timestamp.from(Instant.now()),
                new BotTasks.ChainContext("del_root", "u_root", "run_a", 1)))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("BOT_DUPLICATE_MENTION_IN_TURN");
                });

        // Verify the two downstream bot_task rows carry real source_run_id='run_a', chain_id='del_root', root='u_root', hop=1.
        var downstreamTasks = db.queryForList("""
                SELECT target_bot_id, chain_id, root_trigger_user_id, source_run_id, hop_count
                FROM bot_task WHERE source_run_id='run_a' ORDER BY target_bot_id
                """);
        assertThat(downstreamTasks).hasSize(2);
        assertThat(downstreamTasks).extracting(r -> r.get("target_bot_id")).containsExactly("bot_b", "bot_c");
        for (var row : downstreamTasks) {
            assertThat(row.get("chain_id")).isEqualTo("del_root");
            assertThat(row.get("root_trigger_user_id")).isEqualTo("u_root");
            assertThat(row.get("source_run_id")).isEqualTo("run_a");
            assertThat(((Number) row.get("hop_count")).intValue()).isEqualTo(1);
        }

        // 5. Same run_a finishes passively via BotTasks.finish(COMPLETED) -> produces msg3 with real sourceRunId='run_a'.
        var finishReq = new MockHttpServletRequest("POST", "/api/v2/host/runs/run_a/result");
        var finishResp = botTasks.result("run_a", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "已完成两项协作指派")))), finishReq);
        assertThat(finishResp.get("state")).isEqualTo("COMPLETED");
        String msgIdFinish = (String) finishResp.get("replyMessageId");
        assertThat(Set.of(msgIdB, msgIdC, msgIdFinish)).hasSize(3);

        // 6. Archive ALL 3 staged messages via real MessageArchiveConsumer into MySQL 5.7.41 chat_message!
        assertThat(capturedStages).hasSize(3);
        assertThat(capturedStages.get(0).get("sourceRunId")).isNull();
        assertThat(capturedStages.get(0).get("hasTasks")).isEqualTo(true);
        assertThat(capturedStages.get(1).get("sourceRunId")).isNull();
        assertThat(capturedStages.get(1).get("hasTasks")).isEqualTo(true);
        assertThat(capturedStages.get(2).get("sourceRunId")).isEqualTo("run_a");
        assertThat(capturedStages.get(2).get("hasTasks")).isEqualTo(false);

        var archive = new MessageArchiveConsumer(db, txManager, outbox, null, "events", "archive", 30_000L, 500, "pod-1");
        for (var staged : capturedStages) {
            archive.enqueue(json.valueToTree(fields(
                    "eventId", "ev_" + staged.get("seq"),
                    "roomId", staged.get("roomId"),
                    "sourceRunId", staged.get("sourceRunId"),
                    "deliverUntil", System.currentTimeMillis() + 60_000,
                    "message", staged.get("message"))));
        }
        assertThat(archive.flushBufferedAndCommit()).isEqualTo(3);

        // Read back all 3 distinct messageIds from chat_message!
        var archivedB = db.queryForMap("SELECT id,source_run_id,mentions_json FROM chat_message WHERE id=?", msgIdB);
        var archivedC = db.queryForMap("SELECT id,source_run_id,mentions_json FROM chat_message WHERE id=?", msgIdC);
        var archivedFinish = db.queryForMap("SELECT id,source_run_id,mentions_json FROM chat_message WHERE id=?", msgIdFinish);
        assertThat(archivedB.get("source_run_id")).isNull();
        assertThat(archivedB.get("mentions_json").toString()).contains("bot_b");
        assertThat(archivedC.get("source_run_id")).isNull();
        assertThat(archivedC.get("mentions_json").toString()).contains("bot_c");
        assertThat(archivedFinish.get("source_run_id")).isEqualTo("run_a");
        assertThat(archivedFinish.get("mentions_json").toString()).isEqualTo("[]");

        // 7. Terminal finish replay is idempotent (same replyMessageId, no 4th message) AND uk_msg_source_run still prevents duplicate terminal archive!
        var replayFinish = botTasks.result("run_a", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "已完成两项协作指派")))), finishReq);
        assertThat(replayFinish.get("replyMessageId")).isEqualTo(msgIdFinish);
        assertThat(capturedStages).hasSize(3);

        // Forged duplicate terminal archive with same sourceRunId='run_a' is absorbed by uk_msg_source_run without inserting a 4th row.
        @SuppressWarnings("unchecked")
        var forgedMsg = new LinkedHashMap<>((Map<String, Object>) capturedStages.get(2).get("message"));
        forgedMsg.put("messageId", "m_forged_dup");
        forgedMsg.put("seq", "999");
        archive.enqueue(json.valueToTree(fields(
                "eventId", "ev_forged",
                "roomId", "r_629",
                "sourceRunId", "run_a",
                "deliverUntil", System.currentTimeMillis() + 60_000,
                "message", forgedMsg)));
        archive.flushBufferedAndCommit();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM chat_message WHERE room_id='r_629'", Integer.class)).isEqualTo(3);

        // 8. Real MySQL 5.7.41 sliding window check (in-window block vs out-of-window auto-release + EXPLAIN check).
        // Set bot_b's task to RUNNING (hop_count=1) and set max_hops=1:
        db.update("UPDATE bot_task SET run_id='run_b', state='RUNNING' WHERE source_run_id='run_a' AND target_bot_id='bot_b'");
        db.update("UPDATE system_config SET config_value='1' WHERE config_key='bot.chain.max_hops'");

        // Within 30-min window: bot_b -> bot_a is windowHop=(2-1)+1=2 > 1 -> 403 BOT_CHAIN_LIMIT_EXCEEDED!
        assertThatThrownBy(() -> controller.sendMessage("bot_b", "r_629",
                json.valueToTree(fields("text", "@BotA 2nd hop", "mentions", List.of("bot_a"), "sourceRunId", "run_b")), req))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("BOT_CHAIN_LIMIT_EXCEEDED");
                    assertThat(ex.detailMessage()).containsIgnoringCase("hop");
                });

        // Backdate all bot-to-bot tasks outside the 1800s window -> windowHop resets to 1 <= 1 -> ALLOWED!
        db.update("UPDATE bot_task SET created_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1900 SECOND) WHERE source_run_id='run_a'");
        var afterWindowResp = controller.sendMessage("bot_b", "r_629",
                json.valueToTree(fields("text", "@BotA after 30m", "mentions", List.of("bot_a"), "sourceRunId", "run_b")), req);
        assertThat(afterWindowResp.getStatusCode().value()).isEqualTo(201);

        // Verify EXPLAIN sees idx_task_chain_created in possible_keys on MySQL 5.7.41.
        var explain = db.queryForList("""
                EXPLAIN SELECT COUNT(*) AS recent_bot_tasks, MIN(hop_count) AS min_recent_hop
                FROM bot_task
                WHERE chain_id = 'del_root'
                  AND created_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1800 SECOND)
                  AND source_run_id IS NOT NULL
                """);
        assertThat(explain).isNotEmpty();
        assertThat(String.valueOf(explain.getFirst().get("possible_keys"))).contains("idx_task_chain_created");
    }

    private void seedGroupScenario() {
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at) VALUES
                  ('u_root','u_root','Root Human','HUMAN','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('bot_a','bot_a','Bot A','BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('bot_b','bot_b','Bot B','BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('bot_c','bot_c','Bot C','BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,active_connection_epoch,enabled,created_at,updated_at)
                VALUES ('h_629','u_root','Host 629','hash','ep_1',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,enabled,share_policy,created_at,updated_at) VALUES
                  ('bot_a','h_629','u_root','Bot A','claude',1,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('bot_b','h_629','u_root','Bot B','claude',1,'PRIVATE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('bot_c','h_629','u_root','Bot C','claude',1,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,created_at,updated_at)
                VALUES ('r_629','GROUP','629 Group','u_root',10,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,joined_at,updated_at) VALUES
                  ('r_629','u_root','OWNER',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('r_629','bot_a','BOT',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('r_629','bot_b','BOT',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                  ('r_629','bot_c','BOT',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        // Seed human-triggered RUNNING root task for bot_a (hop_count=0, source_run_id=NULL).
        db.update("""
                INSERT INTO bot_task(delivery_id,run_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                  chain_id,root_trigger_user_id,source_run_id,hop_count,trigger_member_epoch,
                  target_bot_id,target_member_epoch,state,created_at,updated_at)
                VALUES ('del_root','run_a','h_629','r_629','m_root',10,'u_root',
                  'del_root','u_root',NULL,0,1,'bot_a',1,'RUNNING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
    }
}
