package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.isA;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #628 Core Test Group 1:
 * Bot proactive direct room opening (POST /api/v2/host/bots/{botId}/rooms/direct)
 * and proactive message sending (POST /api/v2/host/bots/{botId}/rooms/{roomId}/messages),
 * covering direct/group policies, #618 revocation/PRIVATE/owner exemption, peer active checks,
 * user_block, group ROOM_MUTED / MEMBER_MUTED, mentions/inReplyTo validation, MIXED attachments,
 * shared MessageBody.parseBotContent, and DirectRoomsController.openDirectRoom transactional rollback.
 */
class HostBotProactiveSendTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession sessions;
    private Hosts hosts;
    private Outbox outbox;
    private MessageWindow window;
    private SendReceipts receipts;
    private RoomMembersCache roomMembers;
    private RoomSequence roomSequence;
    private ObjectStoragePort storage;
    private AttachmentService attachmentService;
    private MessageSender messageSender;
    private PlatformTransactionManager txManager;
    private AccountController accounts;
    private ContactsController contacts;
    private DirectRoomsController directRooms;
    private GroupRoomsController groupRooms;
    private RoomHistoryReader historyReader;
    private AttachmentsController attachments;
    private HostBotCapabilityController controller;
    private MockHttpServletRequest request;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        sessions = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        window = mock(MessageWindow.class);
        receipts = mock(SendReceipts.class);
        roomMembers = mock(RoomMembersCache.class);
        roomSequence = mock(RoomSequence.class);
        storage = mock(ObjectStoragePort.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        attachmentService = new AttachmentService(db, storage, "259200", 900, 90);
        messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class),
                mock(AvatarController.class), true);
        contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        directRooms = new DirectRoomsController(db, sessions, outbox, txManager,
                window, receipts, new BotPolicy("ALL"), roomMembers, roomSequence, messageSender, historyReader);
        groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), roomMembers, roomSequence);
        attachments = new AttachmentsController(db, sessions, storage, attachmentService, new BotPolicy("ALL"));
        controller = newController(new BotPolicy("ALL"));

        request = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_1/rooms/direct");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "req_628");
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        now = Instant.parse("2026-12-26T12:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq(anyString())).thenReturn(BigInteger.valueOf(42));
    }

    private HostBotCapabilityController newController(BotPolicy botPolicy) {
        return new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments, botPolicy, roomSequence, messageSender, txManager);
    }

    @Test
    void openDirectRoomReturns201ForNewAnd200ForExistingWithExactFourTopLevelStringFields() throws Exception {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        stubFriendship("bot_1", "u_friend", true);
        stubActivePeer("u_friend", true);
        stubBlocked("bot_1", "u_friend", false);

        // 1. New direct room -> 201 Created, exact 4 top-level JSON String fields.
        final String[] capturedRoomId = new String[1];
        when(db.update(contains("INSERT INTO room (id,room_type,direct_pair_key"), anyString(), eq("bot_1:u_friend")))
                .thenAnswer(inv -> {
                    capturedRoomId[0] = inv.getArgument(1);
                    return 1;
                });
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("bot_1:u_friend")))
                .thenAnswer(inv -> capturedRoomId[0]);
        stubAccess("bot_1", null, "DIRECT", "BOT", false, null, "u_friend", 0L, 0L, false);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();

        mvc.perform(post("/api/v2/host/bots/bot_1/rooms/direct")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peerUserId\":\"u_friend\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roomId", isA(String.class)))
                .andExpect(jsonPath("$.roomType").value("DIRECT"))
                .andExpect(jsonPath("$.memberEpoch").value("1"))
                .andExpect(jsonPath("$.membershipVersion").value("2"))
                .andExpect(jsonPath("$.length()").value(4));

        verify(roomMembers).evictAfterCommit(capturedRoomId[0]);
        verify(db, times(2)).update(contains("INSERT INTO room_member"), eq(capturedRoomId[0]), anyString(), anyString());

        // 2. Existing direct room -> 200 OK, same 4 top-level JSON String fields, no duplicate room_member insert.
        clearInvocations(roomMembers, db);
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        stubFriendship("bot_1", "u_friend", true);
        stubActivePeer("u_friend", true);
        stubBlocked("bot_1", "u_friend", false);
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("bot_1:u_friend")))
                .thenReturn("r_existing");
        stubAccess("bot_1", "r_existing", "DIRECT", "BOT", false, null, "u_friend", 0L, 10L, false);

        mvc.perform(post("/api/v2/host/bots/bot_1/rooms/direct")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peerUserId\":\"u_friend\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value("r_existing"))
                .andExpect(jsonPath("$.roomType").value("DIRECT"))
                .andExpect(jsonPath("$.memberEpoch").value("1"))
                .andExpect(jsonPath("$.membershipVersion").value("2"))
                .andExpect(jsonPath("$.length()").value(4));

        verify(db, never()).update(contains("INSERT INTO room_member"), any(), any(), any());
    }

    @Test
    void openDirectRoomEnforcesSelf400PoliciesRevocationOwnerExemptionPeerActive404AndUserBlock403() {
        // 1. Self direct -> 400 INVALID_ARGUMENT.
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "bot_1")), request));

        // 2. BotMode.OFF -> 403 BOT_POLICY_DENIED.
        var offController = newController(new BotPolicy("OFF"));
        stubFriendship("bot_1", "u_friend", true);
        assertProblem(403, "BOT_POLICY_DENIED",
                () -> offController.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_friend")), request));

        // 3. BotMode.DIRECT_ONLY -> allowed for direct room.
        var directOnlyController = newController(new BotPolicy("DIRECT_ONLY"));
        stubActivePeer("u_friend", true);
        stubBlocked("bot_1", "u_friend", false);
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("bot_1:u_friend"))).thenReturn("r_dir_only");
        stubAccess("bot_1", "r_dir_only", "DIRECT", "BOT", false, null, "u_friend", 0L, 0L, false);
        assertThat(directOnlyController.openDirectRoom("bot_1",
                json.valueToTree(fields("peerUserId", "u_friend")), request).getStatusCode().value()).isEqualTo(200);

        // 4. #618 switched to PRIVATE: non-owner -> 403 BOT_PRIVATE; owner -> exempt and allowed!
        stubActiveBot("h_1", "bot_1", "u_owner", "PRIVATE");
        stubFriendship("bot_1", "u_friend", true);
        assertProblem(403, "BOT_PRIVATE",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_friend")), request));

        stubActivePeer("u_owner", true);
        stubBlocked("bot_1", "u_owner", false);
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("bot_1:u_owner"))).thenReturn("r_owner");
        stubAccess("bot_1", "r_owner", "DIRECT", "BOT", false, null, "u_owner", 0L, 0L, false);
        var ownerResp = controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_owner")), request);
        assertThat(ownerResp.getStatusCode().value()).isEqualTo(200);
        assertThat(ownerResp.getBody()).containsEntry("roomId", "r_owner");

        // 5. #618 friendship revoked (non-friend) -> 403 BOT_NOT_FRIEND.
        stubActiveBot("h_1", "bot_1", "u_owner", "APPROVAL");
        stubFriendship("bot_1", "u_revoked", false);
        assertProblem(403, "BOT_NOT_FRIEND",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_revoked")), request));

        // 6. Inactive/missing human or disabled Bot peer -> 404 ROOM_FORBIDDEN; active Bot peer -> 403 BOT_POLICY_DENIED (#629).
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        stubFriendship("bot_1", "u_disabled", true);
        stubPeerAccount("u_disabled", "HUMAN", "DISABLED");
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_disabled")), request));

        stubFriendship("bot_1", "bot_disabled", true);
        stubPeerAccount("bot_disabled", "BOT", "DISABLED");
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "bot_disabled")), request));

        stubFriendship("bot_1", "bot_peer", true);
        stubPeerAccount("bot_peer", "BOT", "ACTIVE");
        assertProblem(403, "BOT_POLICY_DENIED",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "bot_peer")), request));

        // 7. Bidirectional user_block -> 403 USER_BLOCKED.
        stubFriendship("bot_1", "u_blocked", true);
        stubActivePeer("u_blocked", true);
        stubBlocked("bot_1", "u_blocked", true);
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("bot_1:u_blocked"))).thenReturn("r_blk");
        assertProblem(403, "USER_BLOCKED",
                () -> controller.openDirectRoom("bot_1", json.valueToTree(fields("peerUserId", "u_blocked")), request));
    }

    @Test
    void directAndOpenDirectRoomHaveRealReadCommittedTransactionAndRollbackOrphanRoomForNonFriends() throws Exception {
        // 1. Both direct() and openDirectRoom() declare @Transactional(isolation = READ_COMMITTED).
        Method directMethod = DirectRoomsController.class.getDeclaredMethod(
                "direct", JsonNode.class, jakarta.servlet.http.HttpServletRequest.class);
        Method openMethod = DirectRoomsController.class.getDeclaredMethod(
                "openDirectRoom", String.class, String.class);
        assertThat(directMethod.getAnnotation(Transactional.class)).isNotNull();
        assertThat(directMethod.getAnnotation(Transactional.class).isolation()).isEqualTo(Isolation.READ_COMMITTED);
        assertThat(openMethod.getAnnotation(Transactional.class)).isNotNull();
        assertThat(openMethod.getAnnotation(Transactional.class).isolation()).isEqualTo(Isolation.READ_COMMITTED);

        // 2. Wire real Spring AOP TransactionInterceptor proxy and verify rollback when non-friend throws 404.
        var proxyTxManager = mock(PlatformTransactionManager.class);
        var defCaptor = ArgumentCaptor.forClass(TransactionDefinition.class);
        when(proxyTxManager.getTransaction(defCaptor.capture())).thenAnswer(inv -> new SimpleTransactionStatus());
        var txInterceptor = new TransactionInterceptor();
        txInterceptor.setTransactionManager(proxyTxManager);
        txInterceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource(false));
        var factory = new ProxyFactory(directRooms);
        factory.setProxyTargetClass(true);
        factory.addAdvice(txInterceptor);
        DirectRoomsController proxied = (DirectRoomsController) factory.getProxy();

        final String[] orphanId = new String[1];
        when(db.update(contains("INSERT INTO room (id,room_type,direct_pair_key"), anyString(), eq("u_1:u_2")))
                .thenAnswer(inv -> {
                    orphanId[0] = inv.getArgument(1);
                    return 1;
                });
        when(db.queryForObject(contains("SELECT id FROM room WHERE direct_pair_key=? FOR UPDATE"),
                eq(String.class), eq("u_1:u_2"))).thenAnswer(inv -> orphanId[0]);
        stubBlocked("u_1", "u_2", false);
        stubFriendship("u_1", "u_2", false);

        // Human POST /api/v2/rooms/direct delegates to openDirectRoom and rolls back on 404 ROOM_FORBIDDEN.
        var humanReq = new MockHttpServletRequest("POST", "/api/v2/rooms/direct");
        when(sessions.require(humanReq)).thenReturn(new HumanSession.Session("s_1", "u_1", "H5", Instant.MAX, Map.of()));
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> proxied.direct(json.valueToTree(fields("peerUserId", "u_2")), humanReq));
        verify(proxyTxManager, times(1)).rollback(any(TransactionStatus.class));
        verify(proxyTxManager, never()).commit(any(TransactionStatus.class));
        assertThat(defCaptor.getValue().getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);

        // Direct cross-bean call to openDirectRoom also runs in READ_COMMITTED and rolls back on 404 ROOM_FORBIDDEN.
        clearInvocations(proxyTxManager);
        assertProblem(404, "ROOM_FORBIDDEN", () -> proxied.openDirectRoom("u_1", "u_2"));
        verify(proxyTxManager, times(1)).rollback(any(TransactionStatus.class));
        verify(proxyTxManager, never()).commit(any(TransactionStatus.class));

        // Human regression: friend direct open commits and returns 201 with 4 fields.
        clearInvocations(proxyTxManager);
        stubFriendship("u_1", "u_2", true);
        stubAccess("u_1", null, "DIRECT", "MEMBER", false, null, "u_2", 0L, 0L, false);
        var humanOk = proxied.direct(json.valueToTree(fields("peerUserId", "u_2")), humanReq);
        assertThat(humanOk.getStatusCode().value()).isEqualTo(201);
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) humanOk.getBody();
        assertThat(body).containsOnlyKeys("roomId", "roomType", "memberEpoch", "membershipVersion");
        verify(proxyTxManager, times(1)).commit(any(TransactionStatus.class));
    }

    @Test
    void sendMessageEnforcesGroupMuteMemberMuteBlockPoliciesRevocationPrivateDirectMentionsAndMixedOrder() throws Exception {
        Method sendMethod = HostBotCapabilityController.class.getDeclaredMethod(
                "sendMessage", String.class, String.class, JsonNode.class, jakarta.servlet.http.HttpServletRequest.class);
        assertThat(sendMethod.isAnnotationPresent(Transactional.class)).isFalse();

        // 0. Expired host token -> 401 AUTH_EXPIRED; cross-host/disabled bot -> 404 BOT_NOT_FOUND.
        when(hosts.require(request)).thenThrow(ChatApi.problem(401, "AUTH_EXPIRED"));
        assertProblem(401, "AUTH_EXPIRED", () -> controller.sendMessage("bot_1", "r_group",
                json.valueToTree(fields("text", "hello")), request));
        reset(hosts);
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_missing"), eq("h_1")))
                .thenReturn(List.of());
        assertProblem(404, "BOT_NOT_FOUND", () -> controller.sendMessage("bot_missing", "r_group",
                json.valueToTree(fields("text", "hello")), request));

        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");

        // 1. Group allMuted=true -> 403 ROOM_MUTED (proactive Bot does NOT bypass all_muted).
        stubAccess("bot_1", "r_all_muted", "GROUP", "BOT", true, null, null, 0L, 10L, false);
        assertProblem(403, "ROOM_MUTED", () -> controller.sendMessage("bot_1", "r_all_muted",
                json.valueToTree(fields("text", "hello")), request));

        // 2. Group member speak_muted_until active -> 403 MEMBER_MUTED (takes precedence over allMuted).
        stubAccess("bot_1", "r_mem_muted", "GROUP", "BOT", true, now.plusSeconds(600), null, 0L, 10L, false);
        assertProblem(403, "MEMBER_MUTED", () -> controller.sendMessage("bot_1", "r_mem_muted",
                json.valueToTree(fields("text", "hello")), request));

        // 3. Direct room user_block -> 403 USER_BLOCKED.
        stubAccess("bot_1", "r_dir_blk", "DIRECT", "BOT", false, null, "u_2", 0L, 10L, true);
        assertProblem(403, "USER_BLOCKED", () -> controller.sendMessage("bot_1", "r_dir_blk",
                json.valueToTree(fields("text", "hello")), request));

        // 4. Group with BotMode.DIRECT_ONLY -> 403 BOT_POLICY_DENIED.
        var directOnlyController = newController(new BotPolicy("DIRECT_ONLY"));
        stubAccess("bot_1", "r_group", "GROUP", "BOT", false, null, null, 0L, 10L, false);
        assertProblem(403, "BOT_POLICY_DENIED", () -> directOnlyController.sendMessage("bot_1", "r_group",
                json.valueToTree(fields("text", "hello")), request));

        // 5. Direct room #618 revocation & PRIVATE & inactive/BOT peer checks at messages entry.
        stubAccess("bot_1", "r_dir", "DIRECT", "BOT", false, null, "u_2", 0L, 10L, false);
        stubActiveBot("h_1", "bot_1", "u_owner", "PRIVATE");
        stubFriendship("bot_1", "u_2", true);
        stubActivePeer("u_2", true);
        assertProblem(403, "BOT_PRIVATE", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi")), request));

        stubActiveBot("h_1", "bot_1", "u_owner", "APPROVAL");
        stubFriendship("bot_1", "u_2", false);
        assertProblem(403, "BOT_NOT_FRIEND", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi")), request));

        stubFriendship("bot_1", "u_2", true);
        stubActivePeer("u_2", false);
        assertProblem(404, "ROOM_FORBIDDEN", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi")), request));

        stubAccess("bot_1", "r_dir_bot", "DIRECT", "BOT", false, null, "bot_peer", 0L, 10L, false);
        stubPeerAccount("bot_peer", "BOT", "ACTIVE");
        assertProblem(403, "BOT_POLICY_DENIED", () -> controller.sendMessage("bot_1", "r_dir_bot",
                json.valueToTree(fields("text", "hi")), request));

        // 6. Direct room forbids non-empty mentions (400 INVALID_ARGUMENT), explicit null mentions/inReplyTo -> 400,
        // and invalid inReplyTo (not in window or archive) -> 400.
        stubActivePeer("u_2", true);
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi", "mentions", List.of("u_2"))), request));
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi", "mentions", null)), request));
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi", "inReplyTo", null)), request));
        when(window.read(new MessageWindow.Range("r_dir", BigInteger.ZERO, BigInteger.TEN, 0)))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM chat_message WHERE id=? AND room_id=?"),
                eq(BigInteger.class), eq("m_missing"), eq("r_dir")))
                .thenReturn(List.of());
        assertProblem(400, "INVALID_ARGUMENT", () -> controller.sendMessage("bot_1", "r_dir",
                json.valueToTree(fields("text", "hi", "inReplyTo", "m_missing")), request));

        // 7. BotMode.DIRECT_ONLY allows direct message WITH MIXED attachments (textOnly=true -> no attachment fork!).
        byte[] realPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};
        var mdRow = pendingAttachmentRow("att_md", "r_dir", "bot_1", BigInteger.ONE, "full.md", "text/markdown; charset=utf-8", 4096L);
        var pngRow = pendingAttachmentRow("att_png", "r_dir", "bot_1", BigInteger.ONE, "chart.png", "image/png", 12L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_md")).thenReturn(List.of(mdRow));
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_png")).thenReturn(List.of(pngRow));
        when(storage.statObject(STAGING, "att_md")).thenReturn(new ObjectStoragePort.ObjectStat(4096L, "text/markdown; charset=utf-8"));
        when(storage.statObject(STAGING, "att_png")).thenReturn(new ObjectStoragePort.ObjectStat(12L, "image/png"));
        when(storage.getRange(STAGING, "att_png", 0L, 12L)).thenReturn(new ByteArrayInputStream(realPng));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_md"), eq("att_png")))
                .thenReturn(List.of(mdRow, pngRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        // Valid unarchived inReplyTo in Redis window (DB point lookup misses, falls back to Redis).
        when(db.queryForList(contains("FROM chat_message WHERE id=? AND room_id=?"),
                eq(BigInteger.class), eq("m_prev"), eq("r_dir")))
                .thenReturn(List.of());
        ObjectNode targetMsg = json.createObjectNode().put("messageId", "m_prev").put("seq", "5");
        when(window.read(new MessageWindow.Range("r_dir", BigInteger.ZERO, BigInteger.TEN, 0)))
                .thenReturn(List.of(targetMsg));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(directOnlyController)
                .setControllerAdvice(new ChatErrors())
                .build();

        mvc.perform(post("/api/v2/host/bots/bot_1/rooms/r_dir/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "text": "Preview line1\\r\\nline2",
                                  "attachments": [
                                    {"attachmentId": "att_md", "role": "FULL_TEXT"},
                                    {"attachmentId": "att_png"}
                                  ],
                                  "mentions": [],
                                  "inReplyTo": "m_prev"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roomId").value("r_dir"))
                .andExpect(jsonPath("$.messageId", isA(String.class)))
                .andExpect(jsonPath("$.seq").value("42"))
                .andExpect(jsonPath("$.triggeredBots").isArray())
                .andExpect(jsonPath("$.triggeredBots.length()").value(0))
                .andExpect(jsonPath("$.length()").value(4))
                .andExpect(jsonPath("$.committedAt").doesNotExist())
                .andExpect(jsonPath("$.message").doesNotExist())
                .andExpect(jsonPath("$.receipt").doesNotExist())
                .andExpect(jsonPath("$.deliveries").doesNotExist());

        // Strict ordering: stageAttachments (statObject + copyObject) runs OUTSIDE tx, THEN short tx binds & stages!
        var ordered = inOrder(storage, txManager, window);
        ordered.verify(storage).statObject(STAGING, "att_md");
        ordered.verify(storage).statObject(STAGING, "att_png");
        ordered.verify(storage).copyObject(STAGING, "att_md", ATTACHMENTS, "att_md");
        ordered.verify(storage).copyObject(STAGING, "att_png", ATTACHMENTS, "att_png");
        ordered.verify(txManager).getTransaction(any());
        ordered.verify(window).stage(eq("r_dir"), eq(BigInteger.valueOf(42)), anyMap(), isNull(), eq(false));
        ordered.verify(txManager).commit(any(TransactionStatus.class));

        // Verify staged message metadata & no SendReceipts / no clientMessageId / no bot_task.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_dir"), eq(BigInteger.valueOf(42)), msgCaptor.capture(), isNull(), eq(false));
        JsonNode stagedMsg = json.valueToTree(msgCaptor.getValue());
        assertThat(stagedMsg.path("senderId").asText()).isEqualTo("bot_1");
        assertThat(stagedMsg.path("senderType").asText()).isEqualTo("BOT");
        assertThat(stagedMsg.path("kind").asText()).isEqualTo("MIXED");
        assertThat(stagedMsg.path("inReplyTo").asText()).isEqualTo("m_prev");
        assertThat(stagedMsg.has("clientMessageId")).isFalse();
        assertThat(stagedMsg.at("/body/text").asText()).isEqualTo("Preview line1\nline2");
        assertThat(stagedMsg.at("/body/attachments").size()).isEqualTo(2);
        assertThat(stagedMsg.at("/body/attachments/0/role").asText()).isEqualTo("FULL_TEXT");
        assertThat(stagedMsg.at("/body/attachments/1/kind").asText()).isEqualTo("IMAGE");
        assertThat(stagedMsg.at("/body/attachments/1").has("role")).isFalse();
        verifyNoInteractions(receipts);
        verify(db, never()).update(contains("INSERT INTO bot_task"), any(Object[].class));
    }

    @Test
    void stagedSendRevalidatesInShortTxRejectsEpochOrPermissionChangeWithoutBindingOrWindowWriteAndKeepsTextFastPath() throws Exception {
        // 1. Member epoch changed during out-of-tx OSS staging (1 -> 2) -> rejected inside short tx with 404 ROOM_FORBIDDEN.
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        var attRow = pendingAttachmentRow("att_epoch", "r_grp", "bot_1", BigInteger.ONE, "report.txt", "text/plain", 64L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_epoch")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_epoch")).thenReturn(new ObjectStoragePort.ObjectStat(64L, "text/plain"));
        when(roomSequence.effectiveLastSeq(eq("r_grp"), any())).thenReturn(BigInteger.TEN);
        final int[] groupCalls = {0};
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_1"), eq("r_grp")))
                .thenAnswer(inv -> {
                    int call = ++groupCalls[0];
                    var rs = mockAccessResultSet("GROUP", "BOT", false, null, null, call == 1 ? 1L : 2L, 0L, 10L, false);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });

        var attBody = json.valueToTree(fields(
                "text", "report",
                "attachments", List.of(fields("attachmentId", "att_epoch"))));
        assertProblem(404, "ROOM_FORBIDDEN", () -> controller.sendMessage("bot_1", "r_grp", attBody, request));

        var epochOrder = inOrder(storage, txManager);
        epochOrder.verify(storage).statObject(STAGING, "att_epoch");
        epochOrder.verify(storage).copyObject(STAGING, "att_epoch", ATTACHMENTS, "att_epoch");
        epochOrder.verify(txManager).getTransaction(any());
        epochOrder.verify(txManager).rollback(any(TransactionStatus.class));
        verify(txManager, never()).commit(any(TransactionStatus.class));
        verify(db, never()).update(contains("SET state='BOUND'"), any(Object[].class));
        verifyNoInteractions(window);

        // 2. Group turned all_muted=true during out-of-tx staging -> rejected inside short tx with 403 ROOM_MUTED.
        clearInvocations(storage, txManager, db, window);
        groupCalls[0] = 0;
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_1"), eq("r_grp")))
                .thenAnswer(inv -> {
                    int call = ++groupCalls[0];
                    var rs = mockAccessResultSet("GROUP", "BOT", call > 1, null, null, 1L, 0L, 10L, false);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });

        assertProblem(403, "ROOM_MUTED", () -> controller.sendMessage("bot_1", "r_grp", attBody, request));

        var muteOrder = inOrder(storage, txManager);
        muteOrder.verify(storage).copyObject(STAGING, "att_epoch", ATTACHMENTS, "att_epoch");
        muteOrder.verify(txManager).getTransaction(any());
        muteOrder.verify(txManager).rollback(any(TransactionStatus.class));
        verify(txManager, never()).commit(any(TransactionStatus.class));
        verify(db, never()).update(contains("SET state='BOUND'"), any(Object[].class));
        verifyNoInteractions(window);

        // 3. Direct room sharePolicy switched to PRIVATE during out-of-tx staging -> rejected inside short tx with 403 BOT_PRIVATE.
        clearInvocations(storage, txManager, db, window);
        Map<String, Object> publicBot = activeBotRow("bot_1", "u_owner", "PUBLIC");
        Map<String, Object> privateBot = activeBotRow("bot_1", "u_owner", "PRIVATE");
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1"), eq("h_1")))
                .thenReturn(List.of(publicBot), List.of(privateBot));
        stubFriendship("bot_1", "u_2", true);
        stubActivePeer("u_2", true);
        stubAccess("bot_1", "r_dir_recheck", "DIRECT", "BOT", false, null, "u_2", 0L, 10L, false);
        var dirAttRow = pendingAttachmentRow("att_dir", "r_dir_recheck", "bot_1", BigInteger.ONE, "doc.txt", "text/plain", 32L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_dir")).thenReturn(List.of(dirAttRow));
        when(storage.statObject(STAGING, "att_dir")).thenReturn(new ObjectStoragePort.ObjectStat(32L, "text/plain"));

        var dirBody = json.valueToTree(fields(
                "text", "hi",
                "attachments", List.of(fields("attachmentId", "att_dir"))));
        assertProblem(403, "BOT_PRIVATE", () -> controller.sendMessage("bot_1", "r_dir_recheck", dirBody, request));

        var policyOrder = inOrder(storage, txManager);
        policyOrder.verify(storage).copyObject(STAGING, "att_dir", ATTACHMENTS, "att_dir");
        policyOrder.verify(txManager).getTransaction(any());
        policyOrder.verify(txManager).rollback(any(TransactionStatus.class));
        verify(txManager, never()).commit(any(TransactionStatus.class));
        verify(db, never()).update(contains("SET state='BOUND'"), any(Object[].class));
        verifyNoInteractions(window);

        // 4. Pure-text fast path keeps zero transaction, skips SELECT UTC_TIMESTAMP(3), uses commitTransient (write + publish),
        //    and single requireActiveBot/access check (no duplicate queries).
        clearInvocations(storage, txManager, db, window);
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC");
        stubAccess("bot_1", "r_text_fast", "GROUP", "BOT", false, null, null, 0L, 10L, false);
        when(window.publish(eq("r_text_fast"), anyMap(), isNull(), eq(false))).thenReturn(true);
        var textResp = controller.sendMessage("bot_1", "r_text_fast",
                json.valueToTree(fields("text", "fast plain text")), request);
        assertThat(textResp.getStatusCode().value()).isEqualTo(201);
        assertThat(textResp.getBody()).containsOnlyKeys("roomId", "messageId", "seq", "triggeredBots");
        assertThat(textResp.getBody().get("triggeredBots")).isEqualTo(List.of());
        verifyNoInteractions(txManager);
        verify(db, never()).queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        verify(db, times(1)).queryForList(contains("FROM bot b JOIN account a"), eq("bot_1"), eq("h_1"));
        verify(db, times(1)).query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_1"), eq("r_text_fast"));
        verify(window, times(1)).write(eq("r_text_fast"), eq(BigInteger.valueOf(42)), anyMap(), isNull());
        verify(window, times(1)).publish(eq("r_text_fast"), anyMap(), isNull(), eq(false));
        verify(window, never()).stage(anyString(), any(), anyMap(), any(), anyBoolean());
    }

    @Test
    void parseBotContentEnforcesByteCapNonEmptyAttachmentLimitsDedupAndSingleFullText() {
        String exact262144 = "中".repeat(87_381) + "a";
        assertThat(exact262144.getBytes(StandardCharsets.UTF_8).length).isEqualTo(262_144);

        // Exact 262_144 UTF-8 bytes + CRLF normalization succeeds.
        var okText = MessageBody.parseBotContent(json.valueToTree("a\r\nb"), null);
        assertThat(okText.text()).isEqualTo("a\nb");
        assertThat(okText.attachmentIds()).isEmpty();
        var okExact = MessageBody.parseBotContent(json.valueToTree(exact262144), json.createArrayNode());
        assertThat(okExact.text()).isEqualTo(exact262144);

        // Blank text + 1 attachment -> drops blank text, keeps attachment.
        var blankWithAtt = MessageBody.parseBotContent(
                json.valueToTree("  \n\t "),
                json.valueToTree(List.of(fields("attachmentId", "att_1", "role", null))));
        assertThat(blankWithAtt.text()).isNull();
        assertThat(blankWithAtt.attachmentIds()).containsExactly("att_1");
        assertThat(blankWithAtt.rolesById()).isEmpty();

        // Empty / blank without attachments -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, null));
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(json.valueToTree("   "), null));
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.createArrayNode()));

        // Over 262_144 UTF-8 bytes -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(json.valueToTree(exact262144 + "x"), null));

        // Explicit null text or non-array attachments -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(
                json.nullNode(), json.valueToTree(List.of(fields("attachmentId", "att_1")))));
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(
                json.valueToTree("hi"), json.nullNode()));

        // > 5 attachments -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.valueToTree(List.of(
                fields("attachmentId", "att_1"), fields("attachmentId", "att_2"),
                fields("attachmentId", "att_3"), fields("attachmentId", "att_4"),
                fields("attachmentId", "att_5"), fields("attachmentId", "att_6")))));

        // Duplicate attachmentId -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.valueToTree(List.of(
                fields("attachmentId", "att_1"), fields("attachmentId", "att_1")))));

        // Two FULL_TEXT roles -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.valueToTree(List.of(
                fields("attachmentId", "att_1", "role", "FULL_TEXT"),
                fields("attachmentId", "att_2", "role", "FULL_TEXT")))));

        // Unknown role or extra field -> 400.
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.valueToTree(List.of(
                fields("attachmentId", "att_1", "role", "INLINE")))));
        assertProblem(400, "INVALID_ARGUMENT", () -> MessageBody.parseBotContent(null, json.valueToTree(List.of(
                fields("attachmentId", "att_1", "extra", "nope")))));
    }

    private Map<String, Object> activeBotRow(String botId, String ownerId, String sharePolicy) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", botId);
        row.put("username", botId);
        row.put("display_name", "Bot " + botId);
        row.put("avatar_url", null);
        row.put("description", null);
        row.put("account_type", "BOT");
        row.put("owner_id", ownerId);
        row.put("share_policy", sharePolicy);
        row.put("enabled", 1);
        return row;
    }

    private void stubActiveBot(String hostId, String botId, String ownerId, String sharePolicy) {
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq(botId), eq(hostId)))
                .thenReturn(List.of(activeBotRow(botId, ownerId, sharePolicy)));
    }

    private void stubFriendship(String a, String b, boolean isFriend) {
        var pair = ContactsController.Pair.of(a, b);
        when(db.queryForObject(contains("FROM friendship WHERE pair_low_id=? AND pair_high_id=?"),
                eq(Boolean.class), eq(pair.low()), eq(pair.high()))).thenReturn(isFriend);
    }

    private void stubBlocked(String a, String b, boolean blocked) {
        var pair = ContactsController.Pair.of(a, b);
        when(db.queryForObject(contains("FROM user_block"),
                eq(Boolean.class), eq(pair.low()), eq(pair.high()), eq(pair.high()), eq(pair.low())))
                .thenReturn(blocked);
    }

    private void stubActivePeer(String peerId, boolean active) {
        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq(peerId)))
                .thenReturn(active ? List.of(Map.of("account_type", "HUMAN", "status", "ACTIVE")) : List.of());
    }

    private void stubPeerAccount(String peerId, String accountType, String status) {
        when(db.queryForList(contains("SELECT a.account_type,a.status"), eq(peerId)))
                .thenReturn(List.of(Map.of("account_type", accountType, "status", status)));
    }

    private java.sql.ResultSet mockAccessResultSet(String roomType, String role, boolean allMuted,
                                                   Instant speakMutedUntil, String directPeer, long memberEpoch,
                                                   long joinAfter, long lastSeq, boolean blocked) throws java.sql.SQLException {
        var rs = mock(java.sql.ResultSet.class);
        when(rs.getBoolean("blocked")).thenReturn(blocked);
        when(rs.getString("room_type")).thenReturn(roomType);
        when(rs.getString("role")).thenReturn(role);
        when(rs.getBoolean("all_muted")).thenReturn(allMuted);
        when(rs.getObject("speak_muted_until"))
                .thenReturn(speakMutedUntil == null ? null : Timestamp.from(speakMutedUntil));
        when(rs.getObject("db_now")).thenReturn(Timestamp.from(now));
        when(rs.getString("member_epoch")).thenReturn(Long.toString(memberEpoch));
        when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
        when(rs.getString("read_seq")).thenReturn("0");
        when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
        when(rs.getString("membership_version")).thenReturn("2");
        when(rs.getString("direct_peer")).thenReturn(directPeer);
        when(rs.getBoolean("bot_peer")).thenReturn(directPeer != null && directPeer.startsWith("bot_"));
        when(rs.getBoolean("bot_available")).thenReturn(true);
        return rs;
    }

    @SuppressWarnings("unchecked")
    private void stubAccess(String actor, String room, String roomType, String role, boolean allMuted,
                            Instant speakMutedUntil, String directPeer, long joinAfter, long lastSeq, boolean blocked) {
        if (room != null) {
            when(roomSequence.effectiveLastSeq(eq(room), any())).thenReturn(BigInteger.valueOf(lastSeq));
        } else {
            when(roomSequence.effectiveLastSeq(anyString(), any())).thenReturn(BigInteger.valueOf(lastSeq));
        }
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor),
                room != null ? eq(room) : anyString()))
                .thenAnswer(inv -> {
                    var rs = mockAccessResultSet(roomType, role, allMuted, speakMutedUntil, directPeer,
                            1L, joinAfter, lastSeq, blocked);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });
    }

    private Map<String, Object> pendingAttachmentRow(String id, String roomId, String uploaderId,
                                                     BigInteger epoch, String fileName, String contentType, long byteSize) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("room_id", roomId);
        row.put("uploader_id", uploaderId);
        row.put("uploader_member_epoch", epoch);
        row.put("file_name", fileName);
        row.put("content_type", contentType);
        row.put("byte_size", byteSize);
        row.put("state", "PENDING");
        row.put("upload_by", Timestamp.from(now.plusSeconds(300)));
        row.put("uploaded_at", null);
        row.put("expires_at", null);
        return row;
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
