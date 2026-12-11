package io.huaaichat.v2.api;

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
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final HumanSession sessions = mock(HumanSession.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final DirectRoomsController rooms = new DirectRoomsController(db, sessions,
            new Outbox(db, json, events, "events"), transactions);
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
        var receipt = new AtomicReference<Map<String, Object>>();
        doAnswer(call -> {
            receipt.compareAndSet(null, Map.of("message_id", call.<String>getArgument(5),
                    "request_digest", call.<String>getArgument(7), "seq", "1", "committed_at", committed));
            return 1;
        }).when(db).update(contains("INSERT INTO client_send_receipt"), eq("u_1"), eq(CLIENT_ID), eq("r_1"),
                any(), anyString(), any(), anyString(), eq(committed), eq(committed));
        when(db.queryForMap(contains("FROM client_send_receipt"), eq("u_1"), eq(CLIENT_ID)))
                .thenAnswer(call -> receipt.get());
        var body = json.createObjectNode().put("clientMessageId", CLIENT_ID).put("memberEpoch", "1").put("kind", "TEXT");
        body.putObject("body").put("text", "hello");
        var first = rooms.send("r_1", body, request);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        var ordered = inOrder(db, sessions, transactions);
        ordered.verify(sessions).rateSend("u_1");
        ordered.verify(transactions).getTransaction(any());
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));
        ordered.verify(db).queryForList(contains("FROM room WHERE"), eq("r_1"));
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));
        ordered.verify(db).update(contains("INSERT INTO client_send_receipt"), eq("u_1"), eq(CLIENT_ID),
                eq("r_1"), any(), any(), any(), any(), eq(committed), eq(committed));
        ordered.verify(db).update(contains("INSERT INTO outbox_event"), any(), eq("events"), eq("chat.message.committed"),
                eq("r_1"), any());
        verify(db, never()).queryForObject(contains("FROM account"), eq(String.class), eq("u_1"));
        var retry = rooms.send("r_1", body, request);
        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(((Map<?, ?>) retry.getBody()).get("message")).isNull();
        body.putObject("body").put("text", "different");
        assertThatThrownBy(() -> rooms.send("r_1", body, request))
                .isInstanceOf(ChatApi.Problem.class).hasMessage("SEND_KEY_CONFLICT");
        verify(db, times(1)).update(contains("INSERT INTO chat_message"), any(), any(), any(), any(),
                any(), any(), eq("[]"), isNull(), eq(committed));
        verify(events, times(1)).publishEvent(any(Outbox.Committed.class));
    }
    @SuppressWarnings("unchecked")
    @Test
    void locksInstanceBeforeRoomAndRejectsUnavailableOrChangedPeerBeforeReceipt() throws Exception {
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(db.queryForList(contains("FROM room WHERE"), eq("r_1"))).thenReturn(List.of(Map.of("id", "r_1")));
        when(db.queryForList(contains("FROM aiclaw_instance"), eq("ac_1"))).thenReturn(List.of(Map.of("aiclaw_id", "ac_1")));

        var peer = new AtomicReference<>("ac_1");
        var blocked = new java.util.concurrent.atomic.AtomicBoolean();
        var queries = new java.util.concurrent.atomic.AtomicInteger();
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenAnswer(call -> {
            boolean recheck = queries.incrementAndGet() % 2 == 0;
            var result = mock(java.sql.ResultSet.class);
            when(result.getString("direct_peer")).thenReturn(recheck ? peer.get() : "ac_1");
            when(result.getBoolean("aiclaw_peer")).thenReturn(true);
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
        ordered.verify(db).queryForList(contains("FROM aiclaw_instance"), eq("ac_1"));
        ordered.verify(db).queryForList(contains("FROM room WHERE"), eq("r_1"));
        ordered.verify(db).query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"));

        peer.set("ac_2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("ROUTE_UNCERTAIN");
        verify(db, never()).queryForList(contains("FROM aiclaw_instance"), eq("ac_2"));
        peer.set("ac_1");
        body.put("memberEpoch", "2");
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("MEMBER_EPOCH_STALE");
        blocked.set(true);
        assertThatThrownBy(() -> rooms.send("r_1", body, request)).hasMessage("USER_BLOCKED");
        verify(db, never()).update(anyString(), any(Object[].class));
    }

}
