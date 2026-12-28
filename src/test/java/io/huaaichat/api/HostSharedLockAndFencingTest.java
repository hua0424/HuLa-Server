package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import io.huaaichat.ws.HostIdentity;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * #636 Focused offline tests:
 * 1) Hosts.routeForShare (MySQL 5.7 LOCK IN SHARE MODE), isActiveConnection, lockHostsForShare (TreeSet ASC).
 * 2) BotTasks.receipt() & heartbeat() slow path: Layer-1 Redis fast reject outside tx (0 DB/tx),
 *    Layer-2 DB active_connection_epoch fencing under S lock, 0 Redis I/O inside tx, READ_COMMITTED tx boundary.
 * 3) BotTasks.finish() & finishNonTerminal(): session-based reconnect completion via routeForShare + Hosts.enabled.
 * 4) BotTasks.expire(): 0 lockTarget/bot_host/bot locks, covering-index query, conditional UPDATE only emits changed on hit,
 *    disabled/deleted host tasks expire cleanly.
 * 5) DirectRoomsController unified sendTransactional for plain-text DM Bot & group @Bot:
 *    pre-tx policy/receipt/replay/reply validation, 0 validateReplyTarget inside tx, S-lock ASC order,
 *    rollback/policy-flip safely releases PENDING claim.
 * 6) HostBotCapabilityController.commitBotToBotTriggerMessage(): botChainLimits read outside tx,
 *    bot_host LOCK IN SHARE MODE ASC -> bot FOR UPDATE ASC -> bot_task(sourceRunId) FOR UPDATE (no root task lock).
 */
class HostSharedLockAndFencingTest {
    private static final String CLIENT_ID = "33333333-4444-4555-8666-777777777777";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void hostsShareLockHelpersUseMysql57DialectDeduplicateSortAscAndValidateActiveConnection() {
        var db = mock(JdbcTemplate.class);
        var hosts = new Hosts(db, mock(HumanSession.class), mock(RealtimeRouter.class),
                mock(ApplicationEventPublisher.class), new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));

        var expectedRow = fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_live", "route_version", 3L);
        when(db.queryForList(argThat((String sql) -> sql != null
                && sql.contains("FROM bot_host WHERE host_id=? LOCK IN SHARE MODE")
                && !sql.contains("FOR UPDATE")
                && !sql.contains("FOR SHARE")
                && !sql.contains("NOWAIT")
                && !sql.contains("SKIP LOCKED")), eq("h_1")))
                .thenReturn(List.of(expectedRow));

        assertThat(hosts.routeForShare("h_1")).isEqualTo(expectedRow);

        // isActiveConnection single source of truth
        assertThat(Hosts.isActiveConnection(expectedRow, "ce_live")).isTrue();
        assertThat(Hosts.isActiveConnection(expectedRow, "ce_old")).isFalse();
        assertThat(Hosts.isActiveConnection(expectedRow, null)).isFalse();
        assertThat(Hosts.isActiveConnection(fields("enabled", 0, "deleted_at", null, "active_connection_epoch", "ce_live"), "ce_live")).isFalse();
        assertThat(Hosts.isActiveConnection(fields("enabled", 1, "deleted_at", Timestamp.from(Instant.now()), "active_connection_epoch", "ce_live"), "ce_live")).isFalse();
        assertThat(Hosts.isActiveConnection(Map.of(), "ce_live")).isFalse();
        assertThat(Hosts.isActiveConnection(null, "ce_live")).isFalse();

        // lockHostsForShare deduplicates and locks in strictly ascending host_id order
        Hosts.lockHostsForShare(db, List.of());
        Hosts.lockHostsForShare(db, null);
        verify(db, never()).queryForList(eq("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE"), anyString());

