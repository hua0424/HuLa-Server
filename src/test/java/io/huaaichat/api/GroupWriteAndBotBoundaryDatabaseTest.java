package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.HostIdentity;
import io.huaaichat.attachment.ObjectStoragePort;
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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class GroupWriteAndBotBoundaryDatabaseTest {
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
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private final AttachmentService attachmentService = new AttachmentService(db, storage, 3600);
    private final MessageSender messageSender = new MessageSender(db, attachmentService, window, roomSequence);
    private final GroupChanges changes = new GroupChanges(db, outbox);
    private final AccountController accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class), avatars, true);
    private final Hosts hosts = spy(new Hosts(db, sessions, routes, mock(ApplicationEventPublisher.class), outbox));
    private final GroupRoomsController groups = new GroupRoomsController(db, sessions, changes, avatars, policy, roomMembers, roomSequence);
    private final Bots bots = new Bots(db, sessions, avatars, hosts, groups);
    private final DirectRoomsController directRooms = new DirectRoomsController(db, sessions, outbox, manager, window, receipts, policy, roomMembers, roomSequence, messageSender);
    private final AttachmentsController attachments = new AttachmentsController(db, sessions, storage, attachmentService, policy);
    private final BotTasks tasks = new BotTasks(db, routes, sessions, hosts, outbox, redis, window, policy, roomMembers, roomSequence);

    private final List<String> createdUsers = new ArrayList<>();
    private final List<String> createdBots = new ArrayList<>();
    private final List<String> createdHosts = new ArrayList<>();
    private final List<String> createdRooms = new ArrayList<>();

    @BeforeEach void setUp() throws Exception {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        ReflectionTestUtils.setField(directRooms, "tasks", tasks);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
        ReflectionTestUtils.setField(attachments, "hosts", hosts);
        ReflectionTestUtils.setField(attachments, "tasks", tasks);
        when(broker.publish(anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
        when(storage.presignPut(any(), anyString(), anyLong(), anyString(), any())).thenReturn("https://oss.test/put");
        when(storage.presignGet(any(), anyString(), any(), anyMap())).thenReturn("https://oss.test/get");
        when(storage.statObject(eq(ObjectStoragePort.Area.STAGING), anyString()))
                .thenReturn(new ObjectStoragePort.ObjectStat("hello-file".getBytes(StandardCharsets.UTF_8).length, "text/plain"));
    }

    @AfterEach void cleanUp() {
        for (String room : createdRooms) {
            redis.delete(List.of(RoomMembersCache.key(room), RoomSequence.key(room), "aichat:v2:recent:" + room));
        }
        tx.executeWithoutResult(s -> {
            for (String room : createdRooms) {
                db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
                db.update("DELETE FROM bot_task WHERE room_id=?", room);
                db.update("DELETE FROM attachment WHERE room_id=?", room);
                db.update("DELETE FROM chat_message WHERE room_id=?", room);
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
                db.update("DELETE FROM friendship WHERE pair_low_id=? OR pair_high_id=?", acc, acc);
                db.update("DELETE FROM user_block WHERE blocker_id=? OR blocked_id=?", acc, acc);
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
                json.valueToTree(fields("displayName", "host-619")), ownerReq))).at("/host/hostId").asText();
        createdHosts.add(hostId);
        db.update("UPDATE bot_host SET active_connection_epoch=? WHERE host_id=?", epoch, hostId);
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", epoch)));
        return hostId;
    }

    private String createBot(MockHttpServletRequest ownerReq, String hostId, String sharePolicy) {
        String botId = json.valueToTree(tx.execute(s -> bots.create(
                json.valueToTree(fields("hostId", hostId, "displayName", "bot-619",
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

    private JsonNode presignBody(String filename, long byteSize) {
        return json.valueToTree(fields("fileName", filename, "contentType", "text/plain", "byteSize", byteSize));
    }

    private static void assertProblem(int status, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(ChatApi.Problem.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test
    void muteBlocksTextAndAttachmentUploadsButLeavesReadsDownloadsAndPersonalMuteUntouched() throws Exception {
        String owner = registerHuman("own");
        String admin = registerHuman("adm");
        String member = registerHuman("mem");
        var ownerReq = auth(owner);
        var adminReq = auth(admin);
        var memberReq = auth(member);

        String roomId = createGroup(ownerReq, "Mute Seam Group");
        addMemberDirect(roomId, admin, "ADMIN");
        addMemberDirect(roomId, member, "MEMBER");

        // Owner presigns and sends a FILE message before muting so member can read & download while muted.
        var uploaded = attachments.presign(roomId, presignBody("notes.txt", "hello-file".getBytes(StandardCharsets.UTF_8).length), ownerReq);
        assertEquals(201, uploaded.getStatusCode().value());
        String attachmentId = json.valueToTree(uploaded.getBody()).at("/attachmentId").asText();
        var fileMsg = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "FILE",
                "body", fields("attachmentId", attachmentId))), ownerReq);
        assertEquals(201, fileMsg.getStatusCode().value());

        // Personal room_member.muted (Do-Not-Disturb) must NEVER block sending!
        tx.executeWithoutResult(s -> directRooms.preferences(roomId, json.valueToTree(fields(
                "memberEpoch", "1", "muted", true)), memberReq));
        var dndSend = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "dnd-can-speak"))), memberReq);
        assertEquals(201, dndSend.getStatusCode().value());

        // Enable allMuted: MEMBER is blocked on both text send and attachment presign with 403 ROOM_MUTED;
        // ADMIN and OWNER can still speak and upload.
        tx.executeWithoutResult(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), ownerReq));
        assertProblem(403, "ROOM_MUTED", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "blocked-by-room-mute"))), memberReq));
        assertProblem(403, "ROOM_MUTED", () -> attachments.presign(roomId, presignBody("nope.txt", 7), memberReq));

        var adminSend = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "admin-exempt"))), adminReq);
        assertEquals(201, adminSend.getStatusCode().value());

        // Individual mute overrides allMuted -> 403 MEMBER_MUTED (for both MEMBER and ADMIN).
        tx.executeWithoutResult(s -> groups.muteMember(roomId, member, json.valueToTree(fields("durationSeconds", 600)), ownerReq));
        tx.executeWithoutResult(s -> groups.muteMember(roomId, admin, json.valueToTree(fields("durationSeconds", 600)), ownerReq));
        assertProblem(403, "MEMBER_MUTED", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "double-muted-member"))), memberReq));
        assertProblem(403, "MEMBER_MUTED", () -> attachments.presign(roomId, presignBody("nope2.txt", 7), memberReq));
        assertProblem(403, "MEMBER_MUTED", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "muted-admin"))), adminReq));

        // Read paths & download & nickname remain completely unaffected for muted members.
        var history = directRooms.messages(roomId, null, 20, memberReq);
        assertTrue(json.valueToTree(history).at("/messages").size() >= 2);
        var roomList = directRooms.rooms(50, "", memberReq);
        var groupNode = json.valueToTree(roomList).at("/items/0");
        assertEquals("MEMBER", groupNode.at("/myRole").asText());
        assertTrue(groupNode.at("/allMuted").asBoolean());
        assertFalse(groupNode.at("/mySpeakMutedUntil").isNull());
        assertTrue(groupNode.at("/muted").asBoolean()); // personal DND preserved!

        var downloadReq = auth(member);
        downloadReq.setMethod("GET");
        var downloadResp = attachments.content(attachmentId, downloadReq);
        assertEquals(302, downloadResp.getStatusCode().value());

        tx.executeWithoutResult(s -> groups.nickname(roomId, json.valueToTree(fields(
                "memberEpoch", "1", "nicknameInRoom", "QuietNick")), memberReq));
    }

    @Test
    void mentionMutedBotReturns403BotMutedWhileAllMutedAllowsManagerMentionAndBotReply() {
        String owner = registerHuman("bown");
        String admin = registerHuman("badm");
        String member = registerHuman("bmem");
        var ownerReq = auth(owner);
        var adminReq = auth(admin);
        var memberReq = auth(member);

        String hostId = createOnlineHost(ownerReq, "ce_host_619");
        String botId = createBot(ownerReq, hostId, "PUBLIC");
        String roomId = createGroup(ownerReq, "Bot Mute Group");
        addMemberDirect(roomId, admin, "ADMIN");
        addMemberDirect(roomId, member, "MEMBER");
        addMemberDirect(roomId, botId, "BOT");

        // Enable allMuted: manager (ADMIN) can @Bot and Bot reply succeeds via BotTasks.finish()!
        tx.executeWithoutResult(s -> groups.update(roomId, json.valueToTree(fields("allMuted", true)), ownerReq));
        var mentionResp = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "@bot help"),
                "mentions", List.of(botId))), adminReq);
        assertEquals(201, mentionResp.getStatusCode().value());
        String deliveryId = json.valueToTree(mentionResp.getBody()).at("/deliveries/0/deliveryId").asText();
        assertFalse(deliveryId.isEmpty());

        // Host accepts & finishes while allMuted is ON -> succeeds!
        var conn = new HostIdentity(hostId, "hs_1", "ce_host_619");
        when(routes.isCurrentHost(hostId, "ce_host_619")).thenReturn(true);
        var ack = tx.execute(s -> tasks.receipt(conn, json.valueToTree(fields(
                "deliveryId", deliveryId, "botId", botId))));
        String runId = (String) ack.get("runId");
        assertNotNull(runId);

        // Mute the Bot individually AFTER the task is already in-flight (in-flight task is NOT killed).
        tx.executeWithoutResult(s -> groups.muteMember(roomId, botId, json.valueToTree(fields("durationSeconds", 600)), adminReq));

        // New @Bot mentions from ANY user (owner, admin, member after allMuted off) fail with 403 BOT_MUTED!
        assertProblem(403, "BOT_MUTED", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "hey muted bot"),
                "mentions", List.of(botId))), ownerReq));
        tx.executeWithoutResult(s -> groups.update(roomId, json.valueToTree(fields("allMuted", false)), ownerReq));
        assertProblem(403, "BOT_MUTED", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "member ping muted bot"),
                "mentions", List.of(botId))), memberReq));

        // Mentioning an invalid user alongside muted Bot still fails with 400 INVALID_ARGUMENT.
        assertProblem(400, "INVALID_ARGUMENT", () -> directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "invalid + muted"),
                "mentions", List.of(botId, "u_nonexistent_619"))), ownerReq));

        // Meanwhile the already in-flight task finishes normally without being killed!
        var hostReq = new MockHttpServletRequest();
        doReturn(new Hosts.Session("hs_1", hostId)).when(hosts).require(hostReq);
        doReturn(new Hosts.Session("hs_1", hostId)).when(hosts).byId("hs_1");
        var finish = tx.execute(s -> tasks.result(runId, json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "Bot answer under allMuted")))), hostReq));
        assertEquals("COMPLETED", finish.get("state"));

        // Unmuting the Bot restores @Bot mentions.
        tx.executeWithoutResult(s -> groups.unmuteMember(roomId, botId, adminReq));
        var afterUnmute = directRooms.send(roomId, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "welcome back bot"),
                "mentions", List.of(botId))), memberReq);
        assertEquals(201, afterUnmute.getStatusCode().value());
    }
}
