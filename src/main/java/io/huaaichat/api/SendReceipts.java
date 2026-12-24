package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.huaaichat.api.ChatApi.*;

@Component
@ConditionalOnRole(AichatRole.CORE)
class SendReceipts {
    private static final RedisScript<String> CLAIM = RedisScript.of("""
            if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', 30000) then return ARGV[1] end
            return redis.call('GET', KEYS[1])
            """, String.class);
    private static final RedisScript<Long> FINISH = RedisScript.of("""
            local prior = redis.call('GET', KEYS[1])
            if not prior then return 0 end
            local item = cjson.decode(prior)
            if item.state ~= 'PENDING' or item.ownerToken ~= ARGV[1] then return 0 end
            if #ARGV == 1 then return redis.call('DEL', KEYS[1]) end
            redis.call('SET', KEYS[1], ARGV[2], 'PXAT', ARGV[3])
            return 1
            """, Long.class);

    record Claim(String key, String owner, String digest, JsonNode receipt) {}

    private final StringRedisTemplate redis;
    private final Outbox codec;
    private final int seconds;

    SendReceipts(StringRedisTemplate redis, Outbox codec, @Value("${aichat.chat.receipt-seconds:86400}") int seconds) {
        this.redis = redis;
        this.codec = codec;
        if (seconds < 1 || seconds > 86400) throw new IllegalArgumentException("Invalid receipt TTL");
        this.seconds = seconds;
    }

    Claim probe(String actor, String client, String digest) {
        return lookup(actor, client, digest, null);
    }

    Claim acquire(String actor, String client, String digest) {
        return lookup(actor, client, digest, id(""));
    }

    private Claim lookup(String actor, String client, String digest, String owner) {
        String key = "aichat:v2:send:" + actor + ":" + client;
        String pending = owner == null ? null
                : codec.encode(fields("state", "PENDING", "ownerToken", owner, "digest", digest));
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
        do {
            String raw = MessageWindow.cached(() -> owner == null
                    ? redis.opsForValue().get(key) : redis.execute(CLAIM, List.of(key), pending));
            if (owner == null && raw == null) return new Claim(key, null, digest, null);
            var item = codec.parse(raw);
            if ("COMMITTED".equals(item.path("state").asText())) {
                if (!digest.equals(item.path("digest").asText())) throw problem(409, "SEND_KEY_CONFLICT");
                return new Claim(key, null, digest, item);
            }
            if (owner != null && owner.equals(item.path("ownerToken").asText())) {
                var claim = new Claim(key, owner, digest, null);
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            if (status != STATUS_ROLLED_BACK) return;
                            try {
                                release(claim);
                            } catch (Problem unavailable) {
                                org.slf4j.LoggerFactory.getLogger(SendReceipts.class)
                                        .warn("chat.claim_release deferred to TTL");
                            }
                        }
                    });
                }
                return claim;
            }
            try {
                Thread.sleep(15);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        } while (System.nanoTime() < until);
        throw problem(503, "SEND_IN_PROGRESS");
    }

    void onCommit(Claim claim, String room, String epoch, String messageId, String seq, String committedAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) {
                String value = MessageWindow.cached(() -> redis.opsForValue().get(claim.key));
                if (value == null || !claim.owner.equals(codec.parse(value).path("ownerToken").asText())) {
                    throw problem(503, "SEND_IN_PROGRESS");
                }
            }
            @Override public void afterCommit() {
                try {
                    complete(claim, room, epoch, messageId, seq, committedAt);
                } catch (RuntimeException failure) {
                    // SQL has committed. Let the window synchronization publish the accepted message.
                    org.slf4j.LoggerFactory.getLogger(SendReceipts.class).warn(
                            "chat.receipt_upgrade_unconfirmed roomId={} messageId={} seq={} error={}",
                            hash(room).substring(0, 12), hash(messageId).substring(0, 12), seq,
                            failure instanceof Problem ? "MESSAGE_CACHE_UNAVAILABLE" : failure.getClass().getSimpleName());
                }
            }
        });
    }

    void deleteKey(Claim claim) {
        try {
            redis.delete(claim.key);
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(SendReceipts.class)
                    .warn("chat.claim_delete deferred to TTL error={}", unavailable.getClass().getSimpleName());
        }
    }

    void release(Claim claim) {
        MessageWindow.cached(() -> redis.execute(FINISH, List.of(claim.key), claim.owner));
    }

    void complete(Claim claim, String room, String epoch, String messageId, String seq, String committedAt) {
        String receipt = codec.encode(fields("state", "COMMITTED", "digest", claim.digest, "roomId", room,
                "memberEpoch", epoch, "messageId", messageId, "seq", seq, "committedAt", committedAt));
        Long updated = MessageWindow.cached(() -> redis.execute(FINISH, List.of(claim.key), claim.owner,
                receipt, Long.toString(Instant.parse(committedAt).plusSeconds(seconds).toEpochMilli())));
        if (!Long.valueOf(1).equals(updated)) throw problem(503, "MESSAGE_CACHE_UNAVAILABLE");
    }
}
