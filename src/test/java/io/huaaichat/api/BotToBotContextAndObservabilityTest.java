package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.AichatRole;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * #629 Core Test Group 3:
 * 1) BotContextAssembler returns top-level triggerSenderType ("BOT" | "HUMAN") reusing existing account query
 *    with zero extra aggregate SQL, plus triggerSenderId and triggerSenderDisplayName for Bot triggers.
 * 2) BotTasks.deliverStatus() & status() expose downstream Bot tasks read-only to root_trigger_user_id
 *    (falling back to trigger_user_id on legacy NULL rows, respecting join_after_seq).
 * 3) BotTasks.cancel() permissions remain unchanged (root human who is neither trigger nor target Bot owner gets 403).
 */
class BotToBotContextAndObservabilityTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void botContextAssemblerEmitsTriggerSenderTypeBotAndHumanReusingSingleAccountQuery() {
        var db = mock(JdbcTemplate.class);
        var hosts = mock(Hosts.class);
        var tasks = mock(BotTasks.class);
        var window = mock(MessageWindow.class);
        var configStore = mock(SystemConfigStore.class);
        var assembler = new BotContextAssembler(db, hosts, tasks, window, configStore, json);

        var request = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_b2b/context");
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(configStore.promptTemplate(true)).thenReturn("GROUP_TPL {{currentMessage}}");
        when(configStore.maxContextChars()).thenReturn(65536);
        when(configStore.replyInlineMaxBytes()).thenReturn(65536);

        // Downstream task triggered by bot_a (direct triggerSenderId = bot_a, root_trigger_user_id = u_root).
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("delivery_id", "del_b2b");
        task.put("host_id", "h_1");
        task.put("room_id", "r_grp");
        task.put("message_id", "m_50");
        task.put("message_seq", BigInteger.valueOf(50));
        task.put("trigger_user_id", "bot_a");
        task.put("chain_id", "del_root");
        task.put("root_trigger_user_id", "u_root");
        task.put("source_run_id", "run_a");
        task.put("hop_count", 1);
        task.put("target_bot_id", "bot_b");
        task.put("target_member_epoch", BigInteger.ONE);
        when(tasks.findDelivery("del_b2b")).thenReturn(task);
        when(tasks.canReadInput(task)).thenReturn(true);

        when(db.queryForList(contains("FROM room r"), eq("bot_b"), eq(BigInteger.ONE), eq("r_grp")))
                .thenReturn(List.of(fields("room_type", "GROUP", "room_name", "协作群", "join_after_seq", BigInteger.ZERO)));

