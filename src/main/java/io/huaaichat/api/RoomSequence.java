package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.problem;
import static io.huaaichat.api.ChatApi.sequence;

@Component
@ConditionalOnRole(AichatRole.CORE)
class RoomSequence {
    static final String PREFIX = "aichat:v2:seq:";
    static final BigInteger INIT_JUMP = BigInteger.valueOf(1000);
    private static final int MAX_INIT_ATTEMPTS = 5;
    static final RedisScript<String> NEXT_SEQ = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return '-1'
            else
              redis.call('INCR', KEYS[1])
              return redis.call('GET', KEYS[1])
            end
            """, String.class);

    private final StringRedisTemplate redis;
    private final JdbcTemplate db;

    RoomSequence(StringRedisTemplate redis, JdbcTemplate db) {
        this.redis = redis;
        this.db = db;
    }

    static String key(String roomId) {
        return PREFIX + roomId;
    }

    BigInteger nextSeq(String roomId) {
        String seqKey = key(roomId);
        List<String> keys = List.of(seqKey);
        for (int attempt = 0; attempt < MAX_INIT_ATTEMPTS; attempt++) {
            String raw = MessageWindow.cached(() -> redis.execute(NEXT_SEQ, keys));
            if (raw == null || raw.isBlank()) {
                throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
            }
            if (!"-1".equals(raw)) {
                BigInteger allocated = sequence(raw);
                if (allocated.signum() > 0) {
                    return allocated;
                }
            }
            BigInteger maxSeq = db.queryForObject("""
                    SELECT GREATEST(
                      COALESCE((SELECT last_seq FROM room WHERE id = ?), 0),
                      COALESCE((SELECT MAX(seq) FROM chat_message WHERE room_id = ?), 0)
                    )
                    """, BigInteger.class, roomId, roomId);
            BigInteger initial = maxSeq != null && maxSeq.signum() > 0
                    ? maxSeq.add(INIT_JUMP)
                    : BigInteger.ZERO;
            MessageWindow.cached(() -> redis.opsForValue().setIfAbsent(seqKey, initial.toString()));
        }
        throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
    }

    BigInteger effectiveLastSeq(String roomId, BigInteger dbLastSeq) {
        String raw = MessageWindow.cached(() -> redis.opsForValue().get(key(roomId)));
        if (raw == null || raw.isBlank()) {
            return dbLastSeq;
        }
        return sequence(raw).max(dbLastSeq);
    }

    Map<String, BigInteger> effectiveLastSeqs(List<String> roomIds, Map<String, BigInteger> dbLastSeqs) {
        Map<String, BigInteger> result = new HashMap<>(roomIds.size());
        if (roomIds.isEmpty()) {
            return result;
        }
        List<String> keys = new ArrayList<>(roomIds.size());
        for (String roomId : roomIds) {
            keys.add(key(roomId));
        }
        List<String> values = MessageWindow.cached(() -> redis.opsForValue().multiGet(keys));
        for (int i = 0; i < roomIds.size(); i++) {
            String roomId = roomIds.get(i);
            BigInteger dbSeq = dbLastSeqs.getOrDefault(roomId, BigInteger.ZERO);
            String raw = values == null || i >= values.size() ? null : values.get(i);
            result.put(roomId, raw == null || raw.isBlank() ? dbSeq : sequence(raw).max(dbSeq));
        }
        return result;
    }
}
