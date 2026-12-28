package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DirectSendTest {
    private final BotPolicy policy = new BotPolicy("ALL");
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final HumanSession sessions = mock(HumanSession.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final MessageWindow window = mock(MessageWindow.class);
    private final SendReceipts receipts = mock(SendReceipts.class);
    private final RoomSequence roomSequence = mock(RoomSequence.class);
    private final DirectRoomsController rooms = new DirectRoomsController(db, sessions,
            new Outbox(db, json, events, "events"), transactions, window, receipts, policy, null, roomSequence);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private static final String CLIENT_ID = "caf60d38-af77-4799-b16a-198c594c51bb";

    @SuppressWarnings("unchecked")
    @Test
    void plainTextSendUsesZeroWriteTransactionAndReplaysOnlyTheSameDigest() throws Exception {
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.ONE);
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenAnswer(call -> {
            var result = mock(java.sql.ResultSet.class);
            when(result.getString("direct_peer")).thenReturn("u_2");
            when(result.getString("last_seq")).thenReturn("0");
            when(result.getString("membership_version")).thenReturn("1");
            when(result.getString("member_epoch")).thenReturn("1");
            when(result.getString("join_after_seq")).thenReturn("0");
            when(result.getString("read_seq")).thenReturn("0");
            return List.of(call.<RowMapper<?>>getArgument(1).mapRow(result, 0));
        });
        var claim = new SendReceipts.Claim("key", "owner", "digest", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        when(window.publish(eq("r_1"), anyMap(), isNull(), eq(false))).thenReturn(true);

        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello");
        var first = rooms.send("r_1", body, request);
        assertThat(first.getStatusCode().value()).isEqualTo(201);

        var ordered = inOrder(sessions, receipts, roomSequence, window);
        ordered.verify(sessions).rateSend("u_1");
        ordered.verify(receipts).acquire(eq("u_1"), eq(CLIENT_ID), anyString());
        ordered.verify(roomSequence).nextSeq("r_1");
        ordered.verify(window).write(eq("r_1"), eq(BigInteger.ONE), anyMap(), isNull());
        ordered.verify(window).publish(eq("r_1"), anyMap(), isNull(), eq(false));
        ordered.verify(receipts).complete(eq(claim), eq("r_1"), eq("1"), anyString(), eq("1"), anyString());
        verifyNoInteractions(transactions);
        verify(db, never()).update(anyString(), any(Object[].class));

        var receipt = json.valueToTree(((Map<?, ?>) first.getBody()).get("receipt"));
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString()))
                .thenReturn(new SendReceipts.Claim("key", null, "digest", receipt));
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ONE);
        var retry = rooms.send("r_1", body, request);
        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(((Map<?, ?>) retry.getBody()).get("message")).isNull();
        verifyNoInteractions(events);
        assertThat(mockingDetails(db).getInvocations()).allSatisfy(call ->
                assertThat(call.getArgument(0, String.class)).doesNotContain("chat_message", "client_send_receipt", "outbox_event", "FOR UPDATE"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void locksHostAndBotWithoutRoomRowLockAndRejectsUnavailableOrChangedPeerBeforeReceipt() throws Exception {
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        var claim = new SendReceipts.Claim("key", "owner", "digest", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());
        when(db.queryForList(contains("SELECT host_id FROM bot WHERE"), eq(String.class), eq("bot_1"))).thenReturn(List.of("h_1"));
        when(db.queryForList(contains("FROM bot WHERE bot_id=?"), eq("bot_1"))).thenReturn(List.of(Map.of(
                "bot_id", "bot_1", "owner_id", "u_1", "enabled", 1, "share_policy", "PUBLIC")));

        var probeAvailable = new java.util.concurrent.atomic.AtomicBoolean(false);
        var recheckAvailable = new java.util.concurrent.atomic.AtomicBoolean(false);
        var peer = new AtomicReference<>("bot_1");
        var blocked = new java.util.concurrent.atomic.AtomicBoolean();
        var queries = new java.util.concurrent.atomic.AtomicInteger();
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenAnswer(call -> {
            int n = queries.incrementAndGet();
            boolean isProbe = n == 1;
            boolean recheck = !isProbe && (n - 1) % 3 == 0;
            var result = mock(java.sql.ResultSet.class);
            when(result.getString("direct_peer")).thenReturn(recheck ? peer.get() : "bot_1");
            when(result.getBoolean("bot_peer")).thenReturn(true);
            when(result.getBoolean("bot_available")).thenReturn(isProbe ? probeAvailable.get() : !recheck || recheckAvailable.get());
            when(result.getBoolean("blocked")).thenReturn(recheck && blocked.get());
            when(result.getString("last_seq")).thenReturn("0");
            when(result.getString("membership_version")).thenReturn("1");
            when(result.getString("member_epoch")).thenReturn("1");
            when(result.getString("join_after_seq")).thenReturn("0");
            when(result.getString("read_seq")).thenReturn("0");
            return List.of(call.<RowMapper<?>>getArgument(1).mapRow(result, 0));
        });
        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello");

        // 1. Unavailable bot fast-fails 404 USER_NOT_FOUND outside transaction and before SendReceipts.acquire.
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_NOT_FOUND");
        verifyNoInteractions(transactions, receipts);

        // 2. Policy flip inside transaction: locks bot_host(LOCK IN SHARE MODE) -> bot(FOR UPDATE),
        //    never locks room, re-checks availability -> 404 USER_NOT_FOUND and releases PENDING claim.
        probeAvailable.set(true);
        queries.set(1);
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_NOT_FOUND");
        var ordered = inOrder(db);
        ordered.verify(db).queryForList(contains("FROM bot_host WHERE host_id=? LOCK IN SHARE MODE"), eq("h_1"));
        ordered.verify(db).queryForList(contains("FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1"));
        verify(db, never()).queryForList(contains("FROM room WHERE"), eq("r_1"));
        verify(receipts, times(1)).release(claim);

        // 3. Peer changed between candidate and recheck -> 503 ROUTE_UNCERTAIN, never locks bot_2, releases claim.
        recheckAvailable.set(true);
        peer.set("bot_2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("ROUTE_UNCERTAIN");
        verify(db, never()).queryForList(contains("FROM bot"), eq("bot_2"));
        verify(receipts, times(2)).release(claim);

        // 4. Stale memberEpoch fails fast outside tx before acquiring claim.
        peer.set("bot_1");
        body.put("memberEpoch", "2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("MEMBER_EPOCH_STALE");

        // 5. Blocked on recheck inside tx -> 403 USER_BLOCKED and releases claim.
        body.put("memberEpoch", "1");
        blocked.set(true);
        queries.set(1);
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_BLOCKED");
        verify(receipts, times(3)).release(claim);
        verify(db, never()).update(anyString(), any(Object[].class));
    }
}
