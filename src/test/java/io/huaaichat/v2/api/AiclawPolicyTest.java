package io.huaaichat.v2.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiclawPolicyTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(AiclawPolicy.class);

    @Test void defaultsToDirectOnly() throws IOException {
        assertEquals("${AICHAT_AICLAW_MODE:DIRECT_ONLY}",
                PropertiesLoaderUtils.loadAllProperties("application.properties").getProperty("aichat.aiclaw.mode"));
    }

    @ParameterizedTest @EnumSource(AiclawMode.class)
    void acceptsConfiguredMode(AiclawMode mode) {
        context.withPropertyValues("aichat.aiclaw.mode=" + mode)
                .run(app -> assertEquals(mode, app.getBean(AiclawPolicy.class).mode()));
    }

    @Test void unknownModeFailsAtStartup() {
        context.withPropertyValues("aichat.aiclaw.mode=UNKNOWN")
                .run(app -> assertThat(app).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test void redisOutageIsNotAMiss() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("unavailable"));
        var receipts = new SendReceipts(redis, null, 86400);
        var error = assertThrows(ChatApi.Problem.class, () -> receipts.probe("actor", "id", "digest"));
        assertEquals(503, error.status);
        assertEquals("MESSAGE_CACHE_UNAVAILABLE", error.getMessage());
    }
}
