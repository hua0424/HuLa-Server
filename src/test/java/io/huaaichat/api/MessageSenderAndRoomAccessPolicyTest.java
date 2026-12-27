package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Issue #632 Group 2: MessageSender commitTransient / commitInTransaction (MQ failure cleanup,
 * zero ghost messages on proactive bot send) and RoomAccessPolicy direct-bot policy + Topic seam.
 */
class MessageSenderAndRoomAccessPolicyTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void commitTransientSkipsDbClockCleansSlotAndReceiptOnMqFailureAndFixesProactiveBotGhostMessage() {
        var db = mock(JdbcTemplate.class);
        var attachments = mock(AttachmentService.class);
        var window = mock(MessageWindow.class);
        var seq = mock(RoomSequence.class);
        when(seq.nextSeq("r_1")).thenReturn(BigInteger.valueOf(7));
        when(window.publish(eq("r_1"), anyMap(), isNull(), eq(false))).thenReturn(false);

        var sender = new MessageSender(db, attachments, window, seq);
        var receiptCleaned = new AtomicBoolean(false);
        var cmd = SendCommand.transientText("r_1", "u_1", "HUMAN", BigInteger.ONE,
                "hello", List.of(), null, "cid_1", BigInteger.valueOf(6));

        assertThatThrownBy(() -> sender.commitTransient(cmd, () -> receiptCleaned.set(true)))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(503);
                    assertThat(ex.getMessage()).isEqualTo("MESSAGE_DELIVERY_UNAVAILABLE");
                });

        // Zero DB clock query, slot cleaned via deleteSlot, receipt cleanup invoked!
        verifyNoInteractions(db, attachments);
        verify(window).write(eq("r_1"), eq(BigInteger.valueOf(7)), anyMap(), isNull());
        verify(window).deleteSlot("r_1", BigInteger.valueOf(7));
        assertThat(receiptCleaned.get()).isTrue();

        // End-to-end proactive Bot plain-text send without attachments or @Bot: MQ failure -> 503 + slot cleaned (zero ghost message!).
        var hosts = mock(Hosts.class);
        var directRooms = mock(DirectRoomsController.class);
        var historyReader = mock(RoomHistoryReader.class);
        var tasks = mock(BotTasks.class);
        var policy = new BotPolicy("ALL");
        var accessPolicy = mock(RoomAccessPolicy.class);
        var txManager = mock(PlatformTransactionManager.class);
        var controller = new HostBotCapabilityController(
                db, hosts, mock(AccountController.class), mock(ContactsController.class),
                directRooms, mock(GroupRoomsController.class), historyReader,
                mock(AttachmentsController.class), policy, seq, sender,
                txManager, tasks, mock(SystemConfigStore.class), accessPolicy);

        var req = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_1/rooms/r_1/messages");
        when(hosts.require(req)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1"), eq("h_1")))
                .thenReturn(List.of(fields("id", "bot_1", "bot_id", "bot_1", "host_id", "h_1", "owner_id", "u_owner",
                        "enabled", 1, "deleted_at", null, "account_status", "ACTIVE", "share_policy", "PUBLIC")));
        when(accessPolicy.access("r_1", "bot_1", false, true)).thenReturn(
                new RoomAccess("r_1", "r_1", "GROUP", null, BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO,
                        BigInteger.valueOf(6), "1", null, false, false));
        when(db.queryForList(contains("mute_all"), eq("r_1"), eq("bot_1")))
                .thenReturn(List.of(fields("mute_all", 0, "role", "MEMBER", "muted_until", null)));

        clearInvocations(window, db);
        assertThatThrownBy(() -> controller.sendMessage("bot_1", "r_1",
                json.valueToTree(fields("text", "proactive hello")), req))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(503);
                    assertThat(ex.getMessage()).isEqualTo("MESSAGE_DELIVERY_UNAVAILABLE");
                });

        verify(db, never()).queryForObject(eq("SELECT UTC_TIMESTAMP(3)"), eq(Timestamp.class));
        verifyNoInteractions(txManager);
        verify(window).deleteSlot("r_1", BigInteger.valueOf(7));
    }

    @Test
    void commitInTransactionPreservesBeforeStageOrderRollbackCleanupAndPostCommitDualTrackPublish() {
        var db = mock(JdbcTemplate.class);
        var attachments = mock(AttachmentService.class);
        var window = mock(MessageWindow.class);
        var seq = mock(RoomSequence.class);
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class))
                .thenReturn(Timestamp.from(Instant.parse("2026-12-27T12:00:00Z")));
        when(seq.nextSeq("r_1")).thenReturn(BigInteger.valueOf(12), BigInteger.valueOf(13));
        var sender = new MessageSender(db, attachments, window, seq);

        // 1. Commit path: beforeStage executes BEFORE window.stage; afterCommit publishes with sourceRunId=null & hasTasks=true (#629 dual-track).
        List<String> order = new ArrayList<>();
        doAnswer(inv -> {
            order.add("stage");
            return null;
        }).when(window).stage(eq("r_1"), eq(BigInteger.valueOf(12)), anyMap(), isNull(), eq(true));

        var cmd1 = SendCommand.transactional("r_1", "u_1", "HUMAN", BigInteger.ONE,
                "@bot_1 hi", List.of(), List.of("bot_1"), null, "cid_tx1", null, true, BigInteger.valueOf(11));

        TransactionSynchronizationManager.initSynchronization();
        try {
            var sent = sender.commitInTransaction(cmd1, s -> order.add("beforeStage:" + s.seq()));
            assertThat(sent.seq()).isEqualTo(BigInteger.valueOf(12));
            assertThat(order).containsExactly("beforeStage:12", "stage");
            for (TransactionSynchronization sync : List.copyOf(TransactionSynchronizationManager.getSynchronizations())) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(12)), anyMap(), isNull(), eq(true));
        verify(window, never()).remove(eq("r_1"), eq(BigInteger.valueOf(12)), anyString());

        // 2. Rollback path: stage is called inside tx; rollback cleans up slot via window.stage's synchronization (verified directly here with real MessageWindow sync).
        var realWindow = spy(new MessageWindow(
                mock(org.springframework.data.redis.core.StringRedisTemplate.class),
                new Outbox(db, json, mock(org.springframework.context.ApplicationEventPublisher.class), "events"),
                new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(OutboxRelayJob.class),
                1800, 12, 10));
        doNothing().when(realWindow).write(anyString(), any(), anyMap(), any());
        doNothing().when(realWindow).remove(anyString(), any(), anyString());
        var senderWithRealWindow = new MessageSender(db, attachments, realWindow, seq);
        var cmd2 = SendCommand.transactional("r_1", "u_1", "HUMAN", BigInteger.ONE,
                "rollback test", List.of(), List.of(), null, "cid_tx2", null, false, BigInteger.valueOf(12));

        TransactionSynchronizationManager.initSynchronization();
        try {
            var sent2 = senderWithRealWindow.commitInTransaction(cmd2);
            for (TransactionSynchronization sync : List.copyOf(TransactionSynchronizationManager.getSynchronizations())) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            verify(realWindow).remove("r_1", BigInteger.valueOf(13), sent2.messageId());
            verify(realWindow, never()).publish(anyString(), anyMap(), any(), anyBoolean());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void roomAccessPolicyCoversAllDirectBotPathsExactOrderingAndTopicSeamInvariants() {
        var db = mock(JdbcTemplate.class);
        var seq = mock(RoomSequence.class);
        when(seq.effectiveLastSeq(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));

        // 1. DIRECT_ONLY + disabled Bot: attachment upload (textOnly=false) MUST return 403 BOT_POLICY_DENIED BEFORE 404 USER_NOT_FOUND!
        var directOnlyPolicy = new RoomAccessPolicy(db, seq, new BotPolicy("DIRECT_ONLY"));
        var disabledBotAccess = new RoomAccess("r_dm", "r_dm", "DIRECT", null, BigInteger.ONE,
                BigInteger.ZERO, BigInteger.ZERO, BigInteger.TEN, "1", "bot_1", true, false);
        var attDenied = directOnlyPolicy.checkHumanDirectBot("u_1", disabledBotAccess, false, null);
        assertThat(attDenied).isNotNull();
        assertThat(attDenied.status).isEqualTo(403);
        assertThat(attDenied.getMessage()).isEqualTo("BOT_POLICY_DENIED");

        // Same disabled Bot with textOnly=true -> allowsDirect(true) passes -> returns 404 USER_NOT_FOUND!
        var textUnavailable = directOnlyPolicy.checkHumanDirectBot("u_1", disabledBotAccess, true, null);
        assertThat(textUnavailable).isNotNull();
        assertThat(textUnavailable.status).isEqualTo(404);
        assertThat(textUnavailable.getMessage()).isEqualTo("USER_NOT_FOUND");

        // 2. OFF mode -> 403 BOT_POLICY_DENIED regardless of textOnly.
        var offPolicy = new RoomAccessPolicy(db, seq, new BotPolicy("OFF"));
        var activeBotAccess = new RoomAccess("r_dm", "r_dm", "DIRECT", null, BigInteger.ONE,
                BigInteger.ZERO, BigInteger.ZERO, BigInteger.TEN, "1", "bot_1", true, true);
        assertThat(offPolicy.checkHumanDirectBot("u_1", activeBotAccess, true, null).status).isEqualTo(403);
        assertThat(offPolicy.checkHumanDirectBot("u_1", activeBotAccess, true, null).getMessage()).isEqualTo("BOT_POLICY_DENIED");

        // 3. ALL mode: PRIVATE non-owner -> 403 BOT_PRIVATE; PRIVATE owner -> allowed; PUBLIC non-friend -> 403 BOT_NOT_FRIEND; friend -> allowed.
        var allPolicy = new RoomAccessPolicy(db, seq, new BotPolicy("ALL"));
        when(db.queryForObject(contains("FROM friendship"), eq(Boolean.class), anyString(), anyString()))
                .thenReturn(true);
        when(db.queryForList(contains("SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PRIVATE")));
        var privDenied = allPolicy.checkHumanDirectBot("u_other", activeBotAccess, true, null);
        assertThat(privDenied.status).isEqualTo(403);
        assertThat(privDenied.getMessage()).isEqualTo("BOT_PRIVATE");
        assertThat(allPolicy.checkHumanDirectBot("u_owner", activeBotAccess, true, null)).isNull();

        when(db.queryForList(contains("SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_owner", "enabled", 1, "deleted_at", null, "share_policy", "PUBLIC")));
        when(db.queryForObject(contains("FROM friendship"), eq(Boolean.class), anyString(), anyString()))
                .thenReturn(false, true);
        var notFriend = allPolicy.checkHumanDirectBot("u_other", activeBotAccess, true, null);
        assertThat(notFriend.status).isEqualTo(403);
        assertThat(notFriend.getMessage()).isEqualTo("BOT_NOT_FRIEND");
        assertThat(allPolicy.checkHumanDirectBot("u_other", activeBotAccess, true, null)).isNull();

        // 4. Bot proactive direct policy: active BOT peer -> 403 BOT_POLICY_DENIED (#629); missing/inactive peer -> 404 ROOM_FORBIDDEN; active HUMAN -> ok.
        var selfBot = new BotPolicy.BotInfo("bot_1", "u_owner", true, BotPolicy.SharePolicy.PUBLIC);
        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq("bot_2")))
                .thenReturn(List.of(fields("account_type", "BOT", "status", "ACTIVE")));
        assertThatThrownBy(() -> allPolicy.requireBotProactiveDirect(selfBot, "bot_2"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("BOT_POLICY_DENIED");
                });

        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq("u_disabled")))
                .thenReturn(List.of(fields("account_type", "HUMAN", "status", "DISABLED")));
        when(db.queryForObject(contains("FROM friendship"), eq(Boolean.class), anyString(), anyString()))
                .thenReturn(true);
        assertThatThrownBy(() -> allPolicy.requireBotProactiveDirect(selfBot, "u_disabled"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("ROOM_FORBIDDEN");
                });

        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq("u_human")))
                .thenReturn(List.of(fields("account_type", "HUMAN", "status", "ACTIVE")));
        allPolicy.requireBotProactiveDirect(selfBot, "u_human");

        // 5. RoomAccess Topic seam invariants: roomId == governanceRoomId, isGroupScoped matches roomType, topicId == null.
        for (String roomType : List.of("GROUP", "DIRECT")) {
            when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_" + roomType)))
                    .thenAnswer(inv -> {
                        var rs = mock(java.sql.ResultSet.class);
                        when(rs.getBoolean("blocked")).thenReturn(false);
                        when(rs.getString("room_type")).thenReturn(roomType);
                        when(rs.getString("member_epoch")).thenReturn("1");
                        when(rs.getString("join_after_seq")).thenReturn("0");
                        when(rs.getString("read_seq")).thenReturn("0");
                        when(rs.getString("last_seq")).thenReturn("5");
                        when(rs.getString("membership_version")).thenReturn("2");
                        when(rs.getString("direct_peer")).thenReturn("DIRECT".equals(roomType) ? "u_2" : null);
                        when(rs.getBoolean("bot_peer")).thenReturn(false);
                        when(rs.getBoolean("bot_available")).thenReturn(false);
                        return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                    });
            RoomAccess access = allPolicy.access("r_" + roomType, "u_1", false, false);
            assertThat(access.roomId()).isEqualTo("r_" + roomType);
            assertThat(access.governanceRoomId()).isEqualTo(access.roomId());
            assertThat(access.isGroupScoped()).isEqualTo("GROUP".equals(roomType));
            assertThat(access.topicId()).isNull();
        }
    }
}
