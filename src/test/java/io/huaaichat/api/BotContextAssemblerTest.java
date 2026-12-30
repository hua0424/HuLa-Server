package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BotContextAssemblerTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private Hosts hosts;
    private BotTasks tasks;
    private MessageWindow window;
    private SystemConfigStore configStore;
    private BotContextAssembler assembler;
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        hosts = mock(Hosts.class);
        tasks = mock(BotTasks.class);
        window = mock(MessageWindow.class);
        configStore = mock(SystemConfigStore.class);
        assembler = new BotContextAssembler(db, hosts, tasks, window, configStore, json);

        request = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_1/context");
        when(hosts.require(request)).thenReturn(new Hosts.Session("s_host", "h_1"));
        when(configStore.promptTemplate(true)).thenReturn("GROUP_TPL {{roomName}} {{botDisplayName}} {{senderDisplayName}} {{contextMessages}} {{quotedMessage}} {{currentMessage}}");
        when(configStore.promptTemplate(false)).thenReturn("DIRECT_TPL {{botDisplayName}} {{senderDisplayName}} {{quotedMessage}} {{currentMessage}}");
        when(configStore.maxContextChars()).thenReturn(65536);
        when(configStore.replyInlineMaxBytes()).thenReturn(65536);
    }

    @SuppressWarnings("unchecked")
    @Test
    void tieredReadAcrossTtlAndSeqJumpDeduplicatesResolvesNamesWithLeftAndDisabledFallback() {
        setupGroupTask("del_1", "r_grp", "bot_1", "u_alice", "m_1052", 1052, 2, 0, "研发群");

        // Redis has trigger 1052 + 1051 + 1050 (jump from archived seq 50 -> 1050, plus 1050 duplicated in MySQL).
        ObjectNode trigger1052 = textNode("m_1052", 1052, "u_alice", "HUMAN", "@bot_1 summary", null);
        ObjectNode redis1051 = textNode("m_1051", 1051, "u_left", "HUMAN", "left member msg", null);
        ObjectNode redis1050 = textNode("m_1050", 1050, "bot_1", "BOT", "my own reply", null);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(trigger1052, redis1051, redis1050));

        // MySQL returns duplicate 1050 + older archived 50 & 49 (49 sent by deleted/disabled bot_old).
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_grp"), any(Timestamp.class)))
                .thenReturn(BigInteger.ONE);
        when(db.queryForList(contains("FROM chat_message"), eq("r_grp"), any(), any(), anyInt())).thenReturn(List.of(
                dbTextRow("m_1050", 1050, "bot_1", "BOT", "my own reply", null),
                dbTextRow("m_50", 50, "u_bob", "HUMAN", "@alice check this", null),
                dbTextRow("m_49", 49, "bot_old", "BOT", "deleted bot opinion", null)
        ));

        // Account display_name & account_type query (must NOT filter status='ACTIVE'!).
        when(db.queryForList(startsWith("SELECT id, display_name, account_type FROM account WHERE id IN"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", "bot_1", "display_name", "Alpha Global", "account_type", "BOT"),
                        Map.of("id", "u_alice", "display_name", "Alice Global", "account_type", "HUMAN"),
                        Map.of("id", "u_bob", "display_name", "Bob Global", "account_type", "HUMAN"),
                        Map.of("id", "u_left", "display_name", "Left User Global", "account_type", "HUMAN"),
                        Map.of("id", "bot_old", "display_name", "Retired Bot", "account_type", "BOT")
                ));
        // Active room_member nickname_in_room query: u_left is active=0 so NOT returned; u_bob has group nickname.
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("user_id", "bot_1", "nickname_in_room", "Alpha 群昵称"),
                        Map.of("user_id", "u_bob", "nickname_in_room", "Bob 群昵称")
                ));

        var response = assembler.context("del_1", "0", request);

        assertThat(response.get("roomType")).isEqualTo("GROUP");
        assertThat(response.get("roomName")).isEqualTo("研发群");
        assertThat(response.get("botDisplayName")).isEqualTo("Alpha 群昵称");
        assertThat(response.get("triggerSenderDisplayName")).isEqualTo("Alice Global");
        assertThat(response.get("triggerSenderType")).isEqualTo("HUMAN");
        assertThat(response.get("targetMemberEpoch")).isEqualTo("2");
        assertThat(response.get("replyInlineMaxBytes")).isEqualTo(65536);
        assertThat(response.get("effectiveAfterSeq")).isEqualTo("0");
        assertThat(response.get("quotedMessage")).isNull();

        var ctx = (List<Map<String, Object>>) response.get("contextMessages");
        assertThat(ctx).extracting(m -> m.get("seq")).containsExactly("49", "50", "1050", "1051");
        assertThat(ctx).extracting(m -> m.get("senderDisplayName"))
                .containsExactly("Retired Bot", "Bob 群昵称", "Alpha 群昵称", "Left User Global");
        // Verify @alice passthrough intact.
        assertThat(((JsonNode) ctx.get(1).get("body")).path("text").asText()).isEqualTo("@alice check this");

        // Verify SQL for account lookup has NO status='ACTIVE' filter and chat_message has NO user_block filter.
        var allSql = ArgumentCaptor.forClass(String.class);
        verify(db, atLeastOnce()).queryForList(allSql.capture(), any(Object[].class));
        assertThat(allSql.getAllValues())
                .anySatisfy(sql -> assertThat(sql).contains("FROM account").doesNotContain("status"))
                .anySatisfy(sql -> assertThat(sql).contains("FROM chat_message").doesNotContain("user_block"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void maxCharsTruncatesWholeMessagesHandlesOversizedSingleMessageAndCapsAt500Rows() {
        // Case A: max_chars = 100; newest->oldest lengths: 40, 40, 30, 10 -> keeps [seq 3 (40), seq 4 (40)].
        setupGroupTask("del_a", "r_grp", "bot_1", "u_alice", "m_5", 5, 1, 0, "群A");
        when(configStore.maxContextChars()).thenReturn(100);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                textNode("m_5", 5, "u_alice", "HUMAN", "go", null),
                textNode("m_4", 4, "u_bob", "HUMAN", "a".repeat(40), null),
                textNode("m_3", 3, "u_bob", "HUMAN", "b".repeat(40), null),
                textNode("m_2", 2, "u_bob", "HUMAN", "c".repeat(30), null),
                textNode("m_1", 1, "u_bob", "HUMAN", "d".repeat(10), null)
        ));
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        var respA = assembler.context("del_a", "0", request);
        var ctxA = (List<Map<String, Object>>) respA.get("contextMessages");
        assertThat(ctxA).extracting(m -> m.get("seq")).containsExactly("3", "4");

        // Case B: single newest message length 150 > max_chars 50 -> kept intact without mid-string truncation, stops immediately.
        reset(db, window);
        setupGroupTask("del_b", "r_grp", "bot_1", "u_alice", "m_3", 3, 1, 0, "群B");
        when(configStore.maxContextChars()).thenReturn(50);
        String longText = "x".repeat(150);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                textNode("m_3", 3, "u_alice", "HUMAN", "go", null),
                textNode("m_2", 2, "u_bob", "HUMAN", longText, null),
                textNode("m_1", 1, "u_bob", "HUMAN", "short", null)
        ));
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        var respB = assembler.context("del_b", "0", request);
        var ctxB = (List<Map<String, Object>>) respB.get("contextMessages");
        assertThat(ctxB).hasSize(1);
        assertThat(ctxB.getFirst().get("seq")).isEqualTo("2");
        assertThat(((JsonNode) ctxB.getFirst().get("body")).path("text").asText()).isEqualTo(longText);

        // Case C: 550 archived messages in MySQL -> hard capped at 500 rows (5 pages of 100, never fetches 6th page).
        reset(db, window);
        setupGroupTask("del_c", "r_grp", "bot_1", "u_alice", "m_551", 551, 1, 0, "群C");
        when(configStore.maxContextChars()).thenReturn(1_000_000);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                textNode("m_551", 551, "u_alice", "HUMAN", "go", null)
        ));
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_grp"), any(Timestamp.class)))
                .thenReturn(BigInteger.ONE);
        when(db.queryForList(contains("FROM chat_message"), eq("r_grp"), any(), any(), anyInt())).thenAnswer(inv -> {
            BigInteger before = (BigInteger) inv.getArgument(2);
            int limit = inv.getArgument(4);
            List<Map<String, Object>> page = new ArrayList<>();
            long seq = before.longValue() - 1;
            for (int i = 0; i < limit && seq >= 1; i++, seq--) {
                page.add(dbTextRow("m_" + seq, seq, "u_bob", "HUMAN", "hi", null));
            }
            return page;
        });
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        var respC = assembler.context("del_c", "0", request);
        var ctxC = (List<Map<String, Object>>) respC.get("contextMessages");
        assertThat(ctxC).hasSize(500);
        assertThat(ctxC.getFirst().get("seq")).isEqualTo("51");
        assertThat(ctxC.getLast().get("seq")).isEqualTo("550");
        verify(db, times(5)).queryForList(contains("FROM chat_message"), eq("r_grp"), any(), any(), anyInt());
    }

    @SuppressWarnings("unchecked")
    @Test
    void coldSessionIncludesSelfWarmSessionSkipsSelfAnd7dWindowCannotBeBypassed() {
        // 7-day covering index starts at seq 51 (windowMinSeq = 51 -> floor = 50). Trigger is seq 54 replying to >7d m_40 (seq 40).
        setupGroupTask("del_1", "r_grp", "bot_1", "u_alice", "m_54", 54, 2, 0, "隔离群");
        when(db.queryForObject(contains("SELECT MIN(seq)"), eq(Object.class), eq("r_grp"), any(Timestamp.class)))
                .thenReturn(BigInteger.valueOf(51));
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                textNode("m_54", 54, "u_alice", "HUMAN", "question", "m_40"),
                textNode("m_53", 53, "u_bob", "HUMAN", "human msg", null),
                textNode("m_52", 52, "bot_1", "BOT", "bot previous msg", null),
                textNode("m_51", 51, "u_bob", "HUMAN", "after 7d cutoff msg", null)
        ));
        // >7d quote m_40 is NOT returned when SQL enforces committed_at >= cutoff.
        when(db.queryForList(contains("WHERE room_id = ? AND id = ? AND seq < ? AND committed_at >= ?"),
                eq("r_grp"), eq("m_40"), eq(BigInteger.valueOf(54)), any(Timestamp.class)))
                .thenReturn(List.of());
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        // 1. Cold session (afterSeq = 0): effectiveAfterSeq = 50, includes bot_1 (seq 52), expired >7d quote is null.
        var cold = assembler.context("del_1", "0", request);
        assertThat(cold.get("effectiveAfterSeq")).isEqualTo("50");
        assertThat(cold.get("quotedMessage")).isNull();
        var coldCtx = (List<Map<String, Object>>) cold.get("contextMessages");
        assertThat(coldCtx).extracting(m -> m.get("seq")).containsExactly("51", "52", "53");

        // 2. Warm session attempting to bypass 7d floor with afterSeq = 10:
        //    effectiveAfterSeq stays 50, AND afterSeq > 0 skips bot_1 (seq 52).
        var warmBypass = assembler.context("del_1", "10", request);
        assertThat(warmBypass.get("effectiveAfterSeq")).isEqualTo("50");
        var warmCtx = (List<Map<String, Object>>) warmBypass.get("contextMessages");
        assertThat(warmCtx).extracting(m -> m.get("seq")).containsExactly("51", "53");
    }

    @SuppressWarnings("unchecked")
    @Test
    void directRoomSkipsHistoryAndResolvesSingleHopQuotedAttachment() {
        setupTask("del_dm", "r_dm", "DIRECT", null, "bot_1", "u_alice", "m_15", 15, 1, 0);

        ObjectNode trigger15 = textNode("m_15", 15, "u_alice", "HUMAN", "look at this image", "m_12");
        ObjectNode quoted12 = attachmentNode("m_12", 12, "u_alice", "HUMAN", "IMAGE", "att_img_12", "arch.png", "image/png", 4096);
        when(window.read(new MessageWindow.Range("r_dm", BigInteger.valueOf(14), BigInteger.valueOf(15), 1)))
                .thenReturn(List.of(trigger15));
        when(window.read(new MessageWindow.Range("r_dm", BigInteger.ZERO, BigInteger.valueOf(14), 0)))
                .thenReturn(List.of(quoted12));
        stubSimpleNames("bot_1", "u_alice");

        var resp = assembler.context("del_dm", "0", request);
        assertThat(resp.get("roomType")).isEqualTo("DIRECT");
        assertThat(resp.get("roomName")).isNull();
        assertThat(resp.get("targetMemberEpoch")).isEqualTo("1");
        assertThat(resp.get("promptTemplate").toString()).startsWith("DIRECT_TPL");
        assertThat((List<?>) resp.get("contextMessages")).isEmpty();

        var quoted = (Map<String, Object>) resp.get("quotedMessage");
        assertThat(quoted).isNotNull();
        assertThat(quoted.get("messageId")).isEqualTo("m_12");
        assertThat(quoted.get("kind")).isEqualTo("IMAGE");
        JsonNode body = (JsonNode) quoted.get("body");
        assertThat(body.path("attachmentId").asText()).isEqualTo("att_img_12");
        assertThat(body.path("fileName").asText()).isEqualTo("arch.png");
        assertThat(body.path("contentType").asText()).isEqualTo("image/png");
        assertThat(body.path("byteSize").asLong()).isEqualTo(4096L);
        assertThat(body.has("sha256")).isFalse();
        assertThat(body.path("expiresAt").asText()).isEqualTo("2026-12-28T01:00:00.000Z");

        // Direct chat must NOT query chat_message history pages or room_member nicknames.
        verify(db, never()).queryForList(contains("ORDER BY seq DESC"), any(Object[].class));
        verify(db, never()).queryForList(startsWith("SELECT user_id, nickname_in_room"), any(Object[].class));
    }

    @SuppressWarnings("unchecked")
    @Test
    void quotedMessageIsNotRemovedOnOverlapNotCountedInBudgetAndSingleHopOnly() {
        setupGroupTask("del_q", "r_grp", "bot_1", "u_alice", "m_10", 10, 1, 0, "引用群");
        when(configStore.maxContextChars()).thenReturn(100);

        // m_9 is 30 chars, m_8 is 60 chars (and itself has inReplyTo = "m_1"); both fit in 100 chars.
        // Even if m_8 is overlapped in contextMessages AND has inReplyTo="m_1", m_8 stays in BOTH contextMessages
        // and quotedMessage, and m_1 is NOT fetched recursively.
        ObjectNode trigger10 = textNode("m_10", 10, "u_alice", "HUMAN", "replying to 8", "m_8");
        ObjectNode msg9 = textNode("m_9", 9, "u_bob", "HUMAN", "y".repeat(30), null);
        ObjectNode msg8 = textNode("m_8", 8, "u_bob", "HUMAN", "z".repeat(60), "m_1");
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(trigger10, msg9, msg8));
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        var resp = assembler.context("del_q", "0", request);
        var ctx = (List<Map<String, Object>>) resp.get("contextMessages");
        assertThat(ctx).extracting(m -> m.get("messageId")).containsExactly("m_8", "m_9");

        var quoted = (Map<String, Object>) resp.get("quotedMessage");
        assertThat(quoted).isNotNull();
        assertThat(quoted.get("messageId")).isEqualTo("m_8");
        assertThat(quoted.get("inReplyTo")).isEqualTo("m_1");

        // Also test when quotedMessage (m_5, 500 chars > 100 budget) is outside contextMessages:
        // quotedMessage is returned full 500 chars and does NOT consume contextMessages' 100-char budget!
        reset(db, window);
        setupGroupTask("del_q2", "r_grp", "bot_1", "u_alice", "m_10", 10, 1, 0, "引用群");
        when(configStore.maxContextChars()).thenReturn(100);
        ObjectNode trigger10b = textNode("m_10", 10, "u_alice", "HUMAN", "replying to big 5", "m_5");
        ObjectNode msg9b = textNode("m_9", 9, "u_bob", "HUMAN", "k".repeat(90), null);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(trigger10b, msg9b));
        String hugeQuote = "Q".repeat(500);
        when(db.queryForList(contains("ORDER BY seq DESC"), eq("r_grp"), any(), any(), anyInt())).thenReturn(List.of());
        when(db.queryForList(contains("WHERE room_id = ? AND id = ? AND seq < ? AND committed_at >= ?"),
                eq("r_grp"), eq("m_5"), eq(BigInteger.TEN), any(Timestamp.class)))
                .thenReturn(List.of(dbTextRow("m_5", 5, "u_bob", "HUMAN", hugeQuote, "m_1")));
        stubSimpleNames("bot_1", "u_alice", "u_bob");

        var resp2 = assembler.context("del_q2", "0", request);
        var ctx2 = (List<Map<String, Object>>) resp2.get("contextMessages");
        assertThat(ctx2).extracting(m -> m.get("messageId")).containsExactly("m_9");
        var quoted2 = (Map<String, Object>) resp2.get("quotedMessage");
        assertThat(((JsonNode) quoted2.get("body")).path("text").asText()).isEqualTo(hugeQuote);
    }

    @Test
    void rejectsInvalidAfterSeqAndUnauthorizedDelivery() {
        assertThatThrownBy(() -> assembler.context("del_1", "-1", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        assertThatThrownBy(() -> assembler.context("del_1", "abc", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });

        when(tasks.findDelivery("del_missing")).thenReturn(Map.of());
        assertThatThrownBy(() -> assembler.context("del_missing", "0", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("DELIVERY_NOT_FOUND");
                });
    }

    @SuppressWarnings("unchecked")
    @Test
    void botTasksTriggersRetainsSenderTypeAndInReplyToAndEmitsTargetMemberEpoch() {
        var routes = mock(RealtimeRouter.class);
        var humans = mock(HumanSession.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        var redis = mock(StringRedisTemplate.class);
        var botTasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, new BotPolicy("ALL"));

        Map<String, Object> groupTask = new LinkedHashMap<>();
        groupTask.put("delivery_id", "del_grp");
        groupTask.put("host_id", "h_1");
        groupTask.put("room_id", "r_grp");
        groupTask.put("room_type", "GROUP");
        groupTask.put("message_id", "m_100");
        groupTask.put("message_seq", BigInteger.valueOf(100));
        groupTask.put("trigger_user_id", "u_alice");
        groupTask.put("trigger_member_epoch", BigInteger.ONE);
        groupTask.put("target_bot_id", "bot_1");
        groupTask.put("target_member_epoch", BigInteger.TWO);
        groupTask.put("expected_connection_epoch", "ce_1");
        groupTask.put("handover_deadline", Timestamp.from(Instant.parse("2026-12-25T02:00:00Z")));

        Map<String, Object> directTask = new LinkedHashMap<>(groupTask);
        directTask.put("delivery_id", "del_dm");
        directTask.put("room_id", "r_dm");
        directTask.put("room_type", "DIRECT");
        directTask.put("target_member_epoch", BigInteger.ONE);

        when(db.queryForList(contains("FROM bot_task t"), eq("m_100")))
                .thenReturn(List.of(groupTask, directTask));
        when(db.queryForList(eq("SELECT * FROM bot WHERE bot_id=?"), eq("bot_1"))).thenReturn(List.of(
                fields("bot_id", "bot_1", "host_id", "h_1", "owner_id", "u_owner", "framework_id", "claude",
                        "model_id", "claude-sonnet-4-6", "reasoning_effort", "medium", "persona", "helper",
                        "context_generation", BigInteger.valueOf(3), "enabled", 1, "deleted_at", null)
        ));
        when(hosts.route("h_1", false)).thenReturn(fields("enabled", 1, "deleted_at", null, "active_connection_epoch", "ce_1"));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        ObjectNode triggerMsg = textNode("m_100", 100, "u_alice", "HUMAN", "@bot_1 hello", "m_98");
        triggerMsg.put("clientMessageId", "cid_should_strip");

        botTasks.triggers("ev_1", triggerMsg, new HashMap<>());

        var payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(routes, times(2)).deliverHost(eq("ev_1"), eq("h_1"), eq("ce_1"), eq("bot.trigger"),
                payloadCaptor.capture(), anyMap());

        var payloads = payloadCaptor.getAllValues();
        var groupPayload = (Map<String, Object>) payloads.get(0);
        assertThat(groupPayload.get("targetMemberEpoch")).isEqualTo("2");
        assertThat(groupPayload.get("contextGeneration")).isEqualTo("3");
        JsonNode groupMsg = (JsonNode) groupPayload.get("message");
        assertThat(groupMsg.has("clientMessageId")).isFalse();
        assertThat(groupMsg.path("senderType").asText()).isEqualTo("HUMAN");
        assertThat(groupMsg.path("inReplyTo").asText()).isEqualTo("m_98");

        var directPayload = (Map<String, Object>) payloads.get(1);
        assertThat(directPayload.get("targetMemberEpoch")).isEqualTo("1");
        JsonNode directMsg = (JsonNode) directPayload.get("message");
        assertThat(directMsg.has("clientMessageId")).isFalse();
        assertThat(directMsg.path("senderType").asText()).isEqualTo("HUMAN");
        assertThat(directMsg.path("inReplyTo").asText()).isEqualTo("m_98");
        assertThat(groupPayload).doesNotContainKey("replyInlineMaxBytes");
        assertThat(directPayload).doesNotContainKey("replyInlineMaxBytes");
    }

    @SuppressWarnings("unchecked")
    @Test
    void hostSessionAndDeliveryContextEmitLiveReplyInlineMaxBytesWithoutMaxTextBytes() {
        // 1. POST /api/v2/host/session emits capabilities.replyInlineMaxBytes and omits maxTextBytes.
        var humans = mock(HumanSession.class);
        var routes = mock(RealtimeRouter.class);
        var events = mock(ApplicationEventPublisher.class);
        var outbox = new Outbox(db, json, events, "events");
        var hostController = new Hosts(db, humans, routes, events, outbox, configStore);

        when(configStore.replyInlineMaxBytes()).thenReturn(512);
        String secret = "hs_live_secret";
        when(db.queryForList("SELECT * FROM bot_host WHERE host_id=? FOR UPDATE", "h_1"))
                .thenReturn(List.of(fields("host_id", "h_1", "enabled", 1, "deleted_at", null,
                        "secret_hash", ChatApi.hash(secret))));

        var loginReq = new MockHttpServletRequest("POST", "/api/v2/host/session");
        var loginResp = hostController.login(json.valueToTree(fields("hostId", "h_1", "hostSecret", secret)), loginReq);
        var capabilities = (Map<String, Object>) loginResp.get("capabilities");
        assertThat(capabilities)
                .containsEntry("replyInlineMaxBytes", 512)
                .doesNotContainKey("maxTextBytes");

        // 2. GET /api/v2/host/deliveries/{delivery}/context dynamically reflects updated threshold.
        setupTask("del_dyn", "r_dm", "DIRECT", null, "bot_1", "u_alice", "m_2", 2, 1, 0);
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of(
                textNode("m_2", 2, "u_alice", "HUMAN", "hi", null)));
        stubSimpleNames("bot_1", "u_alice");

        when(configStore.replyInlineMaxBytes()).thenReturn(512);
        assertThat(assembler.context("del_dyn", "0", request).get("replyInlineMaxBytes")).isEqualTo(512);

        when(configStore.replyInlineMaxBytes()).thenReturn(65536);
        assertThat(assembler.context("del_dyn", "0", request).get("replyInlineMaxBytes")).isEqualTo(65536);
    }

    private void setupGroupTask(String deliveryId, String roomId, String botId, String triggerUser,
                                String msgId, long seq, long targetEpoch, long joinAfter, String roomName) {
        setupTask(deliveryId, roomId, "GROUP", roomName, botId, triggerUser, msgId, seq, targetEpoch, joinAfter);
    }

    private void setupTask(String deliveryId, String roomId, String roomType, String roomName,
                           String botId, String triggerUser, String msgId, long seq, long targetEpoch, long joinAfter) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("delivery_id", deliveryId);
        task.put("host_id", "h_1");
        task.put("room_id", roomId);
        task.put("message_id", msgId);
        task.put("message_seq", BigInteger.valueOf(seq));
        task.put("trigger_user_id", triggerUser);
        task.put("target_bot_id", botId);
        task.put("target_member_epoch", BigInteger.valueOf(targetEpoch));
        when(tasks.findDelivery(deliveryId)).thenReturn(task);
        when(tasks.canReadInput(task)).thenReturn(true);

        Map<String, Object> roomRow = new LinkedHashMap<>();
        roomRow.put("room_type", roomType);
        roomRow.put("room_name", roomName);
        roomRow.put("join_after_seq", BigInteger.valueOf(joinAfter));
        when(db.queryForList(contains("FROM room r"), eq(botId), eq(BigInteger.valueOf(targetEpoch)), eq(roomId)))
                .thenReturn(List.of(roomRow));
    }

    private void stubSimpleNames(String... userIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String id : userIds) {
            rows.add(Map.of("id", id, "display_name", "Name_" + id,
                    "account_type", id.startsWith("bot_") ? "BOT" : "HUMAN"));
        }
        when(db.queryForList(startsWith("SELECT id, display_name, account_type FROM account WHERE id IN"), any(Object[].class)))
                .thenReturn(rows);
        when(db.queryForList(startsWith("SELECT user_id, nickname_in_room FROM room_member"), any(Object[].class)))
                .thenReturn(List.of());
    }

    private ObjectNode textNode(String id, long seq, String senderId, String senderType, String text, String inReplyTo) {
        ObjectNode node = json.createObjectNode();
        node.put("messageId", id);
        node.put("seq", Long.toString(seq));
        node.put("senderId", senderId);
        node.put("senderType", senderType);
        node.put("kind", "TEXT");
        node.putObject("body").put("text", text);
        node.putArray("mentions");
        if (inReplyTo != null) node.put("inReplyTo", inReplyTo);
        else node.putNull("inReplyTo");
        node.put("committedAt", "2026-12-25T01:00:00.000Z");
        return node;
    }

    private ObjectNode attachmentNode(String id, long seq, String senderId, String senderType, String kind,
                                      String attachmentId, String fileName, String contentType, long byteSize) {
        ObjectNode node = json.createObjectNode();
        node.put("messageId", id);
        node.put("seq", Long.toString(seq));
        node.put("senderId", senderId);
        node.put("senderType", senderType);
        node.put("kind", kind);
        node.putObject("body")
                .put("attachmentId", attachmentId)
                .put("fileName", fileName)
                .put("contentType", contentType)
                .put("byteSize", byteSize)
                .put("sha256", "a".repeat(64))
                .put("expiresAt", "2026-12-28T01:00:00.000Z");
        node.putArray("mentions");
        node.putNull("inReplyTo");
        node.put("committedAt", "2026-12-25T01:00:00.000Z");
        return node;
    }

    private Map<String, Object> dbTextRow(String id, long seq, String senderId, String senderType,
                                          String text, String inReplyTo) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("room_id", "r_grp");
        row.put("seq", BigInteger.valueOf(seq));
        row.put("sender_id", senderId);
        row.put("sender_type", senderType);
        row.put("kind", "TEXT");
        row.put("body_json", "{\"text\":\"" + text + "\"}");
        row.put("mentions_json", "[]");
        row.put("in_reply_to", inReplyTo);
        row.put("committed_at", LocalDateTime.of(2026, 12, 25, 1, 0, 0));
        return row;
    }
}
