package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.v2.attachment.ObjectStoragePort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
class AcceptedGroupTaskDatabaseTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            System.getenv("V2_M2_DISPOSABLE_JDBC_URL"), System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
            System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD")));
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(db.getDataSource());
    private final TransactionTemplate tx = new TransactionTemplate(manager);
    private final String room = id("r_"), owner = id("u_"), sender = id("u_"), target = id("ac_");
    private final MockHttpServletRequest admin = new MockHttpServletRequest(), member = new MockHttpServletRequest();
    private final MockHttpServletRequest plugin = new MockHttpServletRequest();
    private final ChatRoutes.Connection conn = new ChatRoutes.Connection(target, "session", "PLUGIN", "epoch", null);
    private final ObjectMapper json = new ObjectMapper();
    private final HumanSession humans = mock(HumanSession.class);
    private final ChatRoutes routes = mock(ChatRoutes.class);
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "fixture");
    private final AiclawInstances instances = spy(new AiclawInstances(db, humans, null, null, outbox));
    private final AiclawTasks tasks = new AiclawTasks(db, routes, humans, instances, outbox, mock(StringRedisTemplate.class));
    private final DirectRoomsController rooms = new DirectRoomsController(db, humans, outbox, manager);
    private final GroupRoomsController groups = new GroupRoomsController(db, humans, new GroupChanges(db, outbox), null);
    private JsonNode message, ack;
    private String delivery;

    @BeforeEach void commitMessage() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        ReflectionTestUtils.setField(rooms, "tasks", tasks);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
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
        send(textMessage());
    }

    private void send(JsonNode input) {
        JsonNode sent = json.valueToTree(rooms.send(room, input, member).getBody());
        message = sent.get("message");
        delivery = sent.get("deliveries").get(0).get("deliveryId").asText();
        ack = json.valueToTree(fields("deliveryId", delivery, "connectionEpoch", conn.epoch()));
    }

    @AfterEach void removeFixture() {
        tx.executeWithoutResult(status -> {
            db.update("DELETE FROM outbox_event WHERE sharding_key=?", room);
            db.update("DELETE FROM user_block WHERE blocker_id IN (?,?)", target, sender);
            for (String table : List.of("attachment", "aiclaw_task", "chat_message", "client_send_receipt", "room_member")) {
                db.update("DELETE FROM " + table + " WHERE room_id=?", room);
            }
            db.update("DELETE FROM room WHERE id=?", room);
            db.update("DELETE FROM aiclaw_instance WHERE aiclaw_id=?", target);
            db.update("DELETE FROM account WHERE id IN (?,?,?)", owner, sender, target);
        });
    }

    private JsonNode textMessage() {
        return json.valueToTree(fields("clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "test"), "mentions", List.of(target)));
    }

    private void kick() {
        tx.executeWithoutResult(status -> groups.kick(room, sender, admin));
        assertEquals(404, assertThrows(Problem.class, () -> rooms.send(room, textMessage(), member)).status);
    }

    private String acknowledge() {
        var response = tx.execute(status -> tasks.receipt(conn, ack, false));
        assertEquals("RECEIVED", response.get("state"));
        return (String) response.get("runId");
    }

    private Map<String, Object> finish(String run) {
        JsonNode body = json.valueToTree(fields("connectionEpoch", conn.epoch(), "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))));
        return tx.execute(status -> tasks.result(run, body, plugin));
    }

    @ParameterizedTest
    @ValueSource(strings = {"beforeDelivery", "beforeAck", "afterAck", "beforeResult", "rejoined"})
    void acceptedTaskSurvivesSenderRemoval(String when) {
        if (when.equals("beforeDelivery")) kick();
        tasks.triggers("event", message, new HashMap<>());
        verify(routes).deliverPlugin(eq("event"), eq(target), eq(conn.epoch()), eq("aiclaw.trigger"),
                argThat(payload -> delivery.equals(((Map<?, ?>)payload).get("deliveryId"))), any());
        if (when.equals("beforeAck")) kick();
        String run = acknowledge();
        if (when.equals("afterAck") || when.equals("rejoined")) kick();
        if (when.equals("rejoined")) {
            db.update("UPDATE room_member SET active=1,member_epoch=2,join_after_seq=1 WHERE room_id=? AND user_id=?", room, sender);
        }
        assertEquals(run, tx.execute(status -> tasks.receipt(conn, ack, true)).get("runId"));
        assertEquals(run, acknowledge());
        tx.executeWithoutResult(status -> tasks.heartbeat(conn, json.valueToTree(fields("runId", run,
                "state", "RUNNING", "connectionEpoch", conn.epoch()))));
        assertEquals("RUNNING", tasks.findDelivery(delivery).get("state"));
        if (when.equals("beforeResult")) kick();
        String messageId = message.get("messageId").asText();
        assertTrue(tasks.deliveries(messageId, sender).isEmpty());
        JsonNode query = json.valueToTree(fields("messageIds", List.of(messageId)));
        if (when.equals("rejoined")) assertEquals(List.of(), tasks.status(room, query, member).get("items"));
        else assertEquals(404, assertThrows(Problem.class, () -> tasks.status(room, query, member)).status);
        tasks.deliverStatus("event", json.valueToTree(fields("deliveryId", delivery)), new HashMap<>());
        verify(routes, never()).deliver(any(), eq(sender), any(), eq("chat.task.updated"), any(), any());
        assertEquals(404, assertThrows(Problem.class, () -> tasks.refresh(room, run, member)).status);
        var completed = finish(run);
        assertEquals("COMPLETED", completed.get("state"));
        assertEquals(completed, finish(run));
        assertEquals(List.of(completed.get("replyMessageId")), db.queryForList("""
                SELECT id FROM chat_message WHERE room_id=? AND source_run_id=? AND in_reply_to=? AND seq=2
                """, String.class, room, run, message.get("messageId").asText()));
        assertEquals(2, db.queryForObject("SELECT last_seq FROM room WHERE id=?", Integer.class, room));
        assertEquals(2, db.queryForObject("""
                SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='chat.message.committed'
                """, Integer.class, room));
    }

    @Test void acceptedFileIsReadableByPluginUntilCompletionAfterSenderRemoval() throws IOException {
        var storage = mock(ObjectStoragePort.class);
        var files = new AttachmentsController(db, humans, storage, manager, "3600");
        ReflectionTestUtils.setField(files, "instances", instances);
        ReflectionTestUtils.setField(files, "tasks", tasks);
        String file = id("att_");
        byte[] bytes = "input".getBytes(StandardCharsets.UTF_8);
        when(storage.getObject(ATTACHMENTS, file)).thenReturn(new ByteArrayInputStream(bytes));
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,sha256,state,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,1,'input.txt','text/plain',?,?,'UPLOADED',
                  UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)+INTERVAL 1 HOUR,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, file, ATTACHMENTS.key(file), room, sender, bytes.length, hash("input"));
        send(json.valueToTree(fields("clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "FILE", "body", fields("attachmentId", file), "mentions", List.of(target))));
        kick();
        plugin.setMethod("HEAD");
        var head = files.pluginContent(delivery, file, plugin);
        assertEquals(200, head.getStatusCode().value());
        assertEquals(bytes.length, head.getHeaders().getContentLength());
        verify(storage).statObject(ATTACHMENTS, file);

        String run = acknowledge();
        plugin.setMethod("GET");
        var get = files.pluginContent(delivery, file, plugin);
        assertEquals(200, get.getStatusCode().value());
        var output = new ByteArrayOutputStream();
        get.getBody().writeTo(output);
        assertArrayEquals(bytes, output.toByteArray());

        var completed = finish(run);
        assertEquals("COMPLETED", completed.get("state"));
        assertEquals(completed, finish(run));
        assertEquals(List.of(completed.get("replyMessageId")), db.queryForList("""
                SELECT id FROM chat_message WHERE room_id=? AND source_run_id=? AND in_reply_to=?
                """, String.class, room, run, message.get("messageId").asText()));
        assertTrue(db.queryForObject("SELECT expires_at>UTC_TIMESTAMP(3) FROM attachment WHERE id=?", Boolean.class, file));
        for (String method : List.of("GET", "HEAD")) {
            plugin.setMethod(method);
            assertEquals(404, assertThrows(Problem.class, () -> files.pluginContent(delivery, file, plugin)).status);
        }
    }

    @Test void lostAccessWhileRefreshingDoesNotRejectThePluginResult() {
        String run = acknowledge();
        when(routes.pluginRpc(eq(target), eq("run.query"), any())).thenAnswer(call -> {
            kick();
            return new ChatRoutes.PluginResponse(conn.epoch(), json.valueToTree(fields("runId", run, "state", "RUNNING")));
        });
        assertEquals(404, assertThrows(Problem.class, () -> tasks.refresh(room, run, member)).status);
        assertEquals("QUEUED", tasks.findDelivery(delivery).get("state"));
        assertEquals("COMPLETED", finish(run).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"targetEpoch", "removedTarget", "disabled", "blocked", "direct"})
    void otherRestrictionsStillApply(String reason) {
        String run = acknowledge();
        kick();
        switch (reason) {
            case "targetEpoch" -> db.update("UPDATE room_member SET member_epoch=2 WHERE room_id=? AND user_id=?", room, target);
            case "removedTarget" -> tx.executeWithoutResult(status -> groups.kick(room, target, admin));
            case "disabled" -> db.update("UPDATE account SET status='DISABLED' WHERE id=?", sender);
            case "blocked" -> db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", target, sender);
            case "direct" -> db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
        }
        assertEquals("NOT_FOUND", tx.execute(status -> tasks.receipt(conn, ack, true)).get("state"));
        assertEquals(404, assertThrows(Problem.class, () -> finish(run)).status);
    }
}
