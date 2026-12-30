package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
class MessageWindow {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MessageWindow.class);
    static final String INDEX = "aichat:v2:recent:";
    static final String SLOT = "aichat:v2:msg:";
    private static final RedisScript<Long> WRITE = RedisScript.of("""
            -- Check the index type first: Redis does not undo earlier commands on a script error.
            local size = redis.call('ZCARD', KEYS[2])
            redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])
            redis.call('ZADD', KEYS[2], 0, ARGV[2])
            redis.call('EXPIRE', KEYS[2], ARGV[3])
            return size + 1
            """, Long.class);
    private static final RedisScript<Long> REMOVE = RedisScript.of("""
            local value = redis.call('GET', KEYS[1])
            if value and cjson.decode(value).messageId == ARGV[1]
                and redis.call('ZSCORE', KEYS[2], ARGV[2]) then
                redis.call('DEL', KEYS[1])
                return redis.call('ZREM', KEYS[2], ARGV[2])
            end
            return 0
            """, Long.class);
    private static final RedisScript<List> READ = RedisScript.of(new ClassPathResource("redis/read-window.lua"), List.class);
    static final RedisScript<List> READ_SUMMARY = RedisScript.of(new ClassPathResource("redis/read-room-summary.lua"), List.class);

    private final StringRedisTemplate redis;
    private final Outbox codec;
    private final ObjectProvider<OutboxRelayJob> relay;
    private final int seconds, trimTrigger, keepCount, trimSampleEvery;
    private final AtomicLong writeCounter = new AtomicLong();

    MessageWindow(StringRedisTemplate redis, Outbox codec, ObjectProvider<OutboxRelayJob> relay,
                  int seconds, int trimTrigger, int keepCount) {
        this(redis, codec, relay, seconds, trimTrigger, keepCount, 50);
    }

    @Autowired
    MessageWindow(StringRedisTemplate redis, Outbox codec, ObjectProvider<OutboxRelayJob> relay,
                  @Value("${aichat.chat.message-seconds:14400}") int seconds,
                  @Value("${aichat.chat.trim-trigger:150}") int trimTrigger,
                  @Value("${aichat.chat.keep-count:100}") int keepCount,
                  @Value("${aichat.chat.trim-sample-every:50}") int trimSampleEvery) {
        this.redis = redis;
        this.codec = codec;
        this.relay = relay;
        if (seconds < 1 || keepCount < 1 || trimTrigger < keepCount || trimSampleEvery < 1)
            throw new IllegalArgumentException("Invalid chat window settings");
        this.seconds = seconds;
        this.trimTrigger = trimTrigger;
        this.keepCount = keepCount;
        this.trimSampleEvery = trimSampleEvery;
    }

    static <T> T cached(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException failure) {
            throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
        }
    }

    static String member(BigInteger seq) {
        return String.format(Locale.ROOT, "%020d", seq.max(BigInteger.ZERO));
    }

    void write(String room, BigInteger seq, Map<String, Object> message, String run) {
        var slot = new LinkedHashMap<>(message);
        slot.put("roomId", room);
        slot.put("sourceRunId", run);
        slot.putIfAbsent("clientMessageId", null);
        Long sizeAfterWrite = cached(() -> redis.execute(WRITE, List.of(SLOT + room + ":" + seq, INDEX + room),
                codec.encode(slot), member(seq), Integer.toString(seconds)));
        if (sizeAfterWrite == null || sizeAfterWrite < 1L) throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
        if (sizeAfterWrite > trimTrigger || (writeCounter.incrementAndGet() % trimSampleEvery) == 0L) {
            trimIndex(room);
        }
    }

    void trimIndex(String room) {
        try {
            redis.opsForZSet().removeRange(INDEX + room, 0, -(keepCount + 1L));
        } catch (RuntimeException failure) {
            LOG.warn("chat.trim deferred room={} error={}", room, failure.getClass().getSimpleName());
        }
    }

    void deleteSlot(String room, BigInteger seq) {
        try {
            redis.delete(SLOT + room + ":" + seq);
        } catch (RuntimeException failure) {
            LOG.warn("chat.slot_delete deferred room={} seq={} error={}", room, seq, failure.getClass().getSimpleName());
        }
        try {
            redis.opsForZSet().remove(INDEX + room, member(seq));
        } catch (RuntimeException failure) {
            LOG.warn("chat.index_remove deferred room={} seq={} error={}", room, seq, failure.getClass().getSimpleName());
        }
    }

    boolean publish(String room, Map<String, Object> message, String run, boolean hasTasks) {
        return publish(room, null, message, run, hasTasks);
    }

    boolean publish(String room, String parentRoomId, Map<String, Object> message, String run, boolean hasTasks) {
        var publisher = relay.getIfAvailable();
        if (publisher == null) {
            LOG.warn("chat.delivery_unconfirmed messageId={} reason=no_nameserver", message.get("messageId"));
            return true;
        }
        return parentRoomId == null
                ? publisher.publish(room, message, run, hasTasks)
                : publisher.publish(room, parentRoomId, message, run, hasTasks);
    }

    void stage(String room, BigInteger seq, Map<String, Object> message, String run, boolean hasTasks) {
        stage(room, null, seq, message, run, hasTasks);
    }

    void stage(String room, String parentRoomId, BigInteger seq, Map<String, Object> message, String run, boolean hasTasks) {
        String id = (String) message.get("messageId");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status != STATUS_ROLLED_BACK) return;
                    try {
                        remove(room, seq, id);
                    } catch (DataAccessException unavailable) {
                        LOG.warn("chat.rollback deferred to TTL room={} seq={} messageId={}", room, seq, id);
                    }
                }

                @Override public void afterCommit() {
                    publish(room, parentRoomId, message, run, hasTasks);
                }
            });
            write(room, seq, message, run);
        } else {
            write(room, seq, message, run);
            publish(room, parentRoomId, message, run, hasTasks);
        }
    }

    void remove(String room, BigInteger seq, String messageId) {
        redis.execute(REMOVE, List.of(SLOT + room + ":" + seq, INDEX + room), messageId, member(seq));
    }

    record Range(String room, BigInteger after, BigInteger upper, int limit) {
        Range(String room, BigInteger after, BigInteger upper) {
            this(room, after, upper, 0);
        }
    }

    record SummaryRange(String room, BigInteger after, BigInteger upper, BigInteger readSeq, int limit) {}

    record RoomSummary(ObjectNode previewMessage, long visibleUnreadCount) {
        static final RoomSummary EMPTY = new RoomSummary(null, 0L);
    }

    List<ObjectNode> read(Range range) {
        return read(List.of(range)).get(range.room);
    }

    Map<String, RoomSummary> readSummaries(String actor, List<SummaryRange> ranges) {
        Map<String, RoomSummary> result = new HashMap<>();
        String safeActor = actor == null ? "" : actor;
        // Even an empty list must distinguish a cache outage from an empty window.
        for (int start = 0; start < Math.max(1, ranges.size()); start += 8) {
            var keys = new ArrayList<String>();
            var args = new ArrayList<String>();
            args.add(safeActor);
            for (SummaryRange range : ranges.subList(start, Math.min(start + 8, ranges.size()))) {
                keys.add(INDEX + range.room);
                result.put(range.room, RoomSummary.EMPTY);
                args.add(member(range.upper));
                args.add(member(range.after));
                args.add(range.readSeq.max(BigInteger.ZERO).toString());
                args.add(Integer.toString(Math.max(0, range.limit)));
            }
            List<?> raw = cached(() -> redis.execute(READ_SUMMARY, keys, args.toArray()));
            if (raw == null) continue;
            for (int i = 0; i + 3 < raw.size(); i += 4) {
                String room = (String) raw.get(i);
                String seq = (String) raw.get(i + 1);
                JsonNode item = codec.parse((String) raw.get(i + 2));
                long unread = Long.parseLong(raw.get(i + 3).toString());
                ObjectNode preview = null;
                if (item instanceof ObjectNode row && room.equals(row.path("roomId").textValue())
                        && seq.equals(row.path("seq").textValue()) && row.hasNonNull("messageId")) {
                    row.remove(List.of("sourceRunId", "roomId"));
                    if (!row.hasNonNull("clientMessageId")) row.remove("clientMessageId");
                    preview = row;
                }
                result.put(room, new RoomSummary(preview, unread));
            }
        }
        return result;
    }

    Map<String, List<ObjectNode>> read(List<Range> ranges) {
        Map<String, List<ObjectNode>> result = new HashMap<>();
        // Even an empty list must distinguish a cache outage from an empty window.
        for (int start = 0; start < Math.max(1, ranges.size()); start += 8) {
            var keys = new ArrayList<String>();
            var args = new ArrayList<String>();
            for (Range range : ranges.subList(start, Math.min(start + 8, ranges.size()))) {
                keys.add(INDEX + range.room);
                result.put(range.room, new ArrayList<>());
                args.add(member(range.upper));
                args.add(member(range.after));
                args.add(Integer.toString(Math.max(0, range.limit)));
            }
            List<?> raw = cached(() -> redis.execute(READ, keys, args.toArray()));
            for (int i = 0; i < raw.size(); i += 3) {
                String room = (String) raw.get(i);
                JsonNode item = codec.parse((String) raw.get(i + 2));
                if (item instanceof ObjectNode row && room.equals(row.path("roomId").textValue())
                        && raw.get(i + 1).equals(row.path("seq").textValue()) && row.hasNonNull("messageId")) {
                    row.remove(List.of("sourceRunId", "roomId"));
                    if (!row.hasNonNull("clientMessageId")) row.remove("clientMessageId");
                    result.get(room).add(row);
                }
            }
        }
        return result;
    }
}
