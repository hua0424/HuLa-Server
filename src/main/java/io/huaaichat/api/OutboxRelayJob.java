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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
@ConditionalOnProperty("aichat.mq.nameserver")
class OutboxRelayJob implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelayJob.class);
    static final int RELAY_BATCH_SIZE = 20;
    static final long EXPIRE_INTERVAL_MS = 30_000L;
    private final JdbcTemplate db;
    private final RealtimeRouter routes;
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
    private LongSupplier clockMillis = System::currentTimeMillis;
    private volatile long lastExpireAtMillis;

    OutboxRelayJob(JdbcTemplate db, RealtimeRouter routes, Outbox outbox,
                   String nameserver, String topic, String group, String pod) throws Exception {
        this(db, routes, outbox, new RoomMembersCache(db, null, new ObjectMapper()), nameserver, topic, group, pod);
    }

    @Autowired
    OutboxRelayJob(JdbcTemplate db, RealtimeRouter routes, Outbox outbox, RoomMembersCache roomMembers,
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

    void setClockMillis(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    void expireIfDue() {
        long now = clockMillis.getAsLong();
        if (lastExpireAtMillis > 0L && now - lastExpireAtMillis < EXPIRE_INTERVAL_MS) {
            return;
        }
        lastExpireAtMillis = now;
        int expired = db.update("""
                UPDATE outbox_event SET status='DEAD',payload_json=NULL,claim_token=NULL,lease_until=NULL,
                   finished_at=UTC_TIMESTAMP(3),error_code='DELIVERY_EXPIRED'
                WHERE deliver_until<=UTC_TIMESTAMP(3)
                   AND (status='PENDING' OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3))) LIMIT 100
                """);
        if (expired > 0) LOG.warn("Outbox delivery expired podUid={} count={}", pod, expired);
    }

    boolean relay() throws InterruptedException {
        expireIfDue();
        List<Long> candidates = new ArrayList<>(RELAY_BATCH_SIZE);
        List<Long> pending = db.queryForList("""
                SELECT id FROM outbox_event
                WHERE status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3)
                  AND tag IN ('rooms.changed','notifications.changed','chat.read.updated','bot.task.changed')
                  AND deliver_until>UTC_TIMESTAMP(3)
                ORDER BY id LIMIT ?
                """, Long.class, RELAY_BATCH_SIZE);
        if (pending != null) {
            candidates.addAll(pending);
        }
        int remaining = RELAY_BATCH_SIZE - candidates.size();
        if (remaining > 0) {
            List<Long> expiredLeases = db.queryForList("""
                    SELECT id FROM outbox_event
                    WHERE status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)
                      AND tag IN ('rooms.changed','notifications.changed','chat.read.updated','bot.task.changed')
                      AND deliver_until>UTC_TIMESTAMP(3)
                    ORDER BY id LIMIT ?
                    """, Long.class, remaining);
            if (expiredLeases != null) {
                candidates.addAll(expiredLeases);
            }
        }
        if (candidates.isEmpty()) return false;

        String token = id("");
        String placeholders = String.join(",", Collections.nCopies(candidates.size(), "?"));
        List<Object> claimArgs = new ArrayList<>(candidates.size() + 1);
        claimArgs.add(token);
        claimArgs.addAll(candidates);
        int claimed = db.update("""
                UPDATE outbox_event SET status='CLAIMED',claim_token=?,lease_until=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND
                WHERE id IN (""" + placeholders + """
                ) AND deliver_until>UTC_TIMESTAMP(3)
                  AND ((status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3))
                    OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)))
                """, claimArgs.toArray());
        if (claimed == 0) return true;

        List<Object> fetchArgs = new ArrayList<>(candidates.size() + 1);
        fetchArgs.addAll(candidates);
        fetchArgs.add(token);
        var events = db.queryForList("""
                SELECT id,event_id,topic,tag,payload_json,retry_count
                FROM outbox_event
                WHERE id IN (""" + placeholders + """
                ) AND claim_token=? AND status='CLAIMED'
                ORDER BY id
                """, fetchArgs.toArray());

        List<Long> publishedIds = new ArrayList<>(events.size());
        try {
            for (var event : events) {
                Long eventRowId = ((Number) event.get("id")).longValue();
                var message = new Message((String) event.get("topic"), (String) event.get("tag"), (String) event.get("event_id"),
                        ((String) event.get("payload_json")).getBytes(StandardCharsets.UTF_8));
                try {
                    var result = producer.send(message, 3000);
                    if (result.getSendStatus() != SendStatus.SEND_OK) throw new IllegalStateException(result.getSendStatus().name());
                    LOG.info("outbox.broker_ack podUid={} eventId={} topic={} tag={} broker={} mqId={}", pod,
                            event.get("event_id"), message.getTopic(), message.getTags(),
                            result.getMessageQueue().getBrokerName(), result.getMsgId());
                    publishedIds.add(eventRowId);
                } catch (InterruptedException stop) {
                    throw stop;
                } catch (Exception failure) {
                    int attempt = ((Number) event.get("retry_count")).intValue();
                    db.update("""
                            UPDATE outbox_event SET status='PENDING',claim_token=NULL,lease_until=NULL,
                               next_retry_at=UTC_TIMESTAMP(3)+INTERVAL ? SECOND,retry_count=retry_count+1,error_code='MQ_SEND_FAILED'
                            WHERE id=? AND claim_token=?
                            """, Math.min(30, 1 << Math.min(attempt, 5)), eventRowId, token);
                    LOG.warn("outbox.send_retry podUid={} eventId={} attempt={} error={}", pod, event.get("event_id"),
                            attempt + 1, failure.getClass().getSimpleName());
                }
            }
        } finally {
            if (!publishedIds.isEmpty()) {
                String pubPlaceholders = String.join(",", Collections.nCopies(publishedIds.size(), "?"));
                List<Object> pubArgs = new ArrayList<>(publishedIds.size() + 1);
                pubArgs.addAll(publishedIds);
                pubArgs.add(token);
                db.update("""
                        UPDATE outbox_event SET status='PUBLISHED',payload_json=NULL,claim_token=NULL,lease_until=NULL,
                            finished_at=UTC_TIMESTAMP(3),error_code=NULL
                        WHERE id IN (""" + pubPlaceholders + ") AND claim_token=?", pubArgs.toArray());
            }
        }
        return true;
    }

    boolean publish(String room, Map<String, Object> message, boolean hasTasks) {
        return publish(room, null, message, null, hasTasks);
    }

    boolean publish(String room, Map<String, Object> message, String sourceRunId, boolean hasTasks) {
        return publish(room, null, message, sourceRunId, hasTasks);
    }

    boolean publish(String room, String parentRoomId, Map<String, Object> message, String sourceRunId, boolean hasTasks) {
        String eventId = id("ev_");
        String messageId = (String) message.get("messageId");
        try {
            var snapshot = fields("eventId", eventId, "roomId", room, "sourceRunId", sourceRunId,
                    "message", message, "hasTasks", hasTasks,
                    "requestId", org.slf4j.MDC.get("requestId"), "deliverUntil",
                    java.time.Instant.parse((String) message.get("committedAt")).toEpochMilli() + 1_800_000);
            if (parentRoomId != null && !parentRoomId.isBlank()) {
                snapshot.put("parentRoomId", parentRoomId);
            }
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
                    || !MessageBody.isComplete(data.path("kind").textValue(), data.path("body"))) return;
            String sender = data.path("senderId").asText();
            String room = event.path("roomId").asText();
            String parentRoomId = event.path("parentRoomId").textValue();
            var members = roomMembers.activeHumans(room);
            List<RoomMembersCache.Member> eligible = new ArrayList<>(members.size());
            List<String> actors = new ArrayList<>(members.size());
            for (var member : members) {
                eligible.add(member);
                actors.add(member.userId());
            }
            if (!eligible.isEmpty()) {
                Map<String, Map<String, JsonNode>> routesByActor = routes.onlineBatch(actors);
                ObjectNode sharedView = data.deepCopy();
                sharedView.remove("clientMessageId");
                JsonNode sanitized = MessageBody.sanitizeForOutput(sharedView.path("kind").asText(), sharedView.path("body"), null);
                if (sanitized != sharedView.path("body")) {
                    sharedView.set("body", sanitized);
                }
                ObjectNode senderView = null;
                if (data.hasNonNull("clientMessageId")) {
                    senderView = sharedView.deepCopy();
                    senderView.put("clientMessageId", data.path("clientMessageId").asText());
                }
                for (var member : eligible) {
                    String actor = member.userId();
                    Map<String, JsonNode> actorRoutes = routesByActor.get(actor);
                    if (actorRoutes == null || actorRoutes.isEmpty()) continue;
                    ObjectNode payload = outbox.createObjectNode();
                    payload.put("roomId", room);
                    if (parentRoomId != null && !parentRoomId.isBlank()) {
                        payload.put("parentRoomId", parentRoomId);
                    }
                    payload.put("memberEpoch", member.memberEpoch());
                    payload.set("message", actor.equals(sender) && senderView != null ? senderView : sharedView);
                    routes.deliverToRoutes(eventId, actor, actorRoutes, null, "chat.message", payload, batches);
                }
            }
            boolean isBotSender = "BOT".equals(data.path("senderType").textValue());
            if (tasks != null && (event.path("hasTasks").asBoolean()
                    || (!isBotSender && data.path("mentions").size() > 0))) {
                tasks.triggers(eventId, data, batches);
            }
        } else if (tag.equals("bot.task.changed") && tasks != null) {
            tasks.deliverStatus(eventId, event, batches);
        } else if (tag.equals("rooms.changed")) {
            consumeRoomsChanged(eventId, event, batches);
        } else if (tag.equals("chat.read.updated") || tag.equals("notifications.changed")) {
            routes.deliver(eventId, event.path("actorId").asText(), event.path("sessionId").textValue(),
                    tag, event.path("frame"), batches);
        }
        routes.dispatch(batches);
    }

    private void consumeRoomsChanged(String eventId, JsonNode event, Map<String, List<Map<String, Object>>> batches) {
        JsonNode frame = event.path("frame");
        String skipSession = event.path("sessionId").textValue();
        String singleActor = event.path("actorId").textValue();
        if (singleActor != null && !singleActor.isBlank()) {
            routes.deliver(eventId, singleActor, skipSession, "rooms.changed", frame, batches);
            return;
        }
        JsonNode recipientsNode = event.path("recipients");
        if (recipientsNode.isArray()) {
            Set<String> recipients = new LinkedHashSet<>();
            for (JsonNode recipient : recipientsNode) {
                String actorId = recipient.textValue();
                if (actorId != null && !actorId.isBlank()) {
                    recipients.add(actorId);
                }
            }
            routes.deliverBatch(eventId, recipients, skipSession, "rooms.changed", frame, batches);
            return;
        }
        String roomId = event.path("roomId").textValue();
        if (roomId != null && !roomId.isBlank()) {
            Set<String> targets = new LinkedHashSet<>();
            for (var member : roomMembers.activeHumans(roomId)) {
                targets.add(member.userId());
            }
            JsonNode extraNode = event.path("extraRecipients");
            if (extraNode.isArray()) {
                for (JsonNode extra : extraNode) {
                    String actorId = extra.textValue();
                    if (actorId != null && !actorId.isBlank()) {
                        targets.add(actorId);
                    }
                }
            }
            routes.deliverBatch(eventId, targets, skipSession, "rooms.changed", frame, batches);
        }
    }
}
