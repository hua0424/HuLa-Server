package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MixedMessageProtocolAndLimitTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void enforcesHuman16kCodePointsAnd64KiBUtf8LimitsAndMixedInputRules() {
        // 1. 16,384 ASCII chars -> OK; 16,385 ASCII chars -> 400
        String maxAscii = "a".repeat(MessageBody.HUMAN_MAX_CODE_POINTS);
        var okAscii = MessageBody.parseHumanSend(json.valueToTree(fields("body", fields("text", maxAscii))));
        assertThat(okAscii.text()).isEqualTo(maxAscii);
        assertThat(okAscii.isPureText()).isTrue();

        assertInvalid(() -> MessageBody.parseHumanSend(
                json.valueToTree(fields("body", fields("text", maxAscii + "a")))));

        // 2. 16,384 4-byte emoji = exact 65,536 UTF-8 bytes -> OK; +1 emoji (16,385 code points / 65,540 bytes) -> 400
        String maxEmoji = "\uD83D\uDE00".repeat(16_384);
        assertThat(maxEmoji.codePointCount(0, maxEmoji.length())).isEqualTo(16_384);
        assertThat(maxEmoji.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isEqualTo(65_536);
        var okEmoji = MessageBody.parseHumanSend(json.valueToTree(fields("body", fields("text", maxEmoji))));
        assertThat(okEmoji.text()).isEqualTo(maxEmoji);

        assertInvalid(() -> MessageBody.parseHumanSend(
                json.valueToTree(fields("body", fields("text", maxEmoji + "\uD83D\uDE00")))));

        // 3. Blank text + attachments -> strips blank text and sends as pure attachment message!
        var blankPlusOne = MessageBody.parseHumanSend(json.valueToTree(fields(
                "body", fields("text", "   \n\t  ", "attachmentIds", List.of("att_1")))));
        assertThat(blankPlusOne.text()).isNull();
        assertThat(blankPlusOne.attachmentIds()).containsExactly("att_1");

        var builtSingleImg = MessageBody.build(blankPlusOne.text(), List.of(
                new MessageBody.AttachmentMeta("IMAGE", "att_1", "a.png", "image/png", 100L, null)));
        assertThat(builtSingleImg.kind()).isEqualTo("IMAGE");
        assertThat(builtSingleImg.body()).doesNotContainKey("text").doesNotContainKey("sha256");

        var builtTwoNoText = MessageBody.build(null, List.of(
                new MessageBody.AttachmentMeta("IMAGE", "att_1", "a.png", "image/png", 100L, null),
                new MessageBody.AttachmentMeta("FILE", "att_2", "b.pdf", "application/pdf", 200L, null)));
        assertThat(builtTwoNoText.kind()).isEqualTo("MIXED");
        assertThat(builtTwoNoText.body()).doesNotContainKey("text").containsKey("attachments");

        var builtTextPlusAtt = MessageBody.build("hello", List.of(
                new MessageBody.AttachmentMeta("FILE", "att_1", "b.pdf", "application/pdf", 200L, null)));
        assertThat(builtTextPlusAtt.kind()).isEqualTo("MIXED");
        assertThat(builtTextPlusAtt.body().get("text")).isEqualTo("hello");

        // 4. Blank text without attachments -> 400
        assertInvalid(() -> MessageBody.parseHumanSend(json.valueToTree(fields("body", fields("text", "   ")))));

        // 5. Duplicate attachmentIds -> 400
        assertInvalid(() -> MessageBody.parseHumanSend(json.valueToTree(fields(
                "body", fields("attachmentIds", List.of("att_1", "att_1"))))));

        // 6. More than 5 attachments -> 400
        assertInvalid(() -> MessageBody.parseHumanSend(json.valueToTree(fields(
                "body", fields("attachmentIds", List.of("att_1", "att_2", "att_3", "att_4", "att_5", "att_6"))))));

        // 7. Exactly 5 attachments -> OK
        var five = MessageBody.parseHumanSend(json.valueToTree(fields(
                "body", fields("text", "five", "attachmentIds", List.of("att_1", "att_2", "att_3", "att_4", "att_5")))));
        assertThat(five.attachmentIds()).hasSize(5);
    }

    @Test
    void outboxRelayJobConsumesMixedMessagesWithoutSilentlyDroppingAndTriggersBots() throws Exception {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var roomMembers = mock(RoomMembersCache.class);
        var tasks = mock(BotTasks.class);
        when(roomMembers.activeHumans("r_1")).thenReturn(List.of(
                new RoomMembersCache.Member("u_1", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_2", "1", BigInteger.ZERO)));

        Map<String, JsonNode> u1Routes = Map.of("ce_u1", json.valueToTree(fields("sessionId", "s_1", "podUid", "gw-1")));
        Map<String, JsonNode> u2Routes = Map.of("ce_u2", json.valueToTree(fields("sessionId", "s_2", "podUid", "gw-1")));
        when(routes.onlineBatch(anyCollection())).thenReturn(Map.of("u_1", u1Routes, "u_2", u2Routes));

        var relay = new OutboxRelayJob(db, routes, outbox, roomMembers, "namesrv:9876", "events", "group", "core-1");
        ReflectionTestUtils.setField(relay, "tasks", tasks);

        JsonNode mixedEvent = json.valueToTree(fields(
                "eventId", "ev_mixed",
                "roomId", "r_1",
                "hasTasks", true,
                "deliverUntil", System.currentTimeMillis() + 60_000,
                "message", fields(
                        "messageId", "m_mixed",
                        "seq", "5",
                        "senderId", "u_1",
                        "senderType", "HUMAN",
                        "kind", "MIXED",
                        "body", fields(
                                "text", "look at these",
                                "attachments", List.of(
                                        fields("kind", "IMAGE", "attachmentId", "att_1", "fileName", "a.png",
                                                "contentType", "image/png", "byteSize", 100),
                                        fields("kind", "FILE", "attachmentId", "att_2", "fileName", "b.pdf",
                                                "contentType", "application/pdf", "byteSize", 200))),
                        "mentions", List.of("bot_1"),
                        "inReplyTo", null,
                        "committedAt", "2026-12-25T10:00:00.000Z",
                        "clientMessageId", "cid_sender_only")));

        relay.consume("chat.message.committed", mixedEvent);

        // Both active humans received chat.message (sender keeps clientMessageId, receiver does not).
        var payloadCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(routes).deliverToRoutes(eq("ev_mixed"), eq("u_1"), eq(u1Routes), isNull(), eq("chat.message"), payloadCaptor.capture(), anyMap());
        assertThat(payloadCaptor.getValue().at("/message/kind").asText()).isEqualTo("MIXED");
        assertThat(payloadCaptor.getValue().at("/message/body/attachments").size()).isEqualTo(2);
        assertThat(payloadCaptor.getValue().at("/message/clientMessageId").asText()).isEqualTo("cid_sender_only");

        verify(routes).deliverToRoutes(eq("ev_mixed"), eq("u_2"), eq(u2Routes), isNull(), eq("chat.message"), payloadCaptor.capture(), anyMap());
        assertThat(payloadCaptor.getValue().at("/message/clientMessageId").isMissingNode()).isTrue();

        verify(tasks).triggers(eq("ev_mixed"), argThat(n -> "MIXED".equals(n.path("kind").asText())), anyMap());
        verify(routes).dispatch(anyMap());
    }

    @SuppressWarnings("unchecked")
    @Test
    void legacySha256JsonDeserializesSilentlyAndBotContextAndTriggersProjectMixedWithoutSha256() {
        // 1. Legacy single attachment body with sha256 -> sanitized cleanly without sha256.
        JsonNode legacySingle = json.valueToTree(fields(
                "attachmentId", "att_old", "fileName", "legacy.pdf", "contentType", "application/pdf",
                "byteSize", 512, "sha256", "a".repeat(64), "expiresAt", "2026-12-28T00:00:00.000Z"));
        JsonNode cleanSingle = MessageBody.sanitizeForOutput("FILE", legacySingle, json);
        assertThat(cleanSingle.has("sha256")).isFalse();
        assertThat(cleanSingle.path("attachmentId").asText()).isEqualTo("att_old");

        // 2. BotContextAssembler projects MIXED context + quoted message and estimates char length across all attachments.
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var window = mock(MessageWindow.class);
        var configStore = mock(SystemConfigStore.class);
        var assembler = new BotContextAssembler(db, hosts, tasks, window, configStore, json);

        var req = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_m/context");
        when(hosts.require(req)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(configStore.promptTemplate(true)).thenReturn("TPL");
        when(configStore.maxContextChars()).thenReturn(65536);

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("delivery_id", "del_m");
        task.put("host_id", "h_1");
        task.put("room_id", "r_grp");
        task.put("message_id", "m_10");
        task.put("message_seq", BigInteger.TEN);
        task.put("trigger_user_id", "u_1");
        task.put("target_bot_id", "bot_1");
        task.put("target_member_epoch", BigInteger.ONE);
        when(tasks.findDelivery("del_m")).thenReturn(task);
        when(tasks.canReadInput(task)).thenReturn(true);
        when(db.queryForList(contains("FROM room r"), eq("bot_1"), eq(BigInteger.ONE), eq("r_grp")))
                .thenReturn(List.of(fields("room_type", "GROUP", "room_name", "MixedGrp", "join_after_seq", BigInteger.ZERO)));

        ObjectNode mixedQuoted = (ObjectNode) json.valueToTree(fields(
                "messageId", "m_8", "seq", "8", "senderId", "u_2", "senderType", "HUMAN", "kind", "MIXED",
                "body", fields("text", "two files", "attachments", List.of(
                        fields("kind", "IMAGE", "attachmentId", "att_1", "fileName", "p1.png",
                                "contentType", "image/png", "byteSize", 10, "sha256", "b".repeat(64)),
                        fields("kind", "FILE", "attachmentId", "att_2", "fileName", "f2.pdf",
                                "contentType", "application/pdf", "byteSize", 20, "sha256", "c".repeat(64)))),
                "mentions", List.of(), "inReplyTo", null, "committedAt", "2026-12-25T10:00:00.000Z"));
        ObjectNode triggerMsg = (ObjectNode) json.valueToTree(fields(
                "messageId", "m_10", "seq", "10", "senderId", "u_1", "senderType", "HUMAN", "kind", "MIXED",
                "body", fields("text", "@bot check", "attachments", List.of(
                        fields("kind", "IMAGE", "attachmentId", "att_3", "fileName", "p3.png",
                                "contentType", "image/png", "byteSize", 30))),
                "mentions", List.of("bot_1"), "inReplyTo", "m_8", "committedAt", "2026-12-25T10:01:00.000Z"));
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(triggerMsg, mixedQuoted));
        when(db.queryForList(startsWith("SELECT id, display_name FROM account"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "bot_1", "display_name", "Bot"),
                        Map.of("id", "u_1", "display_name", "Alice"),
                        Map.of("id", "u_2", "display_name", "Bob")));
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room"), any(Object[].class))).thenReturn(List.of());

        var ctx = assembler.context("del_m", "0", req);
        var quoted = (Map<String, Object>) ctx.get("quotedMessage");
        assertThat(quoted.get("kind")).isEqualTo("MIXED");
        JsonNode qBody = (JsonNode) quoted.get("body");
        assertThat(qBody.path("attachments").size()).isEqualTo(2);
        assertThat(qBody.at("/attachments/0").has("sha256")).isFalse();
        assertThat(qBody.at("/attachments/1").has("sha256")).isFalse();
        assertThat(BotContextAssembler.messageCharLength(mixedQuoted)).isGreaterThan("two files".length() + 64);

        // 3. BotTasks.triggers strips legacy sha256 from MIXED trigger payload.
        var routes = mock(RealtimeRouter.class);
        var botTasks = new BotTasks(db, routes, mock(HumanSession.class), hosts,
                new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"),
                mock(StringRedisTemplate.class), window, new BotPolicy("ALL"));
        Map<String, Object> pendingTask = new LinkedHashMap<>(task);
        pendingTask.put("room_type", "GROUP");
        pendingTask.put("trigger_member_epoch", BigInteger.ONE);
        pendingTask.put("expected_connection_epoch", "ce_1");
        pendingTask.put("handover_deadline", Timestamp.from(Instant.parse("2026-12-25T12:00:00Z")));
        when(db.queryForList(contains("FROM bot_task t JOIN room r"), eq("m_8"))).thenReturn(List.of(pendingTask));
        when(db.queryForList(eq("SELECT * FROM bot WHERE bot_id=?"), eq("bot_1"))).thenReturn(List.of(
                fields("bot_id", "bot_1", "host_id", "h_1", "owner_id", "u_owner", "framework_id", "oar",
                        "model_id", null, "reasoning_effort", null, "persona", null,
                        "context_generation", BigInteger.ONE, "enabled", 1, "deleted_at", null)));
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        botTasks.triggers("ev_trig", mixedQuoted, new HashMap<>());
        var trigCaptor = ArgumentCaptor.forClass(Object.class);
        verify(routes).deliverHost(eq("ev_trig"), eq("h_1"), eq("ce_1"), eq("bot.trigger"), trigCaptor.capture(), anyMap());
        JsonNode deliveredMsg = json.valueToTree(((Map<?, ?>) trigCaptor.getValue()).get("message"));
        assertThat(deliveredMsg.path("kind").asText()).isEqualTo("MIXED");
        assertThat(deliveredMsg.at("/body/attachments/0").has("sha256")).isFalse();
        assertThat(deliveredMsg.at("/body/attachments/1").has("sha256")).isFalse();
    }

    private static void assertInvalid(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var p = (ChatApi.Problem) ex;
                    assertThat(p.status).isEqualTo(400);
                    assertThat(p.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
    }
}
