package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.DirectRoomsController.page;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatWindowTest {
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");

    private ObjectNode row(int seq) {
        return json.createObjectNode().put("seq", Integer.toString(seq)).put("senderId", "u" + seq)
                .put("clientMessageId", "private");
    }

    @Test void provesOnlyContiguousInspectedSequences() {
        var upper = BigInteger.valueOf(18);
        var none = Set.<String>of();
        assertNull(page(List.of(), "u", none, upper, 1).start());
        assertNull(page(List.of(row(17)), "u", none, upper, 1).start());
        var gap = page(List.of(row(18), row(16)), "u", none, upper, 2);
        assertNull(gap.start());
        assertEquals("16", gap.messages().getFirst().path("seq").asText());
        assertFalse(gap.messages().getLast().has("clientMessageId"));
        var fallback = page(List.of(row(18), row(17)), "u", none, upper, 2, true);
        assertNull(fallback.start());
        assertEquals(2, fallback.messages().size());
        var filtered = page(List.of(row(18), row(17), row(16)), "u", Set.of("u17"), upper, 2);
        assertEquals("16", filtered.start());
        assertEquals(2, filtered.messages().size());
        var hidden = page(List.of(row(18), row(17)), "u", Set.of("u18", "u17"), upper, 1);
        assertTrue(hidden.messages().isEmpty());
        assertEquals("17", hidden.start());
        var limited = page(List.of(row(17), row(16)), "u17", none, upper.subtract(BigInteger.ONE), 1);
        assertEquals("17", limited.start());
        assertTrue(limited.more());
        assertTrue(limited.messages().getFirst().has("clientMessageId"));
    }

    @Test void sqlOutboxRejectsMessageEvenUnderControlTag() {
        for (String tag : List.of("chat.message.committed", "unknown", "rooms.changed")) {
            assertThrows(IllegalArgumentException.class, () -> outbox.append(tag, "r",
                    fields("frame", fields("body", fields("text", "not allowed")))));
        }
        assertThrows(IllegalArgumentException.class, () -> outbox.append("chat.message.committed", "r", fields()));
        verifyNoInteractions(db);
    }

    @Test void brokerAckAloneDeterminesDeliveryAndFailuresAreNotRetried() throws Exception {
        var routes = mock(ChatRoutes.class);
        var relay = new OutboxRelayJob(db, routes, outbox, "namesrv:9876", "events", "group", "a");
        var producer = mock(DefaultMQProducer.class);
        ReflectionTestUtils.setField(relay, "producer", producer);
        var message = fields("messageId", "m", "committedAt", Instant.now().toString(), "body", fields("text", "input"));
        for (SendStatus status : SendStatus.values()) {
            var result = new SendResult();
            result.setSendStatus(status);
            when(producer.send(any(Message.class), eq(3000L))).thenReturn(result);
            assertEquals(status == SendStatus.SEND_OK, relay.publish("r", message, true));
        }
        when(producer.send(any(Message.class), eq(3000L))).thenAnswer(call -> { throw new SocketTimeoutException(); });
        assertFalse(relay.publish("r", message, true));
        verify(producer, times(SendStatus.values().length + 1)).send(argThat((Message m) ->
                m.getTags().equals("chat.message.committed")
                        && "input".equals(outbox.parse(new String(m.getBody(), java.nio.charset.StandardCharsets.UTF_8)).at("/message/body/text").asText())), eq(3000L));
        relay.consume("chat.message.committed", json.valueToTree(Map.of("deliverUntil", Long.MAX_VALUE, "hasTasks", true)));
        verifyNoInteractions(routes, db);
    }
}