        ObjectNode triggerMsg = json.createObjectNode();
        triggerMsg.put("messageId", "m_50");
        triggerMsg.put("seq", "50");
        triggerMsg.put("senderId", "bot_a");
        triggerMsg.put("senderType", "BOT");
        triggerMsg.put("kind", "TEXT");
        triggerMsg.putObject("body").put("text", "@BotB 请润色");
        triggerMsg.putArray("mentions").add("bot_b");
        triggerMsg.putNull("inReplyTo");
        triggerMsg.put("committedAt", "2026-12-27T06:00:00.000Z");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(triggerMsg));
        when(db.queryForList(contains("FROM chat_message"), eq("r_grp"), any(), any(), anyInt())).thenReturn(List.of());

        when(db.queryForList(startsWith("SELECT id, display_name, account_type FROM account WHERE id IN"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "bot_a", "display_name", "Bot Alpha", "account_type", "BOT"),
                        Map.of("id", "bot_b", "display_name", "Bot Beta", "account_type", "BOT")
                ));
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("user_id", "bot_a", "nickname_in_room", "Alpha 助手")
                ));

        var resp = assembler.context("del_b2b", "0", request);

        assertThat(resp.get("triggerSenderType")).isEqualTo("BOT");
        assertThat(resp.get("triggerSenderId")).isEqualTo("bot_a");
        assertThat(resp.get("triggerSenderDisplayName")).isEqualTo("Alpha 助手");
        // Verify zero extra aggregate SQL against bot_task or account (only 1 account query).
        verify(db, times(1)).queryForList(startsWith("SELECT id, display_name, account_type FROM account WHERE id IN"), any(Object[].class));
        verify(db, never()).queryForList(contains("FROM bot_task"), any(Object[].class));
        assertThat(resp).doesNotContainKeys("remainingHops", "remainingTasks", "chainId");

        // Human trigger returns triggerSenderType = "HUMAN".
        task.put("trigger_user_id", "u_alice");
        when(db.queryForList(startsWith("SELECT id, display_name, account_type FROM account WHERE id IN"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "u_alice", "display_name", "Alice", "account_type", "HUMAN"),
                        Map.of("id", "bot_b", "display_name", "Bot Beta", "account_type", "BOT")
                ));
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), any(Object[].class)))
                .thenReturn(List.of());

        var humanResp = assembler.context("del_b2b", "0", request);
        assertThat(humanResp.get("triggerSenderType")).isEqualTo("HUMAN");
        assertThat(humanResp.get("triggerSenderId")).isEqualTo("u_alice");
        assertThat(humanResp.get("triggerSenderDisplayName")).isEqualTo("Alice");
    }

    @SuppressWarnings("unchecked")
    @Test
    void deliverStatusRoutesTaskUpdatedToRootTriggerHumanAndRunStatusToOtherGroupHumans() {
        var db = mock(JdbcTemplate.class);
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var sets = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var humans = mock(HumanSession.class);
        var routes = spy(new ChatRoutes(redis, json, AichatRole.CORE, humans,
                "core-1", "secret", "", 2500L, true));
        doNothing().when(routes).dispatch(anyMap());
        var roomMembers = mock(RoomMembersCache.class);
        var tasks = new BotTasks(db, routes, humans, mock(Hosts.class), outbox, redis, mock(MessageWindow.class),
                new BotPolicy("ALL"), roomMembers, mock(RoomSequence.class), true);

        Map<String, Object> downstream = new LinkedHashMap<>();
        downstream.put("delivery_id", "del_down");
        downstream.put("host_id", "h_2");
        downstream.put("room_id", "r_grp");
        downstream.put("room_type", "GROUP");
        downstream.put("message_id", "m_bot_a");
        downstream.put("message_seq", BigInteger.valueOf(20));
        downstream.put("trigger_user_id", "bot_a");
        downstream.put("chain_id", "del_root");
        downstream.put("root_trigger_user_id", "u_root");
        downstream.put("source_run_id", "run_a");
        downstream.put("hop_count", 1);
        downstream.put("trigger_member_epoch", BigInteger.ONE);
        downstream.put("target_bot_id", "bot_b");
        downstream.put("target_member_epoch", BigInteger.ONE);
        downstream.put("run_id", "run_b");
        downstream.put("state", "FAILED");
        downstream.put("state_version", 3L);
        downstream.put("failure_code", "HOST_QUEUE_FULL");
        downstream.put("failure_summary", "宿主当前房间排队已满，请稍后重试");
        downstream.put("accepted_at", null);

        when(db.queryForList(contains("FROM bot_task t JOIN room r ON r.id=t.room_id WHERE t.delivery_id=?"),
                eq("del_down"))).thenReturn(List.of(downstream));
        when(db.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);
        when(roomMembers.activeHumans("r_grp")).thenReturn(List.of(
                new RoomMembersCache.Member("u_root", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_bot_b_owner", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_other", "1", BigInteger.ZERO)));
        when(redis.executePipelined(any(org.springframework.data.redis.core.SessionCallback.class)))
                .thenReturn(List.of(Set.of("ce_u_root"), Set.of("ce_u_bot_b_owner"), Set.of("ce_u_other")));
        when(values.multiGet(List.of(
                "aichat:v2:conn:u_root:ce_u_root",
                "aichat:v2:conn:u_bot_b_owner:ce_u_bot_b_owner",
                "aichat:v2:conn:u_other:ce_u_other"))).thenReturn(List.of(
                "{\"sessionId\":\"s_u_root\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}",
                "{\"sessionId\":\"s_u_bot_b_owner\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}",
                "{\"sessionId\":\"s_u_other\",\"podUid\":\"gw-1\",\"clientType\":\"WINDOWS\"}"));

        Map<String, List<Map<String, Object>>> batches = new HashMap<>();
        tasks.deliverStatus("ev_1", json.valueToTree(fields("deliveryId", "del_down", "status", "DONE", "version", "3")), batches);

        List<Map<String, Object>> delivered = batches.get("gw-1");
        assertThat(delivered).hasSize(3);
        Map<String, JsonNode> frameByActor = new HashMap<>();
        for (var item : delivered) {
            frameByActor.put((String) item.get("actorId"), json.valueToTree(item.get("frame")));
        }
        // Root trigger human receives chat.task.updated with failure details (NOT duplicate chat.run.status).
        assertThat(frameByActor.get("u_root").path("type").asText()).isEqualTo("chat.task.updated");
        assertThat(frameByActor.get("u_root").at("/payload/task/state").asText()).isEqualTo("FAILED");
        assertThat(frameByActor.get("u_root").at("/payload/task/failureCode").asText()).isEqualTo("HOST_QUEUE_FULL");
        // Other group humans receive chat.run.status(DONE).
        assertThat(frameByActor.get("u_bot_b_owner").path("type").asText()).isEqualTo("chat.run.status");
        assertThat(frameByActor.get("u_bot_b_owner").at("/payload/state").asText()).isEqualTo("DONE");
        assertThat(frameByActor.get("u_other").path("type").asText()).isEqualTo("chat.run.status");
        assertThat(frameByActor.get("u_other").at("/payload/state").asText()).isEqualTo("DONE");
    }

    @SuppressWarnings("unchecked")
    @Test
    void statusAllowsRootTriggerHumanReadOnlyRespectsJoinAfterSeqAndCancelPermissionRemainsUnchanged() {
        var db = mock(JdbcTemplate.class);
        var humans = mock(HumanSession.class);
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForHash()).thenReturn(mock(org.springframework.data.redis.core.HashOperations.class));
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var tasks = new BotTasks(db, mock(ChatRoutes.class), humans, mock(Hosts.class), outbox,
                redis, mock(MessageWindow.class), new BotPolicy("ALL"));

        Instant now = Instant.parse("2026-12-27T06:00:00Z");
        var reqRoot = new MockHttpServletRequest("POST", "/api/v2/rooms/r_grp/bot-tasks/status");
        when(humans.require(reqRoot)).thenReturn(new HumanSession.Session("s_1", "u_root", "WINDOWS", Instant.MAX, Map.of()));

        Map<String, Object> downstream = new LinkedHashMap<>();
        downstream.put("delivery_id", "del_down");
        downstream.put("host_id", "h_2");
        downstream.put("room_id", "r_grp");
        downstream.put("message_id", "m_bot_a");
        downstream.put("message_seq", BigInteger.valueOf(20));
        downstream.put("trigger_user_id", "bot_a");
        downstream.put("chain_id", "del_root");
        downstream.put("root_trigger_user_id", "u_root");
        downstream.put("source_run_id", "run_a");
        downstream.put("hop_count", 1);
        downstream.put("trigger_member_epoch", BigInteger.ONE);
        downstream.put("target_bot_id", "bot_b");
        downstream.put("target_member_epoch", BigInteger.ONE);
        downstream.put("run_id", "run_b");
        downstream.put("state", "RUNNING");
        downstream.put("state_version", 2L);
        downstream.put("accepted_at", Timestamp.from(now));

        // 1. Root human with join_after_seq=0 < message_seq=20 reads downstream task status via batched status().
        stubReadAccess(db, "u_root", "r_grp", 0L, 25L, now);
        when(db.queryForList(contains("WHERE t.room_id=? AND t.message_id IN"),
                eq("r_grp"), eq("m_bot_a"), eq(BigInteger.ZERO), eq("u_root"), eq("u_root")))
                .thenReturn(List.of(downstream));

        var statusResp = tasks.status("r_grp", json.valueToTree(fields("messageIds", List.of("m_bot_a"))), reqRoot);
        var items = (List<Map<String, Object>>) statusResp.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().get("targetBotId")).isEqualTo("bot_b");
        assertThat(items.getFirst().get("state")).isEqualTo("RUNNING");

        // 2. Root human who rejoined with join_after_seq=20 >= message_seq=20 cannot see earlier downstream task.
        stubReadAccess(db, "u_root", "r_grp", 20L, 25L, now);
        when(db.queryForList(contains("WHERE t.room_id=? AND t.message_id IN"),
                eq("r_grp"), eq("m_bot_a"), eq(BigInteger.valueOf(20)), eq("u_root"), eq("u_root")))
                .thenReturn(List.of());
        var rejoinedResp = tasks.status("r_grp", json.valueToTree(fields("messageIds", List.of("m_bot_a"))), reqRoot);
        assertThat((List<?>) rejoinedResp.get("items")).isEmpty();

        // 3. Cancel permissions remain UNCHANGED: u_root (neither trigger_user_id=bot_a nor bot_b owner u_bot_b_owner) gets 403!
        when(db.queryForList(contains("WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE"),
                eq("r_grp"), eq("m_bot_a"), eq("bot_b"))).thenReturn(List.of(downstream));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=?", "bot_b"))
                .thenReturn(List.of(fields("bot_id", "bot_b", "owner_id", "u_bot_b_owner", "host_id", "h_2")));

        assertThatThrownBy(() -> tasks.cancel("u_root", "r_grp", "m_bot_a", "bot_b"))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(403);
                    assertThat(ex.getMessage()).isEqualTo("TASK_FORBIDDEN");
                });

        // Target Bot B's owner CAN cancel bot_b's downstream task!
        Map<String, Object> cancelled = new LinkedHashMap<>(downstream);
        cancelled.put("state", "CANCELLED");
        cancelled.put("state_version", 3L);
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_down"))
                .thenReturn(List.of(cancelled));
        var cancelResp = tasks.cancel("u_bot_b_owner", "r_grp", "m_bot_a", "bot_b");
        assertThat(cancelResp.get("state")).isEqualTo("CANCELLED");
        assertThat(cancelResp.get("cancelled")).isEqualTo(true);
    }

    @SuppressWarnings("unchecked")
    private void stubReadAccess(JdbcTemplate db, String actor, String room, long joinAfter, long lastSeq, Instant now) {
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room)))
                .thenAnswer(inv -> {
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getBoolean("blocked")).thenReturn(false);
                    when(rs.getString("room_type")).thenReturn("GROUP");
                    when(rs.getString("role")).thenReturn("MEMBER");
                    when(rs.getBoolean("all_muted")).thenReturn(false);
                    when(rs.getObject("speak_muted_until")).thenReturn(null);
                    when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
                    when(rs.getString("member_epoch")).thenReturn("1");
                    when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
                    when(rs.getString("read_seq")).thenReturn("0");
                    when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
                    when(rs.getString("membership_version")).thenReturn("1");
                    when(rs.getString("direct_peer")).thenReturn(null);
                    when(rs.getBoolean("bot_peer")).thenReturn(false);
                    when(rs.getBoolean("bot_available")).thenReturn(false);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });
    }
}
