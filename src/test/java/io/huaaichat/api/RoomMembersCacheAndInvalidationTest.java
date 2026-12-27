package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomMembersCacheAndInvalidationTest {

    @SuppressWarnings("unchecked")
    @Test
    void dualFanoutSharesFiveMinuteCacheWithoutSessionNPlusOneAndFourEntriesEvictAfterCommitOnly() throws Exception {
        var json = new ObjectMapper();
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var sets = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);

        Map<String, String> kv = new ConcurrentHashMap<>();
        Map<String, Duration> ttls = new ConcurrentHashMap<>();
        doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            ttls.put(inv.getArgument(0), inv.getArgument(2));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        when(values.get(anyString())).thenAnswer(inv -> kv.get(inv.getArgument(0)));
        when(redis.delete(anyString())).thenAnswer(inv -> kv.remove(inv.getArgument(0)) != null);

        var humans = mock(HumanSession.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var cache = new RoomMembersCache(db, redis, json);
        var routes = spy(new ChatRoutes(redis, json, AichatRole.CORE, humans, "core-1", "secret", "", 2500L));
        doNothing().when(routes).dispatch(anyMap());

        // Online connections in Redis for u_sender, u_ok, u_blocked (no DB sessions.byId calls expected!).
        Map<String, Set<String>> uconns = new ConcurrentHashMap<>();
        for (String u : List.of("u_sender", "u_ok", "u_blocked")) {
            uconns.put("aichat:v2:uconns:" + u, Set.of("ce_" + u));
            when(sets.members("aichat:v2:uconns:" + u)).thenReturn(Set.of("ce_" + u));
            kv.put("aichat:v2:conn:" + u + ":ce_" + u,
                    json.writeValueAsString(fields("sessionId", "s_" + u, "podUid", "gw-1", "clientType", "WINDOWS")));
        }
        when(redis.executePipelined(any(SessionCallback.class))).thenAnswer(inv -> {
            SessionCallback<?> cb = inv.getArgument(0);
            List<Object> results = new ArrayList<>();
            RedisOperations<String, String> ops = mock(RedisOperations.class);
            SetOperations<String, String> pipeSets = mock(SetOperations.class);
            when(ops.opsForSet()).thenReturn(pipeSets);
            when(pipeSets.members(anyString())).thenAnswer(m -> {
                results.add(uconns.getOrDefault(m.getArgument(0), Set.of()));
                return null;
            });
            when(pipeSets.remove(anyString(), any(Object[].class))).thenAnswer(m -> {
                results.add(1L);
                return null;
            });
            cb.execute(ops);
            return results;
        });
        when(values.multiGet(anyCollection())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            for (String k : keys) out.add(kv.get(k));
            return out;
        });

        // DB returns 3 active humans in room r_hot (u_sender, u_ok, u_blocked).
        when(db.queryForList(contains("FROM room_member m JOIN account a ON a.id=m.user_id"), eq("r_hot")))
                .thenReturn(List.of(
                        Map.of("user_id", "u_sender", "member_epoch", BigInteger.ONE, "join_after_seq", BigInteger.ZERO),
                        Map.of("user_id", "u_ok", "member_epoch", BigInteger.TWO, "join_after_seq", BigInteger.ZERO),
                        Map.of("user_id", "u_blocked", "member_epoch", BigInteger.valueOf(3), "join_after_seq", BigInteger.ZERO)
                ));

        // 1. First chat.message.committed fanout populates aichat:v2:room:members:r_hot with 5m TTL.
        var relay = new OutboxRelayJob(db, routes, outbox, cache, "namesrv:9876", "events", "group", "core-1");
        var msgEvent = json.valueToTree(fields(
                "eventId", "ev_1",
                "roomId", "r_hot",
                "deliverUntil", Long.MAX_VALUE,
                "message", fields("messageId", "m_1", "seq", "5", "senderId", "u_sender", "kind", "TEXT",
                        "body", fields("text", "hi"), "mentions", List.of(), "clientMessageId", "cid_1")
        ));
        relay.consume("chat.message.committed", msgEvent);
        assertThat(kv).containsKey("aichat:v2:room:members:r_hot");
        assertThat(ttls.get("aichat:v2:room:members:r_hot")).isEqualTo(Duration.ofMinutes(5));
        var msgBatchesCaptor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(routes, times(1)).dispatch(msgBatchesCaptor.capture());
        assertThat((List<Map<String, Object>>) msgBatchesCaptor.getValue().get("gw-1"))
                .extracting(item -> item.get("actorId"))
                .containsExactlyInAnyOrder("u_sender", "u_ok", "u_blocked");

        // Second chat.message.committed fanout hits Redis cache (zero additional room_member DB query).
        relay.consume("chat.message.committed", msgEvent);

        // 2. BotTasks.deliverStatus (bot.task.changed) reuses the exact same cached room:members key!
        var hosts = mock(Hosts.class);
        var window = mock(MessageWindow.class);
        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, new BotPolicy("ALL"), cache);
        Map<String, Object> taskRow = new LinkedHashMap<>();
        taskRow.put("delivery_id", "del_1");
        taskRow.put("host_id", "h_1");
        taskRow.put("room_id", "r_hot");
        taskRow.put("room_type", "GROUP");
        taskRow.put("message_id", "m_1");
        taskRow.put("message_seq", BigInteger.valueOf(5));
        taskRow.put("trigger_user_id", "u_sender");
        taskRow.put("trigger_member_epoch", BigInteger.ONE);
        taskRow.put("target_bot_id", "bot_1");
        taskRow.put("target_member_epoch", BigInteger.ONE);
        taskRow.put("state", "RUNNING");
        taskRow.put("state_version", 2);
        when(db.queryForList(contains("FROM bot_task t JOIN room r ON r.id=t.room_id"), eq("del_1")))
                .thenReturn(List.of(taskRow));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        Map<String, List<Map<String, Object>>> statusBatches = new HashMap<>();
        tasks.deliverStatus("ev_task_1", json.valueToTree(fields("deliveryId", "del_1", "status", "BUSY", "version", "2")), statusBatches);

        // Verify: room_member DB query executed ONLY ONCE across all 3 fanouts (2x chat.message + 1x bot.task.changed)!
        verify(db, times(1)).queryForList(contains("FROM room_member m JOIN account a ON a.id=m.user_id"), eq("r_hot"));
        // Verify: WS fanout hot path performs ZERO user_block queries!
        verify(db, never()).queryForList(contains("user_block"), eq(String.class), any(Object[].class));
        // Verify: sessions.byId was NEVER called during deliver (N+1 eliminated!).
        verify(humans, never()).byId(anyString());
        // Verify: all active group humans receive fanout (u_sender gets chat.task.updated, u_ok and u_blocked get chat.run.status).
        var gwItems = statusBatches.get("gw-1");
        assertThat(gwItems).hasSize(3);
        assertThat(gwItems).extracting(item -> item.get("actorId")).containsExactlyInAnyOrder("u_sender", "u_ok", "u_blocked");

        // 3. Verify 4 invalidation entry points (direct create, group join, group leave, group kick):
        //    strictly DEL in afterCommit; rollback does NOT delete; Redis error in afterCommit does NOT throw.
        verifyFourAfterCommitEntryPoints(json, db, redis, kv, cache, humans, outbox);
    }

    @SuppressWarnings("unchecked")
    private void verifyFourAfterCommitEntryPoints(ObjectMapper json, JdbcTemplate db, StringRedisTemplate redis,
                                                  Map<String, String> kv, RoomMembersCache cache,
                                                  HumanSession humans, Outbox outbox) {
        var req = new MockHttpServletRequest();
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_1", "u_owner", "WINDOWS", Instant.MAX, Map.of()));
        var policy = new BotPolicy("ALL");
        var directRooms = new DirectRoomsController(db, humans, outbox, mock(PlatformTransactionManager.class),
                mock(MessageWindow.class), mock(SendReceipts.class), policy, cache);
        var groupChanges = new GroupChanges(db, outbox);
        var avatars = mock(AvatarController.class);
        var groupRooms = new GroupRoomsController(db, humans, groupChanges, avatars, policy, cache);

        // Entry 1: DirectRoomsController.direct (new direct room creation)
        var createdDirectRoom = new java.util.concurrent.atomic.AtomicReference<String>();
        when(db.update(contains("INSERT INTO room (id,room_type,direct_pair_key"), anyString(), anyString())).thenAnswer(inv -> {
            createdDirectRoom.set(inv.getArgument(1));
            return 1;
        });
        when(db.queryForObject(eq("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"), eq(String.class), anyString()))
                .thenAnswer(inv -> createdDirectRoom.get());
        when(db.queryForObject(contains("FROM user_block"), eq(Boolean.class), any(), any(), any(), any())).thenReturn(false);
        when(db.queryForObject(contains("FROM friendship"), eq(Boolean.class), any(), any())).thenReturn(true);
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_owner"), anyString())).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("0");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("direct_peer")).thenReturn("u_peer");
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });

        runInSyncTx(false, () -> {
            directRooms.direct(json.valueToTree(fields("peerUserId", "u_peer")), req);
            kv.put(RoomMembersCache.key(createdDirectRoom.get()), "[]");
        });
        assertThat(kv).containsKey(RoomMembersCache.key(createdDirectRoom.get())); // Rollback must NOT evict!

        runInSyncTx(true, () -> {
            directRooms.direct(json.valueToTree(fields("peerUserId", "u_peer")), req);
            kv.put(RoomMembersCache.key(createdDirectRoom.get()), "[]");
        });
        assertThat(kv).doesNotContainKey(RoomMembersCache.key(createdDirectRoom.get())); // Commit MUST evict!

        // Entry 2: GroupRoomsController.join (via create group)
        var createdGroupRoom = new java.util.concurrent.atomic.AtomicReference<String>();
        when(db.update(contains("INSERT INTO room(id,room_type,name,avatar_url,owner_id"), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    createdGroupRoom.set(inv.getArgument(1));
                    return 1;
                });
        when(db.queryForObject(eq("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?"),
                eq(String.class), anyString(), anyString())).thenReturn("1");
        when(db.queryForList(contains("WHERE m.room_id=? AND (m.active=1 OR m.user_id=?)"),
                eq(String.class), anyString(), any())).thenReturn(List.of());

        runInSyncTx(false, () -> {
            groupRooms.create(json.valueToTree(fields("name", "Team")), req);
            kv.put(RoomMembersCache.key(createdGroupRoom.get()), "[]");
        });
        assertThat(kv).containsKey(RoomMembersCache.key(createdGroupRoom.get()));

        runInSyncTx(true, () -> {
            groupRooms.create(json.valueToTree(fields("name", "Team")), req);
            kv.put(RoomMembersCache.key(createdGroupRoom.get()), "[]");
        });
        assertThat(kv).doesNotContainKey(RoomMembersCache.key(createdGroupRoom.get()));

        // Entry 3: GroupRoomsController.leave (via remove)
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_2", "u_member", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList(contains("FROM room WHERE id=? AND room_type='GROUP'"), eq("r_grp")))
                .thenReturn(List.of(Map.of("id", "r_grp", "owner_id", "u_owner", "membership_version", 2)));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_member"), eq("r_grp"))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("0");
            when(rs.getString("membership_version")).thenReturn("2");
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
        when(db.queryForList(contains("FROM room_invite WHERE status='PENDING'"), any(Object[].class))).thenReturn(List.of());
        when(db.queryForObject(eq("SELECT membership_version FROM room WHERE id=?"), eq(String.class), eq("r_grp")))
                .thenReturn("3");

        kv.put(RoomMembersCache.key("r_grp"), "[{\"userId\":\"u_member\",\"memberEpoch\":\"1\",\"joinAfterSeq\":\"0\"}]");
        runInSyncTx(false, () -> groupRooms.leave("r_grp", json.valueToTree(fields("memberEpoch", "1")), req));
        assertThat(kv).containsKey(RoomMembersCache.key("r_grp"));

        runInSyncTx(true, () -> groupRooms.leave("r_grp", json.valueToTree(fields("memberEpoch", "1")), req));
        assertThat(kv).doesNotContainKey(RoomMembersCache.key("r_grp"));

        // Entry 4: GroupRoomsController.kick (via remove) + Redis failure during afterCommit does not throw
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_1", "u_owner", "WINDOWS", Instant.MAX, Map.of()));
        when(db.queryForList(eq("SELECT role FROM room_member WHERE room_id=? AND user_id=? AND active=1"),
                eq(String.class), eq("r_grp"), eq("u_owner"))).thenReturn(List.of("OWNER"));
        when(db.queryForList(eq("SELECT account_type FROM account WHERE id=?"), eq(String.class), eq("u_member")))
                .thenReturn(List.of("HUMAN"));
        when(db.queryForList(eq("SELECT active,role FROM room_member WHERE room_id=? AND user_id=?"), eq("r_grp"), eq("u_member")))
                .thenReturn(List.of(Map.of("active", 1, "role", "MEMBER")));

        kv.put(RoomMembersCache.key("r_grp"), "[{\"userId\":\"u_member\",\"memberEpoch\":\"1\",\"joinAfterSeq\":\"0\"}]");
        runInSyncTx(true, () -> groupRooms.kick("r_grp", "u_member", req));
        assertThat(kv).doesNotContainKey(RoomMembersCache.key("r_grp"));

        // Redis failure during afterCommit is swallowed cleanly.
        when(redis.delete(RoomMembersCache.key("r_grp"))).thenThrow(new RedisConnectionFailureException("redis down"));
        runInSyncTx(true, () -> groupRooms.kick("r_grp", "u_member", req));
    }

    private static void runInSyncTx(boolean commit, Runnable work) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            work.run();
            var syncs = List.copyOf(TransactionSynchronizationManager.getSynchronizations());
            if (commit) {
                for (TransactionSynchronization sync : syncs) {
                    sync.afterCommit();
                }
            } else {
                for (TransactionSynchronization sync : syncs) {
                    sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                }
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
