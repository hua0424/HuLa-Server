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

import java.time.Duration;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@ConditionalOnRole(AichatRole.CORE)
class SystemConfigStore {
    private static final Logger LOG = LoggerFactory.getLogger(SystemConfigStore.class);
    static final String KEY_PREFIX = "aichat:v2:config:group:";
    static final Duration TTL = Duration.ofMinutes(5);
    static final String GROUP_BOT_CONTEXT = "bot_context";
    static final String KEY_GROUP_TEMPLATE = "bot.prompt.group_template";
    static final String KEY_DIRECT_TEMPLATE = "bot.prompt.direct_template";
    static final String KEY_MAX_CHARS = "bot.context.max_chars";
    static final int DEFAULT_MAX_CHARS = 65_536;
    static final String GROUP_BOT_REPLY = "bot_reply";
    static final String KEY_REPLY_INLINE_MAX_BYTES = "bot.reply.inline_max_bytes";
    static final int DEFAULT_REPLY_INLINE_MAX_BYTES = 65_536;
    static final int MIN_REPLY_INLINE_MAX_BYTES = 256;
    static final int MAX_REPLY_INLINE_MAX_BYTES = 262_144;

    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    SystemConfigStore(JdbcTemplate db, StringRedisTemplate redis, ObjectMapper json) {
        this.db = db;
        this.redis = redis;
        this.json = json;
    }

    static String cacheKey(String group) {
        return KEY_PREFIX + group;
    }

    Map<String, String> getGroup(String group) {
        String key = cacheKey(group);
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(key);
                if (cached != null) {
                    return decode(cached);
                }
            } catch (RuntimeException failure) {
                LOG.warn("System config cache read failed key={} error={}",
                        key, failure.getClass().getSimpleName());
            }
        }
        Map<String, String> loaded = loadFromDb(group);
        if (redis != null) {
            try {
                redis.opsForValue().set(key, encode(loaded), TTL);
            } catch (RuntimeException failure) {
                LOG.warn("System config cache write failed key={} error={}",
                        key, failure.getClass().getSimpleName());
            }
        }
        return loaded;
    }

    String requireTemplate(String group, String key) {
        String value = getGroup(group).get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing or blank system_config template: group=" + group + ", key=" + key);
        }
        return value;
    }

    int getInt(String group, String key, int defaultValue) {
        String raw = getGroup(group).get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                LOG.warn("Invalid non-positive integer system_config group={} key={} value={}, using default={}",
                        group, key, raw, defaultValue);
                return defaultValue;
            }
            return parsed;
        } catch (NumberFormatException failure) {
            LOG.warn("Invalid integer system_config group={} key={} value={}, using default={}",
                    group, key, raw, defaultValue);
            return defaultValue;
        }
    }

    String promptTemplate(boolean group) {
        return requireTemplate(GROUP_BOT_CONTEXT, group ? KEY_GROUP_TEMPLATE : KEY_DIRECT_TEMPLATE);
    }

    int maxContextChars() {
        return getInt(GROUP_BOT_CONTEXT, KEY_MAX_CHARS, DEFAULT_MAX_CHARS);
    }

    int replyInlineMaxBytes() {
        String raw = getGroup(GROUP_BOT_REPLY).get(KEY_REPLY_INLINE_MAX_BYTES);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_REPLY_INLINE_MAX_BYTES;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed < MIN_REPLY_INLINE_MAX_BYTES || parsed > MAX_REPLY_INLINE_MAX_BYTES) {
                LOG.warn("Out-of-range system_config group={} key={} value={} allowed={}..{}, using default={}",
                        GROUP_BOT_REPLY, KEY_REPLY_INLINE_MAX_BYTES, raw,
                        MIN_REPLY_INLINE_MAX_BYTES, MAX_REPLY_INLINE_MAX_BYTES, DEFAULT_REPLY_INLINE_MAX_BYTES);
                return DEFAULT_REPLY_INLINE_MAX_BYTES;
            }
            return parsed;
        } catch (NumberFormatException failure) {
            LOG.warn("Invalid integer system_config group={} key={} value={}, using default={}",
                    GROUP_BOT_REPLY, KEY_REPLY_INLINE_MAX_BYTES, raw, DEFAULT_REPLY_INLINE_MAX_BYTES);
            return DEFAULT_REPLY_INLINE_MAX_BYTES;
        }
    }

    private Map<String, String> loadFromDb(String group) {
        var rows = db.queryForList("""
                SELECT config_key, config_value
                FROM system_config
                WHERE config_group = ?
                """, group);
        Map<String, String> values = new LinkedHashMap<>(rows.size());
        for (var row : rows) {
            Object k = row.get("config_key");
            Object v = row.get("config_value");
            if (k != null && v != null) {
                values.put(k.toString(), v.toString());
            }
        }
        return Collections.unmodifiableMap(values);
    }

    private String encode(Map<String, String> values) {
        try {
            return json.writeValueAsString(values);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot encode system_config cache", failure);
        }
    }

    private Map<String, String> decode(String raw) {
        try {
            JsonNode tree = json.readTree(raw);
            if (!tree.isObject()) {
                throw new IllegalArgumentException("Expected JSON object");
            }
            Map<String, String> values = new LinkedHashMap<>(tree.size());
            Iterator<Map.Entry<String, JsonNode>> fields = tree.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getValue().isTextual()) {
                    values.put(entry.getKey(), entry.getValue().textValue());
                }
            }
            return Collections.unmodifiableMap(values);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot decode system_config cache", failure);
        }
    }
}
