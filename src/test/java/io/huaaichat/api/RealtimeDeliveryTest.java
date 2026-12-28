package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.WsConnectionHub;
import io.netty.channel.embedded.EmbeddedChannel;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RealtimeDeliveryTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ObjectMapper json = new ObjectMapper();
    private final Outbox outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");

    @SuppressWarnings("unchecked")
    @Test
    void routesOnlyTheFirstRedemptionOfATicket() {
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        var auth = mock(HumanSession.class);
        when(auth.authorizeWs("u_1", "s_1", null)).thenReturn(
                ChatApi.fields("valid", true, "userId", "u_1", "sessionId", "s_1", "clientType", "WINDOWS"));
        String ticket = "opaque-test-value";
        when(values.getAndDelete("aichat:v2:wsticket:" + ticket)).thenReturn("""
                {"actorId":"u_1","actorType":"HUMAN","sessionId":"s_1","channel":"chat"}
                """, (String) null);
        var hub = new WsConnectionHub(redis, json, "a", "shared", true);
        var callback = new InProcessCoreWsCallbackAdapter(auth, null, null, json);
        var channel = new EmbeddedChannel();
        var connected = hub.authenticate(ticket, null, channel, "chat", callback);
        assertThat(connected).isNotNull();
        assertThat(hub.authenticate(ticket, null, channel, "chat", callback)).isNull();
        verify(values).set(eq("aichat:v2:conn:u_1:" + connected.epoch()), anyString(), eq(Duration.ofSeconds(90)));
        hub.remove(connected);
        channel.finishAndReleaseAll();
    }

    @Test
    void expiredLeaseIsClaimedWithoutHoldingTransactionDuringBrokerAck() throws Exception {
        var relay = new OutboxRelayJob(db, mock(RealtimeRouter.class), outbox, "namesrv:9876", "events", "group", "b");
        var producer = mock(DefaultMQProducer.class);
        ReflectionTestUtils.setField(relay, "producer", producer);
        when(db.queryForList(contains("status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3)"), eq(Long.class), anyInt()))
                .thenReturn(List.of());
        when(db.queryForList(contains("status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)"), eq(Long.class), anyInt()))
                .thenReturn(List.of(42L));
        when(db.update(contains("status='CLAIMED',claim_token=?"), any(Object[].class))).thenReturn(1);
        when(db.queryForList(contains("payload_json"), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", 42L, "event_id", "ev_1", "topic", "events", "tag", "rooms.changed",
                "payload_json", "{}", "retry_count", 0)));
        var ack = new SendResult(SendStatus.SEND_OK, "mq-1", "offset-1", new MessageQueue("events", "test", 0), 0);
        when(producer.send(any(Message.class), eq(3000L))).thenReturn(ack);

        assertThat(relay.relay()).isTrue();

        var ordered = inOrder(db, producer);
        var claimArgs = org.mockito.ArgumentCaptor.forClass(Object[].class);
        ordered.verify(db).update(contains("status='CLAIMED',claim_token=?"), claimArgs.capture());
        String claimToken = (String) claimArgs.getValue()[0];
        assertThat(claimArgs.getValue()[1]).isEqualTo(42L);
        ordered.verify(producer).send(argThat((Message message) -> message.getKeys().equals("ev_1")), eq(3000L));
        ordered.verify(db).update(contains("status='PUBLISHED',payload_json=NULL"), eq(42L), eq(claimToken));
    }
}
