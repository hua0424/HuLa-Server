package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static io.huaaichat.api.ChatApi.sequence;

@Component
@ConditionalOnRole(AichatRole.CORE)
@ConditionalOnProperty("aichat.mq.nameserver")
class MessageArchiveConsumer implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(MessageArchiveConsumer.class);
    // Stop after Tomcat graceful pause (2147482623) and well before DataSource/Lettuce (phase = 0)
    // so MySQL remains alive for the final shutdown flush.
    static final int SHUTDOWN_PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 2;
    static final String TAG_COMMITTED = "chat.message.committed";
    static final long DEFAULT_MAX_BATCH_BYTES = 2L * 1024 * 1024;
    private static final long FIXED_RECORD_OVERHEAD_BYTES = 128L;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Outbox codec;
    private final DefaultLitePullConsumer consumer;
    private final String topic;
    private final String group;
    private final String pod;
    private final long flushIntervalMs;
    private final int batchSize;
    private final long maxBatchBytes;
    private final List<ArchiveRecord> buffer = new ArrayList<>();
    private long bufferedBytes;
    private boolean flushPending;
    private volatile long windowStartMs;
    private volatile boolean running;
    private Thread worker;

    @Autowired
    MessageArchiveConsumer(JdbcTemplate db,
                           PlatformTransactionManager transactions,
                           Outbox codec,
                           @Value("${aichat.mq.nameserver}") String nameserver,
                           @Value("${aichat.mq.topic:aichat_v2_events}") String topic,
                           @Value("${aichat.mq.archive-group:aichat_v2_archive}") String group,
                           @Value("${aichat.archive.flush-interval-ms:30000}") long flushIntervalMs,
                           @Value("${aichat.archive.batch-size:500}") int batchSize,
                           @Value("${aichat.archive.max-batch-bytes:2097152}") long maxBatchBytes,
                           @Value("${aichat.instance.id}") String pod) throws Exception {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.codec = codec;
        this.topic = topic;
        this.group = group;
        this.pod = pod;
        if (flushIntervalMs < 1 || batchSize < 1 || maxBatchBytes < 1) {
            throw new IllegalArgumentException("Invalid archive settings");
        }
        this.flushIntervalMs = flushIntervalMs;
        this.batchSize = batchSize;
        this.maxBatchBytes = maxBatchBytes;
        this.consumer = createConsumer(nameserver, topic, group, batchSize);
    }

    // Package-private constructors for focused unit tests without a live RocketMQ broker.
    MessageArchiveConsumer(JdbcTemplate db,
                           PlatformTransactionManager transactions,
                           Outbox codec,
                           DefaultLitePullConsumer consumer,
                           String topic,
                           String group,
                           long flushIntervalMs,
                           int batchSize,
                           String pod) {
        this(db, transactions, codec, consumer, topic, group, flushIntervalMs, batchSize, DEFAULT_MAX_BATCH_BYTES, pod);
    }

    MessageArchiveConsumer(JdbcTemplate db,
                           PlatformTransactionManager transactions,
                           Outbox codec,
                           DefaultLitePullConsumer consumer,
                           String topic,
                           String group,
                           long flushIntervalMs,
                           int batchSize,
                           long maxBatchBytes,
                           String pod) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.codec = codec;
        this.topic = topic;
        this.group = group;
        this.pod = pod;
        this.flushIntervalMs = Math.max(1L, flushIntervalMs);
        this.batchSize = Math.max(1, batchSize);
        this.maxBatchBytes = Math.max(1L, maxBatchBytes);
        this.consumer = consumer;
    }

    private static DefaultLitePullConsumer createConsumer(String nameserver, String topic, String group, int batchSize)
            throws Exception {
        var pull = new DefaultLitePullConsumer(group);
        pull.setNamesrvAddr(nameserver);
        pull.setVipChannelEnabled(false);
        pull.setAutoCommit(false);
        pull.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        pull.setPullBatchSize(Math.min(batchSize, 64));
        pull.setPollTimeoutMillis(1000L);
        pull.subscribe(topic, TAG_COMMITTED);
        return pull;
    }

    record ArchiveRecord(String id, String roomId, BigInteger seq, String senderId, String senderType,
                         String kind, String bodyJson, String mentionsJson, String inReplyTo,
                         String sourceRunId, String clientMessageId, LocalDateTime committedAt,
                         long estimatedBytes) {}

    @Override
    public void start() {
        if (running) return;
        try {
            if (consumer != null) {
                consumer.start();
            }
        } catch (Exception failure) {
            if (consumer != null) consumer.shutdown();
            throw new IllegalStateException("Cannot start V2 archive RocketMQ consumer", failure);
        }
        running = true;
        windowStartMs = System.currentTimeMillis();
        if (consumer != null) {
            worker = Thread.ofPlatform().name("chat-archive-consumer").start(this::pollLoop);
        }
        LOG.info("V2 archive consumer started podUid={} topic={} group={} flushIntervalMs={} batchSize={}",
                pod, topic, group, flushIntervalMs, batchSize);
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(Duration.ofSeconds(10));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
        try {
            flushBufferedAndCommit();
        } catch (RuntimeException failure) {
            LOG.error("Archive shutdown flush failed podUid={} group={} error={}",
                    pod, group, failure.getClass().getSimpleName(), failure);
        }
        if (consumer != null) {
            consumer.shutdown();
        }
        LOG.info("V2 archive consumer stopped podUid={} group={}", pod, group);
    }

    @Override
    public int getPhase() {
        return SHUTDOWN_PHASE;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void pollLoop() {
        while (running) {
            try {
                pollOnce();
            } catch (RuntimeException failure) {
                LOG.warn("Archive poll/flush failed podUid={} group={} buffered={} error={}",
                        pod, group, bufferedCount(), failure.getClass().getSimpleName());
                if (!running) break;
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    void pollOnce() {
        long now = System.currentTimeMillis();
        // Backpressure: do not poll more messages while a full or overdue batch is waiting to flush.
        if (shouldFlush(now)) {
            flushBufferedAndCommit();
            return;
        }
        long waitMs = pollWaitMs(now);
        List<MessageExt> polled = consumer.poll(waitMs);
        if (polled != null && !polled.isEmpty()) {
            for (MessageExt ext : polled) {
                ArchiveRecord record;
                try {
                    JsonNode event = codec.parse(new String(ext.getBody(), StandardCharsets.UTF_8));
                    record = parseEvent(event);
                } catch (RuntimeException poison) {
                    LOG.error("Archive poison message skipped podUid={} group={} msgId={} queueId={} offset={} error={}",
                            pod, group, ext.getMsgId(), ext.getQueueId(), ext.getQueueOffset(),
                            poison.getClass().getSimpleName());
                    continue;
                }
                if (record != null) {
                    bufferRecord(record);
                }
            }
        }
        if (shouldFlush(System.currentTimeMillis())) {
            flushBufferedAndCommit();
        }
    }

    private synchronized long pollWaitMs(long now) {
        if (buffer.isEmpty()) {
            return Math.min(1000L, flushIntervalMs);
        }
        return Math.max(50L, Math.min(1000L, flushIntervalMs - (now - windowStartMs)));
    }

    synchronized boolean enqueue(JsonNode event) {
        ArchiveRecord record = parseEvent(event);
        if (record == null) return false;
        bufferRecord(record);
        return true;
    }

    private synchronized void bufferRecord(ArchiveRecord record) {
        if (buffer.isEmpty()) {
            windowStartMs = System.currentTimeMillis();
        }
        buffer.add(record);
        bufferedBytes += record.estimatedBytes();
    }

    synchronized boolean shouldFlush(long nowMs) {
        if (buffer.isEmpty()) return false;
        return flushPending || buffer.size() >= batchSize || bufferedBytes >= maxBatchBytes
                || (nowMs - windowStartMs) >= flushIntervalMs;
    }

    synchronized int bufferedCount() {
        return buffer.size();
    }

    synchronized long bufferedBytes() {
        return bufferedBytes;
    }

    synchronized int flushBufferedAndCommit() {
        if (buffer.isEmpty()) return 0;
        flushPending = true;
        int totalFlushed = 0;
        while (!buffer.isEmpty()) {
            int sliceEnd = nextBatchEnd();
            List<ArchiveRecord> batch = List.copyOf(buffer.subList(0, sliceEnd));
            long sliceBytes = 0L;
            for (ArchiveRecord r : batch) {
                sliceBytes += r.estimatedBytes();
            }
            flushBatch(batch);
            buffer.subList(0, sliceEnd).clear();
            bufferedBytes = Math.max(0L, bufferedBytes - sliceBytes);
            totalFlushed += batch.size();
        }
        if (consumer != null) {
            consumer.commitSync();
        }
        flushPending = false;
        bufferedBytes = 0L;
        windowStartMs = System.currentTimeMillis();
        return totalFlushed;
    }

    private int nextBatchEnd() {
        int count = 0;
        long bytes = 0L;
        int limit = Math.min(buffer.size(), batchSize);
        while (count < limit) {
            long entryBytes = buffer.get(count).estimatedBytes();
            if (count > 0 && bytes + entryBytes > maxBatchBytes) {
                break;
            }
            bytes += entryBytes;
            count++;
        }
        return Math.max(1, count);
    }

    // Intentionally ignores deliverUntil: archive must never drop messages older than 30 minutes.
    ArchiveRecord parseEvent(JsonNode event) {
        if (event == null || !event.isObject()) return null;
        String roomId = event.path("roomId").textValue();
        JsonNode data = event.path("message");
        if (roomId == null || roomId.isBlank() || !data.isObject()) return null;
        String messageId = data.path("messageId").textValue();
        String seqText = data.path("seq").textValue();
        String senderId = data.path("senderId").textValue();
        String kind = data.path("kind").textValue();
        String committedAtText = data.path("committedAt").textValue();
        JsonNode body = data.path("body");
        if (messageId == null || seqText == null || senderId == null || kind == null
                || committedAtText == null || !MessageBody.isComplete(kind, body)) {
            return null;
        }
        String senderType = data.path("senderType").isTextual() ? data.path("senderType").asText() : "HUMAN";
        String bodyJson = codec.encode(body);
        JsonNode mentions = data.path("mentions");
        String mentionsJson = mentions.isArray() ? codec.encode(mentions) : null;
        String inReplyTo = data.path("inReplyTo").textValue();
        String sourceRunId = event.path("sourceRunId").textValue();
        if (sourceRunId == null) {
            sourceRunId = data.path("sourceRunId").textValue();
        }
        String clientMessageId = data.path("clientMessageId").textValue();
        LocalDateTime committedAt = LocalDateTime.ofInstant(Instant.parse(committedAtText), ZoneOffset.UTC);
        long estimatedBytes = estimateUtf8Bytes(messageId, roomId, senderId, senderType, kind,
                bodyJson, mentionsJson, inReplyTo, sourceRunId, clientMessageId);
        return new ArchiveRecord(messageId, roomId, sequence(seqText), senderId, senderType, kind,
                bodyJson, mentionsJson, inReplyTo, sourceRunId, clientMessageId, committedAt, estimatedBytes);
    }

    static long estimateUtf8Bytes(String... values) {
        long total = FIXED_RECORD_OVERHEAD_BYTES;
        for (String value : values) {
            if (value != null) {
                total += value.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return total;
    }

    void flushBatch(List<ArchiveRecord> records) {
        if (records == null || records.isEmpty()) return;
        try {
            tx.executeWithoutResult(status -> {
                insertMessages(records);
                advanceRoomWatermarks(records);
            });
        } catch (DataIntegrityViolationException failure) {
            if (records.size() <= 1) {
                ArchiveRecord r = records.getFirst();
                LOG.error("Archive poison record skipped podUid={} group={} roomId={} seq={} messageId={} error={}",
                        pod, group, r.roomId(), r.seq(), r.id(), failure.getClass().getSimpleName());
                return;
            }
            LOG.warn("Archive batch data integrity failure; isolating per record podUid={} group={} batchSize={} error={}",
                    pod, group, records.size(), failure.getClass().getSimpleName());
            List<ArchiveRecord> succeeded = new ArrayList<>(records.size());
            for (ArchiveRecord record : records) {
                try {
                    tx.executeWithoutResult(status -> insertMessages(List.of(record)));
                    succeeded.add(record);
                } catch (DataIntegrityViolationException poison) {
                    LOG.error("Archive poison record skipped podUid={} group={} roomId={} seq={} messageId={} error={}",
                            pod, group, record.roomId(), record.seq(), record.id(), poison.getClass().getSimpleName());
                }
            }
            if (!succeeded.isEmpty()) {
                tx.executeWithoutResult(status -> advanceRoomWatermarks(succeeded));
            }
        }
    }

    private void insertMessages(List<ArchiveRecord> records) {
        var sql = new StringBuilder("""
                INSERT INTO chat_message
                  (id, room_id, seq, sender_id, sender_type, kind,
                   body_json, mentions_json, in_reply_to, source_run_id, client_message_id, committed_at)
                VALUES\s""");
        var args = new ArrayList<Object>(records.size() * 12);
        for (int i = 0; i < records.size(); i++) {
            if (i > 0) sql.append(',');
            sql.append("(?,?,?,?,?,?,?,?,?,?,?,?)");
            ArchiveRecord r = records.get(i);
            args.add(r.id());
            args.add(r.roomId());
            args.add(r.seq());
            args.add(r.senderId());
            args.add(r.senderType());
            args.add(r.kind());
            args.add(r.bodyJson());
            args.add(r.mentionsJson());
            args.add(r.inReplyTo());
            args.add(r.sourceRunId());
            args.add(r.clientMessageId());
            args.add(r.committedAt());
        }
        sql.append(" ON DUPLICATE KEY UPDATE id = id");
        db.update(sql.toString(), args.toArray());
    }

    private record RoomWatermark(BigInteger maxSeq, LocalDateTime maxCommittedAt) {}

    private void advanceRoomWatermarks(List<ArchiveRecord> records) {
        Map<String, RoomWatermark> watermarks = new TreeMap<>();
        for (ArchiveRecord r : records) {
            watermarks.merge(r.roomId(), new RoomWatermark(r.seq(), r.committedAt()),
                    (a, b) -> new RoomWatermark(
                            a.maxSeq().max(b.maxSeq()),
                            a.maxCommittedAt().isAfter(b.maxCommittedAt()) ? a.maxCommittedAt() : b.maxCommittedAt()));
        }
        List<Object[]> batchArgs = new ArrayList<>(watermarks.size());
        for (var entry : watermarks.entrySet()) {
            batchArgs.add(new Object[]{entry.getValue().maxSeq(), entry.getValue().maxCommittedAt(), entry.getKey()});
        }
        db.batchUpdate("""
                UPDATE room
                SET last_seq = GREATEST(last_seq, ?),
                    updated_at = GREATEST(updated_at, ?)
                WHERE id = ?
                """, batchArgs);
    }
}
