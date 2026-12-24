package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigInteger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
@ConditionalOnProperty("aichat.mq.nameserver")
class OutboxRelayJob implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelayJob.class);
    private final JdbcTemplate db;
    private final ChatRoutes routes;
    private final RoomMembersCache roomMembers;

    @Autowired
    private BotTasks tasks;
    private final Outbox outbox;
    private final DefaultMQProducer producer;
    private final DefaultMQPushConsumer consumer;
    private final Semaphore signal = new Semaphore(0);
    private final String topic;
    private final String group;
    private final String pod;
    private volatile boolean running;
    private Thread worker;

    OutboxRelayJob(JdbcTemplate db, ChatRoutes routes, Outbox outbox,
                   String nameserver, String topic, String group, String pod) throws Exception {
        this(db, routes, outbox, new RoomMembersCache(db, null, new ObjectMapper()), nameserver, topic, group, pod);
    }

    @Autowired
    OutboxRelayJob(JdbcTemplate db, ChatRoutes routes, Outbox outbox, RoomMembersCache roomMembers,
                   @Value("${aichat.mq.nameserver}") String nameserver,
                   @Value("${aichat.mq.topic:aichat_v2_events}") String topic,
                   @Value("${aichat.mq.group:aichat_v2_ws}") String group,
                   @Value("${aichat.instance.id}") String pod) throws Exception {
        this.db = db;
        this.routes = routes;
        this.outbox = outbox;
        this.roomMembers = roomMembers;
        this.topic = topic;
        this.group = group;
        this.pod = pod;
        producer = new DefaultMQProducer(group + "_relay");
        producer.setNamesrvAddr(nameserver);
        producer.setVipChannelEnabled(false);
        producer.setRetryTimesWhenSendFailed(0);
        consumer = new DefaultMQPushConsumer(group);
        consumer.setNamesrvAddr(nameserver);
        consumer.setVipChannelEnabled(false);
        consumer.setPollNameServerInterval(5000);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.subscribe(topic, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            try {
                for (var message : messages) {
                    consume(message.getTags(), outbox.parse(new String(message.getBody(), StandardCharsets.UTF_8)));
                }
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch (RuntimeException failure) {
                LOG.warn("MQ fanout retry podUid={} group={} error={}", pod, group, failure.getClass().getSimpleName());
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
    }

    @Override
    public void start() {
        if (running) return;
        try {
            producer.start();
            consumer.start();
        } catch (Exception failure) {
            producer.shutdown();
            consumer.shutdown();
            throw new IllegalStateException("Cannot start V2 RocketMQ clients", failure);
        }
        running = true;
        worker = Thread.ofPlatform().name("outbox-relay").start(this::run);
        LOG.info("V2 RocketMQ started podUid={} topic={} group={}", pod, topic, group);
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(Duration.ofSeconds(5));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        }
        consumer.shutdown();
        producer.shutdown();
    }

    @Override
    public int getPhase() {
        // Shutdown order: WebSocketListener (2147483647) > WebServerGracefulShutdownLifecycle (2147482623)
        // > OutboxRelayJob (2147482622) > WebServerStartStopLifecycle (2147481599) > LettuceConnectionFactory (0).
        return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 1;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @TransactionalEventListener
    synchronized void wake(Outbox.Committed event) {
        LOG.info("outbox.committed podUid={} eventId={} tag={} scope={} requestId={}",
                pod, event.id(), event.tag(), event.scope(), event.requestId());
        if (signal.availablePermits() == 0) signal.release();
    }

    private void run() {
        while (running) {
            try {
                if (!relay()) signal.tryAcquire(1, TimeUnit.SECONDS);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException failure) {
                LOG.warn("Outbox scan failed podUid={} error={}", pod, failure.getClass().getSimpleName());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    boolean relay() throws InterruptedException {
        int expired = db.update("""
                UPDATE outbox_event SET status='DEAD',payload_json=NULL,claim_token=NULL,lease_until=NULL,
                   finished_at=UTC_TIMESTAMP(3),error_code='DELIVERY_EXPIRED'
                WHERE deliver_until<=UTC_TIMESTAMP(3)
                   AND (status='PENDING' OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3))) LIMIT 100
                """);
        if (expired > 0) LOG.warn("Outbox delivery expired podUid={} count={}", pod, expired);
        var candidate = db.queryForList("""
                SELECT id FROM outbox_event WHERE tag IN ('rooms.changed','notifications.changed','chat.read.updated',
                  'bot.task.changed') AND deliver_until>UTC_TIMESTAMP(3)
                  AND ((status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3))
                    OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)))
                ORDER BY id LIMIT 1
                """, Long.class).stream().findFirst().orElse(null);
        if (candidate == null) return false;
        String token = id("");
        int claimed = db.update("""
                UPDATE outbox_event SET status='CLAIMED',claim_token=?,lease_until=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND
                WHERE id=? AND deliver_until>UTC_TIMESTAMP(3)
                  AND ((status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3))
                    OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)))
                """, token, candidate);
        if (claimed == 0) return true;
        var event = db.queryForMap("SELECT event_id,topic,tag,payload_json,retry_count FROM outbox_event WHERE id=?", candidate);
        var message = new Message((String) event.get("topic"), (String) event.get("tag"), (String) event.get("event_id"),
                ((String) event.get("payload_json")).getBytes(StandardCharsets.UTF_8));
        try {
            var result = producer.send(message, 3000);
            if (result.getSendStatus() != SendStatus.SEND_OK) throw new IllegalStateException(result.getSendStatus().name());
            LOG.info("outbox.broker_ack podUid={} eventId={} topic={} tag={} broker={} mqId={}", pod,
                    event.get("event_id"), message.getTopic(), message.getTags(),
                    result.getMessageQueue().getBrokerName(), result.getMsgId());
        } catch (InterruptedException stop) {
            throw stop;
        } catch (Exception failure) {
            int attempt = ((Number) event.get("retry_count")).intValue();
            db.update("""
                    UPDATE outbox_event SET status='PENDING',claim_token=NULL,lease_until=NULL,
                       next_retry_at=UTC_TIMESTAMP(3)+INTERVAL ? SECOND,retry_count=retry_count+1,error_code='MQ_SEND_FAILED'
                    WHERE id=? AND claim_token=?
                    """, Math.min(30, 1 << Math.min(attempt, 5)), candidate, token);
            LOG.warn("outbox.send_retry podUid={} eventId={} attempt={} error={}", pod, event.get("event_id"),
                    attempt + 1, failure.getClass().getSimpleName());
            return true;
        }
        db.update("""
                UPDATE outbox_event SET status='PUBLISHED',payload_json=NULL,claim_token=NULL,lease_until=NULL,
                    finished_at=UTC_TIMESTAMP(3),error_code=NULL WHERE id=? AND claim_token=?
                """, candidate, token);
        return true;
    }

    boolean publish(String room, Map<String, Object> message, boolean hasTasks) {
        return publish(room, message, null, hasTasks);
    }

    boolean publish(String room, Map<String, Object> message, String sourceRunId, boolean hasTasks) {
        String eventId = id("ev_");
        String messageId = (String) message.get("messageId");
        try {
            var snapshot = fields("eventId", eventId, "roomId", room, "sourceRunId", sourceRunId,
                    "message", message, "hasTasks", hasTasks,
                    "requestId", org.slf4j.MDC.get("requestId"), "deliverUntil",
                    java.time.Instant.parse((String) message.get("committedAt")).toEpochMilli() + 1_800_000);
            var result = producer.send(new Message(topic, "chat.message.committed", eventId,
                    outbox.encode(snapshot).getBytes(StandardCharsets.UTF_8)), 3000);
            if (result.getSendStatus() == SendStatus.SEND_OK) {
                LOG.info("chat.broker_ack podUid={} eventId={} messageId={} delivery=SEND_OK", pod, eventId, messageId);
                return true;
            }
            LOG.warn("chat.delivery_unconfirmed messageId={} status={}", messageId, result.getSendStatus());
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("chat.delivery_unconfirmed messageId={} error={}", messageId, failure.getClass().getSimpleName());
        }
        return false;
    }

    void consume(String tag, JsonNode event) {
        if (event.path("deliverUntil").asLong() <= System.currentTimeMillis()) return;
        String eventId = event.path("eventId").asText();
        Map<String, List<Map<String, Object>>> batches = new HashMap<>();
        if (tag.equals("chat.message.committed")) {
            JsonNode data = event.path("message");
            if (!data.hasNonNull("messageId") || !data.hasNonNull("senderId") || !data.hasNonNull("seq")
                    || !data.path("body").isObject() || data.path("body").isEmpty()) return;
            var body = data.path("body");
            boolean complete = switch (data.path("kind").asText()) {
                case "TEXT" -> body.path("text").isTextual() && !body.path("text").asText().isEmpty();
                case "IMAGE", "FILE" -> body.path("attachmentId").isTextual();
                default -> false;
            };
            if (!complete) return;
            String sender = data.path("senderId").asText();
            String room = event.path("roomId").asText();
            BigInteger messageSeq = sequence(data.path("seq").asText());
            var blocked = roomMembers.blockedWith(sender);
            for (var member : roomMembers.activeHumans(room)) {
                if (member.joinAfterSeq().compareTo(messageSeq) >= 0) continue;
                String actor = member.userId();
                if (blocked.contains(actor)) continue;
                ObjectNode view = data.deepCopy();
                if (!actor.equals(sender)) view.remove("clientMessageId");
                routes.deliver(eventId, actor, null, "chat.message",
                        outbox.parse(outbox.encode(fields("roomId", room, "memberEpoch", member.memberEpoch(),
                                "message", view))), batches);
            }
            if (tasks != null && (event.path("hasTasks").asBoolean() || data.path("mentions").size() > 0)) {
                tasks.triggers(eventId, data, batches);
            }
        } else if (tag.equals("bot.task.changed") && tasks != null) {
            tasks.deliverStatus(eventId, event, batches);
        } else if (tag.equals("chat.read.updated") || tag.equals("rooms.changed") || tag.equals("notifications.changed")) {
            routes.deliver(eventId, event.path("actorId").asText(), event.path("sessionId").textValue(),
                    tag, event.path("frame"), batches);
        }
        routes.dispatch(batches);
    }
}
