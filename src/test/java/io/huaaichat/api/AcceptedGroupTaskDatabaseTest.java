package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.HostIdentity;
import io.huaaichat.ws.WsDeliveryPort;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class AcceptedGroupTaskDatabaseTest {
    private final BotPolicy policy = new BotPolicy("ALL");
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
    private final RoomMembersCache roomMembers = new RoomMembersCache(db, redis, json);
    private final RoomSequence roomSequence = new RoomSequence(redis, db);
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private final AttachmentService attachmentService = new AttachmentService(db, storage, 3600);
    private final MessageSender messageSender = new MessageSender(db, attachmentService, window, roomSequence);
    private final BotTasks tasks = new BotTasks(db, routes, humans, instances, outbox, redis, window, policy, roomMembers, roomSequence);
    private final DirectRoomsController rooms = new DirectRoomsController(db, humans, outbox, manager, window, receipts, policy, roomMembers, roomSequence, messageSender);
    private final GroupRoomsController groups = new GroupRoomsController(db, humans, new GroupChanges(db, outbox), null, policy, roomMembers, roomSequence);
    private JsonNode message, ack;
    private String delivery;

    @BeforeEach void commitMessage() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        ReflectionTestUtils.setField(rooms, "tasks", tasks);
        ReflectionTestUtils.setField(tasks, "transactions", manager);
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
        var botPair = ContactsController.Pair.of(sender, target);
        db.update("""
                INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                VALUES (?,?,?,NOW(3),NOW(3))
                ON DUPLICATE KEY UPDATE pair_low_id=pair_low_id
                """, botPair.low(), botPair.high(), sender);
        send(textMessage());
    }

    private void send(JsonNode input) {
        JsonNode sent = json.valueToTree(rooms.send(room, input, member).getBody());
        message = sent.get("message");
        delivery = sent.get("deliveries").get(0).get("deliveryId").asText();
        ack = json.valueToTree(fields("deliveryId", delivery, "botId", target));
    }

    @AfterEach void removeFixture() {
        redis.delete(List.of(RoomMembersCache.key(room), RoomSequence.key(room), index()));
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

    private JsonNode textMessage() {
        return json.valueToTree(fields("clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "test"), "mentions", List.of(target)));
    }

    private void kick() {
        tx.executeWithoutResult(status -> groups.kick(room, sender, admin));
        assertEquals(404, assertThrows(Problem.class, () -> rooms.send(room, textMessage(), member)).status);
    }

    private String acknowledge() {
        var response = tx.execute(status -> tasks.receipt(conn, ack));
        assertEquals("RECEIVED", response.get("status"));
        return (String) response.get("runId");
    }

    private Map<String, Object> finish(String run) {
        JsonNode body = json.valueToTree(fields("connectionEpoch", conn.connectionEpoch(), "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))));
        return tx.execute(status -> tasks.result(run, body, host));
    }

    @ParameterizedTest
    @ValueSource(strings = {"beforeDelivery", "beforeAck", "afterAck", "beforeResult", "rejoined"})
    void acceptedTaskSurvivesSenderRemoval(String when) {
        if (when.equals("beforeDelivery")) kick();
        tasks.triggers("event", message, new HashMap<>());
        verify(routes).deliverHost(eq("event"), eq(hostId), eq(conn.connectionEpoch()), eq("bot.trigger"),
                argThat(payload -> delivery.equals(((Map<?, ?>)payload).get("deliveryId"))
                        && fields("kind", "group", "groupId", room, "topicId", null).equals(((Map<?, ?>)payload).get("scope"))), any());
        if (when.equals("beforeAck")) kick();
        String run = acknowledge();
        if (when.equals("afterAck") || when.equals("rejoined")) kick();
        if (when.equals("rejoined")) {
            db.update("UPDATE room_member SET active=1,member_epoch=2,join_after_seq=1 WHERE room_id=? AND user_id=?", room, sender);
        }
        assertEquals(run, tx.execute(status -> tasks.receipt(conn, ack)).get("runId"));
        assertEquals(run, acknowledge());
        tx.executeWithoutResult(status -> tasks.heartbeat(conn, json.valueToTree(fields("runId", run,
                "state", "RUNNING", "botId", target, "progressSeq", 1))));
        assertEquals("RUNNING", tasks.findDelivery(delivery).get("state"));
        if (when.equals("beforeResult")) kick();
        String messageId = message.get("messageId").asText();
        assertTrue(tasks.deliveries(messageId, sender).isEmpty());
        JsonNode query = json.valueToTree(fields("messageIds", List.of(messageId)));
        if (when.equals("rejoined")) assertEquals(List.of(), tasks.status(room, query, member).get("items"));
        else assertEquals(404, assertThrows(Problem.class, () -> tasks.status(room, query, member)).status);
        when(routes.onlineBatch(anyCollection())).thenReturn(Map.of(
                owner, Map.of("ce_owner", json.valueToTree(fields("sessionId", "o", "podUid", "gw-1"))),
                sender, Map.of("ce_sender", json.valueToTree(fields("sessionId", "m", "podUid", "gw-1")))));
        tasks.deliverStatus("event", json.valueToTree(fields("deliveryId", delivery)), new HashMap<>());
        verify(routes, never()).deliverToRoutes(any(), eq(sender), anyMap(), any(), eq("chat.task.updated"), any(), any());
        assertEquals(404, assertThrows(Problem.class, () -> tasks.refresh(room, run, member)).status);
        var completed = finish(run);
        assertEquals("COMPLETED", completed.get("state"));
        assertEquals(completed, finish(run));
        var reply = json.valueToTree(rooms.messages(room, null, 1, admin)).path("messages").get(0);
        assertEquals(completed.get("replyMessageId"), reply.path("messageId").asText());
        assertEquals(message.get("messageId"), reply.path("inReplyTo"));
        assertEquals("2", history().path("roomLastSeq").asText());
        assertEquals(0, db.queryForObject("""
                SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='chat.message.committed'
                """, Integer.class, room));
    }

    @Test void acceptedFileIsReadableByHostUntilCompletionAfterSenderRemoval() throws IOException {
        var files = new AttachmentsController(db, humans, storage, attachmentService, policy);
        ReflectionTestUtils.setField(files, "hosts", instances);
        ReflectionTestUtils.setField(files, "tasks", tasks);
        String file = id("att_");
        byte[] bytes = "input".getBytes(StandardCharsets.UTF_8);
        when(storage.statObject(ObjectStoragePort.Area.STAGING, file))
                .thenReturn(new ObjectStoragePort.ObjectStat(bytes.length, "text/plain"));
        when(storage.presignGet(eq(ATTACHMENTS), eq(file), any(), anyMap())).thenReturn("https://oss.test/get/" + file);
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,1,'input.txt','text/plain',?,'PENDING',
                  UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,NULL,NULL,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, file, ATTACHMENTS.key(file), room, sender, bytes.length);
        send(json.valueToTree(fields("clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "FILE", "body", fields("attachmentId", file), "mentions", List.of(target))));
        kick();
        clearInvocations(storage);
        host.setMethod("HEAD");
        var head = files.hostContent(delivery, file, host);
        assertEquals(200, head.getStatusCode().value());
        assertEquals(bytes.length, head.getHeaders().getContentLength());
        verifyNoInteractions(storage);

        String run = acknowledge();
        host.setMethod("GET");
        var get = files.hostContent(delivery, file, host);
        assertEquals(302, get.getStatusCode().value());
        assertEquals("https://oss.test/get/" + file, get.getHeaders().getFirst("Location"));

        var completed = finish(run);
        assertEquals("COMPLETED", completed.get("state"));
        assertEquals(completed, finish(run));
        var reply = json.valueToTree(rooms.messages(room, null, 1, admin)).path("messages").get(0);
        assertEquals(completed.get("replyMessageId"), reply.path("messageId").asText());
        assertEquals(message.get("messageId"), reply.path("inReplyTo"));
        assertTrue(db.queryForObject("SELECT expires_at>UTC_TIMESTAMP(3) FROM attachment WHERE id=?", Boolean.class, file));
        for (String method : List.of("GET", "HEAD")) {
            host.setMethod(method);
            assertEquals(404, assertThrows(Problem.class, () -> files.hostContent(delivery, file, host)).status);
        }
    }

    @Test void lostAccessWhileRefreshingDoesNotRejectTheHostResult() {
        String run = acknowledge();
        when(routes.hostRpc(eq(hostId), eq(conn.connectionEpoch()), eq("run.query"), any())).thenAnswer(call -> {
            kick();
            return new RealtimeRouter.HostResponse(conn.connectionEpoch(), json.valueToTree(fields("runId", run, "botId", target, "state", "RUNNING")));
        });
        assertEquals(404, assertThrows(Problem.class, () -> tasks.refresh(room, run, member)).status);
        assertEquals("QUEUED", tasks.findDelivery(delivery).get("state"));
        assertEquals("COMPLETED", finish(run).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"targetEpoch", "removedTarget", "disabled", "direct", "directBlocked"})
    void otherRestrictionsStillApply(String reason) {
        String run = acknowledge();
        if (!reason.equals("directBlocked")) kick();
        switch (reason) {
            case "targetEpoch" -> db.update("UPDATE room_member SET member_epoch=2 WHERE room_id=? AND user_id=?", room, target);
            case "removedTarget" -> tx.executeWithoutResult(status -> groups.kick(room, target, admin));
            case "disabled" -> db.update("UPDATE account SET status='DISABLED' WHERE id=?", sender);
            case "direct" -> db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
            case "directBlocked" -> {
                db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
                db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", target, sender);
            }
        }
        assertEquals("NOT_FOUND", tx.execute(status -> tasks.receipt(conn, ack)).get("status"));
        assertEquals("REJECTED_PERMISSION", tasks.findDelivery(delivery).get("state"));
        assertEquals(404, assertThrows(Problem.class, () -> finish(run)).status);
    }

    private String slot(long seq) { return "aichat:v2:msg:" + room + ":" + seq; }
    private String index() { return "aichat:v2:recent:" + room; }
    private String key(JsonNode input) { return "aichat:v2:send:" + sender + ":" + input.path("clientMessageId").asText(); }
    private JsonNode history() { return json.valueToTree(rooms.messages(room, null, 50, admin)); }

    private void unavailable(Runnable call) {
        var failure = assertThrows(Problem.class, call::run);
        assertEquals(503, failure.status);
        assertEquals("MESSAGE_CACHE_UNAVAILABLE", failure.getMessage());
    }

    @Test void prewriteRollbackAndLateCleanupCannotRemoveTheReplacement() {
        var a = textMessage();
        tx.executeWithoutResult(status -> {
            send(a);
            assertTrue(redis.hasKey(slot(2)));
            status.setRollbackOnly();
        });
        String old = message.path("messageId").asText();
        assertFalse(redis.hasKey(slot(2)));
        assertFalse(redis.hasKey(key(a)));
        verify(broker, times(1)).publish(any(), anyMap(), any(), anyBoolean());
        send(textMessage());
        // Redis seq is monotonic (INCR 3 after rolled-back 2); late remove(2, old) is a no-op.
        window.remove(room, java.math.BigInteger.TWO, old);
        window.trimIndex(room);
        assertEquals(message.get("messageId"), history().at("/messages/1/messageId"));
        assertEquals(2, redis.opsForZSet().size(index()));
    }

    @Test void indexFailureCannotAdvanceHighWaterOrCommitATask() {
        redis.delete(index());
        redis.opsForValue().set(index(), "wrong-type", java.time.Duration.ofSeconds(10));
        var request = textMessage();
        unavailable(() -> rooms.send(room, request, member));
        assertFalse(redis.hasKey(slot(2)));
        assertFalse(redis.hasKey(key(request)));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM bot_task WHERE room_id=?", Integer.class, room));
    }

    @Test void pendingIsRetryableAndExpiredOwnerCannotCommitOrReleaseAnotherClaim() {
        var input = textMessage();
        var old = tx.execute(status -> receipts.acquire(sender, input.path("clientMessageId").asText(), "other"));
        assertTrue(redis.getExpire(key(input)) <= 30 && redis.getExpire(key(input)) > 25);
        var inFlight = assertThrows(Problem.class, () -> rooms.send(room, input, member));
        assertEquals(503, inFlight.status);
        assertEquals("SEND_IN_PROGRESS", inFlight.getMessage());
        redis.expire(key(input), java.time.Duration.ZERO);
        send(input);
        String stored = redis.opsForValue().get(key(input));
        receipts.release(old);
        assertThrows(Problem.class, () -> receipts.complete(old, room, "1", "stale", "2", Instant.now().toString()));
        assertEquals(stored, redis.opsForValue().get(key(input)));
        var lost = textMessage();
        var failure = assertThrows(Problem.class, () -> tx.executeWithoutResult(status -> {
            send(lost);
            redis.delete(key(lost));
        }));
        assertEquals("SEND_IN_PROGRESS", failure.getMessage());
        assertFalse(redis.hasKey(slot(3)));
    }

    @Test void durableTaskKeySurvivesCacheLossAndLongRun() {
        var input = textMessage();
        send(input);
        var original = json.valueToTree(rooms.send(room, input, member).getBody());
        String run = acknowledge();
        redis.delete(List.of(slot(2), key(input)));
        var replay = rooms.send(room, input, member);
        assertEquals(200, replay.getStatusCode().value());
        JsonNode result = json.valueToTree(replay.getBody());
        assertEquals(original.get("receipt"), result.get("receipt"));
        assertTrue(result.get("message").isNull());
        assertEquals(run, result.at("/deliveries/0/runId").asText());
        var plain = input.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) plain).remove("mentions");
        assertEquals("SEND_KEY_CONFLICT", assertThrows(Problem.class, () -> rooms.send(room, plain, member)).getMessage());
        assertEquals("2", history().path("roomLastSeq").asText());
        verify(broker, times(2)).publish(any(), anyMap(), any(), anyBoolean());
        db.update("UPDATE bot_task SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 25 HOUR WHERE run_id=?", run);
        var outcome = finish(run);
        assertEquals(true, outcome.get("terminal"));
        assertEquals(outcome.get("replyMessageId"), history().at("/messages/1/messageId").asText());
        redis.delete(slot(3));
        assertEquals(outcome, finish(run));
        assertFalse(redis.hasKey(slot(3)));
        var conflict = json.valueToTree(fields("connectionEpoch", conn.connectionEpoch(), "state", "NO_REPLY"));
        assertEquals("RUN_RESULT_CONFLICT", assertThrows(Problem.class,
                () -> tx.execute(status -> tasks.result(run, conflict, host))).getMessage());
    }

    @Test void cacheFailureRollsBackFirstCompletionButDoesNotBlockReplay() {
        String run = acknowledge();
        var broken = new org.springframework.data.redis.RedisConnectionFailureException("fixture");
        var failedRedis = mock(StringRedisTemplate.class, invocation -> { throw broken; });
        ReflectionTestUtils.setField(window, "redis", failedRedis);
        ReflectionTestUtils.setField(roomSequence, "redis", failedRedis);
        unavailable(this::history);
        unavailable(() -> rooms.rooms(50, "", admin));
        unavailable(() -> finish(run));
        when(routes.hostRpc(eq(hostId), eq(conn.connectionEpoch()), eq("run.query"), any())).thenReturn(new RealtimeRouter.HostResponse(
                conn.connectionEpoch(), json.valueToTree(fields("runId", run, "botId", target, "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))))));
        assertEquals("QUEUED", tasks.refresh(room, run, member).get("state"));
        var task = tasks.findDelivery(delivery);
        assertEquals("QUEUED", task.get("state"));
        assertNull(task.get("reply_message_id"));
        ReflectionTestUtils.setField(window, "redis", redis);
        ReflectionTestUtils.setField(roomSequence, "redis", redis);
        var completed = finish(run);
        ReflectionTestUtils.setField(window, "redis", failedRedis);
        ReflectionTestUtils.setField(roomSequence, "redis", failedRedis);
        assertEquals(completed, finish(run));
        verify(broker, times(2)).publish(any(), anyMap(), any(), anyBoolean());
    }

    @ParameterizedTest @ValueSource(strings = {"FAILED", "CANCELLED", "NO_REPLY"})
    void nonBubbleTerminalRequiresNoCache(String state) {
        String run = acknowledge();
        ReflectionTestUtils.setField(window, "redis", mock(StringRedisTemplate.class, call -> {
            throw new org.springframework.data.redis.RedisConnectionFailureException("message cache unavailable");
        }));
        clearInvocations(window);
        JsonNode result = json.valueToTree(fields("connectionEpoch", conn.connectionEpoch(), "state", state, "failureCode", "ERR"));
        var confirmed = tx.execute(status -> tasks.result(run, result, host));
        assertEquals(state, confirmed.get("state"));
        assertEquals(true, confirmed.get("terminal"));
        assertNull(confirmed.get("replyMessageId"));
        verifyNoInteractions(window);
    }

    @ParameterizedTest
    @ValueSource(strings = {"finishZero", "redisFailure", "trimFailure"})
    void postCommitFailuresPreserveAcceptanceAndPublication(String failure) {
        var input = textMessage();
        clearInvocations(window, broker, receipts);
        if (failure.equals("trimFailure")) {
            doThrow(new IllegalStateException("fixture")).when(window).trimIndex(room);
        } else {
            // Inject only after the SQL commit and ownership check, then run the real FINISH path.
            doAnswer(call -> {
                if (failure.equals("finishZero")) {
                    assertTrue(redis.delete(key(input)));
                } else {
                    ReflectionTestUtils.setField(receipts, "redis", mock(StringRedisTemplate.class, invocation -> {
                        throw new org.springframework.data.redis.RedisConnectionFailureException("fixture");
                    }));
                }
                return call.callRealMethod();
            }).when(receipts).complete(any(), anyString(), anyString(), anyString(), anyString(), anyString());
        }
        var response = rooms.send(room, input, member);
        assertEquals(201, response.getStatusCode().value());
        JsonNode accepted = json.valueToTree(response.getBody());
        String id = accepted.at("/receipt/messageId").asText();
        assertFalse(id.isBlank());
        assertEquals(id, accepted.at("/message/messageId").asText());
        assertEquals("2", accepted.at("/receipt/seq").asText());
        assertEquals("2", history().path("roomLastSeq").asText());
        verify(receipts).complete(any(), eq(room), eq("1"), eq(id), eq("2"), anyString());
        verify(broker).publish(eq(room), argThat(payload -> id.equals(payload.get("messageId"))), isNull(), eq(false));
    }

    private void legacyTask(String state) {
        db.update("""
                UPDATE bot_task SET trigger_client_message_id=NULL,trigger_request_digest=NULL,
                  trigger_committed_at=NULL,state=? WHERE delivery_id=?
                """, state, delivery);
    }

    private void assertNewTask(JsonNode input) {
        assertEquals(201, rooms.send(room, input, member).getStatusCode().value());
        assertEquals("2", json.<JsonNode>valueToTree(rooms.messages(room, null, 50, member)).path("roomLastSeq").asText());
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM bot_task WHERE room_id=? AND trigger_client_message_id=?
                  AND target_bot_id=? AND trigger_member_epoch=1 AND message_seq=2
                """, Integer.class, room, input.path("clientMessageId").asText(), target));
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "NO_REPLY", "CANCELLED", "OFFLINE",
            "ROUTE_UNCERTAIN", "DELIVERY_EXPIRED", "REJECTED_PERMISSION"})
    void terminalLegacyTaskAllowsNewDirectMessage(String state) {
        legacyTask(state);
        db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, owner);
        db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
        var input = (com.fasterxml.jackson.databind.node.ObjectNode) textMessage();
        input.remove("mentions");
        assertNewTask(input);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING_HANDOVER", "QUEUED", "RUNNING", "UNKNOWN_AFTER_RESTART"})
    void inFlightLegacyTaskBlocksOnlyUntilTerminal(String state) {
        legacyTask(state);
        var input = textMessage();
        var failure = assertThrows(Problem.class, () -> rooms.send(room, input, member));
        assertEquals(503, failure.status);
        assertEquals("SEND_IN_PROGRESS", failure.getMessage());
        assertEquals("1", history().path("roomLastSeq").asText());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM bot_task WHERE room_id=?", Integer.class, room));
        assertFalse(redis.hasKey(slot(2)));
        assertFalse(redis.hasKey(key(input)));
        legacyTask("COMPLETED");
        assertNewTask(input);
    }

    @Test void incompleteIdentityCannotReplay() {
        db.update("""
                INSERT INTO bot_task(delivery_id,room_id,message_id,message_seq,trigger_user_id,
                  trigger_member_epoch,target_bot_id,host_id,target_member_epoch,state,created_at,updated_at)
                VALUES (?,?,?,1,?,1,?,?,1,'OFFLINE',NOW(3),NOW(3))
                """, id("d_"), room, id("m_"), sender, target, hostId);
        var input = textMessage();
        db.update("UPDATE bot_task SET trigger_client_message_id=? WHERE room_id=? AND trigger_client_message_id IS NULL",
                input.path("clientMessageId").asText(), room);
        assertEquals("SEND_KEY_CONFLICT", assertThrows(Problem.class, () -> rooms.send(room, input, member)).getMessage());
        assertEquals("1", history().path("roomLastSeq").asText());
    }

    @Test void unknownCommitDoesNotReleaseClaimOrDeleteSlotOrPublish() {
        var input = textMessage();
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            receipts.acquire(sender, input.path("clientMessageId").asText(), "digest");
            window.stage(room, java.math.BigInteger.TWO, fields("messageId", "unknown", "seq", "2"), null, false);
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_UNKNOWN);
            }
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
        assertTrue(redis.hasKey(slot(2)));
        assertTrue(redis.hasKey(key(input)));
        assertEquals("1", history().path("roomLastSeq").asText());
        verify(broker, times(1)).publish(any(), anyMap(), any(), anyBoolean());
    }

    @Test void preciseSequenceAndHotRoomEvictionDoNotTruncateBrokerSnapshot() throws Exception {
        long high = 9_007_199_254_740_992L;
        redis.delete(RoomSequence.key(room));
        db.update("UPDATE room SET last_seq=? WHERE id=?", high, room);
        JsonNode trigger = message;
        var payload = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(broker).publish(eq(room), payload.capture(), isNull(), eq(false));
        for (int i = 0; i < 12; i++) {
            var input = (com.fasterxml.jackson.databind.node.ObjectNode) textMessage();
            input.remove("mentions");
            rooms.send(room, input, member);
            if (i == 1) {
                var page = history();
                assertEquals(Long.toString(high + 1001), page.at("/messages/1/seq").asText());
                assertEquals(Long.toString(high + 1002), page.at("/messages/2/seq").asText());
            }
        }
        assertEquals(10, history().path("messages").size());
        var relay = new OutboxRelayJob(db, routes, outbox, "namesrv:9876", "events", "group", "a");
        ReflectionTestUtils.setField(relay, "tasks", tasks);
        relay.consume("chat.message.committed", json.valueToTree(fields("roomId", room, "message", payload.getValue(),
                "eventId", "late", "deliverUntil", Long.MAX_VALUE)));
        verify(routes).deliverHost(eq("late"), eq(hostId), eq(conn.connectionEpoch()), eq("bot.trigger"),
                argThat(view -> trigger.get("body").equals(json.valueToTree(view).get("message").get("body"))), any());
    }

    @Test void independentExpiryAndExplicitNullForEmptyOrIncompleteWindow() throws Exception {
        var input = textMessage();
        send(input);
        long original = redis.getExpire(slot(2), java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue(original > 1_750_000 && original <= 1_800_000);
        redis.expire(slot(2), java.time.Duration.ofMillis(750));
        redis.expire(key(input), java.time.Duration.ofSeconds(5));
        rooms.send(room, input, member);
        send(textMessage());
        history();
        assertTrue(redis.getExpire(slot(2), java.util.concurrent.TimeUnit.MILLISECONDS) <= 750);
        assertTrue(redis.getExpire(key(input)) <= 5);
        Thread.sleep(800);
        assertFalse(redis.hasKey(slot(2)));
        assertTrue(redis.hasKey(slot(3)));
        assertTrue(history().path("historyStartSeq").isNull());
        assertNull(((Map<?, ?>) rooms.send(room, input, member).getBody()).get("message"));
        redis.delete(slot(3));
        assertTrue(history().path("historyStartSeq").isNull());
        redis.delete(index());
        assertTrue(history().path("historyStartSeq").isNull());
        assertTrue(history().path("messages").isEmpty());
    }

    @Test void refreshAndHostResultUseOneReplyEvenAfterTriggerEviction() throws Exception {
        String run = acknowledge();
        redis.delete(slot(1));
        when(routes.hostRpc(eq(hostId), eq(conn.connectionEpoch()), eq("run.query"), any())).thenReturn(new RealtimeRouter.HostResponse(
                conn.connectionEpoch(), json.valueToTree(fields("runId", run, "botId", target, "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "reply"))))));
        var refresh = java.util.concurrent.CompletableFuture.supplyAsync(() -> tasks.refresh(room, run, member));
        var result = finish(run);
        assertEquals(run, refresh.get(15, java.util.concurrent.TimeUnit.SECONDS).get("runId"));
        assertEquals("2", history().path("roomLastSeq").asText());
        assertEquals(result.get("replyMessageId"), history().at("/messages/0/messageId").asText());
        verify(broker, times(2)).publish(any(), anyMap(), any(), anyBoolean());
    }

    @Test void archiveBatchPersistsClientMessageIdAndSourceRunIdAndTieredReadFallsBackToMysql() {
        String cid1 = UUID.randomUUID().toString();
        Instant archiveBase = Instant.now().minusSeconds(120);
        var humanMsg = fields("messageId", id("m_"), "seq", "10", "senderId", sender, "senderType", "HUMAN",
                "kind", "TEXT", "body", fields("text", "archived human"), "mentions", List.of(),
                "inReplyTo", null, "committedAt", HumanSession.time(archiveBase), "clientMessageId", cid1);
        String runId = id("run_");
        var botMsg = fields("messageId", id("m_"), "seq", "11", "senderId", target, "senderType", "BOT",
                "kind", "TEXT", "body", fields("text", "archived bot"), "mentions", List.of(),
                "inReplyTo", humanMsg.get("messageId"), "committedAt", HumanSession.time(archiveBase.plusSeconds(60)));

        var archive = new MessageArchiveConsumer(db, manager, outbox,
                (org.apache.rocketmq.client.consumer.DefaultLitePullConsumer) null,
                "fixture", "aichat_v2_archive", 30_000L, 500, "test-core");
        archive.enqueue(json.valueToTree(fields("eventId", "e1", "roomId", room, "deliverUntil", 1L, "message", humanMsg)));
        archive.enqueue(json.valueToTree(fields("eventId", "e2", "roomId", room, "sourceRunId", runId, "deliverUntil", 1L, "message", botMsg)));
        assertEquals(2, archive.flushBufferedAndCommit());
        // Replay duplicate batch idempotently via ON DUPLICATE KEY UPDATE id = id.
        archive.enqueue(json.valueToTree(fields("eventId", "e1", "roomId", room, "deliverUntil", 1L, "message", humanMsg)));
        assertEquals(1, archive.flushBufferedAndCommit());

        assertEquals(cid1, db.queryForObject("SELECT client_message_id FROM chat_message WHERE id=?", String.class, humanMsg.get("messageId")));
        assertEquals(runId, db.queryForObject("SELECT source_run_id FROM chat_message WHERE id=?", String.class, botMsg.get("messageId")));
        assertEquals(11, db.queryForObject("SELECT last_seq FROM room WHERE id=?", Integer.class, room));

        // Clear Redis seq & window so next send jumps by +1000 (11 + 1000 + 1 = 1012) and tiered read pulls from MySQL.
        redis.delete(List.of(RoomSequence.key(room), index(), slot(1)));
        var latestInput = (com.fasterxml.jackson.databind.node.ObjectNode) textMessage();
        latestInput.remove("mentions");
        var sentResp = json.valueToTree(rooms.send(room, latestInput, member).getBody());
        assertEquals("1012", sentResp.at("/receipt/seq").asText());

        // Sender sees own clientMessageId on archived fallback; owner does NOT see sender's clientMessageId; historyStartSeq is null.
        var senderPage = json.valueToTree(rooms.messages(room, null, 5, member));
        assertTrue(senderPage.path("historyStartSeq").isNull());
        assertEquals("1012", senderPage.path("roomLastSeq").asText());
        assertEquals(3, senderPage.path("messages").size());
        assertEquals("10", senderPage.at("/messages/0/seq").asText());
        assertEquals(cid1, senderPage.at("/messages/0/clientMessageId").asText());
        assertEquals("11", senderPage.at("/messages/1/seq").asText());
        assertEquals("1012", senderPage.at("/messages/2/seq").asText());

        var ownerPage = json.valueToTree(rooms.messages(room, null, 5, admin));
        assertTrue(ownerPage.path("historyStartSeq").isNull());
        assertFalse(ownerPage.at("/messages/0").has("clientMessageId"));

        // Verify read-window.lua limit=1 returns at most 1 entry even when multiple slots exist in Redis.
        var secondInput = (com.fasterxml.jackson.databind.node.ObjectNode) textMessage();
        secondInput.remove("mentions");
        rooms.send(room, secondInput, member);
        var limited = window.read(new MessageWindow.Range(room, java.math.BigInteger.ZERO, java.math.BigInteger.valueOf(2000), 1));
        assertEquals(1, limited.size());
        assertEquals("1013", limited.getFirst().path("seq").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"kickedBot", "disabledBotAccount", "directBlockedBot"})
    void progressBlocksKickedDisabledOrDirectBlockedBotInSingleReadOnlyQuery(String reason) {
        String run = acknowledge();
        var progressFrame = json.valueToTree(fields("runId", run, "chunkSeq", 1, "text", "working..."));
        clearInvocations(routes);
        tasks.progress(conn, progressFrame);
        verify(routes, times(1)).dispatch(anyMap());

        clearInvocations(routes);
        switch (reason) {
            case "kickedBot" -> tx.executeWithoutResult(status -> groups.kick(room, target, admin));
            case "disabledBotAccount" -> db.update("UPDATE account SET status='DISABLED' WHERE id=?", target);
            case "directBlockedBot" -> {
                db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
                db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,NOW(3))", sender, target);
            }
        }
        tasks.progress(conn, json.valueToTree(fields("runId", run, "chunkSeq", 2, "text", "should be blocked")));
        verify(routes, never()).dispatch(anyMap());
    }

    @Test void groupBlockKeepsAllGroupVisibilityWhileDirectAndInvitesStayBlocked() throws Exception {
        var files = new AttachmentsController(db, humans, storage, attachmentService, policy);
        var contacts = new ContactsController(db, humans, outbox, new GroupChanges(db, outbox));
        var pair = ContactsController.Pair.of(owner, sender);
        String directRoom = null;
        String otherGroup = id("r_");
        String groupAtt = id("att_");
        String directAtt = id("att_");
        try {
            // Setup friendship, a DIRECT room between owner & sender, and a second group for invite block checks.
            db.update("""
                    INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                    VALUES (?,?,?,NOW(3),NOW(3))
                    """, pair.low(), pair.high(), owner);
            directRoom = json.valueToTree(tx.execute(s -> rooms.direct(json.valueToTree(fields("peerUserId", sender)), admin)).getBody())
                    .path("roomId").asText();
            db.update("INSERT INTO room(id,room_type,owner_id,created_at,updated_at) VALUES (?,'GROUP',?,NOW(3),NOW(3))", otherGroup, owner);
            db.update("INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'OWNER',NOW(3),NOW(3))", otherGroup, owner);

            // Upload and bind an attachment in DIRECT before blocking.
            byte[] data = "secret".getBytes(StandardCharsets.UTF_8);
            when(storage.statObject(ObjectStoragePort.Area.STAGING, directAtt))
                    .thenReturn(new ObjectStoragePort.ObjectStat(data.length, "text/plain"));
            when(storage.statObject(ObjectStoragePort.Area.STAGING, groupAtt))
                    .thenReturn(new ObjectStoragePort.ObjectStat(data.length, "text/plain"));
            when(storage.presignGet(eq(ATTACHMENTS), anyString(), any(), anyMap())).thenReturn("https://oss.test/get");
            db.update("""
                    INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                      byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                    VALUES (?,?,?,?,1,'direct.txt','text/plain',?,'PENDING',
                      UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,NULL,NULL,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, directAtt, ATTACHMENTS.key(directAtt), directRoom, sender, data.length);
            rooms.send(directRoom, json.valueToTree(fields(
                    "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                    "kind", "FILE", "body", fields("attachmentId", directAtt))), member);

            // Create a pending group invite from owner to sender in otherGroup (must expire on block).
            var invited = json.valueToTree(tx.execute(s -> groups.invite(otherGroup, json.valueToTree(fields("targetUserId", sender)), admin)).getBody());
            String inviteId = invited.path("inviteId").asText();

            // Owner blocks sender -> rooms.changed emitted ONLY for DIRECT room, NOT for shared GROUP room; pending invite expired.
            db.update("DELETE FROM outbox_event WHERE sharding_key IN (?,?)", room, directRoom);
            tx.execute(s -> contacts.block(sender, json.valueToTree(fields("blocked", true)), admin));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='rooms.changed'", Integer.class, room));
            assertEquals(2, db.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='rooms.changed'", Integer.class, directRoom));
            assertEquals("EXPIRED", db.queryForObject("SELECT status FROM room_invite WHERE id=?", String.class, inviteId));

            // 1v1 invariants stay blocked: DIRECT rooms list/history/send/attachment and group invite between blocked humans.
            var ownerRooms = json.valueToTree(rooms.rooms(50, "", admin)).path("items");
            for (JsonNode item : ownerRooms) {
                assertNotEquals(directRoom, item.path("roomId").asText());
            }
            String finalDirectRoom = directRoom;
            assertEquals(404, assertThrows(Problem.class, () -> rooms.messages(finalDirectRoom, null, 20, admin)).status);
            var sendDirectErr = assertThrows(Problem.class, () -> rooms.send(finalDirectRoom, json.valueToTree(fields(
                    "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                    "kind", "TEXT", "body", fields("text", "blocked dm"))), admin));
            assertEquals(403, sendDirectErr.status);
            assertEquals("USER_BLOCKED", sendDirectErr.getMessage());
            admin.setMethod("GET");
            assertEquals(404, assertThrows(Problem.class, () -> files.content(directAtt, admin)).status);
            var inviteErr = assertThrows(Problem.class, () -> tx.execute(s ->
                    groups.invite(otherGroup, json.valueToTree(fields("targetUserId", sender)), admin)));
            assertEquals(403, inviteErr.status);
            assertEquals("USER_BLOCKED", inviteErr.getMessage());

            // Sender also blocks target bot, then sends a FILE message in the shared GROUP room.
            db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES (?,?,NOW(3))", sender, target);
            db.update("""
                    INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                      byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                    VALUES (?,?,?,?,1,'group.txt','text/plain',?,'PENDING',
                      UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,NULL,NULL,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, groupAtt, ATTACHMENTS.key(groupAtt), room, sender, data.length);
            var groupFileSent = json.valueToTree(rooms.send(room, json.valueToTree(fields(
                    "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                    "kind", "FILE", "body", fields("attachmentId", groupAtt))), member).getBody());
            String groupFileMsgId = groupFileSent.at("/message/messageId").asText();

            // Shared GROUP room: owner sees sender's preview & unread, history, attachment download, reply & @mention (human + bot).
            JsonNode groupItem = null;
            for (JsonNode item : json.valueToTree(rooms.rooms(50, "", admin)).path("items")) {
                if (room.equals(item.path("roomId").asText())) groupItem = item;
            }
            assertNotNull(groupItem);
            assertEquals(groupFileMsgId, groupItem.at("/previewMessage/messageId").asText());
            assertEquals(2L, groupItem.path("visibleUnreadCount").asLong());

            admin.setMethod("GET");
            assertEquals(302, files.content(groupAtt, admin).getStatusCode().value());

            // Archive seq=1 into MySQL and clear Redis slot(1) so owner reads blocked sender's archived message via tiered fallback.
            db.update("""
                    INSERT INTO chat_message(id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,committed_at)
                    VALUES (?,?,1,?,'HUMAN','TEXT','{\"text\":\"test\"}','[]',UTC_TIMESTAMP(3))
                    """, message.path("messageId").asText(), room, sender);
            redis.delete(slot(1));
            var historyForOwner = json.valueToTree(rooms.messages(room, null, 10, admin)).path("messages");
            assertEquals(2, historyForOwner.size());
            assertEquals(message.path("messageId").asText(), historyForOwner.get(0).path("messageId").asText());
            assertEquals(groupFileMsgId, historyForOwner.get(1).path("messageId").asText());

            // Owner can reply to blocked sender's message and @mention blocked sender; sender can trigger & finish blocked bot in group.
            var replyResp = rooms.send(room, json.valueToTree(fields(
                    "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                    "kind", "TEXT", "body", fields("text", "replying to blocked"),
                    "inReplyTo", groupFileMsgId, "mentions", List.of(sender, target))), admin);
            assertEquals(201, replyResp.getStatusCode().value());

            String run = acknowledge();
            clearInvocations(routes);
            tasks.progress(conn, json.valueToTree(fields("runId", run, "chunkSeq", 1, "text", "group progress")));
            verify(routes, times(1)).dispatch(anyMap());
            assertEquals(List.of(fields("messageId", message.get("messageId").asText(),
                    "targetBotId", target, "state", "BUSY")), tasks.activeRuns(room, java.math.BigInteger.ZERO));
            assertEquals("COMPLETED", finish(run).get("state"));

            // Unblock also emits rooms.changed ONLY for DIRECT room.
            db.update("DELETE FROM outbox_event WHERE sharding_key IN (?,?)", room, directRoom);
            tx.execute(s -> contacts.block(sender, json.valueToTree(fields("blocked", false)), admin));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='rooms.changed'", Integer.class, room));
            assertEquals(2, db.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE sharding_key=? AND tag='rooms.changed'", Integer.class, directRoom));
        } finally {
            String finalDirect = directRoom;
            if (finalDirect != null) {
                redis.delete(List.of(RoomMembersCache.key(finalDirect), RoomSequence.key(finalDirect), "aichat:v2:recent:" + finalDirect));
            }
            redis.delete(List.of(RoomMembersCache.key(otherGroup), RoomSequence.key(otherGroup), "aichat:v2:recent:" + otherGroup));
            tx.executeWithoutResult(status -> {
                db.update("DELETE FROM user_block WHERE blocker_id IN (?,?,?) OR blocked_id IN (?,?,?)",
                        owner, sender, target, owner, sender, target);
                db.update("DELETE FROM notification WHERE room_id=?", otherGroup);
                db.update("DELETE FROM room_invite WHERE room_id=?", otherGroup);
                db.update("DELETE FROM outbox_event WHERE sharding_key IN (?,?)", otherGroup, finalDirect == null ? "" : finalDirect);
                db.update("DELETE FROM attachment WHERE id IN (?,?)", groupAtt, directAtt);
                if (finalDirect != null) {
                    for (String table : List.of("chat_message", "attachment", "bot_task", "room_member")) {
                        db.update("DELETE FROM " + table + " WHERE room_id=?", finalDirect);
                    }
                    db.update("DELETE FROM room WHERE id=?", finalDirect);
                }
                db.update("DELETE FROM room_member WHERE room_id=?", otherGroup);
                db.update("DELETE FROM room WHERE id=?", otherGroup);
                db.update("DELETE FROM friendship WHERE pair_low_id=? AND pair_high_id=?", pair.low(), pair.high());
            });
        }
    }

    @Test void botContextAssemblerAndQuotedAttachmentEndToEndAgainstMysqlAndRedis() throws Exception {
        db.update("UPDATE room SET name='测试研发群' WHERE id=?", room);
        db.update("UPDATE room_member SET nickname_in_room='群昵称Bot' WHERE room_id=? AND user_id=?", room, target);
        db.update("UPDATE room_member SET nickname_in_room='群昵称Owner' WHERE room_id=? AND user_id=?", room, owner);

        var files = new AttachmentsController(db, humans, storage, attachmentService, policy);
        ReflectionTestUtils.setField(files, "hosts", instances);
        ReflectionTestUtils.setField(files, "tasks", tasks);
        var configStore = new SystemConfigStore(db, redis, json);
        var assembler = new BotContextAssembler(db, instances, tasks, window, configStore, json);

        // 1. Owner sends an IMAGE message (seq 2, unarchived in chat_message) in the group.
        String quotedAtt = id("att_");
        byte[] imgBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
        when(storage.statObject(ObjectStoragePort.Area.STAGING, quotedAtt))
                .thenReturn(new ObjectStoragePort.ObjectStat(imgBytes.length, "image/png"));
        when(storage.getRange(ObjectStoragePort.Area.STAGING, quotedAtt, 0L, 12L))
                .thenAnswer(inv -> new ByteArrayInputStream(imgBytes));
        when(storage.presignGet(eq(ATTACHMENTS), eq(quotedAtt), any(), anyMap()))
                .thenReturn("https://oss.test/get/" + quotedAtt);
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,1,'diagram.png','image/png',?,'PENDING',
                  UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,NULL,NULL,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, quotedAtt, ATTACHMENTS.key(quotedAtt), room, owner, imgBytes.length);
        var imgResp = json.valueToTree(rooms.send(room, json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "IMAGE", "body", fields("attachmentId", quotedAtt))), admin).getBody());
        String quotedMsgId = imgResp.at("/message/messageId").asText();

        // 2. Sender replies to that unarchived IMAGE message and mentions target bot (seq 3).
        send(json.valueToTree(fields(
                "clientMessageId", UUID.randomUUID().toString(), "memberEpoch", "1",
                "kind", "TEXT", "body", fields("text", "@bot 看下这张图"),
                "mentions", List.of(target), "inReplyTo", quotedMsgId)));

        try {
            // 3. BotContextAssembler reads V3 system_config, Redis history + independent quotedMessage.
            var ctx = json.valueToTree(assembler.context(delivery, "0", host));
            assertEquals("GROUP", ctx.path("roomType").asText());
            assertEquals("测试研发群", ctx.path("roomName").asText());
            assertEquals("群昵称Bot", ctx.path("botDisplayName").asText());
            assertEquals("1", ctx.path("targetMemberEpoch").asText());
            assertTrue(ctx.path("promptTemplate").asText().contains("{{contextMessages}}"));
            assertTrue(ctx.path("promptTemplate").asText().contains("{{quotedMessage}}"));
            assertEquals(2, ctx.path("contextMessages").size());
            assertEquals(quotedMsgId, ctx.at("/contextMessages/1/messageId").asText());
            assertEquals("群昵称Owner", ctx.at("/contextMessages/1/senderDisplayName").asText());
            assertEquals(quotedAtt, ctx.at("/contextMessages/1/body/attachmentId").asText());
            assertEquals(quotedMsgId, ctx.at("/quotedMessage/messageId").asText());
            assertEquals("diagram.png", ctx.at("/quotedMessage/body/fileName").asText());

            // 4. Host can download the quoted unarchived attachment via hostContent() (302 Presigned GET).
            host.setMethod("GET");
            var download = files.hostContent(delivery, quotedAtt, host);
            assertEquals(302, download.getStatusCode().value());
            assertEquals("https://oss.test/get/" + quotedAtt, download.getHeaders().getFirst("Location"));

            // 5. Expired visible attachment returns 410 ATTACHMENT_EXPIRED.
            db.update("UPDATE attachment SET expires_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", quotedAtt);
            var expired = assertThrows(Problem.class, () -> files.hostContent(delivery, quotedAtt, host));
            assertEquals(410, expired.status);
            assertEquals("ATTACHMENT_EXPIRED", expired.getMessage());

            // 6. Under #645 unified 7d history, join_after_seq no longer hides recent attachments,
            //    while target member_epoch mismatch still returns 404 ATTACHMENT_NOT_FOUND.
            db.update("UPDATE attachment SET expires_at=UTC_TIMESTAMP(3)+INTERVAL 1 HOUR WHERE id=?", quotedAtt);
            db.update("UPDATE room_member SET join_after_seq=2 WHERE room_id=? AND user_id=?", room, target);
            var stillVisible = files.hostContent(delivery, quotedAtt, host);
            assertEquals(302, stillVisible.getStatusCode().value());
            db.update("UPDATE room_member SET member_epoch=2 WHERE room_id=? AND user_id=?", room, target);
            var hidden = assertThrows(Problem.class, () -> files.hostContent(delivery, quotedAtt, host));
            assertEquals(404, hidden.status);
            assertEquals("ATTACHMENT_NOT_FOUND", hidden.getMessage());
        } finally {
            redis.delete(SystemConfigStore.cacheKey(SystemConfigStore.GROUP_BOT_CONTEXT));
        }
    }

    @Nested
    class TaskStatusAudience {
        private final String observer = id("u_");
        private final RealtimeRouter online = new RealtimeRouter(redis, json, mock(WsDeliveryPort.class), "");
        private final BotTasks consumer = new BotTasks(db, online, humans, instances, outbox, redis, window, policy, roomMembers);
        private final Map<String, List<Map<String, Object>>> batches = new HashMap<>();

        private void connect(String actor, String epoch) {
            boolean isHost = actor.equals(hostId);
            String session = isHost ? conn.sessionId() : id("s_");
            if (!isHost) when(humans.byId(session)).thenReturn(
                    new HumanSession.Session(session, actor, "H5", Instant.MAX, Map.of()));
            redis.opsForSet().add("aichat:v2:uconns:" + actor, epoch);
            redis.opsForValue().set("aichat:v2:conn:" + actor + ":" + epoch, outbox.encode(fields(
                    "sessionId", session, "podUid", "fixture", "clientType", isHost ? "HOST" : "H5")));
            if (isHost) redis.opsForValue().set("aichat:v2:hconn:" + actor,
                    outbox.encode(fields("connectionEpoch", epoch, "podUid", "fixture")));
        }

        @BeforeEach void connections() {
            connect(sender, "phone");
            connect(hostId, conn.connectionEpoch());
        }

        @AfterEach void disconnect() {
            for (String actor : List.of(sender, hostId, owner, observer)) {
                String key = "aichat:v2:uconns:" + actor;
                for (String epoch : redis.opsForSet().members(key)) redis.delete("aichat:v2:conn:" + actor + ":" + epoch);
                redis.delete(key);
            }
            redis.delete("aichat:v2:hconn:" + hostId);
            db.update("DELETE FROM user_block WHERE blocker_id=?", observer);
            db.update("DELETE FROM account WHERE id=?", observer);
        }

        private JsonNode latestChange() {
            return outbox.parse(db.queryForObject("""
                    SELECT payload_json FROM outbox_event WHERE sharding_key=? AND tag='bot.task.changed'
                    ORDER BY id DESC LIMIT 1
                    """, String.class, room));
        }

        private void relay(JsonNode event) {
            assertEquals(delivery, event.path("deliveryId").asText());
            consumer.deliverStatus(event.path("eventId").asText(), event, batches);
        }

        private List<JsonNode> frames(String epoch, String type) {
            return batches.values().stream().flatMap(List::stream)
                    .filter(item -> epoch.equals(item.get("connectionEpoch")))
                    .map(item -> json.<JsonNode>valueToTree(item.get("frame")))
                    .filter(frame -> type.equals(frame.path("type").asText()))
                    .map(frame -> frame.get("payload")).toList();
        }

        private void noUpdates(String epoch) {
            assertEquals(List.of(), frames(epoch, "chat.task.updated"), epoch);
            assertEquals(List.of(), frames(epoch, "chat.run.status"), epoch);
        }

        private void assertObserver(String epoch, String state, String version) {
            assertEquals(List.of(), frames(epoch, "chat.task.updated"));
            var statuses = frames(epoch, "chat.run.status");
            assertEquals(1, statuses.size(), epoch);
            var payload = statuses.getFirst();
            var keys = new java.util.HashSet<String>();
            payload.fieldNames().forEachRemaining(keys::add);
            assertEquals(java.util.Set.of("roomId", "memberEpoch", "messageId", "targetBotId", "state", "version"), keys);
            assertEquals(json.valueToTree(fields("roomId", room, "memberEpoch", "7",
                    "messageId", message.get("messageId"), "targetBotId", target,
                    "state", state, "version", version)), payload);
        }

        private void observe() {
            db.update("UPDATE room_member SET member_epoch=7 WHERE room_id=? AND user_id=?", room, owner);
            connect(owner, "desktop");
        }

        private void running(String run) {
            tx.executeWithoutResult(status -> tasks.heartbeat(conn, json.valueToTree(fields("runId", run,
                    "state", "RUNNING", "botId", target, "progressSeq", 1))));
        }

        @ParameterizedTest
        @CsvSource({"DIRECT,COMPLETED", "DIRECT,FAILED", "GROUP,COMPLETED"})
        void senderOnlyReceivesPrivateUpdates(String type, String terminal) {
            if (type.equals("DIRECT")) {
                db.update("UPDATE room_member SET active=0 WHERE room_id=? AND user_id=?", room, owner);
                db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
                var input = (com.fasterxml.jackson.databind.node.ObjectNode) textMessage();
                input.remove("mentions");
                send(input);
            }
            connect(sender, "tablet");
            String run = acknowledge();
            relay(latestChange());
            running(run);
            relay(latestChange());
            assertEquals(List.of(fields("messageId", message.get("messageId").asText(),
                    "targetBotId", target, "state", "BUSY")), tasks.activeRuns(room, java.math.BigInteger.ZERO));
            if (terminal.equals("COMPLETED")) {
                assertEquals(terminal, finish(run).get("state"));
            } else {
                JsonNode failure = json.valueToTree(fields("connectionEpoch", conn.connectionEpoch(), "state", terminal, "failureCode", "ERR"));
                assertEquals(terminal, tx.execute(status -> tasks.result(run, failure, host)).get("state"));
            }
            relay(latestChange());
            for (String epoch : List.of("phone", "tablet")) {
                assertEquals(List.of("QUEUED", "RUNNING", terminal), frames(epoch, "chat.task.updated").stream()
                        .map(frame -> frame.at("/task/state").asText()).toList());
                assertEquals(List.of(), frames(epoch, "chat.run.status"), type);
            }
            noUpdates(conn.connectionEpoch());
        }

        @Test void groupObserversGetOnlyBusyThenDoneOnEachConnection() {
            observe();
            connect(owner, "laptop");
            String run = acknowledge();
            var busy = latestChange();
            relay(busy);
            assertObserver("desktop", "BUSY", "2");
            assertObserver("laptop", "BUSY", "2");
            noUpdates(conn.connectionEpoch());
            batches.clear();
            finish(run);
            relay(busy); // Delayed BUSY must not revive a completed run.
            relay(latestChange());
            assertObserver("desktop", "DONE", "3");
            assertObserver("laptop", "DONE", "3");
            noUpdates(conn.connectionEpoch());
        }

        @Test void removalStopsPrivateUpdatesButKeepsOneReplyAndClearsBusy() {
            observe();
            String run = acknowledge();
            var busy = latestChange();
            relay(busy);
            assertObserver("desktop", "BUSY", "2");
            noUpdates(conn.connectionEpoch());
            batches.clear();
            kick();
            relay(busy);
            running(run);
            relay(latestChange());
            var result = finish(run);
            assertEquals("COMPLETED", result.get("state"));
            assertEquals(result, finish(run));
            var messages = history().path("messages");
            assertEquals(2, messages.size());
            assertEquals(result.get("replyMessageId"), messages.get(1).path("messageId").asText());
            assertEquals(message.get("messageId"), messages.get(1).get("inReplyTo"));
            relay(latestChange());
            assertObserver("desktop", "DONE", "4");
            noUpdates("phone");
            noUpdates(conn.connectionEpoch());
        }

        @Test void permissionRejectionSuppressesDelayedBusyButStillClearsObservers() {
            observe();
            String run = acknowledge();
            var busy = latestChange();
            db.update("UPDATE bot SET enabled=0 WHERE bot_id=?", target);
            relay(busy);
            running(run);
            assertEquals("REJECTED_PERMISSION", tasks.findDelivery(delivery).get("state"));
            relay(latestChange());
            assertObserver("desktop", "DONE", "3");
            noUpdates("phone");
            noUpdates(conn.connectionEpoch());
        }

        @ParameterizedTest
        @ValueSource(strings = {"removed", "disabled", "direct"})
        void excludedObserverGetsNeitherBusyNorDone(String reason) {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                    VALUES (?,?,?,'HUMAN',NOW(3),NOW(3))
                    """, observer, observer, observer);
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'MEMBER',NOW(3),NOW(3))
                    """, room, observer);
            connect(observer, "desktop");
            String run = acknowledge();
            switch (reason) {
                case "removed" -> tx.executeWithoutResult(status -> groups.kick(room, observer, admin));
                case "disabled" -> db.update("UPDATE account SET status='DISABLED' WHERE id=?", observer);
                // Keep an otherwise eligible extra row to isolate the room type predicate.
                case "direct" -> db.update("UPDATE room SET room_type='DIRECT' WHERE id=?", room);
            }
            relay(latestChange());
            assertEquals("COMPLETED", finish(run).get("state"));
            relay(latestChange());
            noUpdates("desktop");
            noUpdates(conn.connectionEpoch());
            assertEquals(2, frames("phone", "chat.task.updated").size());
            assertEquals(List.of(), frames("phone", "chat.run.status"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"late", "rejoined"})
        void lateOrRejoinedActiveGroupObserverGetsBusyAndDoneUnderUnified7dHistory(String reason) {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                    VALUES (?,?,?,'HUMAN',NOW(3),NOW(3))
                    """, observer, observer, observer);
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'MEMBER',NOW(3),NOW(3))
                    """, room, observer);
            connect(observer, "desktop");
            String run = acknowledge();
            switch (reason) {
                case "late" -> db.update("UPDATE room_member SET join_after_seq=1 WHERE room_id=? AND user_id=?", room, observer);
                case "rejoined" -> {
                    tx.executeWithoutResult(status -> groups.kick(room, observer, admin));
                    db.update("""
                            UPDATE room_member SET active=1,member_epoch=member_epoch+1,join_after_seq=1,left_at=NULL
                            WHERE room_id=? AND user_id=?
                            """, room, observer);
                    roomMembers.evict(room);
                }
            }
            relay(latestChange());
            assertEquals("COMPLETED", finish(run).get("state"));
            relay(latestChange());
            assertEquals(List.of("BUSY", "DONE"), frames("desktop", "chat.run.status").stream()
                    .map(f -> f.path("state").asText()).toList());
            noUpdates(conn.connectionEpoch());
            assertEquals(2, frames("phone", "chat.task.updated").size());
        }

        @ParameterizedTest
        @ValueSource(strings = {"blocksSender", "blockedBySender", "blocksTarget", "blockedByTarget"})
        void blockedGroupObserverStillGetsBusyAndDone(String reason) {
            db.update("""
                    INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                    VALUES (?,?,?,'HUMAN',NOW(3),NOW(3))
                    """, observer, observer, observer);
            db.update("""
                    INSERT INTO room_member(room_id,user_id,role,member_epoch,joined_at,updated_at)
                    VALUES (?,?,'MEMBER',7,NOW(3),NOW(3))
                    """, room, observer);
            connect(observer, "desktop");
            String run = acknowledge();
            switch (reason) {
                case "blocksSender" -> db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", observer, sender);
                case "blockedBySender" -> db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", sender, observer);
                case "blocksTarget" -> db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", observer, target);
                case "blockedByTarget" -> db.update("INSERT INTO user_block VALUES (?,?,NOW(3))", target, observer);
            }
            relay(latestChange());
            assertObserver("desktop", "BUSY", "2");
            assertEquals(List.of(fields("messageId", message.get("messageId").asText(),
                    "targetBotId", target, "state", "BUSY")), tasks.activeRuns(room, java.math.BigInteger.ZERO));
            batches.clear();
            assertEquals("COMPLETED", finish(run).get("state"));
            relay(latestChange());
            assertObserver("desktop", "DONE", "3");
            noUpdates(conn.connectionEpoch());
            assertEquals(1, frames("phone", "chat.task.updated").size());
            assertEquals(List.of(), frames("phone", "chat.run.status"));
        }

        @Test void cancelCommitsDigestConflictsLateFinishAndRespectsGroupOwnerAndPushBoundaries() {
            String botOwner = id("u_");
            try {
                // Separate group owner (owner) from bot owner (botOwner) and trigger user (sender).
                db.update("""
                        INSERT INTO account(id,username,display_name,account_type,created_at,updated_at)
                        VALUES (?,?,?,'HUMAN',NOW(3),NOW(3))
                        """, botOwner, botOwner, botOwner);
                db.update("""
                        INSERT INTO room_member(room_id,user_id,role,joined_at,updated_at) VALUES (?,?,'MEMBER',NOW(3),NOW(3))
                        """, room, botOwner);
                db.update("UPDATE bot SET owner_id=? WHERE bot_id=?", botOwner, target);
                redis.delete(RoomMembersCache.key(room));
                connect(botOwner, "bot-owner-desktop");

                String run = acknowledge();
                running(run);
                String messageId = message.path("messageId").asText();

                // Group owner (neither trigger nor bot owner) -> 403.
                assertEquals(403, assertThrows(Problem.class,
                        () -> tx.execute(s -> tasks.cancel(owner, room, messageId, target))).status);
                // Wrong roomId -> 404.
                assertEquals(404, assertThrows(Problem.class,
                        () -> tx.execute(s -> tasks.cancel(sender, id("r_"), messageId, target))).status);

                // Non-trigger bot owner cancels RUNNING task -> lean 6-field response, DONE for observers, run.cancel with expectedEpoch=null.
                clearInvocations(routes);
                batches.clear();
                var res = tx.execute(s -> tasks.cancel(botOwner, room, messageId, target));
                assertEquals(java.util.Set.of("roomId", "messageId", "targetBotId", "state", "stateVersion", "cancelled"), res.keySet());
                assertEquals("CANCELLED", res.get("state"));
                assertEquals(true, res.get("cancelled"));
                assertEquals(4L, res.get("stateVersion"));
                assertEquals(hash("CANCELLED\n"), db.queryForObject(
                        "SELECT result_digest FROM bot_task WHERE delivery_id=?", String.class, delivery));

                var payloadCaptor = org.mockito.ArgumentCaptor.forClass(Object.class);
                verify(routes, times(1)).deliverHost(anyString(), eq(hostId), isNull(), eq("run.cancel"),
                        payloadCaptor.capture(), anyMap());
                verify(routes, times(1)).dispatch(anyMap());
                JsonNode cancelPayload = json.valueToTree(payloadCaptor.getValue());
                assertEquals(delivery, cancelPayload.path("deliveryId").asText());
                assertEquals(run, cancelPayload.path("runId").asText());

                // Idempotent second cancel -> 200 cancelled=false, no extra outbox/dispatch.
                clearInvocations(routes);
                var again = tx.execute(s -> tasks.cancel(sender, room, messageId, target));
                assertEquals("CANCELLED", again.get("state"));
                assertEquals(false, again.get("cancelled"));
                assertEquals(4L, again.get("stateVersion"));
                verify(routes, never()).deliverHost(any(), any(), any(), eq("run.cancel"), any(), any());
                verify(routes, never()).dispatch(anyMap());

                // Relay bot.task.changed: trigger receives chat.task.updated, non-trigger bot owner receives ONLY chat.run.status(DONE).
                relay(latestChange());
                assertEquals(1, frames("phone", "chat.task.updated").size());
                assertEquals("CANCELLED", frames("phone", "chat.task.updated").getFirst().at("/task/state").asText());
                assertEquals(List.of(), frames("bot-owner-desktop", "chat.task.updated"));
                assertEquals("DONE", frames("bot-owner-desktop", "chat.run.status").getFirst().path("state").asText());

                // Late COMPLETED result hits SHA256("CANCELLED\n") digest mismatch -> 409 RUN_RESULT_CONFLICT.
                var conflict = assertThrows(Problem.class, () -> finish(run));
                assertEquals(409, conflict.status);
                assertEquals("RUN_RESULT_CONFLICT", conflict.getMessage());
            } finally {
                db.update("UPDATE bot SET owner_id=? WHERE bot_id=?", owner, target);
                db.update("DELETE FROM room_member WHERE room_id=? AND user_id=?", room, botOwner);
                db.update("DELETE FROM account WHERE id=?", botOwner);
                redis.delete(List.of(RoomMembersCache.key(room), "aichat:v2:uconns:" + botOwner,
                        "aichat:v2:conn:" + botOwner + ":bot-owner-desktop"));
            }
        }
    }
}
