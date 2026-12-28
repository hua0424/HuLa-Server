package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.isA;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #628 / #629 Dual-track isolation & zero-trigger regression:
 * 1) Proactive group message mentioning only humans ignores sourceRunId, persists & broadcasts mentions,
 *    returns 201 {roomId, messageId, seq, triggeredBots: []}, and creates ZERO bot_task records.
 * 2) OutboxRelayJob.consume() dual-track guard (#629):
 *    - BOT + hasTasks=false (even with mentions) skips tasks.triggers() (zero DB query for passive finish & human-only mentions);
 *    - BOT + hasTasks=true (explicit proactive Bot-to-Bot trigger) invokes tasks.triggers();
 *    - HUMAN with mentions (group) or hasTasks=true (direct) preserves triggers.
 */
class BotMessageZeroTriggerTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private Hosts hosts;
    private Outbox outbox;
    private MessageWindow window;
    private RoomSequence roomSequence;
    private MessageSender messageSender;
    private PlatformTransactionManager txManager;
    private DirectRoomsController directRooms;
    private HostBotCapabilityController controller;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        hosts = mock(Hosts.class);
        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        window = mock(MessageWindow.class);
        roomSequence = mock(RoomSequence.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        var sessions = mock(HumanSession.class);
        var attachmentService = new AttachmentService(db, mock(ObjectStoragePort.class), "259200", 900, 90);
        messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        var accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class),
                mock(AvatarController.class), true);
        var contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        var historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        directRooms = new DirectRoomsController(db, sessions, outbox, txManager,
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, roomSequence, messageSender, historyReader);
        var groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), null, roomSequence);
        var attachments = new AttachmentsController(db, sessions, mock(ObjectStoragePort.class),
                attachmentService, new BotPolicy("ALL"));
        controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, new BotPolicy("ALL"), roomSequence, messageSender, txManager);

        now = Instant.parse("2026-12-26T12:00:00Z");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq("r_group")).thenReturn(BigInteger.valueOf(88));
        when(roomSequence.effectiveLastSeq("r_group", BigInteger.valueOf(87))).thenReturn(BigInteger.valueOf(87));
        when(window.publish(anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
    }

    @Test
    void groupMessageMentioningOnlyHumansIgnoresSourceRunIdCommitsBroadcastsAndCreatesZeroTasks() throws Exception {
        // Active sender bot_1.
        Map<String, Object> botRow = new LinkedHashMap<>();
        botRow.put("id", "bot_1");
        botRow.put("username", "bot_1");
        botRow.put("display_name", "Bot 1");
        botRow.put("avatar_url", null);
        botRow.put("description", null);
        botRow.put("account_type", "BOT");
        botRow.put("owner_id", "u_owner");
        botRow.put("share_policy", "PUBLIC");
        botRow.put("enabled", 1);
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1"), eq("h_1")))
                .thenReturn(List.of(botRow));

        // Active group access for bot_1.
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_1"), eq("r_group")))
                .thenAnswer(inv -> {
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getBoolean("blocked")).thenReturn(false);
                    when(rs.getString("room_type")).thenReturn("GROUP");
                    when(rs.getString("role")).thenReturn("BOT");
                    when(rs.getBoolean("all_muted")).thenReturn(false);
                    when(rs.getObject("speak_muted_until")).thenReturn(null);
                    when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
                    when(rs.getString("member_epoch")).thenReturn("1");
                    when(rs.getString("join_after_seq")).thenReturn("0");
                    when(rs.getString("read_seq")).thenReturn("0");
                    when(rs.getString("last_seq")).thenReturn("87");
                    when(rs.getString("membership_version")).thenReturn("3");
                    when(rs.getString("direct_peer")).thenReturn(null);
                    when(rs.getBoolean("bot_peer")).thenReturn(false);
                    when(rs.getBoolean("bot_available")).thenReturn(false);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });

        // Mentions targets: active humans u_2 and u_3 (deduplicated).
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_group"), eq("u_2")))
                .thenReturn(List.of(mentionRow("HUMAN", null)));
        when(db.queryForList(contains("SELECT a.account_type,m.speak_muted_until"), eq("r_group"), eq("u_3")))
                .thenReturn(List.of(mentionRow("HUMAN", null)));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();

        mvc.perform(post("/api/v2/host/bots/bot_1/rooms/r_group/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "@Alice @Bob 同步一下进度",
                                  "mentions": ["u_2", "u_3", "u_2"],
                                  "sourceRunId": "ignored_when_no_bot_targets"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roomId").value("r_group"))
                .andExpect(jsonPath("$.messageId", isA(String.class)))
                .andExpect(jsonPath("$.seq").value("88"))
                .andExpect(jsonPath("$.triggeredBots").isArray())
                .andExpect(jsonPath("$.triggeredBots.length()").value(0))
                .andExpect(jsonPath("$.length()").value(4));

        // 1. Verify transient message carries senderType=BOT, deduplicated mentions, hasTasks=false, sourceRunId=null.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).write(eq("r_group"), eq(BigInteger.valueOf(88)), msgCaptor.capture(), isNull());
        verify(window).publish(eq("r_group"), anyMap(), isNull(), eq(false));
        JsonNode committedMsg = json.valueToTree(msgCaptor.getValue());
        assertThat(committedMsg.path("senderId").asText()).isEqualTo("bot_1");
        assertThat(committedMsg.path("senderType").asText()).isEqualTo("BOT");
        assertThat(committedMsg.path("kind").asText()).isEqualTo("TEXT");
        assertThat(committedMsg.path("mentions")).extracting(JsonNode::asText)
                .containsExactly("u_2", "u_3");

        // 2. Verify ZERO bot_task inserts occurred.
        verify(db, never()).update(contains("bot_task"), any(Object[].class));

        // 3. Feed committed message through OutboxRelayJob.consume(): broadcasts to humans AND skips tasks.triggers()!
        var relayRoutes = mock(RealtimeRouter.class);
        var relayMembers = mock(RoomMembersCache.class);
        var relayTasks = mock(BotTasks.class);
        when(relayMembers.activeHumans("r_group")).thenReturn(List.of(
                new RoomMembersCache.Member("u_owner", "1", BigInteger.ZERO),
                new RoomMembersCache.Member("u_2", "1", BigInteger.ZERO)));
        when(relayRoutes.onlineBatch(anyCollection())).thenReturn(Map.of(
                "u_owner", Map.of("ce_owner", json.valueToTree(fields("sessionId", "s_o", "podUid", "gw-1"))),
                "u_2", Map.of("ce_2", json.valueToTree(fields("sessionId", "s_2", "podUid", "gw-1")))));
        var relay = new OutboxRelayJob(db, relayRoutes, outbox, relayMembers,
                "namesrv:9876", "events", "ws", "core-1");
        ReflectionTestUtils.setField(relay, "tasks", relayTasks);

        JsonNode mqEvent = json.valueToTree(fields(
                "eventId", "ev_bot_mention_1",
                "roomId", "r_group",
                "sourceRunId", null,
                "hasTasks", false,
                "deliverUntil", System.currentTimeMillis() + 60_000,
                "message", committedMsg));
        relay.consume("chat.message.committed", mqEvent);

        // Both active human members receive chat.message with full mentions preserved via onlineBatch + deliverToRoutes.
        var payloadCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(relayRoutes).deliverToRoutes(eq("ev_bot_mention_1"), eq("u_owner"), anyMap(), isNull(), eq("chat.message"),
                payloadCaptor.capture(), anyMap());
        verify(relayRoutes).deliverToRoutes(eq("ev_bot_mention_1"), eq("u_2"), anyMap(), isNull(), eq("chat.message"),
                any(JsonNode.class), anyMap());
        assertThat(payloadCaptor.getValue().at("/message/mentions")).extracting(JsonNode::asText)
                .containsExactly("u_2", "u_3");
        verify(relayRoutes).dispatch(anyMap());

        // Dual-track guard: hasTasks=false for BOT sender MUST NOT invoke tasks.triggers()!
        verifyNoInteractions(relayTasks);
    }

    @Test
    void outboxRelayJobEnforcesDualTrackGuardForBotAndPreservesHumanTriggers() throws Exception {
        var relayRoutes = mock(RealtimeRouter.class);
        var relayMembers = mock(RoomMembersCache.class);
        var relayTasks = mock(BotTasks.class);
        when(relayMembers.activeHumans(anyString())).thenReturn(List.of(
                new RoomMembersCache.Member("u_1", "1", BigInteger.ZERO)));
        var relay = new OutboxRelayJob(db, relayRoutes, outbox, relayMembers,
                "namesrv:9876", "events", "ws", "core-1");
        ReflectionTestUtils.setField(relay, "tasks", relayTasks);

        // 1. BOT passive finish (hasTasks=false, mentions=[]) -> skips tasks.triggers() with zero DB query.
        relay.consume("chat.message.committed", messageEvent("ev_bot_finish", "r_grp", "bot_1", "BOT", false, List.of()));
        verify(relayTasks, never()).triggers(eq("ev_bot_finish"), any(), anyMap());

        // 2. BOT message with hasTasks=false even if mentions contains bots -> skips tasks.triggers()!
        relay.consume("chat.message.committed", messageEvent("ev_bot_no_tasks", "r_grp", "bot_1", "BOT", false, List.of("bot_2")));
        verify(relayTasks, never()).triggers(eq("ev_bot_no_tasks"), any(), anyMap());

        // 3. BOT explicit proactive trigger with hasTasks=true -> MUST invoke tasks.triggers()!
        relay.consume("chat.message.committed", messageEvent("ev_bot_trigger", "r_grp", "bot_1", "BOT", true, List.of("bot_2")));
        verify(relayTasks, times(1)).triggers(eq("ev_bot_trigger"), any(), anyMap());

        // 4. HUMAN message in group room with mentions -> regression: MUST invoke tasks.triggers().
        relay.consume("chat.message.committed", messageEvent("ev_hum_grp", "r_grp", "u_1", "HUMAN", false, List.of("bot_2")));
        verify(relayTasks, times(1)).triggers(eq("ev_hum_grp"), any(), anyMap());

        // 5. HUMAN message in direct room with hasTasks=true -> regression: MUST invoke tasks.triggers().
        relay.consume("chat.message.committed", messageEvent("ev_hum_dir", "r_dir", "u_1", "HUMAN", true, List.of()));
        verify(relayTasks, times(1)).triggers(eq("ev_hum_dir"), any(), anyMap());

        // 6. HUMAN message in group room with no mentions and hasTasks=false -> skips tasks.triggers().
        relay.consume("chat.message.committed", messageEvent("ev_hum_plain", "r_grp", "u_1", "HUMAN", false, List.of()));
        verify(relayTasks, never()).triggers(eq("ev_hum_plain"), any(), anyMap());
    }

    private JsonNode messageEvent(String eventId, String roomId, String senderId, String senderType,
                                  boolean hasTasks, List<String> mentions) {
        return json.valueToTree(fields(
                "eventId", eventId,
                "roomId", roomId,
                "sourceRunId", null,
                "hasTasks", hasTasks,
                "deliverUntil", System.currentTimeMillis() + 60_000,
                "message", fields(
                        "messageId", "m_" + eventId,
                        "seq", "10",
                        "senderId", senderId,
                        "senderType", senderType,
                        "kind", "TEXT",
                        "body", fields("text", "hello"),
                        "mentions", mentions,
                        "inReplyTo", null,
                        "committedAt", "2026-12-26T12:00:00.000Z")));
    }

    private Map<String, Object> mentionRow(String accountType, Timestamp speakMutedUntil) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("account_type", accountType);
        row.put("speak_muted_until", speakMutedUntil);
        row.put("db_now", Timestamp.from(now));
        return row;
    }
}
