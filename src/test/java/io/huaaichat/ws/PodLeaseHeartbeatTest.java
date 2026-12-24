package io.huaaichat.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PodLeaseHeartbeatTest {
    @SuppressWarnings("unchecked")
    @Test
    void registersRenewsStopsOnDrainWithoutDeletingAndDeletesAfterDrainWithoutMq() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.delete("aichat:v2:pod:pod-a")).thenReturn(true);

        var writes = new AtomicInteger();
        var renewedLatch = new CountDownLatch(3);
        doAnswer(invocation -> {
            writes.incrementAndGet();
            renewedLatch.countDown();
            return null;
        }).when(values).set(eq("aichat:v2:pod:pod-a"), eq("{\"endpoint\":\"http://replica-a:8080\"}"), eq(Duration.ofSeconds(30)));

        var heartbeat = new PodLeaseHeartbeat(redis, new ObjectMapper(), "pod-a", "http://replica-a:8080", 25L);
        try {
            assertThat(heartbeat.isRenewing()).isFalse();
            assertThat(writes.get()).isZero();

            heartbeat.start();
            assertThat(heartbeat.isRenewing()).isTrue();
            assertThat(writes.get()).isGreaterThanOrEqualTo(1);
            assertThat(renewedLatch.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(writes.get()).isGreaterThanOrEqualTo(3);

            // Entering draining=true stops renewal immediately and must NOT delete the pod key.
            heartbeat.stopRenewal();
            assertThat(heartbeat.isRenewing()).isFalse();
            verify(redis, never()).delete(anyString());

            int writesAfterStop = writes.get();
            Thread.sleep(120L);
            assertThat(writes.get()).isEqualTo(writesAfterStop);
            verify(redis, never()).delete(anyString());

            // Explicit DEL only after drain completes.
            heartbeat.deleteLease();
            verify(redis, times(1)).delete("aichat:v2:pod:pod-a");
            assertThat(writes.get()).isEqualTo(writesAfterStop);
        } finally {
            heartbeat.stopRenewal();
        }
    }
}
