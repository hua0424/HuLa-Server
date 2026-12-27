package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomSequenceAndWindowTest {
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void lockFreeInitJumpsBy1000ForHistoricalRoomsAndStartsAtZeroForNewRooms() {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var db = mock(JdbcTemplate.class);
        Map<String, String> store = new ConcurrentHashMap<>();
        when(redis.execute(eq(RoomSequence.NEXT_SEQ), anyList())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String k = keys.getFirst();
            if (!store.containsKey(k)) {
                return "-1";
            }
            BigInteger next = new BigInteger(store.get(k)).add(BigInteger.ONE);
            store.put(k, next.toString());
            return next.toString();
        });
        when(values.setIfAbsent(anyString(), anyString())).thenAnswer(inv ->
                store.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);

        var seq = new RoomSequence(redis, db);

        // Brand-new room: maxSeq = 0 -> SET NX "0" (no TTL), INCR -> 1, 2.
        when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_new"), eq("r_new")))
                .thenReturn(BigInteger.ZERO);
        assertThat(seq.nextSeq("r_new")).isEqualTo(BigInteger.ONE);
        assertThat(seq.nextSeq("r_new")).isEqualTo(BigInteger.TWO);
        verify(values, times(1)).setIfAbsent("aichat:v2:seq:r_new", "0");
        verify(values, never()).set(anyString(), anyString(), any());

        // Historical room: maxSeq = 42 -> SET NX "1042" (no TTL), INCR -> 1043, 1044.
        when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_hist"), eq("r_hist")))
                .thenReturn(BigInteger.valueOf(42));
        assertThat(seq.nextSeq("r_hist")).isEqualTo(BigInteger.valueOf(1043));
        assertThat(seq.nextSeq("r_hist")).isEqualTo(BigInteger.valueOf(1044));
        verify(values, times(1)).setIfAbsent("aichat:v2:seq:r_hist", "1042");
        verify(db, times(1)).queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq("r_hist"), eq("r_hist"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void allFiveLastSeqReadPointsUseMaxOfRedisSeqAndRoomLastSeq() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var db = mock(JdbcTemplate.class);
        var sessions = mock(HumanSession.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var window = mock(MessageWindow.class);
        var receipts = mock(SendReceipts.class);
        var seq = new RoomSequence(redis, db);
        var direct = new DirectRoomsController(db, sessions, outbox, mock(PlatformTransactionManager.class),
                window, receipts, new BotPolicy("ALL"), null, seq);
        var groups = new GroupRoomsController(db, sessions, new GroupChanges(db, outbox),
                null, new BotPolicy("ALL"), null, seq);

        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", "u_1", "WINDOWS", Instant.MAX, Map.of()));

        // Redis seq is ahead of MySQL room.last_seq (Redis=25 vs MySQL=10).
        when(values.get("aichat:v2:seq:r_1")).thenReturn("25");
        when(values.multiGet(List.of("aichat:v2:seq:r_1"))).thenReturn(List.of("25"));

        // 1. GET /api/v2/rooms uses Redis seq=25, passes limit=10, includes all group senders without user_block filtering, keeps SQL sort untouched.
        Map<String, Object> roomRow = new LinkedHashMap<>();
        roomRow.put("id", "r_1");
        roomRow.put("updated_at", Timestamp.from(Instant.parse("2026-12-24T10:00:00Z")));
        roomRow.put("room_type", "GROUP");
        roomRow.put("name", "Team");
        roomRow.put("avatar_url", null);
        roomRow.put("owner_id", "u_1");
        roomRow.put("membership_version", 1);
        roomRow.put("last_seq", 10);
        roomRow.put("member_epoch", 1);
        roomRow.put("read_seq", 20);
        roomRow.put("join_after_seq", 0);
        roomRow.put("pinned", 0);
        roomRow.put("muted", 0);
        roomRow.put("peer_id", null);
        roomRow.put("remark", null);
        when(db.queryForList(contains("ORDER BY me.pinned DESC,r.updated_at DESC,r.id ASC"), any(Object[].class)))
                .thenReturn(List.of(roomRow));
        ObjectNode latest = json.createObjectNode().put("messageId", "m_25").put("seq", "25").put("senderId", "u_blocked");
        ObjectNode preview = json.createObjectNode().put("messageId", "m_24").put("seq", "24").put("senderId", "u_2");
        when(window.readSummaries(eq("u_1"), anyList())).thenReturn(Map.of(
                "r_1", new MessageWindow.RoomSummary(latest, 3L)));

        var roomsResp = direct.rooms(50, "", req);
        var items = (List<Map<String, Object>>) roomsResp.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().get("roomLastSeq")).isEqualTo("25");
        assertThat(((ObjectNode) items.getFirst().get("previewMessage")).path("messageId").asText()).isEqualTo("m_25");
        assertThat(items.getFirst().get("visibleUnreadCount")).isEqualTo(3L);
        verify(db, never()).queryForList(contains("FROM user_block"), eq(String.class), any(Object[].class));
        var rangesCaptor = ArgumentCaptor.forClass(List.class);
        verify(window).readSummaries(eq("u_1"), rangesCaptor.capture());
        MessageWindow.SummaryRange roomsRange = (MessageWindow.SummaryRange) rangesCaptor.getValue().getFirst();
        assertThat(roomsRange.upper()).isEqualTo(BigInteger.valueOf(25));
        assertThat(roomsRange.readSeq()).isEqualTo(BigInteger.valueOf(20));
        assertThat(roomsRange.limit()).isEqualTo(10);

        // Stub access query with stale DB last_seq = 10.
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("20");
            when(rs.getString("last_seq")).thenReturn("10");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("direct_peer")).thenReturn(null);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getBoolean("bot_available")).thenReturn(false);
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });

        // 2. GET /api/v2/rooms/{room}/messages uses upper = 25 (Redis) instead of 10 (DB).
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(preview));
        when(db.queryForList(contains("FROM chat_message"), any(Object[].class))).thenReturn(List.of());
        var msgResp = direct.messages("r_1", null, 50, req);
        assertThat(msgResp.get("roomLastSeq")).isEqualTo("25");
        var msgRangeCaptor = ArgumentCaptor.forClass(MessageWindow.Range.class);
        verify(window).read(msgRangeCaptor.capture());
        assertThat(msgRangeCaptor.getValue().upper()).isEqualTo(BigInteger.valueOf(25));

        // 3. PUT /api/v2/rooms/{room}/read-position clamps against Redis seq=25 (not stale DB 10).
        var readResp = direct.read("r_1", json.valueToTree(fields("memberEpoch", "1", "throughSeq", "24")), req);
        assertThat(readResp.get("readSeq")).isEqualTo("24");
        verify(db).update(contains("UPDATE room_member SET read_seq=?"), eq(BigInteger.valueOf(24)), eq("r_1"), eq("u_1"));

        // 4. Group join_after_seq (both bot invite and human invite accept) uses Redis seq=25.
        when(db.queryForList(contains("FROM room WHERE id=? AND room_type='GROUP'"), eq("r_1")))
                .thenReturn(List.of(Map.of("id", "r_1", "last_seq", 10, "owner_id", "u_1", "membership_version", 1)));
        when(db.queryForList(eq("SELECT room_id,inviter_id,invitee_id FROM room_invite WHERE id=?"), eq("ri_1")))
                .thenReturn(List.of(Map.of("room_id", "r_1", "inviter_id", "u_inv", "invitee_id", "u_1")));
        when(db.queryForList(eq("SELECT owner_id FROM bot WHERE bot_id=?"), eq("u_1")))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM room_invite WHERE id=? FOR UPDATE"), eq("ri_1")))
                .thenReturn(List.of(Map.of("status", "PENDING", "inviter_id", "u_inv", "invitee_id", "u_1")));
        when(db.queryForList(eq("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1"), eq("r_1"), eq("u_inv")))
                .thenReturn(List.of(Map.of("user_id", "u_inv")));
        when(db.queryForList(eq("SELECT user_id FROM room_member WHERE room_id=? AND user_id=? AND active=1"), eq("r_1"), eq("u_1")))
                .thenReturn(List.of());
        when(db.queryForObject(contains("FROM user_block"), eq(Boolean.class), any(), any(), any(), any())).thenReturn(false);
        when(db.queryForObject(eq("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?"), eq(String.class), eq("r_1"), eq("u_1")))
                .thenReturn("1");
        when(db.queryForObject(eq("SELECT membership_version FROM room WHERE id=?"), eq(String.class), eq("r_1"))).thenReturn("2");
        when(db.queryForList(contains("WHERE m.room_id=? AND (m.active=1 OR m.user_id=?)"), eq(String.class), eq("r_1"), isNull()))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?"), eq("ri_1"))).thenReturn(List.of());

        groups.decide("ri_1", json.valueToTree(fields("decision", "accept")), req);
        verify(db).update(contains("INSERT INTO room_member(room_id,user_id,role,join_after_seq,read_seq"),
                eq("r_1"), eq("u_1"), eq("MEMBER"), eq("25"), eq("25"));

        // 5. Send inReplyTo & idempotent replay see seq=25 (above stale DB last_seq=10).
        clearInvocations(window);
        String cid = "22222222-3333-4444-8555-666666666666";
        var priorReceipt = json.valueToTree(fields("messageId", "m_25", "seq", "25", "committedAt", "2026-12-24T12:00:00Z"));
        when(receipts.acquire(eq("u_1"), eq(cid), anyString()))
                .thenReturn(new SendReceipts.Claim("k", null, "d", priorReceipt));
        ObjectNode selfMsg = json.createObjectNode().put("messageId", "m_25").put("seq", "25").put("senderId", "u_1");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(selfMsg));
        var sendBody = json.createObjectNode().put("clientMessageId", cid).put("memberEpoch", "1")
                .put("kind", "TEXT").put("inReplyTo", "m_24");
        sendBody.putObject("body").put("text", "replying");
        var replayResp = direct.send("r_1", sendBody, req);
        assertThat(replayResp.getStatusCode().value()).isEqualTo(200);
        var replayRangeCaptor = ArgumentCaptor.forClass(MessageWindow.Range.class);
        verify(window).read(replayRangeCaptor.capture());
        assertThat(replayRangeCaptor.getValue().upper()).isEqualTo(BigInteger.valueOf(25));
        assertThat(replayRangeCaptor.getValue().limit()).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    void messageWindowAllowsRelaxedTtlAndTriggerRunsWithoutSpringTxAndSamplesZremrangebyrank() {
        var redis = mock(StringRedisTemplate.class);
        var zsets = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(zsets);
        var outbox = new Outbox(mock(JdbcTemplate.class), json, mock(ApplicationEventPublisher.class), "events");

        // Relaxed limits: seconds = 14400 (> 1800) and trimTrigger = 300 (>= 256) succeed cleanly.
        var window = new MessageWindow(redis, outbox,
                new StaticListableBeanFactory().getBeanProvider(OutboxRelayJob.class),
                14400, 300, 100, 3);

        // First two writes below trigger (size 10, 11) do NOT trim; 3rd write hits sample interval (3) -> ZREMRANGEBYRANK 0 -101.
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(10L, 11L, 12L, 301L);

        for (int i = 1; i <= 4; i++) {
            window.write("r_1", BigInteger.valueOf(i), fields("messageId", "m_" + i, "seq", Integer.toString(i)), null);
        }
        // Triggered on write #3 (sample=3) and write #4 (size=301 > trimTrigger=300): twice total.
        verify(zsets, times(2)).removeRange("aichat:v2:recent:r_1", 0L, -101L);

        // Verify read-window.lua receives explicit limit argument per room (3 args per room: upper, after, limit).
        when(redis.execute(any(RedisScript.class), eq(List.of("aichat:v2:recent:r_1")),
                eq("00000000000000000050"), eq("00000000000000000000"), eq("1")))
                .thenReturn(List.of());
        window.read(new MessageWindow.Range("r_1", BigInteger.ZERO, BigInteger.valueOf(50), 1));
        verify(redis).execute(any(RedisScript.class), eq(List.of("aichat:v2:recent:r_1")),
                eq("00000000000000000050"), eq("00000000000000000000"), eq("1"));
    }
}
