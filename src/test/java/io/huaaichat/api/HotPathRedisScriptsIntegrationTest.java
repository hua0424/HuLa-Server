package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigInteger;
import java.time.Duration;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.ChatApi.id;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Real-Redis verification of Issue #632 Lua scripts and pipelines:
 * - RoomSequence.NEXT_SEQ atomic EXISTS+INCR Lua
 * - redis/read-room-summary.lua (first-message unread, self exclusion, limit=10, >2^53 seq precision)
 * - ChatRoutes.onlineBatch 2-RTT pipeline + stale uconns cleanup
 * - BotTasks.RENEW_RUN_HB Lua script + pipelined batchHeartbeats
 */
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
class HotPathRedisScriptsIntegrationTest {
    private static final LettuceConnectionFactory factory = new LettuceConnectionFactory(
            "127.0.0.1", Integer.parseInt(System.getenv("V2_DISPOSABLE_REDIS_PORT")));

    private final ObjectMapper json = new ObjectMapper();
    private final StringRedisTemplate redis = new StringRedisTemplate(factory);

    @BeforeAll
    static void start() {
        factory.afterPropertiesSet();
    }

    @AfterAll
    static void stop() {
        factory.destroy();
    }

    @Test
    void realRedisRoomSequenceNextSeqAtomicLuaNeverReturnsOneAfterKeyEviction() {
        String room = id("r_seq_");
        String seqKey = RoomSequence.key(room);
        try {
            var db = mock(JdbcTemplate.class);
            when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq(room), eq(room)))
                    .thenReturn(BigInteger.valueOf(500));
            var seq = new RoomSequence(redis, db);