        Hosts.lockHostsForShare(db, List.of("h_z", "h_a", "h_m", "h_a"));
        InOrder ordered = inOrder(db);
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_a");
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_m");
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_z");
        verify(db, times(3)).queryForList(eq("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE"), anyString());
    }

    @Test
    void botTasksReceiptUsesReadCommittedTemplateFastRejectsOutsideTxAndFencesInDbWithZeroInTxRedis() throws Exception {
        Method receiptMethod = BotTasks.class.getDeclaredMethod("receipt", HostIdentity.class, JsonNode.class);
        assertThat(receiptMethod.isAnnotationPresent(Transactional.class)).isFalse();

        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var hosts = mock(Hosts.class);
        var redis = mock(StringRedisTemplate.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> {
            TransactionDefinition def = inv.getArgument(0);
            assertThat(def.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
            return new SimpleTransactionStatus();
        });
        var tasks = new BotTasks(db, routes, mock(HumanSession.class), hosts, outbox, redis, mock(MessageWindow.class),
                new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        var ack = json.valueToTree(fields("deliveryId", "del_1", "botId", "bot_1"));

        // 1. Layer-1 fast reject: stale Redis currentHost -> 0 DB queries, 0 DB tx, 0 hosts calls.
        var staleConn = new HostIdentity("h_1", "hs_1", "ce_old");
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(false);
        var rejectedFast = tasks.receipt(staleConn, ack);
        assertThat(rejectedFast.get("status")).isEqualTo("NOT_FOUND");
        verifyNoInteractions(db, txManager, hosts, redis);

        // 2. Layer-2 DB handover fence: Redis still says currentHost=true, DB active_connection_epoch advanced to ce_new ->
        //    findDelivery runs BEFORE tx, routeForShare rejects inside tx, 0 Redis calls inside tx, never locks bot or updates bot_task!
        clearInvocations(routes, db, txManager, hosts);
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(true);
        var pending = pendingTask("del_1", "h_1", "bot_1", "ce_old");
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_1")).thenReturn(List.of(pending));
        when(hosts.routeForShare("h_1")).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_new"));

        var fenced = tasks.receipt(staleConn, ack);
        assertThat(fenced.get("status")).isEqualTo("NOT_FOUND");

        InOrder fenceOrder = inOrder(routes, db, txManager, hosts);
        fenceOrder.verify(routes).isCurrentHost("h_1", "ce_old");
        fenceOrder.verify(db).queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_1");
        fenceOrder.verify(txManager).getTransaction(any());
        fenceOrder.verify(hosts).routeForShare("h_1");
        fenceOrder.verify(txManager).commit(any(TransactionStatus.class));
        // Strictly 1 isCurrentHost call (outside tx) -> ZERO Redis I/O inside tx!
        verify(routes, times(1)).isCurrentHost(anyString(), anyString());
        verify(db, never()).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), anyString());
        verify(db, never()).update(anyString(), any(Object[].class));
        verifyNoInteractions(redis);

        // 3. Valid active connection succeeds with strict pre-tx -> tx order and zero in-tx Redis I/O.
        clearInvocations(routes, db, txManager, hosts);
        var liveConn = new HostIdentity("h_1", "hs_1", "ce_live");
        var livePending = pendingTask("del_live", "h_1", "bot_1", "ce_live");
        var liveQueued = new LinkedHashMap<>(livePending);
        liveQueued.put("state", "QUEUED");
        liveQueued.put("state_version", 2);
        when(routes.isCurrentHost("h_1", "ce_live")).thenReturn(true);
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_live"))
                .thenReturn(List.of(livePending), List.of(liveQueued));
        when(hosts.routeForShare("h_1")).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_live"));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_1"))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1)));
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=? FOR UPDATE", "del_live"))
                .thenReturn(List.of(livePending));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);
        when(db.update(contains("SET run_id=?,state='QUEUED'"), anyString(), eq("del_live"))).thenReturn(1);

        var ok = tasks.receipt(liveConn, json.valueToTree(fields("deliveryId", "del_live", "botId", "bot_1")));
        assertThat(ok.get("status")).isEqualTo("RECEIVED");
        assertThat(ok.get("runId")).isNotNull();

        InOrder okOrder = inOrder(routes, db, txManager, hosts);
        okOrder.verify(routes).isCurrentHost("h_1", "ce_live");
        okOrder.verify(db).queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_live");
        okOrder.verify(txManager).getTransaction(any());
        okOrder.verify(hosts).routeForShare("h_1");
        okOrder.verify(db).queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_1");
        okOrder.verify(db).queryForList("SELECT * FROM bot_task WHERE delivery_id=? FOR UPDATE", "del_live");
        okOrder.verify(db).update(contains("SET run_id=?,state='QUEUED'"), anyString(), eq("del_live"));
        okOrder.verify(txManager).commit(any(TransactionStatus.class));
        verify(routes, times(1)).isCurrentHost(anyString(), anyString());
        verifyNoInteractions(redis);
    }

    @Test
    void botTasksHeartbeatFastRejectsOutsideTxFencesSlowPathInDbWithZeroInTxRedisAndKeepsFinishReconnect() {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var hosts = mock(Hosts.class);
        var redis = mock(StringRedisTemplate.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var tasks = new BotTasks(db, routes, mock(HumanSession.class), hosts, outbox, redis, mock(MessageWindow.class),
                new BotPolicy("ALL"), mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        var hbPayload = json.valueToTree(fields("runId", "run_1", "botId", "bot_1", "state", "RUNNING", "progressSeq", 1));

        // 1. Layer-1 fast reject: !routes.isCurrentHost -> 0 DB queries, 0 tx, 0 Redis HB write.
        var staleConn = new HostIdentity("h_1", "hs_1", "ce_old");
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(false);
        tasks.heartbeat(staleConn, hbPayload);
        verifyNoInteractions(db, txManager, hosts, redis);

        // 2. Slow path (QUEUED -> RUNNING) takeover race: outside tx route(false) saw ce_old,
        //    inside tx routeForShare sees ce_new -> DB fencing rejects, 0 in-tx Redis calls, 0 updates, 0 HB renewal.
        clearInvocations(routes, db, txManager, hosts, redis);
        when(routes.isCurrentHost("h_1", "ce_old")).thenReturn(true);
        var queued = pendingTask("del_1", "h_1", "bot_1", "ce_old");
        queued.put("run_id", "run_1");
        queued.put("state", "QUEUED");
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(queued));
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_old"));
        when(hosts.routeForShare("h_1")).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_new"));

        tasks.heartbeat(staleConn, hbPayload);
        InOrder hbRace = inOrder(routes, txManager, hosts);
        hbRace.verify(routes).isCurrentHost("h_1", "ce_old");
        hbRace.verify(txManager).getTransaction(any());
        hbRace.verify(hosts).routeForShare("h_1");
        hbRace.verify(txManager).commit(any(TransactionStatus.class));
        verify(routes, times(1)).isCurrentHost(anyString(), anyString());
        verify(db, never()).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), anyString());
        verify(db, never()).update(anyString(), any(Object[].class));
        verifyNoInteractions(redis);

        // 3. HTTP finishNonTerminal & finish reconnect completion: active_connection_epoch is null/different after disconnect,
        //    yet valid HTTP session + enabled host succeeds via lockTargetForSession (routeForShare + Hosts.enabled).
        clearInvocations(db, txManager, hosts);
        var session = new Hosts.Session("hs_1", "h_1");
        var req = new MockHttpServletRequest("POST", "/api/v2/host/runs/run_1/result");
        when(hosts.require(req)).thenReturn(session);
        when(hosts.byId("hs_1")).thenReturn(session);
        when(hosts.routeForShare("h_1")).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", null));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_1"))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1)));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(queued));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);
        var unknownState = new LinkedHashMap<>(queued);
        unknownState.put("state", "UNKNOWN_AFTER_RESTART");
        unknownState.put("state_version", 2);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(queued), List.of(unknownState));

        var nonTerminal = tasks.result("run_1", json.valueToTree(fields("state", "UNKNOWN_AFTER_RESTART", "botId", "bot_1")), req);
        assertThat(nonTerminal.get("state")).isEqualTo("UNKNOWN_AFTER_RESTART");
        verify(hosts, times(1)).routeForShare("h_1");
        verify(hosts, never()).route(eq("h_1"), eq(true));
    }

    @Test
    void botTasksExpireUsesCoveringIndexWithZeroHostOrBotLocksAndExpiresDisabledHostTasksConditionally() {
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> {
            TransactionDefinition def = inv.getArgument(0);
            assertThat(def.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
            return new SimpleTransactionStatus();
        });
        var tasks = new BotTasks(db, mock(RealtimeRouter.class), mock(HumanSession.class), hosts, outbox,
                mock(StringRedisTemplate.class), mock(MessageWindow.class), new BotPolicy("ALL"),
                mock(RoomMembersCache.class), mock(RoomSequence.class), true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        // Two candidate delivery IDs: del_disabled_host updates 1 row; del_already_accepted updates 0 rows.
        when(db.queryForList(argThat((String sql) -> sql != null
                && sql.contains("SELECT delivery_id FROM bot_task")
                && sql.contains("WHERE state='PENDING_HANDOVER' AND handover_deadline<UTC_TIMESTAMP(3)")
                && sql.contains("ORDER BY handover_deadline LIMIT 1024")), eq(String.class)))
                .thenReturn(List.of("del_disabled_host", "del_already_accepted"));
        when(db.update(contains("SET state='DELIVERY_EXPIRED'"), eq("del_disabled_host"))).thenReturn(1);
        when(db.update(contains("SET state='DELIVERY_EXPIRED'"), eq("del_already_accepted"))).thenReturn(0);
        var expiredRow = pendingTask("del_disabled_host", "h_disabled", "bot_1", "ce_1");
        expiredRow.put("state", "DELIVERY_EXPIRED");
        expiredRow.put("state_version", 2);
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_disabled_host"))
                .thenReturn(List.of(expiredRow));

        tasks.expire();

        // ZERO host/bot lock queries or hosts interactions; 2 independent short transactions; changed() ONLY for hit row!
        verifyNoInteractions(hosts);
        verify(db, never()).queryForList(contains("bot_host"), any(Object[].class));
        verify(db, never()).queryForList(contains("FROM bot "), any(Object[].class));
        verify(txManager, times(2)).getTransaction(any());
        verify(txManager, times(2)).commit(any(TransactionStatus.class));
        verify(outbox, times(1)).append(eq("bot.task.changed"), eq("r_1"), argThat(m ->
                "del_disabled_host".equals(m.get("deliveryId")) && m.get("status") == null && "2".equals(m.get("version"))));
        verify(db, never()).queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_already_accepted");
    }

    @SuppressWarnings("unchecked")
    @Test
    void directRoomsPlainTextGroupAtBotRunsPreTxChecksSkipsInTxReplyValidationLocksHostsShareAscAndReleasesOnFlip() throws Exception {
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var window = mock(MessageWindow.class);
        var receipts = mock(SendReceipts.class);
        var roomSequence = mock(RoomSequence.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var rooms = new DirectRoomsController(db, sessions, outbox, txManager, window, receipts,
                new BotPolicy("ALL"), null, roomSequence);
        var request = new MockHttpServletRequest();
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(roomSequence.effectiveLastSeq("r_grp", BigInteger.TEN)).thenReturn(BigInteger.TEN);
        when(roomSequence.nextSeq("r_grp")).thenReturn(BigInteger.valueOf(11));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class))
                .thenReturn(Timestamp.from(Instant.parse("2026-12-28T10:00:00Z")));

        // Group room access stub
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_grp"))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("room_type")).thenReturn("GROUP");
            when(rs.getString("role")).thenReturn("MEMBER");
            when(rs.getBoolean("all_muted")).thenReturn(false);
            when(rs.getObject("speak_muted_until")).thenReturn(null);
            when(rs.getObject("db_now")).thenReturn(Timestamp.from(Instant.parse("2026-12-28T10:00:00Z")));
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("10");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("direct_peer")).thenReturn(null);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getBoolean("bot_available")).thenReturn(false);
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });

        // Two bots on different hosts (unsorted input bot_z -> h_2, bot_a -> h_1)
        when(db.queryForList("SELECT account_type FROM account WHERE id=?", String.class, "bot_z")).thenReturn(List.of("BOT"));
        when(db.queryForList("SELECT account_type FROM account WHERE id=?", String.class, "bot_a")).thenReturn(List.of("BOT"));
        when(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, "bot_z")).thenReturn(List.of("h_2"));
        when(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, "bot_a")).thenReturn(List.of("h_1"));
        var botARow = fields("bot_id", "bot_a", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC");
        var botZRow = fields("bot_id", "bot_z", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC");
        when(db.queryForList(contains("SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?"), eq("bot_a")))
                .thenReturn(List.of(botARow));
        when(db.queryForList(contains("SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?"), eq("bot_z")))
                .thenReturn(List.of(botZRow));
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq("bot_a")))
                .thenReturn(List.of(fields("account_type", "BOT", "speak_muted_until", null,
                        "db_now", Timestamp.from(Instant.parse("2026-12-28T10:00:00Z")))));
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq("bot_z")))
                .thenReturn(List.of(fields("account_type", "BOT", "speak_muted_until", null,
                        "db_now", Timestamp.from(Instant.parse("2026-12-28T10:00:00Z")))));

        // Unarchived inReplyTo message m_reply exists in Redis window -> validateReplyTarget hits window.read() ONCE outside tx, ZERO inside tx!
        when(db.queryForList(contains("SELECT seq FROM chat_message WHERE id=? AND room_id=?"), eq(BigInteger.class), eq("m_reply"), eq("r_grp")))
                .thenReturn(List.of());
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                json.valueToTree(fields("messageId", "m_reply", "seq", "5"))));
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());

        var claim = new SendReceipts.Claim("k", "owner_1", "digest", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);

        var body = json.valueToTree(fields(
                "clientMessageId", CLIENT_ID,
                "memberEpoch", "1",
                "kind", "TEXT",
                "inReplyTo", "m_reply",
                "mentions", List.of("bot_z", "bot_a"),
                "body", fields("text", "@bot_z @bot_a hello")));

        var resp = rooms.send("r_grp", body, request);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);

        // Strict ordering: acquire -> durable replay -> validateReplyTarget(window.read) -> getTransaction ->
        // lockHostsForShare(h_1, h_2 ASC) -> bot FOR UPDATE(bot_a, bot_z ASC) -> commit; ZERO second window.read!
        InOrder sendOrder = inOrder(receipts, window, txManager, db);
        sendOrder.verify(receipts).acquire(eq("u_1"), eq(CLIENT_ID), anyString());
        sendOrder.verify(db).queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID));
        sendOrder.verify(window).read(any(MessageWindow.Range.class));
        sendOrder.verify(txManager).getTransaction(any());
        sendOrder.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_1");
        sendOrder.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_2");
        sendOrder.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_a"));
        sendOrder.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_z"));
        sendOrder.verify(txManager).commit(any(TransactionStatus.class));
        verify(window, times(1)).read(any(MessageWindow.Range.class));
        verify(db, never()).queryForList(contains("bot_host WHERE host_id=? FOR UPDATE"), anyString());

        // Case 2: Replay hit on SendReceipts.acquire returns 200 BEFORE opening any DB transaction!
        clearInvocations(txManager, receipts, window);
        var committedReceipt = json.valueToTree(fields(
                "state", "COMMITTED", "messageId", "m_prev", "seq", "11", "committedAt", "2026-12-28T10:00:00.000Z"));
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString()))
                .thenReturn(new SendReceipts.Claim("k", null, "digest", committedReceipt));
        var replayed = rooms.send("r_grp", body, request);
        assertThat(replayed.getStatusCode().value()).isEqualTo(200);
        verifyNoInteractions(txManager);

        // Case 3: Concurrent policy flip inside tx (bot_a flips from PUBLIC outside tx to PRIVATE inside tx) ->
        //         throws 403 BOT_PRIVATE, rolls back tx, AND releases PENDING claim via releaseClaimSafely!
        clearInvocations(txManager, receipts);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        var flippedPrivate = fields("bot_id", "bot_a", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PRIVATE");
        when(db.queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_a")))
                .thenReturn(List.of(flippedPrivate));

        assertThatThrownBy(() -> rooms.send("r_grp", body, request))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("BOT_PRIVATE");
                });
        verify(txManager).rollback(any(TransactionStatus.class));
        verify(receipts, times(1)).release(claim);
    }

    @SuppressWarnings("unchecked")
    @Test
    void hostBotCapabilityReadsBotChainLimitsOutsideTxAndLocksHostsShareAscWithoutLockingRootTask() {
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var window = mock(MessageWindow.class);
        var roomSequence = mock(RoomSequence.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var configStore = mock(SystemConfigStore.class);
        when(configStore.botChainLimits()).thenReturn(new SystemConfigStore.BotChainLimits(5, 10, 1800));

        var sessions = mock(HumanSession.class);
        var attachmentService = new AttachmentService(db, mock(ObjectStoragePort.class), "259200", 900, 90);
        var messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        var botTasks = new BotTasks(db, routes, sessions, hosts, outbox, mock(StringRedisTemplate.class), window,
                new BotPolicy("ALL"), mock(RoomMembersCache.class), roomSequence, messageSender, true);
        var accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class), mock(AvatarController.class), true);
        var contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        var historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        var directRooms = new DirectRoomsController(db, sessions, outbox, txManager,
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, roomSequence, messageSender, historyReader);
        var groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), null, roomSequence);
        var attachments = new AttachmentsController(db, sessions, mock(ObjectStoragePort.class), attachmentService, new BotPolicy("ALL"));
        var controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, new BotPolicy("ALL"), roomSequence,
                messageSender, txManager, botTasks, configStore);

        Instant now = Instant.parse("2026-12-28T10:00:00Z");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_2", "h_2"));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq("r_grp")).thenReturn(BigInteger.valueOf(50));
        when(roomSequence.effectiveLastSeq(eq("r_grp"), any())).thenReturn(BigInteger.valueOf(49));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_m"), eq("h_2"))).thenReturn(List.of(fields(
                "id", "bot_m", "username", "bot_m", "display_name", "Bot M",
                "avatar_url", null, "description", null, "account_type", "BOT",
                "owner_id", "u_owner", "share_policy", "PUBLIC", "enabled", 1)));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_m"), eq("r_grp"))).thenAnswer(inv -> {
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
        for (String target : List.of("bot_z", "bot_a")) {
            String host = target.equals("bot_z") ? "h_3" : "h_1";
            when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_grp"), eq(target)))
                    .thenReturn(List.of(fields("account_type", "BOT", "speak_muted_until", null, "db_now", Timestamp.from(now))));
            when(db.queryForList("SELECT host_id FROM bot WHERE bot_id=?", String.class, target)).thenReturn(List.of(host));
            when(db.queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq(target)))
                    .thenReturn(List.of(fields("bot_id", target, "host_id", host, "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC")));
            when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", target))
                    .thenReturn(List.of(fields("bot_id", target, "host_id", host, "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC", "framework_id", "codex")));
            when(hosts.route(host, false)).thenReturn(fields("host_id", host, "enabled", 1, "active_connection_epoch", "ep_" + host));
            when(routes.hostRoute(host)).thenReturn(json.valueToTree(fields("connectionEpoch", "ep_" + host)));
            when(db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                    BigInteger.class, "r_grp", target)).thenReturn(BigInteger.ONE);
        }
        when(db.queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_m")))
                .thenReturn(List.of(fields("bot_id", "bot_m", "host_id", "h_2", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC")));
        var sourceTask = new LinkedHashMap<String, Object>();
        sourceTask.put("delivery_id", "del_child_hop1");
        sourceTask.put("run_id", "run_m");
        sourceTask.put("host_id", "h_2");
        sourceTask.put("room_id", "r_grp");
        sourceTask.put("trigger_user_id", "bot_prev");
        sourceTask.put("chain_id", "del_root_chain");
        sourceTask.put("root_trigger_user_id", "u_root");
        sourceTask.put("source_run_id", "run_prev");
        sourceTask.put("hop_count", 1);
        sourceTask.put("target_bot_id", "bot_m");
        sourceTask.put("state", "RUNNING");
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_m")).thenReturn(List.of(sourceTask));
        when(db.queryForList(contains("FROM bot_task WHERE source_run_id=? AND target_bot_id IN"), any(Object[].class))).thenReturn(List.of());
        when(db.queryForList(contains("COUNT(*) AS recent_bot_tasks"), eq("del_root_chain"), eq(1800)))
                .thenReturn(List.of(fields("recent_bot_tasks", 1L, "min_recent_hop", 1)));

        var resp = controller.sendMessage("bot_m", "r_grp",
                json.valueToTree(fields("text", "@z @a", "mentions", List.of("bot_z", "bot_a"), "sourceRunId", "run_m")),
                new MockHttpServletRequest());
        assertThat(resp.getStatusCode().value()).isEqualTo(201);

        // configStore.botChainLimits() MUST run BEFORE txManager.getTransaction; locks follow bot_host(S ASC) -> bot(X ASC) -> bot_task(X: sourceRunId).
        InOrder ordered = inOrder(configStore, txManager, db);
        ordered.verify(configStore).botChainLimits();
        ordered.verify(txManager).getTransaction(any());
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_1");
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_2");
        ordered.verify(db).queryForList("SELECT host_id FROM bot_host WHERE host_id=? LOCK IN SHARE MODE", "h_3");
        ordered.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_a"));
        ordered.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_m"));
        ordered.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_z"));
        ordered.verify(db).queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_m");
        ordered.verify(txManager).commit(any(TransactionStatus.class));

        // Never locks bot_host FOR UPDATE and never locks root task delivery_id=del_root_chain!
        verify(db, never()).queryForList(contains("bot_host WHERE host_id=? FOR UPDATE"), anyString());
        verify(db, never()).queryForList(contains("WHERE delivery_id=? FOR UPDATE"), eq("del_root_chain"));
    }

    private static Map<String, Object> pendingTask(String deliveryId, String hostId, String botId, String expectedEpoch) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("delivery_id", deliveryId);
        row.put("host_id", hostId);
        row.put("room_id", "r_1");
        row.put("message_id", "m_1");
        row.put("message_seq", BigInteger.valueOf(5));
        row.put("trigger_user_id", "u_1");
        row.put("trigger_member_epoch", BigInteger.ONE);
        row.put("target_bot_id", botId);
        row.put("target_member_epoch", BigInteger.ONE);
        row.put("expected_connection_epoch", expectedEpoch);
        row.put("state", "PENDING_HANDOVER");
        row.put("state_version", 1);
        row.put("handover_deadline", Timestamp.from(Instant.now().plusSeconds(60)));
        return row;
    }
}
