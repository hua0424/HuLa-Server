package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.ChatApi.sequence;

@Component
@ConditionalOnRole(AichatRole.CORE)
class RoomMembersCache {
    private static final Logger LOG = LoggerFactory.getLogger(RoomMembersCache.class);
    static final String KEY_PREFIX = "aichat:v2:room:members:";
    static final Duration TTL = Duration.ofMinutes(5);

    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    RoomMembersCache(JdbcTemplate db, StringRedisTemplate redis, ObjectMapper json) {
        this.db = db;
        this.redis = redis;
        this.json = json;
    }

    record Member(String userId, String memberEpoch, BigInteger joinAfterSeq) {}

    static String key(String roomId) {
        return KEY_PREFIX + roomId;
    }

    List<Member> activeHumans(String roomId) {
        String cacheKey = key(roomId);
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(cacheKey);
                if (cached != null) {
                    return decode(cached);
                }
            } catch (RuntimeException failure) {
                LOG.warn("Room members cache read failed key={} error={}",
                        cacheKey, failure.getClass().getSimpleName());
            }
        }
        List<Member> loaded = loadFromDb(roomId);
        if (redis != null) {
            try {
                redis.opsForValue().set(cacheKey, encode(loaded), TTL);
            } catch (RuntimeException failure) {
                LOG.warn("Room members cache write failed key={} error={}",
                        cacheKey, failure.getClass().getSimpleName());
            }
        }
        return loaded;
    }

    Set<String> blockedWith(String actor) {
        return new HashSet<>(db.queryForList("""
                SELECT blocked_id FROM user_block WHERE blocker_id=?
                UNION ALL SELECT blocker_id FROM user_block WHERE blocked_id=?
                """, String.class, actor, actor));
    }

    Set<String> blockedWithEither(String first, String second) {
        return new HashSet<>(db.queryForList("""
                SELECT blocked_id FROM user_block WHERE blocker_id IN (?,?)
                UNION ALL SELECT blocker_id FROM user_block WHERE blocked_id IN (?,?)
                """, String.class, first, second, first, second));
    }

    void evictAfterCommit(String roomId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(roomId);
                }
            });
        } else {
            evict(roomId);
        }
    }

    void evict(String roomId) {
        if (redis == null) {
            return;
        }
        String cacheKey = key(roomId);
        try {
            redis.delete(cacheKey);
        } catch (RuntimeException failure) {
            LOG.warn("Room members cache evict failed key={} error={}",
                    cacheKey, failure.getClass().getSimpleName());
        }
    }

    private List<Member> loadFromDb(String roomId) {
        return db.queryForList("""
                SELECT m.user_id,m.member_epoch,m.join_after_seq
                FROM room_member m JOIN account a ON a.id=m.user_id
                WHERE m.room_id=? AND m.active=1 AND a.account_type='HUMAN' AND a.status='ACTIVE'
                """, roomId).stream()
                .map(row -> new Member(
                        (String) row.get("user_id"),
                        row.get("member_epoch").toString(),
                        sequence(row.get("join_after_seq").toString())))
                .toList();
    }

    private String encode(List<Member> members) {
        try {
            var list = members.stream()
                    .map(m -> fields("userId", m.userId(),
                            "memberEpoch", m.memberEpoch(),
                            "joinAfterSeq", m.joinAfterSeq().toString()))
                    .toList();
            return json.writeValueAsString(list);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot encode room members cache", failure);
        }
    }

    private List<Member> decode(String raw) {
        try {
            JsonNode tree = json.readTree(raw);
            if (!tree.isArray()) {
                throw new IllegalArgumentException("Expected JSON array");
            }
            List<Member> result = new ArrayList<>(tree.size());
            for (JsonNode item : tree) {
                result.add(new Member(
                        item.path("userId").asText(),
                        item.path("memberEpoch").asText(),
                        sequence(item.path("joinAfterSeq").asText())));
            }
            return result;
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot decode room members cache", failure);
        }
    }
}
