package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.HostIdentity;
import io.huaaichat.ws.InProcessWsDeliveryAdapter;
import io.huaaichat.ws.WsConnectionHub;
import io.huaaichat.ws.WsRedisKeys;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class BotAdmissionDatabaseTest {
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
    private final String room = id("r_"), owner = id("u_"), sender = id("u_"), target = id("bot_"), hostId = id("h_");
    private final String file = id("att_");
    private final MockHttpServletRequest admin = new MockHttpServletRequest(), member = new MockHttpServletRequest();
    private final MockHttpServletRequest host = new MockHttpServletRequest();
    private final HostIdentity conn = new HostIdentity(hostId, "session", "epoch");
    private final ObjectMapper json = new ObjectMapper();
    private final HumanSession humans = mock(HumanSession.class);
    private final RealtimeRouter routes = mock(RealtimeRouter.class);
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "fixture");
    private final Hosts instances = spy(new Hosts(db, humans, routes, mock(ApplicationEventPublisher.class), outbox));
    private final OutboxRelayJob broker = mock(OutboxRelayJob.class);
    private final MessageWindow window = spy(new MessageWindow(redis, outbox,
            new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("broker", broker))
                    .getBeanProvider(OutboxRelayJob.class), 1800, 12, 10));
    private final SendReceipts receipts = spy(new SendReceipts(redis, outbox, 86400));
    private final RoomSequence roomSequence = new RoomSequence(redis, db);
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private final AttachmentService attachmentService = new AttachmentService(db, storage, 3600);
    private BotTasks tasks;
    private DirectRoomsController rooms;
    private GroupRoomsController groups;
    private AttachmentsController files;

    private void mode(BotMode mode) {
        var policy = new BotPolicy(mode.name());
        var roomMembers = new RoomMembersCache(db, redis, json);
        var messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        tasks = new BotTasks(db, routes, humans, instances, outbox, redis, window, policy, roomMembers, roomSequence);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
        rooms = new DirectRoomsController(db, humans, outbox, manager, window, receipts, policy, roomMembers, roomSequence, messageSender);
        groups = new GroupRoomsController(db, humans, new GroupChanges(db, outbox), null, policy, roomMembers, roomSequence);
        files = new AttachmentsController(db, humans, storage, attachmentService, policy);
        ReflectionTestUtils.setField(files, "hosts", instances);
        ReflectionTestUtils.setField(files, "tasks", tasks);
        ReflectionTestUtils.setField(rooms, "tasks", tasks);
    }

    @BeforeEach void setUp() {
        mode(BotMode.DIRECT_ONLY);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        when(humans.require(admin)).thenReturn(new HumanSession.Session("o", owner, "H5", Instant.MAX, Map.of()));
        when(humans.require(member)).thenReturn(new HumanSession.Session("m", sender, "H5", Instant.MAX, Map.of()));
        var session = new Hosts.Session(conn.sessionId(), hostId);
        doReturn(session).when(instances).require(host);
        doReturn(session).when(instances).byId(conn.sessionId());
        when(routes.hostRoute(hostId)).thenReturn(json.valueToTree(fields("connectionEpoch", conn.connectionEpoch())));
        when(routes.isCurrentHost(hostId, conn.connectionEpoch())).thenReturn(true);
        when(broker.publish(anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
        db.update("INSERT INTO room(id,room_type,owner_id,created_at,updated_at) VALUES (?,'GROUP',?,NOW(3),NOW(3))", room, owner);
        for (String user : List.of(owner, sender, target)) {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                    VALUES (?,?,?,?,NOW(3),NOW(3))
                    """, user, user, user, user.equals(target) ? "BOT" : "HUMAN");
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,?,NOW(3),NOW(3))
                    """, room, user, user.equals(owner) ? "OWNER" : "MEMBER");
        }
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,active_connection_epoch,created_at,updated_at)
                VALUES (?,?,'fixture','unused',?,NOW(3),NOW(3))
                """, hostId, owner, conn.connectionEpoch());
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,share_policy,created_at,updated_at)
                VALUES (?,?,?,'fixture','codex','PUBLIC',NOW(3),NOW(3))
                """, target, hostId, owner);
    }

    @AfterEach void removeFixture() {
        redis.delete(List.of(RoomMembersCache.key(room), RoomSequence.key(room), "aichat:v2:recent:" + room));
        tx.executeWithoutResult(status -> {
            db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
            db.update("DELETE FROM friendship WHERE pair_low_id IN (?,?) OR pair_high_id IN (?,?)", sender, target, sender, target);
            db.update("DELETE FROM user_block WHERE blocker_id IN (?,?)", target, sender);
            for (String table : List.of("chat_message", "attachment", "bot_task", "room_member")) {
                db.update("DELETE FROM " + table + " WHERE room_id=?", room);
            }
            db.update("DELETE FROM room WHERE id=?", room);
            db.update("DELETE FROM bot WHERE bot_id=?", target);
            db.update("DELETE FROM bot_host WHERE host_id=?", hostId);
            db.update("DELETE FROM account WHERE id IN (?,?,?)", owner, sender, target);
        });
    }

    private JsonNode input(String kind, String... targets) {
        var body = "TEXT".equals(kind) ? fields("text", "literal @X") : fields("attachmentId", file);
        return json.valueToTree(fields("clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", kind, "body", body, "mentions", List.of(targets)));
    }

    private void denied(org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(Problem.class, action);
        assertEquals(403, error.status);
        assertEquals("BOT_POLICY_DENIED", error.getMessage());
    }

    @ParameterizedTest @EnumSource(BotMode.class)
    void roomsExposeModeOnEmptyFirstAndSubsequentPages(BotMode mode) {
        mode(mode);
        db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, sender);
        var empty = rooms.rooms(1, "", member);
        assertEquals(mode.name(), empty.get("botMode"));
        assertEquals(List.of(), empty.get("items"));
        assertNull(empty.get("nextCursor"));
        db.update("UPDATE room_member SET active=1 WHERE room_id=? AND user_id=?", room, sender);
        tx.executeWithoutResult(status -> {
            String extra = id("r_");
            db.update("INSERT INTO room(id,room_type,created_at,updated_at) VALUES (?,'GROUP',NOW(3),NOW(3))", extra);
            db.update("INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'OWNER',NOW(3),NOW(3))",
                    extra, sender);
            var first = rooms.rooms(1, "", member);
            assertEquals(mode.name(), first.get("botMode"));
            assertNotNull(first.get("nextCursor"));
            var next = rooms.rooms(1, (String) first.get("nextCursor"), member);
            assertEquals(mode.name(), next.get("botMode"));
            assertEquals(1, ((List<?>) next.get("items")).size());
            assertNull(next.get("nextCursor"));
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest @EnumSource(BotMode.class)
    void invitationChecksPolicyBeforeAlreadyMember(BotMode mode) {
        mode(mode);
        JsonNode invite = json.valueToTree(fields("targetUserId", target));
        for (int active : List.of(1, 0)) {
            db.update("UPDATE room_member SET active=? WHERE room_id=? AND user_id=?", active, room, target);
            if (mode == BotMode.ALL) {
                var result = tx.execute(s -> groups.invite(room, invite, member));
                assertEquals(active == 1 ? "ALREADY_MEMBER" : "JOINED", json.valueToTree(result.getBody()).path("status").asText());
            } else {
                denied(() -> tx.execute(s -> groups.invite(room, invite, member)));
                assertEquals(active, db.queryForObject("SELECT active FROM room_member WHERE room_id=? AND user_id=?",
                        Integer.class, room, target));
                assertEquals(1, db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                        Integer.class, room, target));
                assertEquals(1, db.queryForObject("SELECT membership_version FROM room WHERE id=?", Integer.class, room));
            }
        }
    }

    private void direct(String peer) {
        db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id NOT IN (?,?)", room, sender, peer);
        db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
        var pair = ContactsController.Pair.of(sender, peer);
        db.update("""
                INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                VALUES (?,?,?,NOW(3),NOW(3))
                ON DUPLICATE KEY UPDATE pair_low_id=pair_low_id
                """, pair.low(), pair.high(), sender);
    }

    private void uploaded() {
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,1,'image.png','image/png',8,'PENDING',NOW(3)+INTERVAL 15 MINUTE,NULL,NULL,NOW(3),NOW(3))
                """, file, ATTACHMENTS.key(file), room, sender);
        try {
            when(storage.statObject(ObjectStoragePort.Area.STAGING, file))
                    .thenReturn(new ObjectStoragePort.ObjectStat(8L, "image/png"));
            when(storage.getRange(ObjectStoragePort.Area.STAGING, file, 0L, 8L))
                    .thenAnswer(inv -> new java.io.ByteArrayInputStream(
                            new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A}));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private String key(JsonNode message) {
        return "aichat:v2:send:" + sender + ":" + message.path("clientMessageId").asText();
    }

    @ParameterizedTest
    @CsvSource({"DIRECT_ONLY,GROUP,TEXT", "DIRECT_ONLY,GROUP,IMAGE", "DIRECT_ONLY,GROUP,FILE",
            "OFF,GROUP,TEXT", "OFF,GROUP,IMAGE", "OFF,GROUP,FILE",
            "DIRECT_ONLY,DIRECT,IMAGE", "DIRECT_ONLY,DIRECT,FILE",
            "OFF,DIRECT,TEXT", "OFF,DIRECT,IMAGE", "OFF,DIRECT,FILE"})
    void deniedBeforeAnyClaimOrBusinessWrite(BotMode mode, String type, String kind) {
        mode(mode);
        boolean group = type.equals("GROUP");
        if (!group) direct(target);
        uploaded();
        var message = group ? input(kind, owner, target) : input(kind);
        denied(() -> rooms.send(room, message, member));
        verify(receipts, never()).acquire(any(), any(), any());
        assertFalse(redis.hasKey(key(message)));
        verify(window, never()).stage(any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(broker);
        assertEquals(0, db.queryForObject("SELECT last_seq FROM room WHERE id=?", Integer.class, room));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM bot_task WHERE room_id=?", Integer.class, room));
        assertEquals("PENDING", db.queryForObject("SELECT state FROM attachment WHERE id=?", String.class, file));
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "inactive", "disabled", "deleted"})
    void invalidMentionTakesPriorityOverPolicy(String reason) {
        switch (reason) {
            case "inactive" -> db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, target);
            case "disabled" -> db.update("UPDATE bot SET enabled=0 WHERE bot_id=?", target);
            case "deleted" -> db.update("UPDATE bot SET deleted_at=NOW(3) WHERE bot_id=?", target);
        }
        var message = input("TEXT", target, reason.equals("missing") ? id("u_") : owner);
        var error = assertThrows(Problem.class, () -> rooms.send(room, message, member));
        assertEquals(400, error.status);
        assertEquals("INVALID_ARGUMENT", error.getMessage());
    }

    @ParameterizedTest @ValueSource(strings = {"blocked", "reverse"})
    void blockedGroupMentionIsValidAndRespectsBotPolicy(String reason) {
        db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,NOW(3))",
                reason.equals("blocked") ? sender : target, reason.equals("blocked") ? target : sender);
        denied(() -> rooms.send(room, input("TEXT", target, owner), member));
        mode(BotMode.ALL);
        assertEquals(201, rooms.send(room, input("TEXT", target, owner), member).getStatusCode().value());
    }

    @ParameterizedTest @EnumSource(BotMode.class)
    void aiUploadAdmissionPrecedesStorage(BotMode mode) throws IOException {
        mode(mode);
        direct(target);
        var presignReq = presignBody();
        if (mode == BotMode.ALL) {
            when(storage.presignPut(any(), anyString(), anyLong(), anyString(), any())).thenReturn("https://oss.test/put");
            assertEquals(201, files.presign(room, presignReq, member).getStatusCode().value());
        } else {
            denied(() -> files.presign(room, presignReq, member));
            verifyNoInteractions(storage);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM attachment WHERE room_id=?", Integer.class, room));
        }
    }

    private JsonNode presignBody() {
        return json.valueToTree(fields("fileName", "input.txt", "contentType", "text/plain", "byteSize", 5));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void humanChatsKeepTextUploadsAndFilesWhenOff(boolean group) throws IOException {
        mode(BotMode.OFF);
        if (!group) direct(owner);
        assertEquals(201, rooms.send(room, input("TEXT"), member).getStatusCode().value());
        if (group) assertEquals(201, rooms.send(room, input("TEXT", owner), member).getStatusCode().value());
        when(storage.presignPut(any(), anyString(), anyLong(), anyString(), any())).thenReturn("https://oss.test/put");
        var upload = json.valueToTree(files.presign(room, presignBody(), member).getBody());
        String attachment = upload.path("attachmentId").asText();
        when(storage.statObject(ObjectStoragePort.Area.STAGING, attachment))
                .thenReturn(new ObjectStoragePort.ObjectStat(5L, "text/plain"));
        var message = group ? input("FILE", owner) : input("FILE");
        ((com.fasterxml.jackson.databind.node.ObjectNode) message.get("body")).put("attachmentId", attachment);
        assertEquals(201, rooms.send(room, message, member).getStatusCode().value());
        member.setMethod("HEAD");
        assertEquals(200, files.content(attachment, member).getStatusCode().value());
        uploaded();
        assertEquals(201, rooms.send(room, input("IMAGE"), member).getStatusCode().value());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM bot_task WHERE room_id=?", Integer.class, room));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void committedAndDurableKeysReplayBeforePolicy(boolean cacheHit) {
        mode(BotMode.ALL);
        var message = input("TEXT", target);
        var first = json.valueToTree(rooms.send(room, message, member).getBody());
        mode(BotMode.OFF);
        if (!cacheHit) {
            redis.delete(key(message));
            db.update("UPDATE bot_task SET trigger_committed_at=NOW(3)-INTERVAL 2 DAY WHERE room_id=?", room);
        }
        var retry = rooms.send(room, message, member);
        assertEquals(200, retry.getStatusCode().value());
        assertEquals(first.at("/receipt/messageId"), json.valueToTree(retry.getBody()).at("/receipt/messageId"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) message.get("body")).put("text", "different");
        var error = assertThrows(Problem.class, () -> rooms.send(room, message, member));
        assertEquals(409, error.status);
        assertEquals("SEND_KEY_CONFLICT", error.getMessage());
        verify(receipts, times(1)).acquire(any(), any(), any());
        verify(broker, times(1)).publish(any(), any(), any(), anyBoolean());
        assertEquals(java.math.BigInteger.ONE, roomSequence.effectiveLastSeq(room, java.math.BigInteger.ZERO));
    }

    @Test void inFlightKeyRemainsOwnedByOriginalSender() {
        var message = input("TEXT", target);
        String pending = outbox.encode(fields("state", "PENDING", "ownerToken", "other"));
        redis.opsForValue().set(key(message), pending, java.time.Duration.ofSeconds(30));
        var error = assertThrows(Problem.class, () -> rooms.send(room, message, member));
        assertEquals(503, error.status);
        assertEquals("SEND_IN_PROGRESS", error.getMessage());
        assertEquals(pending, redis.opsForValue().get(key(message)));
        verify(receipts, never()).acquire(any(), any(), any());
    }

    private JsonNode sendToAi(boolean group, String kind) {
        if (!group) direct(target);
        if (!kind.equals("TEXT")) uploaded();
        var input = group ? input(kind, target) : input(kind);
        var sent = rooms.send(room, input, member);
        assertEquals(201, sent.getStatusCode().value());
        return json.valueToTree(sent.getBody());
    }

    private JsonNode ack(String delivery) {
        return json.valueToTree(fields("deliveryId", delivery, "botId", target));
    }

    @ParameterizedTest
    @CsvSource({"DIRECT_ONLY,true,TEXT", "DIRECT_ONLY,true,FILE", "DIRECT_ONLY,false,IMAGE",
            "DIRECT_ONLY,false,FILE", "OFF,false,TEXT", "OFF,true,FILE"})
    void disabledHandoverCannotTriggerAckOrReadInput(BotMode next, boolean group, String kind) throws IOException {
        mode(BotMode.ALL);
        var sent = sendToAi(group, kind);
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        mode(next);
        redis.delete("aichat:v2:msg:" + room + ":1");
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        verify(routes, never()).deliverHost(any(), any(), any(), any(), any(), any());
        assertEquals("NOT_FOUND", tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("status"));
        assertNull(tasks.findDelivery(delivery).get("run_id"));
        assertEquals("PENDING_HANDOVER", tasks.findDelivery(delivery).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE sharding_key=?", Integer.class, room));
        if (!kind.equals("TEXT")) {
            host.setMethod("HEAD");
            missingInput(delivery);
            member.setMethod("HEAD");
            assertEquals(200, files.content(file, member).getStatusCode().value());
        }
        db.update("UPDATE bot_task SET handover_deadline=NOW(3)-INTERVAL 1 SECOND WHERE delivery_id=?", delivery);
        tx.executeWithoutResult(s -> tasks.expire());
        assertEquals("DELIVERY_EXPIRED", tasks.findDelivery(delivery).get("state"));
        if (!kind.equals("TEXT")) missingInput(delivery);
    }

    private void missingInput(String delivery) {
        var error = assertThrows(Problem.class, () -> files.hostContent(delivery, file, host));
        assertEquals(404, error.status);
        assertEquals("ATTACHMENT_NOT_FOUND", error.getMessage());
    }

    @Test void directOnlyAcceptsTextThroughCompletion() {
        var sent = sendToAi(false, "TEXT");
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        verify(routes).deliverHost(eq("event"), eq(hostId), eq(conn.connectionEpoch()), eq("bot.trigger"), any(), any());
        String run = (String) tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("runId");
        assertNotNull(run);
        assertEquals("COMPLETED", finish(run, "COMPLETED").get("state"));
    }

    private Map<String, Object> finish(String run, String state) {
        JsonNode result = json.valueToTree(fields("connectionEpoch", conn.connectionEpoch(), "state", state,
                "failureCode", "UNAVAILABLE", "failureSummary", "try later",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))));
        return tx.execute(s -> tasks.result(run, result, host));
    }

    @ParameterizedTest @CsvSource({"true,COMPLETED", "true,FAILED", "false,COMPLETED", "false,FAILED"})
    void offPreservesAcceptedRunsAndStatusAudience(boolean group, String terminal) throws IOException {
        mode(BotMode.ALL);
        var sent = sendToAi(group, "FILE");
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        String run = (String) tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("runId");
        assertNotNull(run);
        mode(BotMode.OFF);
        if (group) tx.executeWithoutResult(s -> groups.kick(room, sender, admin));
        assertEquals(run, tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("runId"));
        host.setMethod("HEAD");
        assertEquals(200, files.hostContent(delivery, file, host).getStatusCode().value());
        tx.executeWithoutResult(s -> tasks.heartbeat(conn, json.valueToTree(fields("runId", run,
                "state", "RUNNING", "botId", target, "progressSeq", 1))));
        assertEquals("RUNNING", tasks.findDelivery(delivery).get("state"));
        var outcome = finish(run, terminal);
        assertEquals(terminal, outcome.get("state"));
        assertEquals(outcome, finish(run, terminal));
        if (terminal.equals("FAILED")) {
            assertEquals("UNAVAILABLE", outcome.get("failureCode"));
            assertEquals("try later", outcome.get("failureSummary"));
        }
        assertEquals(terminal.equals("FAILED") ? java.math.BigInteger.ONE : java.math.BigInteger.TWO,
                roomSequence.effectiveLastSeq(room, java.math.BigInteger.ZERO));
        String event = db.queryForObject("""
                SELECT payload_json FROM outbox_event WHERE sharding_key=? AND tag='bot.task.changed'
                AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.status'))='DONE'
                """, String.class, room);
        when(routes.onlineBatch(anyCollection())).thenReturn(Map.of(
                owner, Map.of("ce_owner", json.valueToTree(fields("sessionId", "o", "podUid", "gw-1"))),
                sender, Map.of("ce_sender", json.valueToTree(fields("sessionId", "m", "podUid", "gw-1")))));
        tasks.deliverStatus("event", outbox.parse(event), new HashMap<>());
        verify(routes, times(group ? 1 : 0)).deliverToRoutes(any(), eq(owner), anyMap(), any(), eq("chat.run.status"),
                argThat(data -> "DONE".equals(data.path("state").asText())), any());
        verify(routes, times(group ? 0 : 1)).deliverToRoutes(any(), eq(sender), anyMap(), any(), eq("chat.task.updated"), any(), any());
    }

    @Test void offKeepsManagementLoginHistoryAndRoomCreation() {
        mode(BotMode.OFF);
        tx.executeWithoutResult(status -> {
            var created = instances.create(json.valueToTree(fields("displayName", "test")), member);
            var login = instances.login(json.valueToTree(fields("hostId", json.valueToTree(created).at("/host/hostId"), "hostSecret", created.get("hostSecret"))), host);
            assertNotNull(login.get("accessToken"));
            var contacts = new ContactsController(db, humans, outbox, new GroupChanges(db, outbox));
            assertEquals(200, contacts.request(json.valueToTree(fields("targetUserId", target)), member).getStatusCode().value());
            assertEquals(201, rooms.direct(json.valueToTree(fields("peerUserId", target)), member).getStatusCode().value());
            JsonNode page = json.valueToTree(fields("botId", target, "items", List.of()));
            when(routes.hostRpc(eq(hostId), eq(conn.connectionEpoch()), eq("history.query"), any()))
                    .thenReturn(new RealtimeRouter.HostResponse(conn.connectionEpoch(), page));
            assertEquals(page, new BotHistory(humans, new Bots(db, humans, null, instances), instances, routes)
                    .sessions(target, null, 20, admin));
            status.setRollbackOnly();
        });
    }

    @Test void blockedInvitationKeepsOriginalError() {
        db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,NOW(3))", sender, target);
        JsonNode invite = json.valueToTree(fields("targetUserId", target));
        var error = assertThrows(Problem.class, () -> tx.execute(s -> groups.invite(room, invite, member)));
        assertEquals(403, error.status);
        assertEquals("USER_BLOCKED", error.getMessage());
    }

    @Test void humanInvitationAndAcceptanceStillWorkWhenOff() {
        mode(BotMode.OFF);
        tx.executeWithoutResult(status -> {
            groups.kick(room, sender, admin);
            var response = groups.invite(room, json.valueToTree(fields("targetUserId", sender)), admin);
            assertEquals(201, response.getStatusCode().value());
            String invite = json.valueToTree(response.getBody()).path("inviteId").asText();
            var accepted = groups.decide(invite, json.valueToTree(fields("decision", "accept")), member);
            assertEquals("ACCEPTED", accepted.get("status"));
            status.setRollbackOnly();
        });
    }

    @Test void oldDirectFileReplaysWithoutBindingAgainAndRemainsReadable() throws IOException {
        mode(BotMode.ALL);
        direct(target);
        uploaded();
        var request = input("FILE");
        var original = json.valueToTree(rooms.send(room, request, member).getBody());
        mode(BotMode.DIRECT_ONLY);
        for (boolean cold : List.of(false, true)) {
            if (cold) redis.delete(List.of(key(request), "aichat:v2:msg:" + room + ":1"));
            var replay = rooms.send(room, request, member);
            assertEquals(200, replay.getStatusCode().value());
            assertEquals(original.get("receipt"), json.valueToTree(replay.getBody()).get("receipt"));
        }
        verify(receipts, times(1)).acquire(any(), any(), any());
        verify(broker, times(1)).publish(any(), any(), any(), anyBoolean());
        member.setMethod("GET");
        when(storage.presignGet(eq(ATTACHMENTS), eq(file), any(), anyMap())).thenReturn("https://oss.test/get/" + file);
        var download = files.content(file, member);
        assertEquals(302, download.getStatusCode().value());
        assertEquals("https://oss.test/get/" + file, download.getHeaders().getFirst("Location"));
    }

    @Test void zeroBotHostRotatesConnectsAndRefreshesCatalog() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var hub = new WsConnectionHub(redis, json, "fixture", "", true);
            var wsDelivery = new InProcessWsDeliveryAdapter(hub, redis, json, "fixture", "", WsRedisKeys.DEFAULT_DELIVER_TIMEOUT_MS);
            var online = new RealtimeRouter(redis, json, wsDelivery, "");
            var hosts = new Hosts(db, humans, online, mock(ApplicationEventPublisher.class), outbox);
            var callback = new InProcessCoreWsCallbackAdapter(humans, hosts, null, json);
            var internalCore = new InternalCoreController(online, humans, null, hosts);
            var created = json.valueToTree(hosts.create(json.valueToTree(fields("displayName", "desktop")), admin));
            String id = created.at("/host/hostId").asText();
            assertEquals(0, created.at("/host/botCount").intValue());
            var rotated = hosts.rotate(id, admin);
            assertThrows(Problem.class, () -> hosts.login(json.valueToTree(fields("hostId", id,
                    "hostSecret", created.get("hostSecret"))), host));
            var login = hosts.login(json.valueToTree(rotated), host);
            host.addHeader("Authorization", "Bearer " + login.get("accessToken"));
            var ticket = internalCore.ticket(json.valueToTree(fields("channel", "host")), host);
            var channel = new io.netty.channel.embedded.EmbeddedChannel();
            var connection = hub.authenticate((String) ticket.get("ticket"), null, channel, "host", callback);
            try {
                hub.ready(connection);
                channel.runPendingTasks();
                assertTrue(hosts.online(hosts.row(id, false)));
                var frameworks = List.of("logged_in", "logged_out", "unknown").stream().map(auth ->
                        fields("id", auth, "displayName", auth, "authStatus", auth, "installed", true, "supportsEffort", true)).toList();
                JsonNode report = json.valueToTree(fields("hostId", id, "osPlatform", "linux", "osArch", "x64", "frameworks", frameworks));
                hub.hostFrame(connection, json.valueToTree(fields("type", "host.catalog.report", "payload", report)), callback);
                var catalog = new HostCatalog(hosts, humans, routes, outbox);
                when(routes.hostRpc(eq(id), eq(connection.epoch()), eq("host.models.request"), any()))
                        .thenReturn(new RealtimeRouter.HostResponse(
                                connection.epoch(), json.valueToTree(fields("frameworkId", "unknown", "models", List.of()))));
                assertEquals(false, catalog.models(id, "unknown", false, admin).get("cached"));
                assertEquals(true, catalog.models(id, "unknown", false, admin).get("cached"));
                assertEquals(400, assertThrows(Problem.class, () -> catalog.models(id, "../bad", false, admin)).status);
                when(routes.hostRpc(eq(id), eq(connection.epoch()), eq("host.models.request"), any()))
                        .thenReturn(new RealtimeRouter.HostResponse(
                                connection.epoch(), json.valueToTree(fields("error", fields("code", "", "message", "broken")))));
                var modelError = assertThrows(Problem.class, () -> catalog.models(id, "unknown", true, admin));
                assertEquals(503, modelError.status);
                assertEquals("FRAMEWORK_UNAVAILABLE", modelError.getMessage());
                when(routes.hostRpc(eq(id), eq(connection.epoch()), eq("host.scan.request"), any()))
                        .thenReturn(new RealtimeRouter.HostResponse(connection.epoch(), report));
                assertEquals("2", catalog.scan(id, admin).get("catalogVersion"));
                assertNull(hosts.row(id, false).get("models_cache_json"));
                assertEquals(45, WsRedisKeys.rpcSeconds("host.scan.request"));
                assertEquals(45, WsRedisKeys.rpcSeconds("host.models.request"));
                assertEquals(8, WsRedisKeys.rpcSeconds("history.query"));
                assertEquals(8, WsRedisKeys.rpcSeconds("run.query"));
            } finally {
                hub.remove(connection);
                online.shutdown();
                channel.finishAndReleaseAll();
            }
        });
    }

    @Test void offlineAllowsManagementAndMissingFrameworkFailsWithoutReply() {
        var bots = new Bots(db, humans, mock(AvatarController.class), instances);
        JsonNode input = json.valueToTree(fields("hostId", hostId, "displayName", "assistant"));
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            for (var bad : List.of(
                    fields("hostId", hostId, "displayName", "assistant", "frameworkId", ""),
                    fields("hostId", hostId, "displayName", "assistant", "frameworkId", "../bad"),
                    fields("hostId", hostId, "displayName", "assistant", "modelId", "   "),
                    fields("hostId", hostId, "displayName", "assistant", "reasoningEffort", ""))) {
                var invalid = assertThrows(Problem.class, () -> bots.create(json.valueToTree(bad), admin));
                assertEquals(400, invalid.status);
                assertEquals("INVALID_ARGUMENT", invalid.getMessage());
            }
            var created = json.valueToTree(bots.create(input, admin)).path("bot");
            assertTrue(created.path("frameworkId").isNull());
            String id = created.path("botId").asText();
            assertEquals(bots.list(null, admin), bots.list("", admin));
            assertEquals(400, assertThrows(Problem.class, () -> bots.patch(id, json.valueToTree(fields("frameworkId", "")), admin)).status);
            when(routes.hostRoute(hostId)).thenReturn(null);
            var error = assertThrows(Problem.class, () -> bots.create(input, admin));
            assertEquals(503, error.status);
            assertEquals("HOST_OFFLINE", error.getMessage());
            bots.patch(id, json.valueToTree(fields("persona", "test", "modelId", "anthropic/claude-sonnet-4-5")), admin);
            bots.delete(id, admin);
            assertEquals("DISABLED", db.queryForObject("SELECT status FROM account WHERE id=?", String.class, id));
        });
        bots.patch(target, json.valueToTree(fields("frameworkId", null)), admin);
        var sent = sendToAi(false, "TEXT");
        var failed = sent.at("/deliveries/0");
        assertEquals("FAILED", failed.path("state").asText());
        assertEquals("FRAMEWORK_NOT_CONFIGURED", failed.path("failureCode").asText());
        assertFalse(failed.path("failureSummary").asText().isBlank());
        assertTrue(failed.path("replyMessageId").isNull());
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        verify(routes, never()).deliverHost(any(), any(), any(), any(), any(), any());
        assertEquals(java.math.BigInteger.ONE, roomSequence.effectiveLastSeq(room, java.math.BigInteger.ZERO));
    }

    @Test void directTriggerUsesCurrentConfigAndOnlyOneRunAndReply() {
        var bots = new Bots(db, humans, mock(AvatarController.class), instances);
        var updated = json.valueToTree(bots.patch(target, json.valueToTree(fields(
                "persona", "test", "modelId", "model", "reasoningEffort", "high")), admin));
        assertEquals("1", updated.at("/bot/contextGeneration").asText());
        var sent = sendToAi(false, "TEXT");
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        var payload = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(routes).deliverHost(eq("event"), eq(hostId), eq(conn.connectionEpoch()), eq("bot.trigger"), payload.capture(), any());
        var frame = json.valueToTree(payload.getValue());
        assertEquals(owner, frame.path("ownerAccountId").asText());
        assertEquals("direct", frame.at("/scope/kind").asText());
        assertEquals(sender, frame.at("/scope/peerAccountId").asText());
        for (String key : List.of("botId", "frameworkId", "modelId", "reasoningEffort", "persona", "contextGeneration")) {
            assertEquals(updated.path("bot").get(key), frame.get(key));
        }
        String delivery = frame.path("deliveryId").asText();
        var foreign = new HostIdentity(id("h_"), conn.sessionId(), conn.connectionEpoch());
        assertEquals("NOT_FOUND", tx.execute(s -> tasks.receipt(foreign, ack(delivery))).get("status"));
        JsonNode otherBot = json.valueToTree(fields("deliveryId", delivery, "botId", id("bot_")));
        assertEquals("NOT_FOUND", tx.execute(s -> tasks.receipt(conn, otherBot)).get("status"));
        String run = (String) tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("runId");
        assertNotNull(run);
        var changed = json.valueToTree(bots.patch(target, json.valueToTree(fields("frameworkId", "claude")), admin));
        assertEquals("2", changed.at("/bot/contextGeneration").asText());
        assertTrue(changed.at("/bot/modelId").isNull());
        assertTrue(changed.at("/bot/reasoningEffort").isNull());
        assertEquals(run, tx.execute(s -> tasks.receipt(conn, ack(delivery))).get("runId"));
        assertEquals(finish(run, "COMPLETED"), finish(run, "COMPLETED"));
        assertEquals(java.math.BigInteger.TWO, roomSequence.effectiveLastSeq(room, java.math.BigInteger.ZERO));
        var secondSent = sendToAi(false, "TEXT");
        String secondRun = (String) tx.execute(s -> tasks.receipt(conn, ack(secondSent.at("/deliveries/0/deliveryId").asText()))).get("runId");
        var nullSummary = json.valueToTree(fields("botId", target, "state", "FAILED",
                "failureCode", "FRAMEWORK_UNAVAILABLE", "failureSummary", null));
        var failed = tx.execute(s -> tasks.result(secondRun, nullSummary, host));
        assertEquals("FAILED", failed.get("state"));
        assertEquals("FRAMEWORK_UNAVAILABLE", failed.get("failureCode"));
        assertNull(failed.get("failureSummary"));
        assertEquals(java.math.BigInteger.valueOf(3), roomSequence.effectiveLastSeq(room, java.math.BigInteger.ZERO));
    }
}
