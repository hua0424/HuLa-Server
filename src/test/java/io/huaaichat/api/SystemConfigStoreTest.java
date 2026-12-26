package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SystemConfigStoreTest {
    private final ObjectMapper json = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @Test
    void readsDbCachesForFiveMinutesAndHitsRedisOnSubsequentReads() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        Map<String, String> kv = new ConcurrentHashMap<>();
        Map<String, Duration> ttls = new ConcurrentHashMap<>();
        when(values.get(anyString())).thenAnswer(inv -> kv.get(inv.getArgument(0)));
        doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            ttls.put(inv.getArgument(0), inv.getArgument(2));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));

        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_GROUP_TEMPLATE, "config_value", "GROUP {{currentMessage}}"),
                Map.of("config_key", SystemConfigStore.KEY_DIRECT_TEMPLATE, "config_value", "DIRECT {{currentMessage}}"),
                Map.of("config_key", SystemConfigStore.KEY_MAX_CHARS, "config_value", "32768")
        ));

        var store = new SystemConfigStore(db, redis, json);

        assertThat(store.promptTemplate(true)).isEqualTo("GROUP {{currentMessage}}");
        assertThat(store.promptTemplate(false)).isEqualTo("DIRECT {{currentMessage}}");
        assertThat(store.maxContextChars()).isEqualTo(32768);

        // Only 1 DB query across all 3 reads; cached under aichat:v2:config:group:bot_context for 5 minutes.
        verify(db, times(1)).queryForList(contains("FROM system_config"), eq("bot_context"));
        assertThat(kv).containsKey("aichat:v2:config:group:bot_context");
        assertThat(ttls.get("aichat:v2:config:group:bot_context")).isEqualTo(Duration.ofMinutes(5));
    }

    @SuppressWarnings("unchecked")
    @Test
    void degradesGracefullyToDbWhenRedisReadOrWriteFails() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("read down"));
        doThrow(new RedisConnectionFailureException("write down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));

        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_GROUP_TEMPLATE, "config_value", "GROUP_FROM_DB"),
                Map.of("config_key", SystemConfigStore.KEY_MAX_CHARS, "config_value", "65536")
        ));

        var store = new SystemConfigStore(db, redis, json);
        assertThat(store.promptTemplate(true)).isEqualTo("GROUP_FROM_DB");
        assertThat(store.maxContextChars()).isEqualTo(65536);
        verify(db, times(2)).queryForList(contains("FROM system_config"), eq("bot_context"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void missingOrBlankTemplateThrowsExplicitlyAndMaxCharsFallsBackTo65536() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn(null);

        // Missing direct template, blank group template, invalid max_chars.
        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_GROUP_TEMPLATE, "config_value", "   "),
                Map.of("config_key", SystemConfigStore.KEY_MAX_CHARS, "config_value", "not-a-number")
        ));

        var store = new SystemConfigStore(db, redis, json);
        assertThatThrownBy(() -> store.promptTemplate(true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SystemConfigStore.KEY_GROUP_TEMPLATE);
        assertThatThrownBy(() -> store.promptTemplate(false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SystemConfigStore.KEY_DIRECT_TEMPLATE);
        assertThat(store.maxContextChars()).isEqualTo(65536);

        // Zero / negative max_chars also fall back to 65536; missing key also falls back to 65536.
        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_MAX_CHARS, "config_value", "0")
        ));
        assertThat(store.maxContextChars()).isEqualTo(65536);

        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_MAX_CHARS, "config_value", "-100")
        ));
        assertThat(store.maxContextChars()).isEqualTo(65536);

        when(db.queryForList(contains("FROM system_config"), eq("bot_context"))).thenReturn(List.of());
        assertThat(store.maxContextChars()).isEqualTo(65536);
    }

    @SuppressWarnings("unchecked")
    @Test
    void replyInlineMaxBytesCachesInBotReplyGroupEnforcesBoundsAndFallsBackTo65536() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        Map<String, String> kv = new ConcurrentHashMap<>();
        Map<String, Duration> ttls = new ConcurrentHashMap<>();
        when(values.get(anyString())).thenAnswer(inv -> kv.get(inv.getArgument(0)));
        doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            ttls.put(inv.getArgument(0), inv.getArgument(2));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));

        when(db.queryForList(contains("FROM system_config"), eq("bot_reply"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_REPLY_INLINE_MAX_BYTES, "config_value", "512")
        ));

        var store = new SystemConfigStore(db, redis, json);
        assertThat(store.replyInlineMaxBytes()).isEqualTo(512);
        assertThat(store.replyInlineMaxBytes()).isEqualTo(512);
        verify(db, times(1)).queryForList(contains("FROM system_config"), eq("bot_reply"));
        assertThat(kv).containsKey("aichat:v2:config:group:bot_reply");
        assertThat(ttls.get("aichat:v2:config:group:bot_reply")).isEqualTo(Duration.ofMinutes(5));

        // Cache invalidation via Redis DEL immediately picks up updated DB value without restart.
        kv.remove("aichat:v2:config:group:bot_reply");
        when(db.queryForList(contains("FROM system_config"), eq("bot_reply"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_REPLY_INLINE_MAX_BYTES, "config_value", "256")
        ));
        assertThat(store.replyInlineMaxBytes()).isEqualTo(256);

        kv.clear();
        when(db.queryForList(contains("FROM system_config"), eq("bot_reply"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_REPLY_INLINE_MAX_BYTES, "config_value", " 262144 ")
        ));
        assertThat(store.replyInlineMaxBytes()).isEqualTo(262_144);

        // Out-of-range and invalid values all fall back to 65536.
        for (String bad : List.of("255", "262145", "0", "-512", "abc", "999999999999", "   ")) {
            kv.clear();
            when(db.queryForList(contains("FROM system_config"), eq("bot_reply"))).thenReturn(List.of(
                    Map.of("config_key", SystemConfigStore.KEY_REPLY_INLINE_MAX_BYTES, "config_value", bad)
            ));
            assertThat(store.replyInlineMaxBytes()).as("value=%s", bad).isEqualTo(65_536);
        }

        // Missing row falls back to 65536.
        kv.clear();
        when(db.queryForList(contains("FROM system_config"), eq("bot_reply"))).thenReturn(List.of());
        assertThat(store.replyInlineMaxBytes()).isEqualTo(65_536);
    }

    @Test
    void flywayV7MigrationSeedsSingleBotReplyRowWithoutDdl() throws Exception {
        try (var stream = getClass().getClassLoader()
                .getResourceAsStream("db/migration/V7__bot_reply_inline_max_bytes.sql")) {
            assertThat(stream).isNotNull();
            String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(sql)
                    .contains("INSERT INTO `system_config`")
                    .contains("'bot.reply.inline_max_bytes'")
                    .contains("'bot_reply'")
                    .contains("'65536'")
                    .doesNotContainIgnoringCase("ALTER TABLE")
                    .doesNotContainIgnoringCase("CREATE TABLE");
        }
    }
}
