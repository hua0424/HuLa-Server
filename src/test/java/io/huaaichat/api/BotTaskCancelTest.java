package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigInteger;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.ChatApi.hash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BotTaskCancelTest {
    private final ObjectMapper json = new ObjectMapper();

    private static Map<String, Object> taskRow(String state, long stateVersion, String runId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("delivery_id", "del_1");
        row.put("host_id", "h_1");
        row.put("room_id", "r_grp");
        row.put("room_type", "GROUP");
        row.put("message_id", "m_1");
        row.put("message_seq", BigInteger.ONE);
        row.put("trigger_user_id", "u_trigger");
        row.put("trigger_member_epoch", BigInteger.ONE);
        row.put("target_bot_id", "bot_1");
        row.put("target_member_epoch", BigInteger.ONE);
        row.put("run_id", runId);
        row.put("state", state);
        row.put("state_version", stateVersion);
        row.put("result_digest", null);
        row.put("accepted_at", null);
        return row;
    }

    @SuppressWarnings("unchecked")
    private Fixture newFixture() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var sets = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        var outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        var humans = mock(HumanSession.class);
        var hosts = mock(Hosts.class);
        var routes = spy(new ChatRoutes(redis, json, AichatRole.CORE, humans,
                "core-1", "secret", "", 2500L, true));
        doNothing().when(routes).dispatch(anyMap());
        var window = mock(MessageWindow.class);
        var roomMembers = mock(RoomMembersCache.class);
        var roomSequence = mock(RoomSequence.class);
        var tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window,
                new BotPolicy("ALL"), roomMembers, roomSequence, true);
        return new Fixture(db, redis, values, sets, outbox, humans, hosts, routes, roomMembers, tasks);
    }

    private record Fixture(JdbcTemplate db, StringRedisTemplate redis,
                           ValueOperations<String, String> values, SetOperations<String, String> sets,
                           Outbox outbox, HumanSession humans, Hosts hosts,
                           ChatRoutes routes, RoomMembersCache roomMembers, BotTasks tasks) {}

    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @CsvSource({
            "u_trigger, RUNNING, run_1, DONE",
            "u_bot_owner, RUNNING, run_1, DONE",
            "u_trigger, QUEUED, run_2, DONE",
            "u_bot_owner, UNKNOWN_AFTER_RESTART, run_3, DONE",
            "u_trigger, PENDING_HANDOVER, , "
    })
    void triggerOrBotOwnerCancelsInFlightTaskWithLeanResponseAndPostCommitRunCancel(
            String actorId, String initialState, String runId, String expectedStatus) {
        var f = newFixture();
        var initial = taskRow(initialState, 2L, runId);
        var updated = taskRow("CANCELLED", 3L, runId);
        updated.put("result_digest", hash("CANCELLED\n"));

        when(f.db.queryForList(contains("WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE"),
                eq("r_grp"), eq("m_1"), eq("bot_1"))).thenReturn(List.of(initial));
        when(f.db.queryForList(contains("SELECT * FROM bot WHERE bot_id=?"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_bot_owner", "host_id", "h_1", "enabled", 0)));
        when(f.db.queryForList(contains("SELECT * FROM bot_task WHERE delivery_id=?"), eq("del_1")))
                .thenReturn(List.of(updated));
        // Host reconnected with a brand-new connectionEpoch; expectedEpoch=null must still deliver run.cancel.
        when(f.values.get("aichat:v2:hconn:h_1"))
                .thenReturn("{\"routeVersion\":\"9\",\"connectionEpoch\":\"ce_reconnected\",\"podUid\":\"gw-2\"}");

        var req = new MockHttpServletRequest("POST", "/api/v2/rooms/r_grp/messages/m_1/bot-tasks/bot_1/cancel");
        when(f.humans.require(req)).thenReturn(new HumanSession.Session("s_1", actorId, "WINDOWS", Instant.MAX, Map.of()));

        TransactionSynchronizationManager.initSynchronization();
        Map<String, Object> response;
        try {
            response = f.tasks.cancelTask("r_grp", "m_1", "bot_1", req);
            // Before commit, run.cancel must NOT have been dispatched.
            verify(f.routes, never()).deliverHost(any(), any(), any(), eq("run.cancel"), any(), any());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // Strict 6-field lean response, identical for trigger user and non-trigger bot owner, no deliveryId / runId.
        assertThat(response).containsOnlyKeys("roomId", "messageId", "targetBotId", "state", "stateVersion", "cancelled");
        assertThat(response.get("roomId")).isEqualTo("r_grp");
        assertThat(response.get("messageId")).isEqualTo("m_1");
        assertThat(response.get("targetBotId")).isEqualTo("bot_1");
        assertThat(response.get("state")).isEqualTo("CANCELLED");
        assertThat(response.get("stateVersion")).isEqualTo(3L);
        assertThat(response.get("cancelled")).isEqualTo(true);
        assertThat(response).doesNotContainKeys("deliveryId", "runId");

        // DB update writes CANCELLED + SHA256("CANCELLED\n").
        verify(f.db).update(contains("SET state='CANCELLED'"), eq(hash("CANCELLED\n")), eq("del_1"));

        // Outbox bot.task.changed uses RUNNING.contains(previous) ? "DONE" : null.
        var outboxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(f.outbox).append(eq("bot.task.changed"), eq("r_grp"), outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().get("deliveryId")).isEqualTo("del_1");
        assertThat(outboxCaptor.getValue().get("status")).isEqualTo(expectedStatus);
        assertThat(outboxCaptor.getValue().get("version")).isEqualTo("3");

        // Post-commit deliverHost uses expectedEpoch == null and exact { deliveryId, runId } payload.
        var payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(f.routes).deliverHost(anyString(), eq("h_1"), isNull(), eq("run.cancel"), payloadCaptor.capture(), anyMap());
        JsonNode cancelPayload = json.valueToTree(payloadCaptor.getValue());
        assertThat(cancelPayload.path("deliveryId").asText()).isEqualTo("del_1");
        if (runId == null) {
            assertThat(cancelPayload.has("runId")).isTrue();
            assertThat(cancelPayload.get("runId").isNull()).isTrue();
        } else {
            assertThat(cancelPayload.path("runId").asText()).isEqualTo(runId);
        }

        var batchesCaptor = ArgumentCaptor.forClass(Map.class);
        verify(f.routes).dispatch(batchesCaptor.capture());
        List<Map<String, Object>> hostItems = (List<Map<String, Object>>) batchesCaptor.getValue().get("gw-2");
        assertThat(hostItems).hasSize(1);
        assertThat(hostItems.getFirst().get("connectionEpoch")).isEqualTo("ce_reconnected");
        JsonNode frame = json.valueToTree(hostItems.getFirst().get("frame"));
        assertThat(frame.path("v").asInt()).isEqualTo(2);
        assertThat(frame.path("type").asText()).isEqualTo("run.cancel");
        assertThat(frame.path("payload")).isEqualTo(cancelPayload);
    }

    @Test
    void deliverStatusPushesTaskUpdatedOnlyToTriggerAndDoneOnlyToOtherGroupMembersIncludingBotOwner() {
        var f = newFixture();
        var cancelled = taskRow("CANCELLED", 3L, "run_1");
        when(f.db.queryForList(contains("FROM bot_task t JOIN room r ON r.id=t.room_id WHERE t.delivery_id=?"),
                eq("del_1"))).thenReturn(List.of(cancelled));
        when(f.db.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class),
                any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(f.roomMembers.activeHumans("r_grp")).thenReturn(List.of(
                new RoomMembersCache.Member("u_trigger", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_bot_owner", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_member", "1", BigInteger.ZERO)));
        when(f.redis.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenReturn(List.of(Set.of("ce_u_trigger"), Set.of("ce_u_bot_owner"), Set.of("ce_u_member")));
        when(f.values.multiGet(List.of(
                "aichat:v2:conn:u_trigger:ce_u_trigger",
                "aichat:v2:conn:u_bot_owner:ce_u_bot_owner",
                "aichat:v2:conn:u_member:ce_u_member"))).thenReturn(List.of(
                "{\"sessionId\":\"s_u_trigger\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}",
                "{\"sessionId\":\"s_u_bot_owner\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}",
                "{\"sessionId\":\"s_u_member\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}"));

        Map<String, List<Map<String, Object>>> batches = new HashMap<>();
        f.tasks.deliverStatus("ev_1", json.valueToTree(fields("deliveryId", "del_1", "status", "DONE", "version", "3")), batches);

        List<Map<String, Object>> delivered = batches.get("gw-1");
        assertThat(delivered).hasSize(3);
        Map<String, String> typeByActor = new HashMap<>();
        for (var item : delivered) {
            String actor = (String) item.get("actorId");
            JsonNode frame = json.valueToTree(item.get("frame"));
            typeByActor.put(actor, frame.path("type").asText());
            if ("u_trigger".equals(actor)) {
                assertThat(frame.at("/payload/task/state").asText()).isEqualTo("CANCELLED");
            } else {
                assertThat(frame.at("/payload/state").asText()).isEqualTo("DONE");
            }
        }
        assertThat(typeByActor).containsEntry("u_trigger", "chat.task.updated");
        assertThat(typeByActor).containsEntry("u_bot_owner", "chat.run.status");
        assertThat(typeByActor).containsEntry("u_member", "chat.run.status");
    }

    @ParameterizedTest
    @ValueSource(strings = {"u_group_owner", "u_other_member", "u_outsider"})
    void unauthorizedActorIncludingGroupOwnerReturns403(String actorId) {
        var f = newFixture();
        when(f.db.queryForList(contains("WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE"),
                eq("r_grp"), eq("m_1"), eq("bot_1"))).thenReturn(List.of(taskRow("RUNNING", 2L, "run_1")));
        when(f.db.queryForList(contains("SELECT * FROM bot WHERE bot_id=?"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_bot_owner", "host_id", "h_1")));

        assertThatThrownBy(() -> f.tasks.cancel(actorId, "r_grp", "m_1", "bot_1"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> assertThat(ex.status).isEqualTo(403));
        verify(f.db, never()).update(anyString(), any(Object[].class));
        verify(f.outbox, never()).append(anyString(), anyString(), anyMap());
        verify(f.routes, never()).deliverHost(any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingTaskReturns404AndInvalidIdsReturn400() {
        var f = newFixture();
        when(f.db.queryForList(contains("WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE"),
                eq("r_missing"), eq("m_1"), eq("bot_1"))).thenReturn(List.of());

        assertThatThrownBy(() -> f.tasks.cancel("u_trigger", "r_missing", "m_1", "bot_1"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> assertThat(ex.status).isEqualTo(404));
        assertThatThrownBy(() -> f.tasks.cancel("u_trigger", "bad/room", "m_1", "bot_1"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> assertThat(ex.status).isEqualTo(400));
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "NO_REPLY", "CANCELLED"})
    void terminalTaskCancelIsIdempotent200WithNoBroadcastOrRunCancel(String terminalState) {
        var f = newFixture();
        when(f.db.queryForList(contains("WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE"),
                eq("r_grp"), eq("m_1"), eq("bot_1"))).thenReturn(List.of(taskRow(terminalState, 5L, "run_1")));
        when(f.db.queryForList(contains("SELECT * FROM bot WHERE bot_id=?"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "owner_id", "u_bot_owner", "host_id", "h_1")));

        var response = f.tasks.cancel("u_trigger", "r_grp", "m_1", "bot_1");

        assertThat(response).containsOnlyKeys("roomId", "messageId", "targetBotId", "state", "stateVersion", "cancelled");
        assertThat(response.get("state")).isEqualTo(terminalState);
        assertThat(response.get("stateVersion")).isEqualTo(5L);
        assertThat(response.get("cancelled")).isEqualTo(false);
        verify(f.db, never()).update(anyString(), any(Object[].class));
        verify(f.outbox, never()).append(anyString(), anyString(), anyMap());
        verify(f.routes, never()).deliverHost(any(), any(), any(), any(), any(), any());
        verify(f.routes, never()).dispatch(anyMap());
    }

    @Test
    void cancelledResultDigestAlignsWithFinishAndRejectsLateResultWith409() {
        var f = newFixture();
        var cancelled = taskRow("CANCELLED", 3L, "run_1");
        cancelled.put("result_digest", hash("CANCELLED\n"));

        when(f.db.queryForList(contains("SELECT * FROM bot_task WHERE run_id=?"), eq("run_1")))
                .thenReturn(List.of(cancelled));
        when(f.hosts.route("h_1", true)).thenReturn(fields("host_id", "h_1", "enabled", 1));
        when(f.db.queryForList(contains("SELECT * FROM bot WHERE bot_id=? FOR UPDATE"), eq("bot_1")))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1)));
        var hostSession = new Hosts.Session("hs_1", "h_1");
        var hostReq = new MockHttpServletRequest("POST", "/api/v2/host/runs/run_1/result");
        when(f.hosts.require(hostReq)).thenReturn(hostSession);
        when(f.hosts.byId("hs_1")).thenReturn(hostSession);
        when(f.db.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class),
                any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(true);

        // Late COMPLETED result conflicts with SHA256("CANCELLED\n") -> 409 RUN_RESULT_CONFLICT.
        var lateCompleted = json.valueToTree(fields("state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", "late reply"))));
        assertThatThrownBy(() -> f.tasks.result("run_1", lateCompleted, hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(409);
                    assertThat(ex.getMessage()).isEqualTo("RUN_RESULT_CONFLICT");
                });

        // Late FAILED result also conflicts -> 409 RUN_RESULT_CONFLICT.
        var lateFailed = json.valueToTree(fields("state", "FAILED", "failureCode", "EXEC_ERROR"));
        assertThatThrownBy(() -> f.tasks.result("run_1", lateFailed, hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(409);
                    assertThat(ex.getMessage()).isEqualTo("RUN_RESULT_CONFLICT");
                });

        // Matching CANCELLED result aligns with digest and returns 200 idempotently.
        var lateCancelled = json.valueToTree(fields("state", "CANCELLED"));
        var idempotent = f.tasks.result("run_1", lateCancelled, hostReq);
        assertThat(idempotent.get("state")).isEqualTo("CANCELLED");
        assertThat(idempotent.get("terminal")).isEqualTo(true);
    }
}
