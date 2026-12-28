package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
class GroupAdminAndMuteDatabaseTest {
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

    private final List<String> createdUsers = new ArrayList<>();
    private final List<String> createdBots = new ArrayList<>();
    private final List<String> createdHosts = new ArrayList<>();
    private final List<String> createdRooms = new ArrayList<>();

    @BeforeEach void setUp() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        when(broker.publish(anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
        when(avatars.avatarUrl(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node.hasNonNull("avatarUrl") ? node.get("avatarUrl").asText() : null;
        });
    }

    @AfterEach void cleanUp() {
        for (String room : createdRooms) {
            redis.delete(List.of(RoomMembersCache.key(room), RoomSequence.key(room), "aichat:v2:recent:" + room));
        }
        tx.executeWithoutResult(s -> {
            for (String room : createdRooms) {
                db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
                db.update("DELETE FROM bot_task WHERE room_id=?", room);
                db.update("DELETE FROM room_invite WHERE room_id=?", room);
                db.update("DELETE FROM notification WHERE room_id=?", room);
                db.update("DELETE FROM room_member WHERE room_id=?", room);
                db.update("DELETE FROM room WHERE id=?", room);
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

    private String createBot(MockHttpServletRequest ownerReq) {
        String hostId = json.valueToTree(tx.execute(s -> hosts.create(
                json.valueToTree(fields("displayName", "h619")), ownerReq))).at("/host/hostId").asText();
        createdHosts.add(hostId);
        db.update("UPDATE bot_host SET active_connection_epoch='ce_1' WHERE host_id=?", hostId);
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", "ce_1")));
        String botId = json.valueToTree(tx.execute(s -> bots.create(
                json.valueToTree(fields("hostId", hostId, "displayName", "bot-adm",
                        "frameworkId", "oar", "sharePolicy", "PUBLIC")), ownerReq)))
                .at("/bot/botId").asText();
        createdBots.add(botId);
        return botId;
    }

    private String createGroup(MockHttpServletRequest ownerReq, String name, String avatarUrl) {
        var body = avatarUrl == null ? fields("name", name) : fields("name", name, "avatarUrl", avatarUrl);
        String roomId = json.valueToTree(tx.execute(s -> groups.create(
                json.valueToTree(body), ownerReq)).getBody()).at("/roomId").asText();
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
    void partialPatchAllMutedAdminPromotionAutoUnmuteMuteOverwriteAndRejoinClearsMute() throws Exception {
        String owner = registerHuman("gown");
        String admin1 = registerHuman("gadm1");
        String admin2 = registerHuman("gadm2");
        String member = registerHuman("gmem");
        String outsider = registerHuman("gout");
        var ownerReq = auth(owner);
        var admin1Req = auth(admin1);
        var memberReq = auth(member);
        var outsiderReq = auth(outsider);
        String botId = createBot(ownerReq);

        String roomId = createGroup(ownerReq, "Original Name", "https://cdn.example/avatar.png");
        addMemberDirect(roomId, admin1, "MEMBER");
        addMemberDirect(roomId, admin2, "MEMBER");
        addMemberDirect(roomId, member, "MEMBER");
        addMemberDirect(roomId, botId, "BOT");

        // 1. Active non-manager gets 403 GROUP_PERMISSION_DENIED on update/kick; outsider gets 404 ROOM_FORBIDDEN.
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), memberReq)));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.kick(roomId, admin1, memberReq)));
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> tx.execute(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), outsiderReq)));
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> tx.execute(s -> groups.kick(roomId, member, outsiderReq)));

        // 2. Partial PATCH { allMuted: true } preserves name & avatarUrl; idempotent PATCH does not bump version.
        var patch1 = tx.execute(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), ownerReq));
        assertEquals("Original Name", patch1.get("name"));
        assertEquals("https://cdn.example/avatar.png", patch1.get("avatarUrl"));
        assertEquals(true, patch1.get("allMuted"));
        String vAfterAllMuted = (String) patch1.get("membershipVersion");
        assertEquals("2", vAfterAllMuted);

        var patchIdem = tx.execute(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), ownerReq));
        assertEquals(vAfterAllMuted, patchIdem.get("membershipVersion"));

        // 3. Mute admin1 first, then promote admin1 to ADMIN -> auto-clears speak_muted_until!
        var muteAdmin1 = tx.execute(s -> groups.muteMember(roomId, admin1,
                json.valueToTree(fields("durationSeconds", 3600)), ownerReq));
        assertNotNull(muteAdmin1.get("speakMutedUntil"));

        var promoted = tx.execute(s -> groups.setAdmin(roomId, admin1, ownerReq));
        assertEquals("ADMIN", promoted.get("role"));
        assertNull(db.queryForObject("SELECT speak_muted_until FROM room_member WHERE room_id=? AND user_id=?",
                Object.class, roomId, admin1));

        // Bot and self cannot be made admin (400 INVALID_ARGUMENT); non-owner cannot setAdmin (403); non-member 404.
        assertProblem(400, "INVALID_ARGUMENT", () -> tx.execute(s -> groups.setAdmin(roomId, botId, ownerReq)));
        assertProblem(400, "INVALID_ARGUMENT", () -> tx.execute(s -> groups.setAdmin(roomId, owner, ownerReq)));
        assertProblem(404, "MEMBER_NOT_FOUND", () -> tx.execute(s -> groups.setAdmin(roomId, outsider, ownerReq)));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> tx.execute(s -> groups.setAdmin(roomId, admin2, admin1Req)));

        // Promote admin2 too; admin1 can edit group & toggle allMuted, but CANNOT mute/kick admin2 or owner.
        tx.execute(s -> groups.setAdmin(roomId, admin2, ownerReq));
        var adminPatch = tx.execute(s -> groups.update(roomId, json.valueToTree(fields("allMuted", false)), admin1Req));
        assertEquals("Original Name", adminPatch.get("name"));
        assertEquals(false, adminPatch.get("allMuted"));

        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.muteMember(roomId, admin2, json.valueToTree(fields("durationSeconds", 60)), admin1Req)));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.muteMember(roomId, owner, json.valueToTree(fields("durationSeconds", 60)), admin1Req)));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.kick(roomId, admin2, admin1Req)));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.kick(roomId, owner, admin1Req)));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> tx.execute(s -> groups.kick(roomId, owner, ownerReq)));

        // 4. Repeat PUT /mute overwrites duration (timed -> longer timed -> permanent) and invalid durationSeconds -> 400.
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.muteMember(roomId, member, outbox.parse("{\"durationSeconds\":0}"), admin1Req)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.muteMember(roomId, member, outbox.parse("{\"durationSeconds\":31536001}"), admin1Req)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.muteMember(roomId, member, outbox.parse("{\"durationSeconds\":12.5}"), admin1Req)));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> tx.execute(s -> groups.muteMember(roomId, member, outbox.parse("{}"), admin1Req)));

        var m1 = tx.execute(s -> groups.muteMember(roomId, member, json.valueToTree(fields("durationSeconds", 60)), admin1Req));
        Instant until1 = Instant.parse((String) m1.get("speakMutedUntil"));
        var m2 = tx.execute(s -> groups.muteMember(roomId, member, json.valueToTree(fields("durationSeconds", 7200)), admin1Req));
        Instant until2 = Instant.parse((String) m2.get("speakMutedUntil"));
        assertTrue(until2.isAfter(until1.plusSeconds(3600)));

        var mPerm = tx.execute(s -> groups.muteMember(roomId, member, outbox.parse("{\"durationSeconds\":null}"), admin1Req));
        assertEquals("9999-12-31T00:00:00.000Z", mPerm.get("speakMutedUntil"));

        // Verify GET /members projects speakMutedUntil & ADMIN role and keeps ORDER BY user_id.
        var membersResp = json.valueToTree(groups.members(roomId, "", 100, ownerReq));
        var items = membersResp.at("/items");
        List<String> ids = new ArrayList<>();
        Map<String, JsonNode> byId = new HashMap<>();
        for (JsonNode item : items) {
            String uid = item.at("/userId").asText();
            ids.add(uid);
            byId.put(uid, item);
        }
        var sorted = new ArrayList<>(ids);
        Collections.sort(sorted);
        assertEquals(sorted, ids);
        assertEquals("ADMIN", byId.get(admin1).at("/role").asText());
        assertTrue(byId.get(admin1).at("/speakMutedUntil").isNull());
        assertEquals("9999-12-31T00:00:00.000Z", byId.get(member).at("/speakMutedUntil").asText());

        // 5. ADMIN kicks muted member; member re-joins via invite+decide -> join() resets speak_muted_until = NULL!
        tx.execute(s -> groups.kick(roomId, member, admin1Req));
        var invResp = tx.execute(s -> groups.invite(roomId, json.valueToTree(fields("targetUserId", member)), ownerReq));
        assertEquals(201, invResp.getStatusCode().value());
        String inviteId = json.valueToTree(invResp.getBody()).at("/inviteId").asText();
        tx.execute(s -> groups.decide(inviteId, json.valueToTree(fields("decision", "accept")), memberReq));

        assertNull(db.queryForObject("SELECT speak_muted_until FROM room_member WHERE room_id=? AND user_id=?",
                Object.class, roomId, member));
        assertEquals("2", db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                String.class, roomId, member));

        // 6. Expired mute automatically reports null in GET /rooms and GET /members without any background job.
        db.update("""
                UPDATE room_member SET speak_muted_until=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND
                WHERE room_id=? AND user_id=?
                """, roomId, member);
        var roomsResp = json.valueToTree(directRooms.rooms(50, "", memberReq));
        assertTrue(roomsResp.at("/items/0/mySpeakMutedUntil").isNull());
        var membersAfterExpire = json.valueToTree(groups.members(roomId, "", 100, ownerReq));
        for (JsonNode item : membersAfterExpire.at("/items")) {
            if (member.equals(item.at("/userId").asText())) {
                assertTrue(item.at("/speakMutedUntil").isNull());
            }
        }

        // 7. Demote admin1 back to MEMBER (and idempotent second call).
        var demoted = tx.execute(s -> groups.removeAdmin(roomId, admin1, ownerReq));
        assertEquals("MEMBER", demoted.get("role"));
        String vDemoted = (String) demoted.get("membershipVersion");
        var demotedIdem = tx.execute(s -> groups.removeAdmin(roomId, admin1, ownerReq));
        assertEquals(vDemoted, demotedIdem.get("membershipVersion"));
    }
}
