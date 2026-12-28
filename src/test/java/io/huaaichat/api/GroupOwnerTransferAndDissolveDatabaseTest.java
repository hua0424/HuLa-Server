package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.HostIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class GroupOwnerTransferAndDissolveDatabaseTest {
    private static final org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
            new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                    "127.0.0.1", Integer.parseInt(System.getenv("V2_DISPOSABLE_REDIS_PORT")));

    @org.junit.jupiter.api.BeforeAll static void start() { factory.afterPropertiesSet(); }
    @org.junit.jupiter.api.AfterAll static void stop() { factory.destroy(); }

    private final StringRedisTemplate redis = new StringRedisTemplate(factory);
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            System.getenv("V2_M2_DISPOSABLE_JDBC_URL"), System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
            System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD")));
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(db.getDataSource());
    private final TransactionTemplate tx = new TransactionTemplate(manager);
    private final ObjectMapper json = new ObjectMapper();
    private final BotPolicy policy = new BotPolicy("ALL");
    private final HumanSession sessions = mock(HumanSession.class);
    private final AvatarController avatars = mock(AvatarController.class);
    private final RealtimeRouter routes = mock(RealtimeRouter.class);
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "fixture");
    private final OutboxRelayJob broker = mock(OutboxRelayJob.class);
    private final MessageWindow window = new MessageWindow(redis, outbox,
            new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("broker", broker))
                    .getBeanProvider(OutboxRelayJob.class), 1800, 12, 10);
    private final SendReceipts receipts = new SendReceipts(redis, outbox, 86400);
    private final RoomMembersCache roomMembers = new RoomMembersCache(db, redis, json);
    private final RoomSequence roomSequence = new RoomSequence(redis, db);
    private final GroupChanges changes = new GroupChanges(db, outbox);
    private final AccountController accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class), avatars, true);
    private final Hosts hosts = spy(new Hosts(db, sessions, routes, mock(ApplicationEventPublisher.class), outbox));
    private final GroupRoomsController groups = new GroupRoomsController(db, sessions, changes, avatars, policy, roomMembers, roomSequence);
    private final Bots bots = new Bots(db, sessions, avatars, hosts, groups);
    private final DirectRoomsController directRooms = new DirectRoomsController(db, sessions, outbox, manager, window, receipts, policy, roomMembers, roomSequence);
    private final BotTasks tasks = new BotTasks(db, routes, sessions, hosts, outbox, redis, window, policy, roomMembers, roomSequence);

    private final List<String> createdUsers = new ArrayList<>();
    private final List<String> createdBots = new ArrayList<>();
    private final List<String> createdHosts = new ArrayList<>();
    private final List<String> createdRooms = new ArrayList<>();
    private final List<String> createdInvites = new ArrayList<>();

    @BeforeEach void setUp() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        ReflectionTestUtils.setField(directRooms, "tasks", tasks);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
        when(broker.publish(anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
    }

    @AfterEach void cleanUp() {
        for (String room : createdRooms) {
            redis.delete(List.of(RoomMembersCache.key(room), RoomSequence.key(room), "aichat:v2:recent:" + room));
        }
        tx.executeWithoutResult(s -> {
            for (String room : createdRooms) {
                db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
                db.update("DELETE FROM bot_task WHERE room_id=?", room);
                db.update("DELETE FROM chat_message WHERE room_id=?", room);
                db.update("DELETE FROM room_invite WHERE room_id=?", room);
                db.update("DELETE FROM notification WHERE room_id=?", room);
                db.update("DELETE FROM room_member WHERE room_id=?", room);
                db.update("DELETE FROM room WHERE id=?", room);
            }
            for (String inv : createdInvites) {
                db.update("DELETE FROM outbox_event WHERE sharding_key IN (SELECT id FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?)", inv);
                db.update("DELETE FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?", inv);
                db.update("DELETE FROM room_invite WHERE id=?", inv);
            }
            var allAccounts = new ArrayList<String>();
            allAccounts.addAll(createdUsers);
            allAccounts.addAll(createdBots);
            for (String acc : allAccounts) {
                db.update("DELETE FROM notification WHERE recipient_id=? OR actor_id=?", acc, acc);
                db.update("DELETE FROM room_invite WHERE inviter_id=? OR invitee_id=?", acc, acc);
                db.update("DELETE FROM login_session WHERE account_id=?", acc);
            }
            for (String botId : createdBots) db.update("DELETE FROM bot WHERE bot_id=?", botId);
            for (String hostId : createdHosts) {
                db.update("DELETE FROM login_session WHERE account_id=?", hostId);
                db.update("DELETE FROM bot_host WHERE host_id=?", hostId);
            }
            for (String acc : allAccounts) db.update("DELETE FROM account WHERE id=?", acc);
        });
    }

    private MockHttpServletRequest auth(String userId) {
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_" + userId, userId, "WINDOWS", Instant.MAX, Map.of()));
        return req;
    }

    private String registerHuman(String prefix) {
        var req = new MockHttpServletRequest();
        String u = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
        var resp = accounts.register(json.valueToTree(fields(
                "username", u, "password", "secret123", "displayName", u)), req);
        String uid = json.valueToTree(resp.getBody()).at("/account/id").asText();
        createdUsers.add(uid);
        return uid;
    }

    private String createOnlineHost(MockHttpServletRequest ownerReq, String epoch) {
        String hostId = json.valueToTree(tx.execute(s -> hosts.create(
                json.valueToTree(fields("displayName", "h-dissolve")), ownerReq))).at("/host/hostId").asText();
        createdHosts.add(hostId);
        db.update("UPDATE bot_host SET active_connection_epoch=? WHERE host_id=?", epoch, hostId);
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", epoch)));
        return hostId;
    }

    private String createBot(MockHttpServletRequest ownerReq, String hostId, String sharePolicy) {
        String botId = json.valueToTree(tx.execute(s -> bots.create(
                json.valueToTree(fields("hostId", hostId, "displayName", "bot-dis",
                        "frameworkId", "oar", "sharePolicy", sharePolicy)), ownerReq)))
                .at("/bot/botId").asText();
        createdBots.add(botId);
        return botId;
    }

    private String createGroup(MockHttpServletRequest ownerReq, String name) {
        String roomId = json.valueToTree(tx.execute(s -> groups.create(
                json.valueToTree(fields("name", name)), ownerReq)).getBody()).at("/roomId").asText();
        createdRooms.add(roomId);
        return roomId;
    }

    private void addMemberDirect(String roomId, String userId, String role) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,read_seq,joined_at,updated_at)
                VALUES (?,?,?,1,1,0,0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, userId, role);
    }

    private static void assertProblem(int status, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(ChatApi.Problem.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test
    void transferOwnerAtomicallySwitchesRolesClearsTargetMuteAndAllowsFormerOwnerToLeave() {
        String owner = registerHuman("town");
        String target = registerHuman("ttgt");
        String outsider = registerHuman("tout");
        var ownerReq = auth(owner);
        var targetReq = auth(target);
        var outsiderReq = auth(outsider);
        String hostId = createOnlineHost(ownerReq, "ce_t");
        String botId = createBot(ownerReq, hostId, "PUBLIC");

        String roomId = createGroup(ownerReq, "Transfer Group");
        addMemberDirect(roomId, target, "MEMBER");
        addMemberDirect(roomId, botId, "BOT");

        // Mute target before transferring ownership.
        tx.execute(s -> groups.muteMember(roomId, target, json.valueToTree(fields("durationSeconds", 3600)), ownerReq));

        // Guard checks: non-owner -> 403; outsider -> 404; self or bot -> 400; non-member target -> 404.
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", owner)), targetReq)));
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", target)), outsiderReq)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", owner)), ownerReq)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", botId)), ownerReq)));
        assertProblem(404, "MEMBER_NOT_FOUND",
                () -> tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", outsider)), ownerReq)));

        // Owner cannot leave before transfer.
        assertProblem(409, "GROUP_OWNER_CANNOT_LEAVE",
                () -> tx.execute(s -> groups.leave(roomId, json.valueToTree(fields("memberEpoch", "1")), ownerReq)));

        // Atomic transfer succeeds.
        var res = tx.execute(s -> groups.transferOwner(roomId, json.valueToTree(fields("targetUserId", target)), ownerReq));
        assertEquals(roomId, res.get("roomId"));
        assertEquals(target, res.get("ownerId"));
        assertNotNull(res.get("membershipVersion"));

        assertEquals(target, db.queryForObject("SELECT owner_id FROM room WHERE id=?", String.class, roomId));
        assertEquals("OWNER", db.queryForObject("SELECT role FROM room_member WHERE room_id=? AND user_id=?",
                String.class, roomId, target));
        assertNull(db.queryForObject("SELECT speak_muted_until FROM room_member WHERE room_id=? AND user_id=?",
                Object.class, roomId, target));
        assertEquals("MEMBER", db.queryForObject("SELECT role FROM room_member WHERE room_id=? AND user_id=?",
                String.class, roomId, owner));

        // New owner cannot leave; former owner can leave cleanly!
        assertProblem(409, "GROUP_OWNER_CANNOT_LEAVE",
                () -> tx.execute(s -> groups.leave(roomId, json.valueToTree(fields("memberEpoch", "1")), targetReq)));
        var left = tx.execute(s -> groups.leave(roomId, json.valueToTree(fields("memberEpoch", "1")), ownerReq));
        assertEquals(false, left.get("active"));
    }

    @Test
    void softDissolveKeepsRoomRowExpiresInvitesEvictsCachePushesRoomDissolvedAndInFlightBotReturns404() throws Exception {
        String owner = registerHuman("down");
        String admin = registerHuman("dadm");
        String member = registerHuman("dmem");
        String inviteeHuman = registerHuman("dinv");
        String botOwner = registerHuman("dbown");
        var ownerReq = auth(owner);
        var adminReq = auth(admin);
        var memberReq = auth(member);
        var inviteeReq = auth(inviteeHuman);
        var botOwnerReq = auth(botOwner);

        String hostId = createOnlineHost(ownerReq, "ce_dis_1");
        String botInGroup = createBot(ownerReq, hostId, "PUBLIC");
        String approvalHost = createOnlineHost(botOwnerReq, "ce_dis_2");
        String approvalBot = createBot(botOwnerReq, approvalHost, "APPROVAL");

        String roomId = createGroup(ownerReq, "Dissolve Group");
        addMemberDirect(roomId, admin, "ADMIN");
        addMemberDirect(roomId, member, "MEMBER");
        addMemberDirect(roomId, botInGroup, "BOT");

        // Create two PENDING invites: one for a human, one for an APPROVAL bot (notification goes to botOwner).
        var humanInvResp = tx.execute(s -> groups.invite(roomId, json.valueToTree(fields("targetUserId", inviteeHuman)), ownerReq));
        assertEquals(201, humanInvResp.getStatusCode().value());
        String humanInviteId = json.valueToTree(humanInvResp.getBody()).at("/inviteId").asText();
        createdInvites.add(humanInviteId);

        var botInvResp = tx.execute(s -> groups.invite(roomId, json.valueToTree(fields("targetUserId", approvalBot)), ownerReq));
        assertEquals(201, botInvResp.getStatusCode().value());
        String botInviteId = json.valueToTree(botInvResp.getBody()).at("/inviteId").asText();
        createdInvites.add(botInviteId);

        // Start an in-flight RUNNING bot task before dissolving the group.
        var sendResp = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "@bot start long run"),
                "mentions", List.of(botInGroup))), ownerReq);
        assertEquals(201, sendResp.getStatusCode().value());
        String deliveryId = json.valueToTree(sendResp.getBody()).at("/deliveries/0/deliveryId").asText();
        var conn = new HostIdentity(hostId, "hs_dis", "ce_dis_1");
        when(routes.isCurrentHost(hostId, "ce_dis_1")).thenReturn(true);
        var ack = tx.execute(s -> tasks.receipt(conn, json.valueToTree(fields(
                "deliveryId", deliveryId, "botId", botInGroup))));
        String runId = (String) ack.get("runId");
        assertNotNull(runId);

        // Warm up Redis room:members cache.
        var cachedBefore = roomMembers.activeHumans(roomId);
        assertEquals(3, cachedBefore.size());
        assertNotNull(redis.opsForValue().get(RoomMembersCache.key(roomId)));

        // Non-owner (ADMIN / MEMBER) cannot dissolve -> 403 GROUP_PERMISSION_DENIED; outsider -> 404 ROOM_FORBIDDEN.
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> tx.execute(s -> groups.dissolve(roomId, adminReq)));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> tx.execute(s -> groups.dissolve(roomId, memberReq)));
        assertProblem(404, "ROOM_FORBIDDEN", () -> tx.execute(s -> groups.dissolve(roomId, inviteeReq)));

        // Owner soft-dissolves the group.
        var dissolveResp = tx.execute(s -> groups.dissolve(roomId, ownerReq));
        assertEquals(roomId, dissolveResp.get("roomId"));
        assertEquals(true, dissolveResp.get("dissolved"));
        String dissolvedVersion = (String) dissolveResp.get("membershipVersion");

        // 1. Room row MUST still exist (NO physical DELETE) with dissolved_at set.
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM room WHERE id=?", Integer.class, roomId));
        assertNotNull(db.queryForObject("SELECT dissolved_at FROM room WHERE id=?", Object.class, roomId));

        // 2. All members (including Bot) are active=0 with left_at set.
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM room_member WHERE room_id=? AND active=1", Integer.class, roomId));
        assertEquals(4, db.queryForObject("SELECT COUNT(*) FROM room_member WHERE room_id=? AND left_at IS NOT NULL", Integer.class, roomId));

        // 3. Both PENDING invites & their notifications are EXPIRED.
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM room_invite WHERE id=?", String.class, humanInviteId));
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM room_invite WHERE id=?", String.class, botInviteId));
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?",
                String.class, humanInviteId));
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?",
                String.class, botInviteId));

        // 4. Redis room:members cache was evicted after commit.
        assertNull(redis.opsForValue().get(RoomMembersCache.key(roomId)));

        // 5. Outbox has 1 ROOM_DISSOLVED event carrying the pre-dissolve human recipients snapshot (owner, admin, member) and NOT bot.
        var outboxPayloads = db.queryForList("""
                SELECT payload_json FROM outbox_event WHERE tag='rooms.changed' AND sharding_key=?
                """, String.class, roomId);
        int dissolvedEventCount = 0;
        Set<String> dissolvedRecipients = new HashSet<>();
        for (String raw : outboxPayloads) {
            JsonNode ev = json.readTree(raw);
            if ("ROOM_DISSOLVED".equals(ev.at("/frame/reason").asText())) {
                dissolvedEventCount++;
                assertEquals(roomId, ev.path("roomId").asText());
                assertEquals(dissolvedVersion, ev.at("/frame/membershipVersion").asText());
                for (JsonNode r : ev.path("recipients")) {
                    dissolvedRecipients.add(r.asText());
                }
            }
        }
        assertEquals(1, dissolvedEventCount);
        assertEquals(Set.of(owner, admin, member), dissolvedRecipients);

        // 6. Dissolved group disappears from GET /rooms; invite / send / dissolve again return 404 ROOM_FORBIDDEN;
        //    decide() on expired invite returns 409 INVITE_EXPIRED.
        assertEquals(0, json.valueToTree(directRooms.rooms(50, "", ownerReq)).at("/items").size());
        assertEquals(0, json.valueToTree(directRooms.rooms(50, "", memberReq)).at("/items").size());
        assertProblem(404, "ROOM_FORBIDDEN", () -> tx.execute(s -> groups.dissolve(roomId, ownerReq)));
        assertProblem(404, "ROOM_FORBIDDEN", () -> tx.execute(s -> groups.invite(roomId, json.valueToTree(fields("targetUserId", inviteeHuman)), ownerReq)));
        assertProblem(404, "ROOM_FORBIDDEN", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "after dissolve"))), ownerReq));
        assertProblem(409, "INVITE_EXPIRED",
                () -> tx.execute(s -> groups.decide(humanInviteId, json.valueToTree(fields("decision", "accept")), inviteeReq)));
        assertProblem(409, "INVITE_EXPIRED",
                () -> tx.execute(s -> groups.decide(botInviteId, json.valueToTree(fields("decision", "accept")), botOwnerReq)));

        // 7. In-flight BotTasks.finish() MUST return 404 RUN_NOT_FOUND (NEVER 403 or 500) and persist REJECTED_PERMISSION!
        var hostReq = new MockHttpServletRequest();
        doReturn(new Hosts.Session("hs_dis", hostId)).when(hosts).require(hostReq);
        doReturn(new Hosts.Session("hs_dis", hostId)).when(hosts).byId("hs_dis");
        // Match BotTasks.result()'s @Transactional(noRollbackFor = RejectedPermission.class) semantics.
        ChatApi.Problem err = tx.execute(s -> {
            try {
                tasks.result(runId, json.valueToTree(fields(
                        "state", "COMPLETED",
                        "result", fields("kind", "TEXT", "body", fields("text", "late reply after dissolve")))), hostReq);
                fail("Expected 404 RUN_NOT_FOUND");
                return null;
            } catch (ChatApi.Problem problem) {
                return problem;
            }
        });
        assertNotNull(err);
        assertEquals(404, err.status);
        assertEquals("RUN_NOT_FOUND", err.getMessage());
        assertEquals("REJECTED_PERMISSION",
                db.queryForObject("SELECT state FROM bot_task WHERE run_id=?", String.class, runId));
    }
}
