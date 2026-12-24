package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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
import java.util.function.Supplier;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
class MessageWindow {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MessageWindow.class);
    private static final String INDEX = "aichat:v2:recent:";
    private static final String SLOT = "aichat:v2:msg:";
    private static final RedisScript<Long> WRITE = RedisScript.of("""
            -- Check the index type first: Redis does not undo earlier commands on a script error.
            redis.call('ZCARD', KEYS[2])
            redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])
            redis.call('ZADD', KEYS[2], 0, ARGV[2])
            return redis.call('EXPIRE', KEYS[2], ARGV[3])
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
    private static final RedisScript<Long> TRIM = RedisScript.of(new ClassPathResource("redis/trim-window.lua"), Long.class);
    private static final RedisScript<List> READ = RedisScript.of(new ClassPathResource("redis/read-window.lua"), List.class);

    private final StringRedisTemplate redis;
    private final Outbox codec;
    private final ObjectProvider<OutboxRelayJob> relay;
    private final int seconds, trimTrigger, keepCount;

    MessageWindow(StringRedisTemplate redis, Outbox codec, ObjectProvider<OutboxRelayJob> relay,
                  @Value("${aichat.chat.message-seconds:1800}") int seconds,
                  @Value("${aichat.chat.trim-trigger:12}") int trimTrigger,
                  @Value("${aichat.chat.keep-count:10}") int keepCount) {
        this.redis = redis;
        this.codec = codec;
        this.relay = relay;
        if (seconds < 1 || seconds > 1800 || keepCount < 1 || trimTrigger < keepCount || trimTrigger >= 256)
            throw new IllegalArgumentException("Invalid chat window settings");
        this.seconds = seconds;
        this.trimTrigger = trimTrigger;
        this.keepCount = keepCount;
    }

    static <T> T cached(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException failure) {
            throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
        }
    }

    private static String member(BigInteger seq) {
        return String.format(Locale.ROOT, "%020d", seq.max(BigInteger.ZERO));
    }

    void stage(String room, BigInteger seq, Map<String, Object> message, String run, boolean hasTasks) {
        String id = (String) message.get("messageId");
        var slot = new LinkedHashMap<>(message);
        slot.put("roomId", room);
        slot.put("sourceRunId", run);
        slot.putIfAbsent("clientMessageId", null);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                // A failed commit with unknown outcome may already have advanced the high water mark.
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    remove(room, seq, id);
                } catch (DataAccessException unavailable) {
                    LOG.warn("chat.rollback deferred to TTL room={} seq={} messageId={}", room, seq, id);
                }
            }

            @Override public void afterCommit() {
                try {
                    trim(room, seq);
                } catch (RuntimeException failure) {
                    LOG.warn("chat.trim deferred room={} seq={}", room, seq);
                }
                var publisher = relay.getIfAvailable();
                if (publisher == null) LOG.warn("chat.delivery_unconfirmed messageId={} reason=no_nameserver", id);
                else publisher.publish(room, message, hasTasks);
            }
        });
        Long result = cached(() -> redis.execute(WRITE, List.of(SLOT + room + ":" + seq, INDEX + room),
                codec.encode(slot), member(seq), Integer.toString(seconds)));
        if (!Long.valueOf(1).equals(result)) throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
    }

    void remove(String room, BigInteger seq, String messageId) {
        redis.execute(REMOVE, List.of(SLOT + room + ":" + seq, INDEX + room), messageId, member(seq));
    }

    void trim(String room, BigInteger last) {
        redis.execute(TRIM, List.of(INDEX + room), member(last), SLOT + room + ":",
                Integer.toString(trimTrigger), Integer.toString(keepCount));
    }

    record Range(String room, BigInteger after, BigInteger upper) {}

    List<ObjectNode> read(Range range) {
        return read(List.of(range)).get(range.room);
    }

    Map<String, List<ObjectNode>> read(List<Range> ranges) {
        Map<String, List<ObjectNode>> result = new HashMap<>();
        // Even an empty list must distinguish a cache outage from an empty window.
        for (int start = 0; start < Math.max(1, ranges.size()); start += 8) {
            var keys = new ArrayList<String>();
            var bounds = new ArrayList<String>();
            for (Range range : ranges.subList(start, Math.min(start + 8, ranges.size()))) {
                keys.add(INDEX + range.room);
                result.put(range.room, new ArrayList<>());
                bounds.add(member(range.upper));
                bounds.add(member(range.after));
            }
            List<?> raw = cached(() -> redis.execute(READ, keys, bounds.toArray()));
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
