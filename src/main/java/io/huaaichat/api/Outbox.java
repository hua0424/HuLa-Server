package io.huaaichat.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
class Outbox {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final String topic;

    Outbox(JdbcTemplate db, ObjectMapper json, ApplicationEventPublisher events,
           @Value("${aichat.mq.topic:aichat_v2_events}") String topic) {
        this.db = db;
        this.json = json;
        this.events = events;
        this.topic = topic;
    }

    private static final java.util.Set<String> CONTROL = java.util.Set.of("bot.task.changed",
            "rooms.changed", "notifications.changed", "chat.read.updated");

    static boolean control(String tag) {
        return CONTROL.contains(tag);
    }

    void append(String tag, String scope, Map<String, Object> data) {
        JsonNode payload = json.valueToTree(data);
        if (!control(tag) || payload.findValue("message") != null || payload.findValue("body") != null) {
            throw new IllegalArgumentException("SQL outbox accepts control events only");
        }
        String eventId = id("ev_");
        data.put("eventId", eventId);
        data.put("requestId", MDC.get("requestId"));
        data.put("deliverUntil", System.currentTimeMillis() + 1_800_000);
        db.update("""
                INSERT INTO outbox_event
                  (event_id,topic,tag,sharding_key,payload_json,deliver_until,next_retry_at,created_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(3)+INTERVAL 30 MINUTE,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, eventId, topic, tag, scope, encode(data));
        events.publishEvent(new Committed(eventId, tag, scope, MDC.get("requestId")));
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }

    ObjectNode createObjectNode() {
        return json.createObjectNode();
    }

    JsonNode toTree(Object value) {
        return json.valueToTree(value);
    }

    record Committed(String id, String tag, String scope, String requestId) {}
}
