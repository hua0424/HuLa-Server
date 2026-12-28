package io.huaaichat.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnRole(AichatRole.GATEWAY)
public class PodLeaseHeartbeat {
    private static final Logger LOG = LoggerFactory.getLogger(PodLeaseHeartbeat.class);
    static final String KEY_PREFIX = WsRedisKeys.POD_PREFIX;
    static final Duration LEASE_TTL = Duration.ofSeconds(30);
    static final long DEFAULT_RENEW_INTERVAL_MS = 10_000L;

    private final StringRedisTemplate redis;
    private final String pod;
    private final String podKey;
    private final String payload;
    private final long renewIntervalMs;
    private ScheduledExecutorService scheduler;
    private volatile boolean draining;
    private volatile boolean renewing;

    @Autowired
    public PodLeaseHeartbeat(StringRedisTemplate redis, ObjectMapper json,
                             @Value("${aichat.instance.id}") String pod,
                             @Value("${aichat.internal.endpoint:http://127.0.0.1:8080}") String endpoint) {
        this(redis, json, pod, endpoint, DEFAULT_RENEW_INTERVAL_MS);
    }

    PodLeaseHeartbeat(StringRedisTemplate redis, ObjectMapper json, String pod, String endpoint, long renewIntervalMs) {
        this.redis = redis;
        this.pod = pod;
        this.podKey = KEY_PREFIX + pod;
        this.payload = encodeEndpoint(json, endpoint);
        this.renewIntervalMs = Math.max(1L, renewIntervalMs);
    }

    private static String encodeEndpoint(ObjectMapper json, String endpoint) {
        try {
            return json.writeValueAsString(Map.of("endpoint", endpoint));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode pod lease payload", failure);
        }
    }

    public String podKey() {
        return podKey;
    }

    public boolean isRenewing() {
        return renewing;
    }

    public synchronized void start() {
        if (renewing) return;
        draining = false;
        renewing = true;
        renewOnce();
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pod-lease-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::renewTick, renewIntervalMs, renewIntervalMs, TimeUnit.MILLISECONDS);
        LOG.info("Pod lease heartbeat started key={} podUid={} ttlSeconds={} intervalMs={}",
                podKey, pod, LEASE_TTL.toSeconds(), renewIntervalMs);
    }

    public synchronized void stopRenewal() {
        boolean wasActive = renewing || scheduler != null || !draining;
        draining = true;
        renewing = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (wasActive) {
            LOG.info("Pod lease renewal stopped key={} podUid={}", podKey, pod);
        }
    }

    public synchronized void deleteLease() {
        stopRenewal();
        try {
            Boolean deleted = redis.delete(podKey);
            LOG.info("Deleted pod lease key={} podUid={} deleted={}", podKey, pod, deleted);
        } catch (RuntimeException failure) {
            LOG.warn("Failed to delete pod lease key={} podUid={} error={}",
                    podKey, pod, failure.getClass().getSimpleName());
        }
    }

    private synchronized void renewTick() {
        if (draining || !renewing) return;
        renewOnce();
    }

    private void renewOnce() {
        try {
            redis.opsForValue().set(podKey, payload, LEASE_TTL);
        } catch (RuntimeException failure) {
            LOG.warn("Pod lease renewal failed key={} podUid={} error={}",
                    podKey, pod, failure.getClass().getSimpleName());
        }
    }
}
