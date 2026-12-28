package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.huaaichat.ws.HostIdentity;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * #636 Isolated MySQL 5.7.41 dual-transaction integration test:
 * 1) Two independent MySQL transactions concurrently holding S locks (Hosts.routeForShare / Hosts.lockHostsForShare)
 *    on the same bot_host row proceed simultaneously without blocking each other.
 * 2) While transaction A holds an S lock on bot_host, real Hosts.authorizeConnection (X lock via route(hostId, true))
 *    in transaction B deterministically blocks in InnoDB (verified via information_schema.INNODB_LOCK_WAITS / INNODB_LOCKS)
 *    until transaction A commits, then advances active_connection_epoch; a subsequent stale receipt() carrying the old epoch
 *    is rejected by the DB S-lock handover fence even when Redis routes.isCurrentHost() still permits the old epoch.
 * 3) BotTasks.expire() uses covering index idx_task_handover_expire and expires PENDING_HANDOVER tasks belonging to
 *    disabled and deleted hosts without locking bot_host or bot.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
class HostSharedLockAndFencingDatabaseTest {
    private final ObjectMapper json = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTemplate db;
    private DataSourceTransactionManager txManager;

    @BeforeAll
    void initDb() {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(System.getenv("V2_M2_DISPOSABLE_JDBC_URL"));
        cfg.setUsername(System.getenv("V2_M2_DISPOSABLE_JDBC_USER"));
        cfg.setPassword(System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD"));
        cfg.setMaximumPoolSize(6);
        dataSource = new HikariDataSource(cfg);
        db = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
    }

    @AfterAll
    void tearDownDb() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void twoConcurrentTransactionsAcquireHostShareLocksWithoutBlockingEachOther() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String ownerId = "u_s_" + tag;
        String hostId = "h_s_" + tag;
        seedOwnerAndHost(ownerId, hostId, "ce_shared_1", 1, false);

        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var hosts = new Hosts(db, mock(HumanSession.class), mock(RealtimeRouter.class),
                mock(ApplicationEventPublisher.class), outbox);

        var txAHoldsShare = new CountDownLatch(1);
        var txBHoldsShare = new CountDownLatch(1);
        var releaseBoth = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> txA = pool.submit(() -> readCommittedTx().execute(status -> {
                Map<String, Object> row = hosts.routeForShare(hostId);
                Hosts.lockHostsForShare(db, List.of(hostId));
                txAHoldsShare.countDown();
                awaitLatch(releaseBoth, "releaseBoth in txA");
                return row;
            }));

            assertThat(txAHoldsShare.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Map<String, Object>> txB = pool.submit(() -> readCommittedTx().execute(status -> {
                Map<String, Object> row = hosts.routeForShare(hostId);
                Hosts.lockHostsForShare(db, List.of(hostId));
                txBHoldsShare.countDown();
                awaitLatch(releaseBoth, "releaseBoth in txB");
                return row;
            }));

            // Deterministic proof: txB acquired BOTH routeForShare and lockHostsForShare while txA still holds its S lock!
            assertThat(txBHoldsShare.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(txA.isDone()).isFalse();

            releaseBoth.countDown();
            Map<String, Object> rowA = txA.get(5, TimeUnit.SECONDS);
            Map<String, Object> rowB = txB.get(5, TimeUnit.SECONDS);
            assertThat(Hosts.isActiveConnection(rowA, "ce_shared_1")).isTrue();
            assertThat(Hosts.isActiveConnection(rowB, "ce_shared_1")).isTrue();
        } finally {
            releaseBoth.countDown();
            pool.shutdownNow();
            cleanupHostFixture(hostId, ownerId, null, null, null);
        }
    }

    @Test
    void hostShareLockBlocksRealAuthorizeConnectionExclusiveLockUntilCommitThenFencesStaleReceipt() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String ownerId = "u_x_" + tag;
        String hostId = "h_x_" + tag;
        String sessionId = "hs_x_" + tag;
        String botId = "bot_x_" + tag;
        String roomId = "r_x_" + tag;
        String deliveryId = "del_x_" + tag;
        String oldEpoch = "ce_old_" + tag;
        String newEpoch = "ce_new_" + tag;

        seedOwnerAndHost(ownerId, hostId, oldEpoch, 1, false);
        db.update("""
                INSERT INTO login_session(id,account_id,token_hash,client_type,expires_at,created_at,last_seen_at)
                VALUES (?,?,'tok_hash','HOST',UTC_TIMESTAMP(3)+INTERVAL 1 DAY,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, sessionId, hostId);
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, botId, "Bot " + tag);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,enabled,share_policy,created_at,updated_at)
                VALUES (?,?,?,?,'codex',1,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, hostId, ownerId, "Bot " + tag);
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,created_at,updated_at)
                VALUES (?,'GROUP','636 Fence Room',?,5,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, ownerId);
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,joined_at,updated_at)
                VALUES (?,?,'OWNER',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                       (?,?,'BOT',1,1,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, ownerId, roomId, botId);
        db.update("""
                INSERT INTO bot_task(delivery_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                  chain_id,root_trigger_user_id,hop_count,trigger_member_epoch,target_bot_id,target_member_epoch,
                  expected_connection_epoch,handover_deadline,state,created_at,updated_at)
                VALUES (?,?,?,?,5,?,?,?,0,1,?,1,?,UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,'PENDING_HANDOVER',
                  UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, deliveryId, hostId, roomId, "m_" + tag, ownerId, deliveryId, ownerId, botId, oldEpoch);

        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var hosts = new Hosts(db, mock(HumanSession.class), routes, mock(ApplicationEventPublisher.class), outbox);
        var tasks = new BotTasks(db, routes, mock(HumanSession.class), hosts, outbox, mock(StringRedisTemplate.class),
                mock(MessageWindow.class), new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        var txAHoldsShare = new CountDownLatch(1);
        var releaseTxA = new CountDownLatch(1);
        var txBStarted = new CountDownLatch(1);
        var txBCompleted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Transaction A holds S lock on bot_host via real Hosts.routeForShare.
            Future<Map<String, Object>> txA = pool.submit(() -> readCommittedTx().execute(status -> {
                Map<String, Object> row = hosts.routeForShare(hostId);
                txAHoldsShare.countDown();
                awaitLatch(releaseTxA, "releaseTxA");
                return row;
            }));
            assertThat(txAHoldsShare.await(5, TimeUnit.SECONDS)).isTrue();

            // Transaction B runs real Hosts.authorizeConnection (which executes route(hostId, true) FOR UPDATE X lock).
            Future<Map<String, Object>> txB = pool.submit(() -> readCommittedTx().execute(status -> {
                txBStarted.countDown();
                Map<String, Object> auth = hosts.authorizeConnection(hostId, sessionId, newEpoch);
                txBCompleted.countDown();
                return auth;
            }));
            assertThat(txBStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Deterministic InnoDB lock-wait observation on real MySQL 5.7.41:
            // confirm txB's X lock request on bot_host is genuinely blocked by txA's S lock!
            boolean observedSxWait = waitForCondition(5_000L, () -> {
                Integer waits = db.queryForObject("""
                        SELECT COUNT(*)
                        FROM information_schema.INNODB_LOCK_WAITS w
                        JOIN information_schema.INNODB_LOCKS req ON req.lock_id = w.requested_lock_id
                        JOIN information_schema.INNODB_LOCKS blk ON blk.lock_id = w.blocking_lock_id
                        WHERE req.lock_table LIKE '%bot_host%'
                          AND req.lock_mode = 'X'
                          AND blk.lock_mode = 'S'
                        """, Integer.class);
                return waits != null && waits > 0;
            });
            assertThat(observedSxWait).as("authorizeConnection X lock must block on active routeForShare S lock").isTrue();
            assertThat(txBCompleted.getCount()).isEqualTo(1L);

            // Commit txA -> txB unblocks immediately and advances active_connection_epoch to newEpoch!
            releaseTxA.countDown();
            assertThat(txBCompleted.await(5, TimeUnit.SECONDS)).isTrue();

            Map<String, Object> rowA = txA.get(5, TimeUnit.SECONDS);
            Map<String, Object> authResult = txB.get(5, TimeUnit.SECONDS);
            assertThat(rowA.get("active_connection_epoch")).isEqualTo(oldEpoch);
            assertThat(authResult.get("valid")).isEqualTo(true);
            assertThat(db.queryForObject("SELECT active_connection_epoch FROM bot_host WHERE host_id=?",
                    String.class, hostId)).isEqualTo(newEpoch);

            // Simulate cross-process handover window: Redis hconn STILL permits oldEpoch (isCurrentHost == true),
            // yet real BotTasks.receipt() MUST reject via DB S-lock active_connection_epoch fence!
            when(routes.isCurrentHost(hostId, oldEpoch)).thenReturn(true);
            Map<String, Object> staleAck = tasks.receipt(
                    new HostIdentity(hostId, sessionId, oldEpoch),
                    json.valueToTree(fields("deliveryId", deliveryId, "botId", botId)));
            assertThat(staleAck.get("status")).isEqualTo("NOT_FOUND");
            assertThat(staleAck.get("runId")).isNull();

            Map<String, Object> taskAfter = db.queryForMap(
                    "SELECT state,run_id FROM bot_task WHERE delivery_id=?", deliveryId);
            assertThat(taskAfter.get("state")).isEqualTo("PENDING_HANDOVER");
            assertThat(taskAfter.get("run_id")).isNull();
        } finally {
            releaseTxA.countDown();
            pool.shutdownNow();
            cleanupHostFixture(hostId, ownerId, botId, roomId, deliveryId);
        }
    }

    @Test
    void expireExpiresDisabledAndDeletedHostPendingHandoverTasksViaCoveringIndex() {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String ownerId = "u_e_" + tag;
        String disabledHost = "h_ed_" + tag;
        String deletedHost = "h_ex_" + tag;
        String botDisabled = "bot_ed_" + tag;
        String botDeleted = "bot_ex_" + tag;
        String roomId = "r_e_" + tag;
        String delDisabled = "del_ed_" + tag;
        String delDeleted = "del_ex_" + tag;

        seedOwnerAndHost(ownerId, disabledHost, null, 0, false);
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,enabled,deleted_at,created_at,updated_at)
                VALUES (?,?,'Deleted Host','hash',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, deletedHost, ownerId);
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                       (?,?,?,'BOT','DISABLED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botDisabled, botDisabled, "Bot Disabled", botDeleted, botDeleted, "Bot Deleted");
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,enabled,share_policy,created_at,updated_at)
                VALUES (?,?,?,'Bot Disabled','codex',1,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                       (?,?,?,'Bot Deleted','codex',0,'PUBLIC',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botDisabled, disabledHost, ownerId, botDeleted, deletedHost, ownerId);
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,created_at,updated_at)
                VALUES (?,'GROUP','636 Expire Room',?,5,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, ownerId);
        db.update("""
                INSERT INTO bot_task(delivery_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                  chain_id,root_trigger_user_id,hop_count,trigger_member_epoch,target_bot_id,target_member_epoch,
                  expected_connection_epoch,handover_deadline,state,created_at,updated_at)
                VALUES (?,?,?,?,'3',?,?,?,0,1,?,1,'ce_1',UTC_TIMESTAMP(3)-INTERVAL 5 SECOND,'PENDING_HANDOVER',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
                       (?,?,?,?,'4',?,?,?,0,1,?,1,'ce_2',UTC_TIMESTAMP(3)-INTERVAL 5 SECOND,'PENDING_HANDOVER',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """,
                delDisabled, disabledHost, roomId, "m_ed_" + tag, ownerId, delDisabled, ownerId, botDisabled,
                delDeleted, deletedHost, roomId, "m_ex_" + tag, ownerId, delDeleted, ownerId, botDeleted);

        try {
            var explain = db.queryForList("""
                    EXPLAIN SELECT delivery_id FROM bot_task
                    WHERE state='PENDING_HANDOVER' AND handover_deadline<UTC_TIMESTAMP(3)
                    ORDER BY handover_deadline LIMIT 1024
                    """);
            assertThat(explain).isNotEmpty();
            assertThat(String.valueOf(explain.getFirst().get("possible_keys"))).contains("idx_task_handover_expire");
            assertThat(String.valueOf(explain.getFirst().get("Extra"))).contains("Using index");

            var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
            var tasks = new BotTasks(db, mock(RealtimeRouter.class), mock(HumanSession.class),
                    mock(Hosts.class), outbox, mock(StringRedisTemplate.class), mock(MessageWindow.class),
                    new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
            ReflectionTestUtils.setField(tasks, "transactions", txManager);

            tasks.expire();

            assertThat(db.queryForObject("SELECT state FROM bot_task WHERE delivery_id=?", String.class, delDisabled))
                    .isEqualTo("DELIVERY_EXPIRED");
            assertThat(db.queryForObject("SELECT state FROM bot_task WHERE delivery_id=?", String.class, delDeleted))
                    .isEqualTo("DELIVERY_EXPIRED");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE sharding_key=?", Integer.class, roomId))
                    .isEqualTo(2);
        } finally {
            db.update("DELETE FROM outbox_event WHERE sharding_key=?", roomId);
            db.update("DELETE FROM bot_task WHERE delivery_id IN (?,?)", delDisabled, delDeleted);
            db.update("DELETE FROM room WHERE id=?", roomId);
            db.update("DELETE FROM bot WHERE bot_id IN (?,?)", botDisabled, botDeleted);
            db.update("DELETE FROM bot_host WHERE host_id IN (?,?)", disabledHost, deletedHost);
            db.update("DELETE FROM account WHERE id IN (?,?,?)", ownerId, botDisabled, botDeleted);
        }
    }

    private TransactionTemplate readCommittedTx() {
        var tx = new TransactionTemplate(txManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx;
    }

    private void seedOwnerAndHost(String ownerId, String hostId, String activeEpoch, int enabled, boolean deleted) {
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'HUMAN','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, ownerId, ownerId, "Owner " + ownerId);
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,active_connection_epoch,enabled,deleted_at,created_at,updated_at)
                VALUES (?,?,'636 Host','hash',?,?,IF(?,UTC_TIMESTAMP(3),NULL),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, hostId, ownerId, activeEpoch, enabled, deleted);
    }

    private void cleanupHostFixture(String hostId, String ownerId, String botId, String roomId, String deliveryId) {
        if (roomId != null) {
            db.update("DELETE FROM outbox_event WHERE sharding_key=?", roomId);
        }
        if (deliveryId != null) {
            db.update("DELETE FROM bot_task WHERE delivery_id=?", deliveryId);
        }
        if (roomId != null) {
            db.update("DELETE FROM room_member WHERE room_id=?", roomId);
            db.update("DELETE FROM room WHERE id=?", roomId);
        }
        if (botId != null) {
            db.update("DELETE FROM bot WHERE bot_id=?", botId);
        }
        db.update("DELETE FROM login_session WHERE account_id=?", hostId);
        db.update("DELETE FROM bot_host WHERE host_id=?", hostId);
        if (botId != null) {
            db.update("DELETE FROM account WHERE id=?", botId);
        }
        db.update("DELETE FROM account WHERE id=?", ownerId);
    }

    private static void awaitLatch(CountDownLatch latch, String label) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for " + label);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for " + label, interrupted);
        }
    }

    private static boolean waitForCondition(long timeoutMs, Callable<Boolean> check) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(check.call())) {
                return true;
            }
            Thread.sleep(20);
        }
        return Boolean.TRUE.equals(check.call());
    }
}
