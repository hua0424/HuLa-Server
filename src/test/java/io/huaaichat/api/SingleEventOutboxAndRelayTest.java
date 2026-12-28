package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Issue #632 Group 4: Single-event rooms.changed outbox fanout (regular, kick/leave extraRecipients,
 * dissolve recipients snapshot, legacy actorId compatibility) and OutboxRelayJob 30s throttled expiry + batch CAS.
 */
class SingleEventOutboxAndRelayTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void groupChangesRoomEventWritesSingleRoomLevelEventForRegularKickLeaveAndDissolve() {
        var db = mock(JdbcTemplate.class);
        var outbox = mock(Outbox.class);
        var changes = new GroupChanges(db, outbox);

        // 1. Regular group change -> 1 outbox event {roomId, frame} (zero room_member fanout query!).
        changes.roomEvent("r_grp", "GROUP_RENAMED", "2", (String) null);
        var regularCaptor = ArgumentCaptor.forClass(Map.class);
        verify(outbox, times(1)).append(eq("rooms.changed"), eq("r_grp"), regularCaptor.capture());
        assertThat(regularCaptor.getValue()).containsOnlyKeys("roomId", "frame");
        assertThat(regularCaptor.getValue().get("roomId")).isEqualTo("r_grp");
        verifyNoInteractions(db);

        // 2. Leave / kick / revoke -> 1 outbox event with extraRecipients: [departed].
        clearInvocations(outbox);
        changes.roomEvent("r_grp", "MEMBER_REMOVED", "3", "u_kicked");
        var kickCaptor = ArgumentCaptor.forClass(Map.class);
        verify(outbox, times(1)).append(eq("rooms.changed"), eq("r_grp"), kickCaptor.capture());
        assertThat(kickCaptor.getValue()).containsOnlyKeys("roomId", "extraRecipients", "frame");
        assertThat((List<String>) kickCaptor.getValue().get("extraRecipients")).containsExactly("u_kicked");