            // Missing key -> Lua returns -1 -> DB fallback 500 + 1000 = 1500 -> returns 1501.
            assertThat(seq.nextSeq(room)).isEqualTo(BigInteger.valueOf(1501));
            assertThat(seq.nextSeq(room)).isEqualTo(BigInteger.valueOf(1502));
            verify(db, times(1)).queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq(room), eq(room));

            // Wipe key in real Redis -> MUST jump again rather than creating seq=1.
            redis.delete(seqKey);
            when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq(room), eq(room)))
                    .thenReturn(BigInteger.valueOf(1502));
            assertThat(seq.nextSeq(room)).isEqualTo(BigInteger.valueOf(2503));

            // Precision above 2^53 (9007199254740992): Lua GET string avoids IEEE-754 float64 truncation!
            redis.delete(seqKey);
            BigInteger high = new BigInteger("9007199254740992");
            when(db.queryForObject(contains("SELECT GREATEST"), eq(BigInteger.class), eq(room), eq(room)))
                    .thenReturn(high);
            assertThat(seq.nextSeq(room)).isEqualTo(new BigInteger("9007199254741993"));
            assertThat(seq.nextSeq(room)).isEqualTo(new BigInteger("9007199254741994"));
        } finally {
            redis.delete(seqKey);
        }
    }

    @Test
    void realRedisReadRoomSummaryLuaVerifiesFirstMessageUnreadSelfExclusionCapAndBigIntPrecision() throws Exception {
        String rOtherNewest = id("r_sum_a_");
        String rSelfNewest = id("r_sum_b_");
        String rBigInt = id("r_sum_big_");
        String rCap = id("r_sum_cap_");
        List<String> keysToClean = new ArrayList<>();
        try {
            var outbox = new Outbox(mock(JdbcTemplate.class), json, mock(ApplicationEventPublisher.class), "events");
            var window = new MessageWindow(redis, outbox,
                    new StaticListableBeanFactory().getBeanProvider(OutboxRelayJob.class),
                    1800, 128, 64);

            // Room A: newest message (seq=5) is from u_other (> readSeq=3) -> preview=m_5 AND unread counts m_5 + m_4 (excludes m_3 <= readSeq).
            putWindowMsg(rOtherNewest, BigInteger.valueOf(3), "m_3", "u_other", keysToClean);
            putWindowMsg(rOtherNewest, BigInteger.valueOf(4), "m_4", "u_other", keysToClean);
            putWindowMsg(rOtherNewest, BigInteger.valueOf(5), "m_5", "u_other", keysToClean);

            // Room B: newest (seq=10) is from u_self -> preview=m_10, NOT counted; seq=9 from u_other counted; seq=8 from u_self skipped; seq=7 from u_other counted (readSeq=6).
            putWindowMsg(rSelfNewest, BigInteger.valueOf(7), "m_7", "u_other", keysToClean);
            putWindowMsg(rSelfNewest, BigInteger.valueOf(8), "m_8", "u_self", keysToClean);
            putWindowMsg(rSelfNewest, BigInteger.valueOf(9), "m_9", "u_other", keysToClean);
            putWindowMsg(rSelfNewest, BigInteger.valueOf(10), "m_10", "u_self", keysToClean);

            // Room BigInt: seq > 2^53 (9007199254740992 vs 9007199254740993 vs 9007199254740994)
            // IEEE-754 double cannot distinguish 9007199254740992 and 9007199254740993! Lua string gt() MUST!
            BigInteger base = new BigInteger("9007199254740992");
            BigInteger basePlus1 = new BigInteger("9007199254740993");
            BigInteger basePlus2 = new BigInteger("9007199254740994");
            putWindowMsg(rBigInt, base, "m_big0", "u_other", keysToClean);
            putWindowMsg(rBigInt, basePlus1, "m_big1", "u_other", keysToClean);
            putWindowMsg(rBigInt, basePlus2, "m_big2", "u_other", keysToClean);

            // Room Cap: 12 unread messages from u_other -> capped by limit=10.
            for (int i = 1; i <= 12; i++) {
                putWindowMsg(rCap, BigInteger.valueOf(i), "m_cap_" + i, "u_other", keysToClean);
            }

            var summaries = window.readSummaries("u_self", List.of(
                    new MessageWindow.SummaryRange(rOtherNewest, BigInteger.ZERO, BigInteger.valueOf(5), BigInteger.valueOf(3), 10),
                    new MessageWindow.SummaryRange(rSelfNewest, BigInteger.ZERO, BigInteger.valueOf(10), BigInteger.valueOf(6), 10),
                    new MessageWindow.SummaryRange(rBigInt, BigInteger.ZERO, basePlus2, base, 10),
                    new MessageWindow.SummaryRange(rCap, BigInteger.ZERO, BigInteger.valueOf(12), BigInteger.ZERO, 10)));

            assertThat(summaries.get(rOtherNewest).previewMessage().path("messageId").asText()).isEqualTo("m_5");
            assertThat(summaries.get(rOtherNewest).visibleUnreadCount()).isEqualTo(2L);

            assertThat(summaries.get(rSelfNewest).previewMessage().path("messageId").asText()).isEqualTo("m_10");
            assertThat(summaries.get(rSelfNewest).visibleUnreadCount()).isEqualTo(2L);

            assertThat(summaries.get(rBigInt).previewMessage().path("messageId").asText()).isEqualTo("m_big2");
            assertThat(summaries.get(rBigInt).visibleUnreadCount()).isEqualTo(2L);

            assertThat(summaries.get(rCap).previewMessage().path("messageId").asText()).isEqualTo("m_cap_12");
            assertThat(summaries.get(rCap).visibleUnreadCount()).isEqualTo(10L);
        } finally {
            if (!keysToClean.isEmpty()) redis.delete(keysToClean);
        }
    }

    @Test
    void realRedisChatRoutesOnlineBatchResolvesLiveConnectionsAndPrunesStaleEpochs() {
        String u1 = id("u_ob_");
        String u2 = id("u_ob_");
        String u1Set = "aichat:v2:uconns:" + u1;
        String u2Set = "aichat:v2:uconns:" + u2;
        String u1LiveKey = "aichat:v2:conn:" + u1 + ":ce_live1";
        String u2LiveKey = "aichat:v2:conn:" + u2 + ":ce_live2";
        try {
            redis.opsForSet().add(u1Set, "ce_live1", "ce_stale1");
            redis.opsForSet().add(u2Set, "ce_live2", "ce_stale2");
            redis.opsForValue().set(u1LiveKey, "{\"sessionId\":\"s1\",\"podUid\":\"gw-1\"}", Duration.ofSeconds(60));
            redis.opsForValue().set(u2LiveKey, "{\"sessionId\":\"s2\",\"podUid\":\"gw-2\"}", Duration.ofSeconds(60));

            var routes = new ChatRoutes(redis, json, AichatRole.CORE, mock(HumanSession.class),
                    "core-1", "secret", "", 2500L);
            var batch = routes.onlineBatch(List.of(u1, u2, "u_offline"));

            assertThat(batch).containsOnlyKeys(u1, u2);
            assertThat(batch.get(u1)).containsOnlyKeys("ce_live1");
            assertThat(batch.get(u2)).containsOnlyKeys("ce_live2");
            assertThat(redis.opsForSet().members(u1Set)).containsExactly("ce_live1");
            assertThat(redis.opsForSet().members(u2Set)).containsExactly("ce_live2");
        } finally {
            redis.delete(List.of(u1Set, u2Set, u1LiveKey, u2LiveKey));
        }
    }

    @Test
    void realRedisBotTasksRenewRunHbLuaWritesHashFieldsAndTtl() {
        String runId = id("run_hb_");
        String key = "aichat:v2:runhb:" + runId;
        try {
            redis.execute(BotTasks.RENEW_RUN_HB, List.of(key), "RUNNING", "2026-12-27T12:00:00.000Z", "7");
            assertThat(redis.opsForHash().get(key, "state")).isEqualTo("RUNNING");
            assertThat(redis.opsForHash().get(key, "lastHeartbeatAt")).isEqualTo("2026-12-27T12:00:00.000Z");
            assertThat(redis.opsForHash().get(key, "progressSeq")).isEqualTo("7");
            assertThat(redis.getExpire(key)).isGreaterThan(0L).isLessThanOrEqualTo(86_400L);
        } finally {
            redis.delete(key);
        }
    }

    private void putWindowMsg(String room, BigInteger seq, String messageId, String senderId, List<String> cleanup) throws Exception {
        String indexKey = "aichat:v2:recent:" + room;
        String msgKey = "aichat:v2:msg:" + room + ":" + seq;
        String member = String.format("%020d", seq);
        String payload = json.writeValueAsString(fields(
                "roomId", room,
                "messageId", messageId,
                "seq", seq.toString(),
                "senderId", senderId,
                "senderType", "HUMAN",
                "kind", "TEXT",
                "body", fields("text", "msg " + messageId)));
        redis.opsForValue().set(msgKey, payload, Duration.ofMinutes(5));
        redis.opsForZSet().add(indexKey, member, 0.0);
        cleanup.add(indexKey);
        cleanup.add(msgKey);
    }
}
