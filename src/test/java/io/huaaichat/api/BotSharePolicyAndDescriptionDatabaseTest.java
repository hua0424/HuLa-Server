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

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static io.huaaichat.api.ChatApi.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class BotSharePolicyAndDescriptionDatabaseTest {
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
    private final HumanSession realSessions = new HumanSession(db, redis, "", false, "");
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
    private final ContactsController contacts = new ContactsController(db, sessions, outbox, changes, policy);
    private final NotificationsController notifications = new NotificationsController(db, sessions, changes, true);
    private final DirectRoomsController directRooms = new DirectRoomsController(db, sessions, outbox, manager, window, receipts, policy, roomMembers, roomSequence, messageSender);
    private final AttachmentsController attachments = new AttachmentsController(db, sessions, storage, attachmentService, policy);
    private final BotTasks tasks = new BotTasks(db, routes, sessions, hosts, outbox, redis, window, policy, roomMembers, roomSequence);
    private final ChatMaintenance maintenance = new ChatMaintenance(db, storage, attachments);

    private final List<String> createdUsers = new ArrayList<>();
    private final List<String> createdBots = new ArrayList<>();
    private final List<String> createdHosts = new ArrayList<>();
    private final List<String> createdRooms = new ArrayList<>();
    private final List<String> createdRequests = new ArrayList<>();
    private final List<String> createdInvites = new ArrayList<>();

    @BeforeEach void setUp() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        ReflectionTestUtils.setField(directRooms, "tasks", tasks);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
        ReflectionTestUtils.setField(attachments, "hosts", hosts);
        ReflectionTestUtils.setField(attachments, "tasks", tasks);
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
                db.update("DELETE FROM attachment WHERE room_id=?", room);
                db.update("DELETE FROM chat_message WHERE room_id=?", room);
                db.update("DELETE FROM room_invite WHERE room_id=?", room);
                db.update("DELETE FROM notification WHERE room_id=?", room);
                db.update("DELETE FROM room_member WHERE room_id=?", room);
                db.update("DELETE FROM room WHERE id=?", room);
            }
            for (String reqId : createdRequests) {
                db.update("DELETE FROM notification WHERE kind='CONTACT_REQUEST' AND subject_id=?", reqId);
                db.update("DELETE FROM contact_request WHERE id=?", reqId);
            }
            for (String invId : createdInvites) {
                db.update("DELETE FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?", invId);
                db.update("DELETE FROM room_invite WHERE id=?", invId);
            }
            var allAccounts = new ArrayList<String>();
            allAccounts.addAll(createdUsers);
            allAccounts.addAll(createdBots);
            for (String acc : allAccounts) {
                db.update("DELETE FROM notification WHERE recipient_id=? OR actor_id=?", acc, acc);
                db.update("DELETE FROM contact_request WHERE requester_id=? OR target_id=?", acc, acc);
                db.update("DELETE FROM room_invite WHERE inviter_id=? OR invitee_id=?", acc, acc);
                db.update("DELETE FROM friendship WHERE pair_low_id=? OR pair_high_id=?", acc, acc);
                db.update("DELETE FROM user_block WHERE blocker_id=? OR blocked_id=?", acc, acc);
                db.update("DELETE FROM login_session WHERE account_id=?", acc);
            }
            for (String botId : createdBots) {
                db.update("DELETE FROM bot WHERE bot_id=?", botId);
            }
            for (String hostId : createdHosts) {
                db.update("DELETE FROM login_session WHERE account_id=?", hostId);
                db.update("DELETE FROM bot_host WHERE host_id=?", hostId);
            }
            for (String acc : allAccounts) {
                db.update("DELETE FROM account WHERE id=?", acc);
            }
        });
    }

    private MockHttpServletRequest auth(String userId) {
        var req = new MockHttpServletRequest();
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_" + userId, userId, "WINDOWS", Instant.MAX, Map.of()));
        return req;
    }

    private String registerHuman(String username, String displayName) {
        var req = new MockHttpServletRequest();
        var resp = accounts.register(json.valueToTree(fields(
                "username", username, "password", "secret123", "displayName", displayName)), req);
        assertEquals(201, resp.getStatusCode().value());
        String uid = json.valueToTree(resp.getBody()).at("/account/id").asText();
        createdUsers.add(uid);
        return uid;
    }

    private String createOnlineHost(MockHttpServletRequest ownerReq, String epoch) {
        String hostId = json.valueToTree(tx.execute(s -> hosts.create(
                json.valueToTree(fields("displayName", "test-host")), ownerReq))).at("/host/hostId").asText();
        createdHosts.add(hostId);
        db.update("UPDATE bot_host SET active_connection_epoch=? WHERE host_id=?", epoch, hostId);
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", epoch)));
        return hostId;
    }

    private String createBot(MockHttpServletRequest ownerReq, String hostId, Map<String, Object> extra) {
        var payload = new LinkedHashMap<String, Object>(fields("hostId", hostId, "displayName", "ShareBot618", "frameworkId", "codex"));
        payload.putAll(extra);
        var resp = json.valueToTree(tx.execute(s -> bots.create(json.valueToTree(payload), ownerReq))).path("bot");
        String botId = resp.path("botId").asText();
        createdBots.add(botId);
        return botId;
    }

    private static void assertProblem(int status, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(Problem.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test
    void descriptionProjectionsNormalizationSearchFilterAndPersonaIsolation() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ownerId = registerHuman("own618_" + suffix, "Owner618");
        String otherId = registerHuman("oth618_" + suffix, "Other618");
        var ownerReq = auth(ownerId);
        var otherReq = auth(otherId);

        // 1. AccountController login + HumanSession.lookup (/auth/session projection) + standalone PATCH /me/profile
        var loginResp = json.valueToTree(accounts.login(json.valueToTree(fields(
                "username", "own618_" + suffix, "password", "secret123", "clientType", "WINDOWS")), new MockHttpServletRequest()).getBody());
        assertTrue(loginResp.at("/account/description").isNull());
        String realSessionId = loginResp.path("sessionId").asText();

        var patchedProfile = json.valueToTree(accounts.profile(
                json.valueToTree(fields("description", "  专注系统设计  ")), ownerReq)).path("account");
        assertEquals("专注系统设计", patchedProfile.path("description").asText());
        assertEquals("Owner618", patchedProfile.path("displayName").asText());
        assertEquals("专注系统设计", realSessions.byId(realSessionId).account().get("description"));

        var clearedProfile = json.valueToTree(accounts.profile(
                json.valueToTree(fields("description", "   \t  ")), ownerReq)).path("account");
        assertTrue(clearedProfile.path("description").isNull());
        assertProblem(400, "INVALID_ARGUMENT", () -> accounts.profile(
                json.valueToTree(fields("description", "a".repeat(257))), ownerReq));
        accounts.profile(json.valueToTree(fields("description", "后端工程师")), ownerReq);

        // 2. Bots create (default PRIVATE, invalid sharePolicy -> 400) & patch (only description/sharePolicy keeps configVersion)
        String hostId = createOnlineHost(ownerReq, "ep_1");
        assertProblem(400, "INVALID_ARGUMENT", () -> tx.execute(s -> bots.create(json.valueToTree(fields(
                "hostId", hostId, "displayName", "Bad", "sharePolicy", "INVALID")), ownerReq)));

        String uniqueName = "星尘助手_" + suffix;
        String botId = createBot(ownerReq, hostId, fields(
                "displayName", uniqueName, "description", "  公开简介A  ", "persona", "PRIVATE_SYSTEM_PROMPT"));
        var listed = json.valueToTree(bots.list(hostId, ownerReq)).at("/items/0");
        assertEquals("PRIVATE", listed.path("sharePolicy").asText());
        assertEquals("公开简介A", listed.path("description").asText());
        assertEquals("PRIVATE_SYSTEM_PROMPT", listed.path("persona").asText());
        assertEquals("1", listed.path("configVersion").asText());
        assertEquals("1", listed.path("contextGeneration").asText());

        // Patch ONLY description + sharePolicy -> configVersion & contextGeneration MUST NOT increment
        var patchedBot = json.valueToTree(tx.execute(s -> bots.patch(botId, json.valueToTree(fields(
                "description", "  公开简介B  ", "sharePolicy", "PUBLIC")), ownerReq))).path("bot");
        assertEquals("PUBLIC", patchedBot.path("sharePolicy").asText());
        assertEquals("公开简介B", patchedBot.path("description").asText());
        assertEquals("1", patchedBot.path("configVersion").asText());
        assertEquals("1", patchedBot.path("contextGeneration").asText());

        // Switch back to PRIVATE -> account.status stays ACTIVE, users/batch still returns it with description and NO persona
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PRIVATE")), ownerReq));
        assertEquals("ACTIVE", db.queryForObject("SELECT status FROM account WHERE id=?", String.class, botId));
        var batched = json.valueToTree(accounts.batch(json.valueToTree(fields("userIds", List.of(botId, ownerId))), otherReq));
        assertEquals("公开简介B", batched.at("/users/" + botId + "/description").asText());
        assertTrue(batched.at("/users/" + botId + "/persona").isMissingNode());
        assertEquals("后端工程师", batched.at("/users/" + ownerId + "/description").asText());

        // Search filter: owner sees own PRIVATE bot; non-owner does NOT see PRIVATE or deleted bot; non-owner sees APPROVAL/PUBLIC
        assertEquals(List.of(botId), json.valueToTree(accounts.search(uniqueName, "", 20, ownerReq)).findValuesAsText("id"));
        assertEquals(List.of(), json.valueToTree(accounts.search(uniqueName, "", 20, otherReq)).findValuesAsText("id"));
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PUBLIC")), ownerReq));
        var otherSearch = json.valueToTree(accounts.search(uniqueName, "", 20, otherReq)).at("/items/0");
        assertEquals(botId, otherSearch.path("id").asText());
        assertEquals("公开简介B", otherSearch.path("description").asText());
        assertTrue(otherSearch.path("persona").isMissingNode());

        // 3. ContactsController.request (auto-accept branch) & ContactsController.contacts
        var added = json.valueToTree(tx.execute(s -> contacts.request(
                json.valueToTree(fields("targetUserId", botId)), otherReq)).getBody());
        assertTrue(added.path("autoAccepted").asBoolean());
        assertEquals("公开简介B", added.at("/contact/user/description").asText());
        assertTrue(added.at("/contact/user/persona").isMissingNode());

        var contactList = json.valueToTree(contacts.contacts("", 50, otherReq)).at("/items/0/user");
        assertEquals("公开简介B", contactList.path("description").asText());
        assertTrue(contactList.path("persona").isMissingNode());

        // 4. GroupRoomsController.members projection
        String groupId = json.valueToTree(tx.execute(s -> groups.create(
                json.valueToTree(fields("name", "DescGroup")), otherReq)).getBody()).path("roomId").asText();
        createdRooms.add(groupId);
        tx.execute(s -> groups.invite(groupId, json.valueToTree(fields("targetUserId", botId)), otherReq));
        var members = json.valueToTree(groups.members(groupId, "", 50, otherReq)).path("items");
        JsonNode botMember = null;
        for (var m : members) {
            if (botId.equals(m.path("userId").asText())) botMember = m.path("user");
        }
        assertNotNull(botMember);
        assertEquals("公开简介B", botMember.path("description").asText());
        assertTrue(botMember.path("persona").isMissingNode());
    }

    @Test
    void approvalFlowPayloadPrivateAcceptRollbackExpiryAndBlockBoundary() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ownerId = registerHuman("apOwn_" + suffix, "ApOwner");
        String otherId = registerHuman("apOth_" + suffix, "ApOther");
        String thirdId = registerHuman("apThd_" + suffix, "ApThird");
        var ownerReq = auth(ownerId);
        var otherReq = auth(otherId);
        var thirdReq = auth(thirdId);
        String hostId = createOnlineHost(ownerReq, "ep_2");

        String botId = createBot(ownerReq, hostId, fields("displayName", "ApprovalBot", "sharePolicy", "APPROVAL"));

        // 1. Contact request approval flow + payload_json + PRIVATE accept allowed + ALREADY_CONTACTS
        var crResp = tx.execute(s -> contacts.request(json.valueToTree(fields(
                "targetUserId", botId, "greeting", "请通过")), otherReq));
        assertEquals(201, crResp.getStatusCode().value());
        String crId = json.valueToTree(crResp.getBody()).at("/contactRequest/requestId").asText();
        createdRequests.add(crId);

        // Human-to-human request has NO payload
        var humanCr = tx.execute(s -> contacts.request(json.valueToTree(fields(
                "targetUserId", ownerId, "greeting", "hi")), thirdReq));
        createdRequests.add(json.valueToTree(humanCr.getBody()).at("/contactRequest/requestId").asText());

        var ownerNotices = json.valueToTree(notifications.notifications("", 30, ownerReq)).path("items");
        JsonNode botCrNotice = null;
        JsonNode humanCrNotice = null;
        for (var n : ownerNotices) {
            if (crId.equals(n.path("subjectId").asText())) botCrNotice = n;
            if (thirdId.equals(n.path("actorId").asText())) humanCrNotice = n;
        }
        assertNotNull(botCrNotice);
        assertEquals(botId, botCrNotice.at("/payload/targetBotId").asText());
        assertEquals("ApprovalBot", botCrNotice.at("/payload/targetBotName").asText());
        assertEquals("请通过", botCrNotice.at("/payload/greeting").asText());
        assertNotNull(humanCrNotice);
        assertTrue(humanCrNotice.path("payload").isMissingNode());

        // Non-owner cannot decide
        assertProblem(404, "CONTACT_REQUEST_NOT_FOUND", () -> tx.execute(s -> contacts.decide(
                crId, json.valueToTree(fields("decision", "accept")), otherReq)));

        // Switch bot to PRIVATE -> owner accepting old PENDING request MUST succeed and link Pair(other, bot)
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PRIVATE")), ownerReq));
        var decidedCr = json.valueToTree(tx.execute(s -> contacts.decide(
                crId, json.valueToTree(fields("decision", "accept")), ownerReq))).path("contactRequest");
        assertEquals("ACCEPTED", decidedCr.path("status").asText());
        assertEquals(botId, decidedCr.path("targetUserId").asText());
        assertTrue(ContactsController.isFriend(db, ContactsController.Pair.of(otherId, botId)));
        assertFalse(ContactsController.isFriend(db, ContactsController.Pair.of(otherId, ownerId)));

        // Already friends -> 409 ALREADY_CONTACTS on APPROVAL bot
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "APPROVAL")), ownerReq));
        assertProblem(409, "ALREADY_CONTACTS", () -> tx.execute(s -> contacts.request(
                json.valueToTree(fields("targetUserId", botId)), otherReq)));

        // 2. Disabled/deleted bot on contact accept -> 409 CONTACT_REQUEST_EXPIRED with clean rollback (no EXPIRED write/outbox), decline still works
        String bot2 = createBot(ownerReq, hostId, fields("displayName", "DisabledBot", "sharePolicy", "APPROVAL"));
        String cr2 = json.valueToTree(tx.execute(s -> contacts.request(
                json.valueToTree(fields("targetUserId", bot2)), otherReq)).getBody()).at("/contactRequest/requestId").asText();
        createdRequests.add(cr2);
        tx.execute(s -> bots.patch(bot2, json.valueToTree(fields("enabled", false)), ownerReq));
        int outboxBefore = db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tag='notifications.changed'", Integer.class);
        assertProblem(409, "CONTACT_REQUEST_EXPIRED", () -> tx.execute(s -> contacts.decide(
                cr2, json.valueToTree(fields("decision", "accept")), ownerReq)));
        assertEquals("PENDING", db.queryForObject("SELECT status FROM contact_request WHERE id=?", String.class, cr2));
        assertEquals("PENDING", db.queryForObject(
                "SELECT status FROM notification WHERE kind='CONTACT_REQUEST' AND subject_id=?", String.class, cr2));
        assertEquals(outboxBefore, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tag='notifications.changed'", Integer.class));
        assertEquals("DECLINED", json.valueToTree(tx.execute(s -> contacts.decide(
                cr2, json.valueToTree(fields("decision", "decline")), ownerReq))).at("/contactRequest/status").asText());

        // 3. Group invite approval + payload_json + PRIVATE accept + role='BOT'
        String groupId = json.valueToTree(tx.execute(s -> groups.create(
                json.valueToTree(fields("name", "ApprovalGroup")), otherReq)).getBody()).path("roomId").asText();
        createdRooms.add(groupId);
        var invResp = tx.execute(s -> groups.invite(groupId, json.valueToTree(fields("targetUserId", botId)), otherReq));
        assertEquals(201, invResp.getStatusCode().value());
        String invId = json.valueToTree(invResp.getBody()).path("inviteId").asText();
        createdInvites.add(invId);
        var invNotice = json.valueToTree(notifications.notifications("", 30, ownerReq)).path("items");
        JsonNode foundInvNotice = null;
        for (var n : invNotice) {
            if (invId.equals(n.path("subjectId").asText())) foundInvNotice = n;
        }
        assertNotNull(foundInvNotice);
        assertEquals(botId, foundInvNotice.at("/payload/targetBotId").asText());
        assertEquals("ApprovalBot", foundInvNotice.at("/payload/targetBotName").asText());
        assertEquals("ApprovalGroup", foundInvNotice.at("/payload/roomName").asText());

        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PRIVATE")), ownerReq));
        var decidedInv = json.valueToTree(tx.execute(s -> groups.decide(
                invId, json.valueToTree(fields("decision", "accept")), ownerReq)));
        assertEquals("ACCEPTED", decidedInv.path("status").asText());
        assertEquals(botId, decidedInv.path("targetUserId").asText());
        assertEquals("BOT", db.queryForObject("SELECT role FROM room_member WHERE room_id=? AND user_id=?",
                String.class, groupId, botId));

        // 4. Deleted bot on group invite accept -> 409 INVITE_EXPIRED rollback; decline succeeds
        String bot3 = createBot(ownerReq, hostId, fields("displayName", "DelBot", "sharePolicy", "APPROVAL"));
        String inv3 = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", bot3)), otherReq)).getBody()).path("inviteId").asText();
        createdInvites.add(inv3);
        tx.executeWithoutResult(s -> bots.delete(bot3, ownerReq));
        assertProblem(409, "INVITE_EXPIRED", () -> tx.execute(s -> groups.decide(
                inv3, json.valueToTree(fields("decision", "accept")), ownerReq)));
        assertEquals("PENDING", db.queryForObject("SELECT status FROM room_invite WHERE id=?", String.class, inv3));
        assertEquals("PENDING", db.queryForObject(
                "SELECT status FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?", String.class, inv3));
        assertEquals("DECLINED", json.valueToTree(tx.execute(s -> groups.decide(
                inv3, json.valueToTree(fields("decision", "decline")), ownerReq))).path("status").asText());

        // 5. GroupChanges.expireInvites updates owner's notification by (kind, subject_id) when inviter leaves
        String bot4 = createBot(ownerReq, hostId, fields("displayName", "ExpBot", "sharePolicy", "APPROVAL"));
        // Add thirdId to groupId
        String thirdInv = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", thirdId)), otherReq)).getBody()).path("inviteId").asText();
        createdInvites.add(thirdInv);
        tx.execute(s -> groups.decide(thirdInv, json.valueToTree(fields("decision", "accept")), thirdReq));
        String bot4Inv = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", bot4)), thirdReq)).getBody()).path("inviteId").asText();
        createdInvites.add(bot4Inv);
        String bot4NoticeId = db.queryForObject(
                "SELECT id FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?", String.class, bot4Inv);
        tx.execute(s -> groups.leave(groupId, json.valueToTree(fields("memberEpoch", "1")), thirdReq));
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM room_invite WHERE id=?", String.class, bot4Inv));
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM notification WHERE id=?", String.class, bot4NoticeId));
        assertTrue(db.queryForObject("""
                SELECT COUNT(*) FROM outbox_event WHERE tag='notifications.changed' AND sharding_key=?
                  AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.actorId'))=?
                  AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.frame.status'))='EXPIRED'
                """, Integer.class, bot4NoticeId, ownerId) >= 1);

        // 6. GroupRoomsController.decide() checks user_block against inviteeId (NOT actor/owner)
        tx.execute(s -> contacts.block(ownerId, json.valueToTree(fields("blocked", true)), otherReq));
        String bot5 = createBot(ownerReq, hostId, fields("displayName", "BlockCheckBot", "sharePolicy", "APPROVAL"));
        String inv5 = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", bot5)), otherReq)).getBody()).path("inviteId").asText();
        createdInvites.add(inv5);
        // other blocked owner, NOT bot5 -> owner accepting MUST SUCCEED
        assertEquals("ACCEPTED", json.valueToTree(tx.execute(s -> groups.decide(
                inv5, json.valueToTree(fields("decision", "accept")), ownerReq))).path("status").asText());

        // Now other blocks bot6 directly (simulated race after invite) -> owner accepting MUST throw 409 INVITE_EXPIRED
        String bot6 = createBot(ownerReq, hostId, fields("displayName", "BlockBot6", "sharePolicy", "APPROVAL"));
        String inv6 = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", bot6)), otherReq)).getBody()).path("inviteId").asText();
        createdInvites.add(inv6);
        db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,UTC_TIMESTAMP(3))", otherId, bot6);
        assertProblem(409, "INVITE_EXPIRED", () -> tx.execute(s -> groups.decide(
                inv6, json.valueToTree(fields("decision", "accept")), ownerReq)));

        // 7. ChatMaintenance.cleanDecisions cleans 30-day terminal bot requests & invites AND owner notifications
        Timestamp now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        Timestamp old = Timestamp.from(now.toInstant().minus(31, ChronoUnit.DAYS));
        db.update("UPDATE contact_request SET decided_at=? WHERE id=?", old, crId);
        db.update("UPDATE room_invite SET decided_at=? WHERE id=?", old, invId);
        maintenance.clean(now);
        assertTrue(db.queryForList("SELECT id FROM contact_request WHERE id=?", crId).isEmpty());
        assertTrue(db.queryForList("SELECT id FROM notification WHERE kind='CONTACT_REQUEST' AND subject_id=?", crId).isEmpty());
        assertTrue(db.queryForList("SELECT id FROM room_invite WHERE id=?", invId).isEmpty());
        assertTrue(db.queryForList("SELECT id FROM notification WHERE kind='ROOM_INVITE' AND subject_id=?", invId).isEmpty());
    }

    @Test
    void revocationApisDisabledModeDirectAndGroupHardAuthAndInFlightTask() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ownerId = registerHuman("rvOwn_" + suffix, "RevOwner");
        String otherId = registerHuman("rvOth_" + suffix, "RevOther");
        var ownerReq = auth(ownerId);
        var otherReq = auth(otherId);
        accounts.profile(json.valueToTree(fields("description", "外部好友简介")), otherReq);

        String hostId = createOnlineHost(ownerReq, "ep_3");
        var hostReq = new MockHttpServletRequest();
        var conn = new HostIdentity(hostId, "hs_3", "ep_3");
        doReturn(new Hosts.Session("hs_3", hostId)).when(hosts).require(hostReq);
        doReturn(new Hosts.Session("hs_3", hostId)).when(hosts).byId("hs_3");
        when(routes.isCurrentHost(hostId, "ep_3")).thenReturn(true);

        String botId = createBot(ownerReq, hostId, fields(
                "displayName", "RevokeBot", "description", "可撤权Bot", "persona", "TOP_SECRET", "sharePolicy", "PUBLIC"));
        // Both owner and other add bot as friend
        tx.execute(s -> contacts.request(json.valueToTree(fields("targetUserId", botId)), ownerReq));
        tx.execute(s -> contacts.request(json.valueToTree(fields("targetUserId", botId)), otherReq));
        String directRoom = json.valueToTree(tx.execute(s -> directRooms.direct(
                json.valueToTree(fields("peerUserId", botId)), otherReq)).getBody()).path("roomId").asText();
        createdRooms.add(directRoom);
        String ownerDirectRoom = json.valueToTree(tx.execute(s -> directRooms.direct(
                json.valueToTree(fields("peerUserId", botId)), ownerReq)).getBody()).path("roomId").asText();
        createdRooms.add(ownerDirectRoom);

        String groupId = json.valueToTree(tx.execute(s -> groups.create(
                json.valueToTree(fields("name", "RevokeGroup")), ownerReq)).getBody()).path("roomId").asText();
        createdRooms.add(groupId);
        String otherInv = json.valueToTree(tx.execute(s -> groups.invite(
                groupId, json.valueToTree(fields("targetUserId", otherId)), ownerReq)).getBody()).path("inviteId").asText();
        createdInvites.add(otherInv);
        tx.execute(s -> groups.decide(otherInv, json.valueToTree(fields("decision", "accept")), otherReq));
        tx.execute(s -> groups.invite(groupId, json.valueToTree(fields("targetUserId", botId)), ownerReq));

        // 1. Disable bot (enabled=0): all 3 revocation endpoints MUST remain usable by owner, forbidden (404) for non-owner
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("enabled", false)), ownerReq));
        assertProblem(404, "USER_NOT_FOUND", () -> bots.access(botId, otherReq));
        assertProblem(404, "USER_NOT_FOUND", () -> tx.executeWithoutResult(s -> bots.removeGroup(botId, groupId, otherReq)));
        assertProblem(404, "USER_NOT_FOUND", () -> tx.executeWithoutResult(s -> bots.removeFriend(botId, otherId, otherReq)));

        var access = json.valueToTree(bots.access(botId, ownerReq));
        assertEquals(1, access.path("friends").size()); // owner excluded!
        assertEquals(otherId, access.at("/friends/0/user/id").asText());
        assertEquals("外部好友简介", access.at("/friends/0/user/description").asText());
        assertTrue(access.at("/friends/0/user/persona").isMissingNode());
        assertFalse(access.at("/friends/0/createdAt").asText().isBlank());
        assertEquals(1, access.path("groups").size());
        var g = access.at("/groups/0");
        assertEquals(groupId, g.path("roomId").asText());
        assertEquals("RevokeGroup", g.path("name").asText());
        assertTrue(g.has("avatarUrl"));
        assertFalse(g.path("joinedAt").asText().isBlank());
        assertTrue(g.path("memberCount").isMissingNode());
        assertTrue(g.path("ownerId").isMissingNode());

        // Populate RoomMembersCache, remove group via revocation API -> afterCommit evicts cache, idempotent 204
        roomMembers.activeHumans(groupId);
        assertTrue(Boolean.TRUE.equals(redis.hasKey(RoomMembersCache.key(groupId))));
        int verBefore = db.queryForObject("SELECT membership_version FROM room WHERE id=?", Integer.class, groupId);
        tx.executeWithoutResult(s -> bots.removeGroup(botId, groupId, ownerReq));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(RoomMembersCache.key(groupId))));
        assertEquals(0, db.queryForObject("SELECT active FROM room_member WHERE room_id=? AND user_id=?", Integer.class, groupId, botId));
        assertEquals(verBefore + 1, db.queryForObject("SELECT membership_version FROM room WHERE id=?", Integer.class, groupId));
        // Second call is idempotent no-op
        tx.executeWithoutResult(s -> bots.removeGroup(botId, groupId, ownerReq));
        assertEquals(verBefore + 1, db.queryForObject("SELECT membership_version FROM room WHERE id=?", Integer.class, groupId));

        // Remove friend (and idempotent repeat + ownerId no 400 special case)
        tx.executeWithoutResult(s -> bots.removeFriend(botId, otherId, ownerReq));
        assertFalse(ContactsController.isFriend(db, ContactsController.Pair.of(botId, otherId)));
        tx.executeWithoutResult(s -> bots.removeFriend(botId, otherId, ownerReq));
        tx.executeWithoutResult(s -> bots.removeFriend(botId, ownerId, ownerReq));
        assertFalse(ContactsController.isFriend(db, ContactsController.Pair.of(botId, ownerId)));

        // 2. Re-enable bot & re-join group; verify existing direct room stays 200 readable, but send & upload return 403 BOT_NOT_FRIEND
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("enabled", true, "sharePolicy", "PUBLIC")), ownerReq));
        tx.execute(s -> groups.invite(groupId, json.valueToTree(fields("targetUserId", botId)), ownerReq));

        assertEquals(200, tx.execute(s -> directRooms.direct(
                json.valueToTree(fields("peerUserId", botId)), otherReq)).getStatusCode().value());
        assertProblem(403, "BOT_NOT_FRIEND", () -> directRooms.send(directRoom, textInput(), otherReq));
        assertProblem(403, "BOT_NOT_FRIEND", () -> attachments.presign(directRoom, presignInput(), otherReq));
        verifyNoInteractions(storage);

        // 3. Re-add friendship, switch to PRIVATE -> non-owner direct send/presign & group @Bot whole-message reject 403 BOT_PRIVATE; owner works!
        tx.execute(s -> contacts.request(json.valueToTree(fields("targetUserId", botId)), otherReq));
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PRIVATE")), ownerReq));
        assertProblem(403, "BOT_PRIVATE", () -> directRooms.send(directRoom, textInput(), otherReq));
        assertProblem(403, "BOT_PRIVATE", () -> attachments.presign(directRoom, presignInput(), otherReq));
        verifyNoInteractions(storage);
        assertProblem(403, "BOT_PRIVATE", () -> directRooms.send(groupId, textInput(ownerId, botId), otherReq));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM bot_task WHERE room_id=?", Integer.class, groupId));

        // Owner triggers own PRIVATE bot (even without friendship!) in direct text, direct attachment presign, and group @Bot
        assertEquals(201, directRooms.send(ownerDirectRoom, textInput(), ownerReq).getStatusCode().value());
        try {
            when(storage.presignPut(any(), anyString(), anyLong(), anyString(), any())).thenReturn("https://oss.test/put");
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        assertEquals(201, attachments.presign(ownerDirectRoom, presignInput(), ownerReq).getStatusCode().value());
        assertEquals(201, directRooms.send(groupId, textInput(botId), ownerReq).getStatusCode().value());

        // 4. Switching to PRIVATE & removing friendship MUST NOT kill an already in-flight bot_task
        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PUBLIC")), ownerReq));
        var sent = json.valueToTree(directRooms.send(directRoom, textInput(), otherReq).getBody());
        String deliveryId = sent.at("/deliveries/0/deliveryId").asText();
        String runId = (String) tx.execute(s -> tasks.receipt(conn, json.valueToTree(fields(
                "deliveryId", deliveryId, "botId", botId)))).get("runId");
        assertNotNull(runId);

        tx.execute(s -> bots.patch(botId, json.valueToTree(fields("sharePolicy", "PRIVATE")), ownerReq));
        tx.executeWithoutResult(s -> bots.removeFriend(botId, otherId, ownerReq));

        assertTrue(tasks.allowed(tasks.findDelivery(deliveryId)));
        tx.executeWithoutResult(s -> tasks.heartbeat(conn, json.valueToTree(fields(
                "runId", runId, "botId", botId, "state", "RUNNING", "progressSeq", 1))));
        assertEquals("RUNNING", tasks.findDelivery(deliveryId).get("state"));
        var completed = tx.execute(s -> tasks.result(runId, json.valueToTree(fields(
                "connectionEpoch", "ep_3", "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "in-flight reply")))), hostReq));
        assertEquals("COMPLETED", completed.get("state"));
        assertNotNull(completed.get("replyMessageId"));
    }

    private JsonNode textInput(String... mentions) {
        return json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", "1",
                "kind", "TEXT",
                "body", fields("text", "hello"),
                "mentions", List.of(mentions)));
    }

    private JsonNode presignInput() {
        return json.valueToTree(fields("fileName", "doc.txt", "contentType", "text/plain", "byteSize", 7));
    }
}
