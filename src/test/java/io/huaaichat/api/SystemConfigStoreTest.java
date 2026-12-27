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

    @SuppressWarnings("unchecked")
    @Test
    void botChainLimitsReadsSingleGroupCacheEnforcesBoundsAndFallsBackToDefaults() {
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

        when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_HOPS, "config_value", "1"),
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_TASKS, "config_value", "200"),
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_WINDOW_SECONDS, "config_value", "60")
        ));

        var store = new SystemConfigStore(db, redis, json);
        var first = store.botChainLimits();
        var second = store.botChainLimits();
        assertThat(first).isEqualTo(new SystemConfigStore.BotChainLimits(1, 200, 60));
        assertThat(second).isEqualTo(first);
        // Single group cache read across all 3 parameters + cache hit on second call.
        verify(db, times(1)).queryForList(contains("FROM system_config"), eq("bot_chain"));
        assertThat(kv).containsKey("aichat:v2:config:group:bot_chain");
        assertThat(ttls.get("aichat:v2:config:group:bot_chain")).isEqualTo(Duration.ofMinutes(5));

        // Upper/lower exact boundaries.
        kv.clear();
        when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of(
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_HOPS, "config_value", " 50 "),
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_TASKS, "config_value", "1"),
                Map.of("config_key", SystemConfigStore.KEY_CHAIN_WINDOW_SECONDS, "config_value", "86400")
        ));
        assertThat(store.botChainLimits()).isEqualTo(new SystemConfigStore.BotChainLimits(50, 1, 86400));

        // Out-of-range and invalid values independently fall back to 5 / 10 / 1800.
        for (String badHops : List.of("0", "-1", "51", "abc", "   ", "999999999999")) {
            kv.clear();
            when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of(
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_HOPS, "config_value", badHops),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_TASKS, "config_value", "12"),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_WINDOW_SECONDS, "config_value", "300")
            ));
            assertThat(store.botChainLimits()).as("badHops=%s", badHops)
                    .isEqualTo(new SystemConfigStore.BotChainLimits(5, 12, 300));
        }

        for (String badTasks : List.of("0", "-5", "201", "xyz", "")) {
            kv.clear();
            when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of(
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_HOPS, "config_value", "3"),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_TASKS, "config_value", badTasks),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_WINDOW_SECONDS, "config_value", "300")
            ));
            assertThat(store.botChainLimits()).as("badTasks=%s", badTasks)
                    .isEqualTo(new SystemConfigStore.BotChainLimits(3, 10, 300));
        }

        for (String badWindow : List.of("59", "0", "-60", "86401", "nan")) {
            kv.clear();
            when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of(
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_HOPS, "config_value", "3"),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_MAX_TASKS, "config_value", "8"),
                    Map.of("config_key", SystemConfigStore.KEY_CHAIN_WINDOW_SECONDS, "config_value", badWindow)
            ));
            assertThat(store.botChainLimits()).as("badWindow=%s", badWindow)
                    .isEqualTo(new SystemConfigStore.BotChainLimits(3, 8, 1800));
        }

        // Missing rows fall back to 5 / 10 / 1800.
        kv.clear();
        when(db.queryForList(contains("FROM system_config"), eq("bot_chain"))).thenReturn(List.of());
        assertThat(store.botChainLimits()).isEqualTo(new SystemConfigStore.BotChainLimits(5, 10, 1800));
    }

    @Test
    void flywayV8MigrationMatchesFrozenSchemaWithoutNewTableOrBackfill() throws Exception {
        try (var stream = getClass().getClassLoader()
                .getResourceAsStream("db/migration/V8__bot_to_bot_chain_guard.sql")) {
            assertThat(stream).isNotNull();
            String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(sql)
                    .contains("ALTER TABLE `bot_task`")
                    .contains("ADD COLUMN `chain_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL")
                    .contains("ADD COLUMN `root_trigger_user_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL")
                    .contains("ADD COLUMN `source_run_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL")
                    .contains("ADD COLUMN `hop_count` INT UNSIGNED NOT NULL DEFAULT 0")
                    .contains("ADD UNIQUE KEY `uk_task_source_run_target` (`source_run_id`, `target_bot_id`)")
                    .contains("ADD KEY `idx_task_chain_created` (`chain_id`, `created_at`, `source_run_id`, `hop_count`)")
                    .contains("'bot.chain.max_hops'")
                    .contains("'bot.chain.max_tasks'")
                    .contains("'bot.chain.window_seconds'")
                    .contains("'bot_chain'")
                    .doesNotContainIgnoringCase("CREATE TABLE")
                    .doesNotContainIgnoringCase("UPDATE `bot_task`")
                    .doesNotContainIgnoringCase("chat_message");
        }
    }
}
