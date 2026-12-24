package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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
    private final DirectRoomsController rooms = new DirectRoomsController(db, sessions,
            new Outbox(db, json, events, "events"), transactions, window, receipts, policy);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private static final String CLIENT_ID = "caf60d38-af77-4799-b16a-198c594c51bb";

    @SuppressWarnings("unchecked")
    @Test
    void locksRoomBeforeSendKeyAndReplaysOnlyTheSameDigest() throws Exception {
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList(contains("FROM room WHERE"), eq("r_1"))).thenReturn(List.of(Map.of("id", "r_1")));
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
        var committed = Timestamp.from(Instant.parse("2026-12-11T07:00:00Z"));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(committed);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        var claim = new SendReceipts.Claim("key", "owner", "digest", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello");
        var first = rooms.send("r_1", body, request);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        var ordered = inOrder(db, sessions, transactions, window, receipts);
        ordered.verify(sessions).rateSend("u_1");
        ordered.verify(transactions).getTransaction(any());
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));
        ordered.verify(db).queryForList(contains("FROM room WHERE"), eq("r_1"));
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));
        ordered.verify(receipts).acquire(eq("u_1"), eq(CLIENT_ID), anyString());
        ordered.verify(window).stage(eq("r_1"), eq(java.math.BigInteger.ONE), anyMap(), isNull(), eq(false));
        ordered.verify(db).update(contains("UPDATE room SET last_seq"), any(), eq(committed), eq("r_1"));
        ordered.verify(transactions).commit(any());
        var receipt = json.valueToTree(((Map<?, ?>) first.getBody()).get("receipt"));
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString()))
                .thenReturn(new SendReceipts.Claim("key", null, "digest", receipt));
        var retry = rooms.send("r_1", body, request);
        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(((Map<?, ?>) retry.getBody()).get("message")).isNull();
        verifyNoInteractions(events);
        assertThat(mockingDetails(db).getInvocations()).allSatisfy(call ->
                assertThat(call.getArgument(0, String.class)).doesNotContain("chat_message", "client_send_receipt", "outbox_event"));
    }
    @SuppressWarnings("unchecked")
    @Test
    void locksHostAndBotBeforeRoomAndRejectsUnavailableOrChangedPeerBeforeReceipt() throws Exception {
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(db.queryForList(contains("FROM room WHERE"), eq("r_1"))).thenReturn(List.of(Map.of("id", "r_1")));
        when(db.queryForList(contains("SELECT host_id FROM bot WHERE"), eq(String.class), eq("bot_1"))).thenReturn(List.of("h_1"));
        when(db.queryForList(contains("FROM bot"), eq("bot_1"))).thenReturn(List.of(Map.of("bot_id", "bot_1")));

        var peer = new AtomicReference<>("bot_1");
        var blocked = new java.util.concurrent.atomic.AtomicBoolean();
        var queries = new java.util.concurrent.atomic.AtomicInteger();
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenAnswer(call -> {
            boolean recheck = queries.incrementAndGet() % 2 == 0;
            var result = mock(java.sql.ResultSet.class);
            when(result.getString("direct_peer")).thenReturn(recheck ? peer.get() : "bot_1");
            when(result.getBoolean("bot_peer")).thenReturn(true);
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
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_NOT_FOUND");
        var ordered = inOrder(db);
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));
        ordered.verify(db).queryForList(contains("FROM bot_host WHERE host_id=? FOR UPDATE"), eq("h_1"));
        ordered.verify(db).queryForList(contains("FROM bot"), eq("bot_1"));
        ordered.verify(db).queryForList(contains("FROM room WHERE"), eq("r_1"));
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));

        peer.set("bot_2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("ROUTE_UNCERTAIN");
        verify(db, never()).queryForList(contains("FROM bot"), eq("bot_2"));
        peer.set("bot_1");
        body.put("memberEpoch", "2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("MEMBER_EPOCH_STALE");
        blocked.set(true);
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_BLOCKED");
        verify(db, never()).update(anyString(), any(Object[].class));
    }

}