        // 3. Soft dissolve -> 1 outbox event with pre-dissolve recipients snapshot.
        clearInvocations(outbox);
        changes.roomEvent("r_grp", "ROOM_DISSOLVED", "4", List.of("u_owner", "u_admin", "u_member"));
        var dissolveCaptor = ArgumentCaptor.forClass(Map.class);
        verify(outbox, times(1)).append(eq("rooms.changed"), eq("r_grp"), dissolveCaptor.capture());
        assertThat(dissolveCaptor.getValue()).containsOnlyKeys("roomId", "recipients", "frame");
        assertThat((List<String>) dissolveCaptor.getValue().get("recipients"))
                .containsExactly("u_owner", "u_admin", "u_member");
    }

    @SuppressWarnings("unchecked")
    @Test
    void outboxRelayJobConsumesRoomsChangedAcrossRegularExtraRecipientsDissolveAndLegacyActorId() throws Exception {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var roomMembers = mock(RoomMembersCache.class);
        var relay = new OutboxRelayJob(db, routes, outbox, roomMembers, "namesrv:9876", "events", "group", "core-1");

        JsonNode frame = json.valueToTree(fields("reason", "GROUP_RENAMED", "roomId", "r_grp", "membershipVersion", "2"));

        // 1. Regular room-level event -> fans out to roomMembers.activeHumans via deliverBatch.
        when(roomMembers.activeHumans("r_grp")).thenReturn(List.of(
                new RoomMembersCache.Member("u_owner", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_member", "1", BigInteger.ZERO)));
        relay.consume("rooms.changed", json.valueToTree(fields(
                "eventId", "ev_1", "roomId", "r_grp", "deliverUntil", Long.MAX_VALUE, "frame", frame)));
        var actorsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(routes).deliverBatch(eq("ev_1"), actorsCaptor.capture(), isNull(), eq("rooms.changed"), eq(frame), anyMap());
        assertThat(actorsCaptor.getValue()).containsExactlyInAnyOrder("u_owner", "u_member");

        // 2. Kick/leave with extraRecipients -> deduplicated union with activeHumans guarantees departed user receives it!
        clearInvocations(routes);
        relay.consume("rooms.changed", json.valueToTree(fields(
                "eventId", "ev_2", "roomId", "r_grp", "deliverUntil", Long.MAX_VALUE,
                "extraRecipients", List.of("u_kicked", "u_owner"), "frame", frame)));
        verify(routes).deliverBatch(eq("ev_2"), actorsCaptor.capture(), isNull(), eq("rooms.changed"), eq(frame), anyMap());
        assertThat(actorsCaptor.getValue()).containsExactlyInAnyOrder("u_owner", "u_member", "u_kicked");

        // 3. Dissolve with recipients snapshot -> directly fans out to snapshot without calling activeHumans!
        clearInvocations(routes, roomMembers);
        relay.consume("rooms.changed", json.valueToTree(fields(
                "eventId", "ev_3", "roomId", "r_grp", "deliverUntil", Long.MAX_VALUE,
                "recipients", List.of("u_owner", "u_admin", "u_member"), "frame", frame)));
        verifyNoInteractions(roomMembers);
        verify(routes).deliverBatch(eq("ev_3"), actorsCaptor.capture(), isNull(), eq("rooms.changed"), eq(frame), anyMap());
        assertThat(actorsCaptor.getValue()).containsExactlyInAnyOrder("u_owner", "u_admin", "u_member");

        // 4. Legacy single-actor event (preferences / block) -> stays 100% compatible via routes.deliver!
        clearInvocations(routes);
        relay.consume("rooms.changed", json.valueToTree(fields(
                "eventId", "ev_4", "actorId", "u_pref", "deliverUntil", Long.MAX_VALUE, "frame", frame)));
        verify(routes).deliver(eq("ev_4"), eq("u_pref"), isNull(), eq("rooms.changed"), eq(frame), anyMap());
    }

    @Test
    void outboxRelayJobThrottlesExpiryTo30SecondsAndClaimsSmallBatchesWithPartialRetry() throws Exception {
        var db = mock(JdbcTemplate.class);
        var routes = mock(RealtimeRouter.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var relay = new OutboxRelayJob(db, routes, outbox, "namesrv:9876", "events", "group", "core-1");
        var producer = mock(DefaultMQProducer.class);
        ReflectionTestUtils.setField(relay, "producer", producer);

        AtomicLong nowMs = new AtomicLong(100_000L);
        relay.setClockMillis(nowMs::get);

        // First call at T=100s runs expiry; no pending rows.
        when(db.queryForList(contains("status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3)"), eq(Long.class), eq(OutboxRelayJob.RELAY_BATCH_SIZE)))
                .thenReturn(List.of());
        when(db.queryForList(contains("status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(3)"), eq(Long.class), eq(OutboxRelayJob.RELAY_BATCH_SIZE)))
                .thenReturn(List.of());
        assertThat(relay.relay()).isFalse();
        verify(db, times(1)).update(contains("error_code='DELIVERY_EXPIRED'"));

        // Second call at T=110s (+10s < 30s) skips expiry!
        nowMs.set(110_000L);
        assertThat(relay.relay()).isFalse();
        verify(db, times(1)).update(contains("error_code='DELIVERY_EXPIRED'"));

        // Third call at T=130s (+30s) runs expiry again, and claims a 2-row batch where row 101 succeeds and row 102 fails!
        nowMs.set(130_000L);
        when(db.queryForList(contains("status='PENDING' AND next_retry_at<=UTC_TIMESTAMP(3)"), eq(Long.class), eq(OutboxRelayJob.RELAY_BATCH_SIZE)))
                .thenReturn(List.of(101L, 102L));
        when(db.update(contains("status='CLAIMED',claim_token=?"), any(Object[].class))).thenReturn(2);
        when(db.queryForList(contains("WHERE id IN (?,?) AND claim_token=? AND status='CLAIMED'"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", 101L, "event_id", "ev_101", "topic", "events", "tag", "rooms.changed", "payload_json", "{}", "retry_count", 0),
                        Map.of("id", 102L, "event_id", "ev_102", "topic", "events", "tag", "rooms.changed", "payload_json", "{}", "retry_count", 1)));
        var ack = new SendResult(SendStatus.SEND_OK, "mq-1", "off-1", new MessageQueue("events", "b", 0), 0);
        when(producer.send(argThat((Message m) -> m != null && "ev_101".equals(m.getKeys())), eq(3000L))).thenReturn(ack);
        when(producer.send(argThat((Message m) -> m != null && "ev_102".equals(m.getKeys())), eq(3000L)))
                .thenThrow(new RuntimeException("broker timeout"));

        assertThat(relay.relay()).isTrue();
        verify(db, times(2)).update(contains("error_code='DELIVERY_EXPIRED'"));

        // Row 102 is scheduled for retry with exponential backoff; row 101 is batch-marked PUBLISHED.
        verify(db).update(contains("error_code='MQ_SEND_FAILED'"), eq(2), eq(102L), anyString());
        verify(db).update(contains("status='PUBLISHED',payload_json=NULL"), eq(101L), anyString());
    }
}
