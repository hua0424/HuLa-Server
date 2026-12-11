package io.huaaichat.v2.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.huaaichat.v2.api.ChatApi.*;

@Component
@ConditionalOnProperty("aichat.mq.nameserver")
class OutboxRelayJob implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelayJob.class);
    private final JdbcTemplate db;
    private final ChatRoutes routes;

    @org.springframework.beans.factory.annotation.Autowired
    private AiclawTasks tasks;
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
                   @Value("${aichat.mq.nameserver}") String nameserver,
                   @Value("${aichat.mq.topic:aichat_v2_events}") String topic,
                   @Value("${aichat.mq.group:aichat_v2_ws}") String group,
                   @Value("${aichat.instance.id}") String pod) throws Exception {
        this.db = db;
        this.routes = routes;
        this.outbox = outbox;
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
            routes.publishPod();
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
    public boolean isRunning() {
        return running;
    }

    @TransactionalEventListener
    synchronized void wake(Outbox.Committed event) {
        LOG.info("outbox.committed podUid={} eventId={} tag={} scope={} requestId={} clientMessageId={} messageId={} seq={}",
                pod, event.id(), event.tag(), event.scope(), event.requestId(), event.clientMessageId(), event.messageId(),
                event.seq());
        if (signal.availablePermits() == 0) signal.release();
    }

    private void run() {
        long nextLease = 0;
        while (running) {
            try {
                if (System.nanoTime() >= nextLease) {
                    routes.publishPod();
                    nextLease = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                }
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
                SELECT id FROM outbox_event WHERE deliver_until>UTC_TIMESTAMP(3)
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

    private void consume(String tag, JsonNode event) {
        if (event.path("deliverUntil").asLong() <= System.currentTimeMillis()) return;
        String eventId = event.path("eventId").asText();
        Map<String, List<Map<String, Object>>> batches = new HashMap<>();
        if (tag.equals("chat.message.committed")) {
            JsonNode data = event.path("message");
            String sender = data.path("senderId").asText();
            String room = event.path("roomId").asText();
            var recipients = db.queryForList("""
                    SELECT m.user_id,m.member_epoch FROM room_member m JOIN account a ON a.id=m.user_id
                    WHERE m.room_id=? AND m.active=1 AND m.join_after_seq<?
                      AND a.account_type='HUMAN' AND a.status='ACTIVE'
                      AND NOT EXISTS (SELECT 1 FROM user_block b WHERE
                        (b.blocker_id=? AND b.blocked_id=m.user_id) OR
                        (b.blocked_id=? AND b.blocker_id=m.user_id))
                    """, room, sequence(data.path("seq").asText()), sender, sender);
            for (var row : recipients) {
                String actor = (String) row.get("user_id");
                ObjectNode view = data.deepCopy();
                if (!actor.equals(sender)) view.remove("clientMessageId");
                routes.deliver(eventId, actor, null, "chat.message",
                        outbox.parse(outbox.encode(fields("roomId", room, "memberEpoch", row.get("member_epoch").toString(),
                                "message", view))), batches);
            }
            if (tasks != null && (event.path("hasTasks").asBoolean() || data.path("mentions").size() > 0)) {
                tasks.triggers(eventId, data, batches);
            }
        } else if (tag.equals("aiclaw.config.updated")) {
            routes.deliverPlugin(eventId, event.path("aiclawId").asText(), null, tag,
                    fields("aiclawId", event.path("aiclawId").asText(), "configVersion", event.path("configVersion").asText()), batches);
        } else if (tag.equals("aiclaw.task.changed") && tasks != null) {
            tasks.deliverStatus(eventId, event, batches);
        } else if (tag.equals("chat.read.updated") || tag.equals("rooms.changed") || tag.equals("notifications.changed")) {
            routes.deliver(eventId, event.path("actorId").asText(), event.path("sessionId").textValue(),
                    tag, event.path("frame"), batches);
        }
        routes.dispatch(batches);
    }
}
