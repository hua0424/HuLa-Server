package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.v2.attachment.ObjectStoragePort;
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

import static io.huaaichat.v2.api.ChatApi.*;
import static io.huaaichat.v2.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class AiclawAdmissionDatabaseTest {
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
    private final String room = id("r_"), owner = id("u_"), sender = id("u_"), target = id("ac_");
    private final String file = id("att_");
    private final MockHttpServletRequest admin = new MockHttpServletRequest(), member = new MockHttpServletRequest();
    private final MockHttpServletRequest plugin = new MockHttpServletRequest();
    private final ChatRoutes.Connection conn = new ChatRoutes.Connection(target, "session", "PLUGIN", "epoch", null);
    private final ObjectMapper json = new ObjectMapper();
    private final HumanSession humans = mock(HumanSession.class);
    private final ChatRoutes routes = mock(ChatRoutes.class);
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "fixture");
    private final AiclawInstances instances = spy(new AiclawInstances(db, humans, null, null, outbox));
    private final OutboxRelayJob broker = mock(OutboxRelayJob.class);
    private final MessageWindow window = spy(new MessageWindow(redis, outbox,
            new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("broker", broker))
                    .getBeanProvider(OutboxRelayJob.class), 1800, 12, 10));
    private final SendReceipts receipts = spy(new SendReceipts(redis, outbox, 86400));
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private AiclawTasks tasks;
    private DirectRoomsController rooms;
    private GroupRoomsController groups;
    private AttachmentsController files;

    private void mode(AiclawMode mode) {
        var policy = new AiclawPolicy(mode.name());
        tasks = new AiclawTasks(db, routes, humans, instances, outbox, redis, window, policy);
        rooms = new DirectRoomsController(db, humans, outbox, manager, window, receipts, policy);
        groups = new GroupRoomsController(db, humans, new GroupChanges(db, outbox), null, policy);
        files = new AttachmentsController(db, humans, storage, manager, "3600", policy);
        ReflectionTestUtils.setField(files, "instances", instances);
        ReflectionTestUtils.setField(files, "tasks", tasks);
        ReflectionTestUtils.setField(rooms, "tasks", tasks);
    }

    @BeforeEach void setUp() {
        mode(AiclawMode.DIRECT_ONLY);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        when(humans.require(admin)).thenReturn(new HumanSession.Session("o", owner, "H5", Instant.MAX, Map.of()));
        when(humans.require(member)).thenReturn(new HumanSession.Session("m", sender, "H5", Instant.MAX, Map.of()));
        var session = new AiclawInstances.Session(conn.session(), target);
        doReturn(session).when(instances).require(plugin);
        doReturn(session).when(instances).byId(conn.session());
        when(routes.pluginRoute(target)).thenReturn(json.valueToTree(fields("connectionEpoch", conn.epoch())));
        when(routes.currentPlugin(conn)).thenReturn(true);
        db.update("INSERT INTO room(id,room_type,owner_id,created_at,updated_at) VALUES (?,'GROUP',?,NOW(3),NOW(3))", room, owner);
        for (String user : List.of(owner, sender, target)) {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                    VALUES (?,?,?,?,NOW(3),NOW(3))
                    """, user, user, user, user.equals(target) ? "AICLAW" : "HUMAN");
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,?,NOW(3),NOW(3))
                    """, room, user, user.equals(owner) ? "OWNER" : "MEMBER");
        }
        db.update("""
                INSERT INTO aiclaw_instance(aiclaw_id,owner_id,display_name,secret_hash,active_connection_epoch,created_at,updated_at)
                VALUES (?,?,'fixture','unused',?,NOW(3),NOW(3))
                """, target, owner, conn.epoch());
    }

    @AfterEach void removeFixture() {
        tx.executeWithoutResult(status -> {
            db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
            db.update("DELETE FROM user_block WHERE blocker_id IN (?,?)", target, sender);
            for (String table : List.of("attachment", "aiclaw_task", "room_member")) {
                db.update("DELETE FROM " + table + " WHERE room_id=?", room);
            }
            db.update("DELETE FROM room WHERE id=?", room);
            db.update("DELETE FROM aiclaw_instance WHERE aiclaw_id=?", target);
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
        assertEquals("AICLAW_POLICY_DENIED", error.getMessage());
    }

    @ParameterizedTest @EnumSource(AiclawMode.class)
    void roomsExposeModeOnEmptyFirstAndSubsequentPages(AiclawMode mode) {
        mode(mode);
        db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, sender);
        var empty = rooms.rooms(1, "", member);
        assertEquals(mode.name(), empty.get("aiclawMode"));
        assertEquals(List.of(), empty.get("items"));
        assertNull(empty.get("nextCursor"));
        db.update("UPDATE room_member SET active=1 WHERE room_id=? AND user_id=?", room, sender);
        tx.executeWithoutResult(status -> {
            String extra = id("r_");
            db.update("INSERT INTO room(id,room_type,created_at,updated_at) VALUES (?,'GROUP',NOW(3),NOW(3))", extra);
            db.update("INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'OWNER',NOW(3),NOW(3))",
                    extra, sender);
            var first = rooms.rooms(1, "", member);
            assertEquals(mode.name(), first.get("aiclawMode"));
            assertNotNull(first.get("nextCursor"));
            var next = rooms.rooms(1, (String) first.get("nextCursor"), member);
            assertEquals(mode.name(), next.get("aiclawMode"));
            assertEquals(1, ((List<?>) next.get("items")).size());
            assertNull(next.get("nextCursor"));
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest @EnumSource(AiclawMode.class)
    void invitationChecksPolicyBeforeAlreadyMember(AiclawMode mode) {
        mode(mode);
        JsonNode invite = json.valueToTree(fields("targetUserId", target));
        for (int active : List.of(1, 0)) {
            db.update("UPDATE room_member SET active=? WHERE room_id=? AND user_id=?", active, room, target);
            if (mode == AiclawMode.ALL) {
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
    }

    private void uploaded() {
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,sha256,state,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,1,'image.png','image/png',1,?,'UPLOADED',NOW(3),NOW(3)+INTERVAL 1 HOUR,NOW(3),NOW(3))
                """, file, ATTACHMENTS.key(file), room, sender, hash("x"));
    }

    private String key(JsonNode message) {
        return "aichat:v2:send:" + sender + ":" + message.path("clientMessageId").asText();
    }

    @ParameterizedTest
    @CsvSource({"DIRECT_ONLY,GROUP,TEXT", "DIRECT_ONLY,GROUP,IMAGE", "DIRECT_ONLY,GROUP,FILE",
            "OFF,GROUP,TEXT", "OFF,GROUP,IMAGE", "OFF,GROUP,FILE",
            "DIRECT_ONLY,DIRECT,IMAGE", "DIRECT_ONLY,DIRECT,FILE",
            "OFF,DIRECT,TEXT", "OFF,DIRECT,IMAGE", "OFF,DIRECT,FILE"})
    void deniedBeforeAnyClaimOrBusinessWrite(AiclawMode mode, String type, String kind) {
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
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM aiclaw_task WHERE room_id=?", Integer.class, room));
        assertEquals("UPLOADED", db.queryForObject("SELECT state FROM attachment WHERE id=?", String.class, file));
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "inactive", "disabled", "deleted", "blocked", "reverse"})
    void invalidMentionTakesPriorityOverPolicy(String reason) {
        switch (reason) {
            case "inactive" -> db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, target);
            case "disabled" -> db.update("UPDATE aiclaw_instance SET enabled=0 WHERE aiclaw_id=?", target);
            case "deleted" -> db.update("UPDATE aiclaw_instance SET deleted_at=NOW(3) WHERE aiclaw_id=?", target);
            case "blocked", "reverse" -> db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,NOW(3))",
                    reason.equals("blocked") ? sender : target, reason.equals("blocked") ? target : sender);
        }
        var message = input("TEXT", target, reason.equals("missing") ? id("u_") : owner);
        var error = assertThrows(Problem.class, () -> rooms.send(room, message, member));
        assertEquals(400, error.status);
        assertEquals("INVALID_ARGUMENT", error.getMessage());
    }

    @ParameterizedTest @EnumSource(AiclawMode.class)
    void aiUploadAdmissionPrecedesStorage(AiclawMode mode) {
        mode(mode);
        direct(target);
        multipart();
        if (mode == AiclawMode.ALL) {
            assertEquals(201, files.upload(room, member).getStatusCode().value());
        } else {
            denied(() -> files.upload(room, member));
            verifyNoInteractions(storage);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM attachment WHERE room_id=?", Integer.class, room));
        }
    }

    private void multipart() {
        member.setContentType("multipart/form-data; boundary=test");
        member.setContent(("--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"input.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\ninput\r\n--test--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void humanChatsKeepTextUploadsAndFilesWhenOff(boolean group) throws IOException {
        mode(AiclawMode.OFF);
        if (!group) direct(owner);
        assertEquals(201, rooms.send(room, input("TEXT"), member).getStatusCode().value());
        if (group) assertEquals(201, rooms.send(room, input("TEXT", owner), member).getStatusCode().value());
        multipart();
        var upload = json.valueToTree(files.upload(room, member).getBody());
        String attachment = upload.path("attachmentId").asText();
        var message = group ? input("FILE", owner) : input("FILE");
        ((com.fasterxml.jackson.databind.node.ObjectNode) message.get("body")).put("attachmentId", attachment);
        assertEquals(201, rooms.send(room, message, member).getStatusCode().value());
        member.setMethod("HEAD");
        assertEquals(200, files.content(attachment, member).getStatusCode().value());
        uploaded();
        assertEquals(201, rooms.send(room, input("IMAGE"), member).getStatusCode().value());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM aiclaw_task WHERE room_id=?", Integer.class, room));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void committedAndDurableKeysReplayBeforePolicy(boolean cacheHit) {
        mode(AiclawMode.ALL);
        var message = input("TEXT", target);
        var first = json.valueToTree(rooms.send(room, message, member).getBody());
        mode(AiclawMode.OFF);
        if (!cacheHit) {
            redis.delete(key(message));
            db.update("UPDATE aiclaw_task SET trigger_committed_at=NOW(3)-INTERVAL 2 DAY WHERE room_id=?", room);
        }
        var retry = rooms.send(room, message, member);
        assertEquals(200, retry.getStatusCode().value());
        assertEquals(first.at("/receipt/messageId"), json.valueToTree(retry.getBody()).at("/receipt/messageId"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) message.get("body")).put("text", "different");
        var error = assertThrows(Problem.class, () -> rooms.send(room, message, member));
        assertEquals(409, error.status);
        assertEquals("SEND_KEY_CONFLICT", error.getMessage());
        verify(receipts, times(1)).acquire(any(), any(), any());
        verify(broker, times(1)).publish(any(), any(), anyBoolean());
        assertEquals(1, db.queryForObject("SELECT last_seq FROM room WHERE id=?", Integer.class, room));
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
        return json.valueToTree(fields("deliveryId", delivery, "connectionEpoch", conn.epoch()));
    }

    @ParameterizedTest
    @CsvSource({"DIRECT_ONLY,true,TEXT", "DIRECT_ONLY,true,FILE", "DIRECT_ONLY,false,IMAGE",
            "DIRECT_ONLY,false,FILE", "OFF,false,TEXT", "OFF,true,FILE"})
    void disabledHandoverCannotTriggerAckOrReadInput(AiclawMode next, boolean group, String kind) throws IOException {
        mode(AiclawMode.ALL);
        var sent = sendToAi(group, kind);
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        mode(next);
        redis.delete("aichat:v2:msg:" + room + ":1");
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        verify(routes, never()).deliverPlugin(any(), any(), any(), any(), any(), any());
        assertEquals("NOT_FOUND", tx.execute(s -> tasks.receipt(conn, ack(delivery), false)).get("state"));
        assertEquals("NOT_FOUND", tx.execute(s -> tasks.receipt(conn, ack(delivery), true)).get("state"));
        assertNull(tasks.findDelivery(delivery).get("run_id"));
        assertEquals("PENDING_HANDOVER", tasks.findDelivery(delivery).get("state"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE sharding_key=?", Integer.class, room));
        if (!kind.equals("TEXT")) {
            plugin.setMethod("HEAD");
            missingInput(delivery);
            member.setMethod("HEAD");
            assertEquals(200, files.content(file, member).getStatusCode().value());
        }
        db.update("UPDATE aiclaw_task SET handover_deadline=NOW(3)-INTERVAL 1 SECOND WHERE delivery_id=?", delivery);
        tx.executeWithoutResult(s -> tasks.expire());
        assertEquals("DELIVERY_EXPIRED", tasks.findDelivery(delivery).get("state"));
        if (!kind.equals("TEXT")) missingInput(delivery);
    }

    private void missingInput(String delivery) {
        var error = assertThrows(Problem.class, () -> files.pluginContent(delivery, file, plugin));
        assertEquals(404, error.status);
        assertEquals("ATTACHMENT_NOT_FOUND", error.getMessage());
    }

    @Test void directOnlyAcceptsTextThroughCompletion() {
        var sent = sendToAi(false, "TEXT");
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        tasks.triggers("event", sent.get("message"), new HashMap<>());
        verify(routes).deliverPlugin(eq("event"), eq(target), eq(conn.epoch()), eq("aiclaw.trigger"), any(), any());
        String run = (String) tx.execute(s -> tasks.receipt(conn, ack(delivery), false)).get("runId");
        assertNotNull(run);
        assertEquals("COMPLETED", finish(run, "COMPLETED").get("state"));
    }

    private Map<String, Object> finish(String run, String state) {
        JsonNode result = json.valueToTree(fields("connectionEpoch", conn.epoch(), "state", state,
                "failureCode", "UNAVAILABLE", "failureSummary", "try later",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))));
        return tx.execute(s -> tasks.result(run, result, plugin));
    }

    @ParameterizedTest @CsvSource({"true,COMPLETED", "true,FAILED", "false,COMPLETED", "false,FAILED"})
    void offPreservesAcceptedRunsAndStatusAudience(boolean group, String terminal) throws IOException {
        mode(AiclawMode.ALL);
        var sent = sendToAi(group, "FILE");
        String delivery = sent.at("/deliveries/0/deliveryId").asText();
        String run = (String) tx.execute(s -> tasks.receipt(conn, ack(delivery), false)).get("runId");
        assertNotNull(run);
        mode(AiclawMode.OFF);
        if (group) tx.executeWithoutResult(s -> groups.kick(room, sender, admin));
        for (boolean query : List.of(true, false)) {
            assertEquals(run, tx.execute(s -> tasks.receipt(conn, ack(delivery), query)).get("runId"));
        }
        plugin.setMethod("HEAD");
        assertEquals(200, files.pluginContent(delivery, file, plugin).getStatusCode().value());
        tx.executeWithoutResult(s -> tasks.heartbeat(conn, json.valueToTree(fields("runId", run,
                "state", "RUNNING", "connectionEpoch", conn.epoch()))));
        assertEquals("RUNNING", tasks.findDelivery(delivery).get("state"));
        var outcome = finish(run, terminal);
        assertEquals(terminal, outcome.get("state"));
        assertEquals(outcome, finish(run, terminal));
        if (terminal.equals("FAILED")) {
            assertEquals("UNAVAILABLE", outcome.get("failureCode"));
            assertEquals("try later", outcome.get("failureSummary"));
        }
        assertEquals(terminal.equals("FAILED") ? 1 : 2,
                db.queryForObject("SELECT last_seq FROM room WHERE id=?", Integer.class, room));
        String event = db.queryForObject("""
                SELECT payload_json FROM outbox_event WHERE sharding_key=? AND tag='aiclaw.task.changed'
                AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.status'))='DONE'
                """, String.class, room);
        tasks.deliverStatus("event", outbox.parse(event), new HashMap<>());
        verify(routes, times(group ? 1 : 0)).deliver(any(), eq(owner), any(), eq("chat.run.status"),
                argThat(data -> "DONE".equals(data.path("state").asText())), any());
        verify(routes, times(group ? 0 : 1)).deliver(any(), eq(sender), any(), eq("chat.task.updated"), any(), any());
    }

    @Test void offKeepsManagementLoginHistoryAndRoomCreation() {
        mode(AiclawMode.OFF);
        tx.executeWithoutResult(status -> {
            var management = new AiclawInstances(db, humans, mock(AvatarController.class), null, outbox);
            var created = management.create(json.valueToTree(fields("displayName", "test")), member);
            var login = management.login(json.valueToTree(created), plugin);
            assertNotNull(login.get("accessToken"));
            var contacts = new ContactsController(db, humans, outbox, new GroupChanges(db, outbox));
            assertEquals(200, contacts.request(json.valueToTree(fields("targetUserId", target)), member).getStatusCode().value());
            assertEquals(201, rooms.direct(json.valueToTree(fields("peerUserId", target)), member).getStatusCode().value());
            JsonNode page = json.valueToTree(fields("items", List.of()));
            when(routes.pluginRpc(eq(target), eq("history.sessions.query"), any()))
                    .thenReturn(new ChatRoutes.PluginResponse(conn.epoch(), page));
            assertEquals(page, new AiclawHistory(humans, instances, routes).sessions(target, null, 20, admin));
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
        mode(AiclawMode.OFF);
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
        mode(AiclawMode.ALL);
        direct(target);
        uploaded();
        var request = input("FILE");
        var original = json.valueToTree(rooms.send(room, request, member).getBody());
        mode(AiclawMode.DIRECT_ONLY);
        for (boolean cold : List.of(false, true)) {
            if (cold) redis.delete(List.of(key(request), "aichat:v2:msg:" + room + ":1"));
            var replay = rooms.send(room, request, member);
            assertEquals(200, replay.getStatusCode().value());
            assertEquals(original.get("receipt"), json.valueToTree(replay.getBody()).get("receipt"));
        }
        verify(receipts, times(1)).acquire(any(), any(), any());
        verify(broker, times(1)).publish(any(), any(), anyBoolean());
        member.setMethod("GET");
        when(storage.getObject(ATTACHMENTS, file)).thenReturn(new java.io.ByteArrayInputStream(new byte[]{42}));
        var output = new java.io.ByteArrayOutputStream();
        files.content(file, member).getBody().writeTo(output);
        assertArrayEquals(new byte[]{42}, output.toByteArray());
    }
}
