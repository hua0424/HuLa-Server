package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HostBotCapabilityControllerTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession sessions;
    private Hosts hosts;
    private Outbox outbox;
    private MessageWindow window;
    private RoomSequence roomSequence;
    private ObjectStoragePort storage;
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
        roomSequence = mock(RoomSequence.class);
        storage = mock(ObjectStoragePort.class);

        accounts = new AccountController(db, sessions, mock(ApplicationEventPublisher.class),
                mock(AvatarController.class), true);
        contacts = new ContactsController(db, sessions, outbox, mock(GroupChanges.class), new BotPolicy("ALL"));
        historyReader = new RoomHistoryReader(db, outbox, window, roomSequence);
        directRooms = new DirectRoomsController(db, sessions, outbox, mock(PlatformTransactionManager.class),
                window, mock(SendReceipts.class), new BotPolicy("ALL"), null, roomSequence, null, historyReader);
        groupRooms = new GroupRoomsController(db, sessions, mock(GroupChanges.class),
                mock(AvatarController.class), new BotPolicy("ALL"), null, roomSequence);
        attachments = new AttachmentsController(db, sessions, storage, "259200", new BotPolicy("ALL"));
        controller = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms,
                groupRooms, historyReader, attachments);

        request = new MockHttpServletRequest("GET", "/api/v2/host/bots/bot_1/profile");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "req_627");
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        now = Instant.parse("2026-12-26T12:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
    }

    @Test
    void authRejectsExpiredHostTokenWith401AndCrossHostOrDisabledBotWith404BotNotFound() {
        // 1. Expired Host token -> 401 AUTH_EXPIRED.
        when(hosts.require(request)).thenThrow(ChatApi.problem(401, "AUTH_EXPIRED"));
        assertProblem(401, "AUTH_EXPIRED", () -> controller.profile("bot_1", request));
        verifyNoInteractions(db);

        // 2. Cross-host / disabled / deleted / non-ACTIVE account -> 404 BOT_NOT_FOUND via single SQL.
        reset(hosts);
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_other", "h_other"));
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq("bot_1"), eq("h_other")))
                .thenReturn(List.of());
        assertProblem(404, "BOT_NOT_FOUND", () -> controller.profile("bot_1", request));

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).queryForList(sqlCaptor.capture(), eq("bot_1"), eq("h_other"));
        assertThat(sqlCaptor.getValue())
                .contains("b.bot_id=?")
                .contains("b.host_id=?")
                .contains("b.enabled=1")
                .contains("b.deleted_at IS NULL")
                .contains("a.status='ACTIVE'");
    }

    @Test
    void profileReturnsPublicUserOwnerSharePolicyEnabledWithoutPersona() {
        stubActiveBot("h_1", "bot_1", "u_owner", "APPROVAL", "公开简介");

        var resp = controller.profile("bot_1", request);
        assertThat(resp).containsOnlyKeys("user", "ownerId", "sharePolicy", "enabled");
        assertThat(resp.get("ownerId")).isEqualTo("u_owner");
        assertThat(resp.get("sharePolicy")).isEqualTo("APPROVAL");
        assertThat(resp.get("enabled")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var user = (Map<String, Object>) resp.get("user");
        assertThat(user).containsOnlyKeys("id", "username", "displayName", "avatarUrl", "description", "accountType");
        assertThat(user.get("id")).isEqualTo("bot_1");
        assertThat(user.get("description")).isEqualTo("公开简介");
        assertThat(user.get("accountType")).isEqualTo("BOT");
    }

    @Test
    void searchUsersReusesPrimitiveExcludesSelfFiltersPrivateBotsAndSkipsHumanSession() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);
        when(db.queryForList(contains("FROM account a LEFT JOIN bot b"), any(Object[].class)))
                .thenReturn(List.of(
                        accountRow("u_2", "alice", "Alice", null, "hi", "HUMAN"),
                        accountRow("bot_pub", "bot_pub", "Alice Bot", null, "pub", "BOT")));

        var resp = controller.searchUsers("bot_1", "Alice", "", 20, request);
        assertThat(resp).containsOnlyKeys("items", "nextCursor");
        assertThat(resp.get("nextCursor")).isNull();
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) resp.get("items");
        assertThat(items).extracting(m -> m.get("id")).containsExactly("u_2", "bot_pub");

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        var argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db, atLeastOnce()).queryForList(sqlCaptor.capture(), argsCaptor.capture());
        int idx = sqlCaptor.getAllValues().size() - 1;
        assertThat(sqlCaptor.getAllValues().get(idx))
                .contains("a.id<>?")
                .contains("b.share_policy<>'PRIVATE'")
                .contains("b.enabled=1 AND b.deleted_at IS NULL");
        assertThat(argsCaptor.getAllValues().get(idx)[1]).isEqualTo("bot_1");
        assertThat(argsCaptor.getAllValues().get(idx)[2]).isEqualTo("bot_1");
        verifyNoInteractions(sessions);
    }

    @Test
    void batchUsersEnforcesLimitAndPrivateBotPrivacyFilterSql() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);

        // Over 100 userIds -> 400 INVALID_ARGUMENT.
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) tooMany.add("u_" + i);
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.batchUsers("bot_1", json.valueToTree(fields("userIds", tooMany)), request));

        // Empty list -> 200 {users: {}} without hitting account batch query.
        var empty = controller.batchUsers("bot_1", json.valueToTree(fields("userIds", List.of())), request);
        assertThat(empty).isEqualTo(Map.of("users", fields()));

        // Valid batch with duplicates: SQL strictly filters PRIVATE bots to self / friends / shared active GROUP.
        when(db.queryForList(contains("FROM account a"), any(Object[].class)))
                .thenReturn(List.of(
                        accountRow("u_1", "u1", "User1", null, "human bio", "HUMAN"),
                        accountRow("bot_1", "bot_1", "Self", null, "self bio", "BOT"),
                        accountRow("bot_friend_priv", "bot_friend_priv", "FriendPriv", null, "friend bio", "BOT")));

        var resp = controller.batchUsers("bot_1",
                json.valueToTree(fields("userIds", List.of("u_1", "bot_1", "bot_friend_priv", "bot_stranger_priv", "u_1"))),
                request);
        @SuppressWarnings("unchecked")
        var users = (Map<String, Map<String, Object>>) resp.get("users");
        assertThat(users).containsOnlyKeys("u_1", "bot_1", "bot_friend_priv");
        assertThat(users).doesNotContainKey("bot_stranger_priv");
        assertThat(users.get("bot_friend_priv").get("description")).isEqualTo("friend bio");

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        var argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db, atLeastOnce()).queryForList(sqlCaptor.capture(), argsCaptor.capture());
        int idx = sqlCaptor.getAllValues().size() - 1;
        assertThat(sqlCaptor.getAllValues().get(idx))
                .contains("a.status='ACTIVE'")
                .contains("a.account_type='HUMAN'")
                .contains("OR a.id=?")
                .contains("b.bot_id IS NOT NULL AND b.enabled=1 AND b.deleted_at IS NULL")
                .contains("b.share_policy<>'PRIVATE'")
                .contains("FROM friendship f")
                .contains("FROM room_member m1")
                .contains("r.room_type='GROUP' AND r.dissolved_at IS NULL");
        // 4 unique IDs + 4 actor bindings (self, pair_low, pair_high, m1.user_id).
        assertThat(argsCaptor.getAllValues().get(idx)).containsExactly(
                "u_1", "bot_1", "bot_friend_priv", "bot_stranger_priv",
                "bot_1", "bot_1", "bot_1", "bot_1");
    }

    @Test
    void contactsReturnsOnlyActiveFriendsWithEnabledOnlyOnBotItemsAndPreservesHumanContract() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);
        Map<String, Object> humanFriend = accountRow("u_2", "bob", "Bob", null, "bob bio", "HUMAN");
        humanFriend.put("remark", null);
        Map<String, Object> botFriend = accountRow("bot_2", "bot_2", "Helper", null, "helper bio", "BOT");
        botFriend.put("remark", null);

        when(db.queryForList(contains("FROM friendship f"), any(Object[].class)))
                .thenReturn(List.of(humanFriend, botFriend));

        var resp = controller.contacts("bot_1", "", 50, request);
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) resp.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsOnlyKeys("user", "remark");
        assertThat(items.get(0)).doesNotContainKey("enabled");
        assertThat(items.get(1)).containsOnlyKeys("user", "remark", "enabled");
        assertThat(items.get(1).get("enabled")).isEqualTo(true);

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).queryForList(sqlCaptor.capture(), eq("bot_1"), eq("bot_1"), eq("bot_1"), eq("bot_1"), eq(""), eq(51));
        assertThat(sqlCaptor.getValue())
                .contains("a.status='ACTIVE'")
                .contains("b.enabled=1 AND b.deleted_at IS NULL");

        // Human GET /api/v2/contacts regression: no enabled field added on Bot items.
        var humanReq = new MockHttpServletRequest("GET", "/api/v2/contacts");
        when(sessions.require(humanReq)).thenReturn(new HumanSession.Session("s_h", "u_1", "H5", Instant.MAX, Map.of()));
        var humanContacts = contacts.contacts("", 50, humanReq);
        @SuppressWarnings("unchecked")
        var humanItems = (List<Map<String, Object>>) humanContacts.get("items");
        assertThat(humanItems.get(1)).containsOnlyKeys("user", "remark");
    }

    @SuppressWarnings("unchecked")
    @Test
    void roomsUsesPreviewLimitOneRoomLastSeqOmitsMemberCountAndDirectRoleWhilePreservingHumanRooms() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);
        Map<String, Object> groupRow = roomRow("r_group", "GROUP", null, "研发群", "u_owner", true,
                "BOT", Timestamp.from(now.plusSeconds(300)), 42L);
        Map<String, Object> directRow = roomRow("r_direct", "DIRECT", "u_owner", null, null, false,
                "BOT", null, 7L);
        when(db.queryForList(contains("FROM room r JOIN room_member me"), any(Object[].class)))
                .thenReturn(List.of(groupRow, directRow));
        when(roomSequence.effectiveLastSeqs(anyList(), anyMap())).thenReturn(Map.of(
                "r_group", BigInteger.valueOf(42), "r_direct", BigInteger.valueOf(7)));
        ObjectNode preview = json.createObjectNode().put("messageId", "m_42").put("seq", "42")
                .put("senderId", "u_owner").put("senderType", "HUMAN").put("kind", "TEXT")
                .put("committedAt", "2026-12-26T11:59:00.000Z");
        preview.putObject("body").put("text", "latest");
        preview.putArray("mentions");
        when(window.readSummaries(anyString(), anyList())).thenReturn(Map.of(
                "r_group", new MessageWindow.RoomSummary(preview, 1L),
                "r_direct", MessageWindow.RoomSummary.EMPTY));

        var botResp = controller.rooms("bot_1", 50, "", request);
        assertThat(botResp).containsOnlyKeys("items", "nextCursor");
        assertThat(botResp).doesNotContainKey("botMode");
        var items = (List<Map<String, Object>>) botResp.get("items");
        assertThat(items).hasSize(2);

        var gItem = items.get(0);
        assertThat(gItem).containsOnlyKeys("roomId", "roomType", "peerUserId", "updatedAt",
                "memberEpoch", "membershipVersion", "roomLastSeq", "previewMessage",
                "name", "avatarUrl", "ownerId", "myRole", "allMuted", "mySpeakMutedUntil");
        assertThat(gItem.get("roomLastSeq")).isEqualTo("42");
        assertThat(gItem.get("allMuted")).isEqualTo(true);
        assertThat(gItem.get("myRole")).isEqualTo("BOT");
        assertThat(gItem.get("mySpeakMutedUntil")).isNotNull();
        assertThat(gItem).doesNotContainKeys("memberCount", "visibleUnreadCount", "readSeq", "pinned", "muted", "remark");

        var dItem = items.get(1);
        assertThat(dItem).containsOnlyKeys("roomId", "roomType", "peerUserId", "updatedAt",
                "memberEpoch", "membershipVersion", "roomLastSeq", "previewMessage");
        assertThat(dItem.get("peerUserId")).isEqualTo("u_owner");
        assertThat(dItem).doesNotContainKey("myRole");

        // Verify previewLimit=1 was passed to MessageWindow.readSummaries for Bot!
        var rangesCaptor = ArgumentCaptor.forClass(List.class);
        verify(window).readSummaries(eq("bot_1"), rangesCaptor.capture());
        List<MessageWindow.SummaryRange> botRanges = rangesCaptor.getValue();
        assertThat(botRanges).allMatch(r -> r.limit() == 1);

        // Verify human GET /api/v2/rooms regression keeps previewLimit=10, botMode, visibleUnreadCount.
        clearInvocations(window);
        var humanReq = new MockHttpServletRequest("GET", "/api/v2/rooms");
        when(sessions.require(humanReq)).thenReturn(new HumanSession.Session("s_h", "u_owner", "H5", Instant.MAX, Map.of()));
        var humanResp = directRooms.rooms(50, "", humanReq);
        assertThat(humanResp).containsKeys("items", "nextCursor", "botMode");
        var humanItems = (List<Map<String, Object>>) humanResp.get("items");
        assertThat(humanItems.get(0)).containsKeys("visibleUnreadCount", "readSeq", "pinned", "muted", "remark");
        verify(window).readSummaries(eq("u_owner"), rangesCaptor.capture());
        List<MessageWindow.SummaryRange> humanRanges = rangesCaptor.getValue();
        assertThat(humanRanges).allMatch(r -> r.limit() == 10);
    }

    @SuppressWarnings("unchecked")
    @Test
    void roomMembersMergesRoomMetaAndActualBotEnabledWhilePreservingHumanMembers() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);
        stubAccess("bot_1", "r_group", 0L, 10L, false);
        Map<String, Object> roomMeta = new LinkedHashMap<>();
        roomMeta.put("room_type", "GROUP");
        roomMeta.put("name", "测试群");
        roomMeta.put("avatar_url", null);
        roomMeta.put("owner_id", "u_owner");
        roomMeta.put("all_muted", 1);
        when(db.queryForMap("SELECT room_type,name,avatar_url,owner_id,all_muted FROM room WHERE id=?", "r_group"))
                .thenReturn(roomMeta);

        Map<String, Object> humanMember = accountRow("u_owner", "owner", "Owner", null, "owner bio", "HUMAN");
        humanMember.put("role", "OWNER");
        humanMember.put("member_epoch", BigInteger.ONE);
        humanMember.put("nickname_in_room", "群主");
        humanMember.put("speak_muted_until", null);
        humanMember.put("db_now", Timestamp.from(now));

        Map<String, Object> disabledBotMember = accountRow("bot_off", "bot_off", "OffBot", null, "off bio", "BOT");
        disabledBotMember.put("role", "BOT");
        disabledBotMember.put("member_epoch", BigInteger.ONE);
        disabledBotMember.put("nickname_in_room", null);
        disabledBotMember.put("speak_muted_until", Timestamp.from(now.plusSeconds(600)));
        disabledBotMember.put("db_now", Timestamp.from(now));
        disabledBotMember.put("bot_enabled", 0);
        disabledBotMember.put("bot_deleted_at", null);

        when(db.queryForList(contains("LEFT JOIN bot b ON b.bot_id=m.user_id"), eq("r_group"), eq(""), eq(101)))
                .thenReturn(List.of(humanMember, disabledBotMember));

        var resp = controller.roomMembers("bot_1", "r_group", "", 100, request);
        assertThat(resp).containsOnlyKeys("roomId", "roomType", "name", "avatarUrl", "ownerId",
                "allMuted", "membershipVersion", "items", "nextCursor");
        assertThat(resp.get("roomType")).isEqualTo("GROUP");
        assertThat(resp.get("name")).isEqualTo("测试群");
        assertThat(resp.get("ownerId")).isEqualTo("u_owner");
        assertThat(resp.get("allMuted")).isEqualTo(true);

        var items = (List<Map<String, Object>>) resp.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).doesNotContainKey("enabled");
        assertThat(items.get(1).get("enabled")).isEqualTo(false);
        assertThat(items.get(1).get("speakMutedUntil")).isNotNull();

        // Human GET /api/v2/rooms/{room}/members regression: no room meta, no enabled.
        stubAccess("u_owner", "r_group", 0L, 10L, false);
        when(db.queryForList(contains("FROM room_member m JOIN account a ON a.id=m.user_id\nWHERE"), eq("r_group"), eq(""), eq(101)))
                .thenReturn(List.of(humanMember, disabledBotMember));
        var humanReq = new MockHttpServletRequest("GET", "/api/v2/rooms/r_group/members");
        when(sessions.require(humanReq)).thenReturn(new HumanSession.Session("s_h", "u_owner", "H5", Instant.MAX, Map.of()));
        var humanResp = groupRooms.members("r_group", "", 100, humanReq);
        assertThat(humanResp).containsOnlyKeys("roomId", "membershipVersion", "items", "nextCursor");
    }

    @Test
    void roomMessagesRejectsDualCursorsAndDistinguishesRoomForbiddenVsMessageNotFound() {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);

        // Both beforeSeq and afterSeq -> 400 INVALID_ARGUMENT.
        assertProblem(400, "INVALID_ARGUMENT",
                () -> controller.roomMessages("bot_1", "r_1", "10", "5", 20, request));

        // Single message lookup: no room access -> 404 ROOM_FORBIDDEN.
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("bot_1"), eq("r_forbidden")))
                .thenReturn(List.of());
        assertProblem(404, "ROOM_FORBIDDEN",
                () -> controller.roomMessageById("bot_1", "r_forbidden", "m_1", request));

        // Single message lookup: authorized room, missing message -> 404 MESSAGE_NOT_FOUND.
        stubAccess("bot_1", "r_1", 5L, 10L, false);
        when(window.read(new MessageWindow.Range("r_1", BigInteger.valueOf(5), BigInteger.valueOf(10), 0)))
                .thenReturn(List.of());
        when(db.queryForList(contains("WHERE room_id=? AND id=? AND seq>? AND seq<=?"),
                eq("r_1"), eq("m_missing"), eq(BigInteger.valueOf(5)), eq(BigInteger.valueOf(10))))
                .thenReturn(List.of());
        assertProblem(404, "MESSAGE_NOT_FOUND",
                () -> controller.roomMessageById("bot_1", "r_1", "m_missing", request));

        // Single message lookup: found -> {message}.
        ObjectNode msg = json.createObjectNode().put("messageId", "m_8").put("seq", "8")
                .put("senderId", "u_owner").put("senderType", "HUMAN").put("kind", "TEXT")
                .put("committedAt", "2026-12-26T11:00:00.000Z");
        msg.putObject("body").put("text", "found");
        msg.putArray("mentions");
        when(window.read(new MessageWindow.Range("r_1", BigInteger.valueOf(5), BigInteger.valueOf(10), 0)))
                .thenReturn(List.of(msg));
        var found = controller.roomMessageById("bot_1", "r_1", "m_8", request);
        assertThat(found).containsOnlyKeys("message");
        assertThat(((ObjectNode) found.get("message")).path("messageId").asText()).isEqualTo("m_8");
    }

    @SuppressWarnings("unchecked")
    @Test
    void roomAttachmentContentEnforcesExpectedRoomJoinAfterUserBlockDeletedExpired410UnexpiredDeleted404AndHeadGet() throws Exception {
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", null);
        var attReq = new MockHttpServletRequest("GET", "/api/v2/host/bots/bot_1/rooms/r_1/attachments/att_1/content");
        attReq.setAttribute(RequestIdFilter.ATTRIBUTE, "req_att");
        when(hosts.require(attReq)).thenReturn(new Hosts.Session("hs_1", "h_1"));

        // 1. Cross-room mismatch -> 404 ATTACHMENT_NOT_FOUND (with Cache-Control: private, no-store).
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_other_room"))
                .thenReturn(List.of(attachmentRow("att_other_room", "r_other", "BOUND", BigInteger.TEN, "a.png", "image/png", 10L, now.plusSeconds(600))));
        assertProblemWithNoStore(404, "ATTACHMENT_NOT_FOUND",
                () -> controller.roomAttachmentContent("bot_1", "r_1", "att_other_room", null, attReq), attReq);

        // 2. DIRECT room user_block (access throws 404 ROOM_FORBIDDEN) -> 404 ATTACHMENT_NOT_FOUND.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_blocked"))
                .thenReturn(List.of(attachmentRow("att_blocked", "r_direct", "BOUND", BigInteger.TEN, "a.png", "image/png", 10L, now.plusSeconds(600))));
        stubAccess("bot_1", "r_direct", 0L, 20L, true);
        assertProblemWithNoStore(404, "ATTACHMENT_NOT_FOUND",
                () -> controller.roomAttachmentContent("bot_1", "r_direct", "att_blocked", null, attReq), attReq);

        // 3. seq <= join_after_seq -> 404 ATTACHMENT_NOT_FOUND.
        stubAccess("bot_1", "r_1", 10L, 20L, false);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_pre_join"))
                .thenReturn(List.of(attachmentRow("att_pre_join", "r_1", "BOUND", BigInteger.TEN, "a.png", "image/png", 10L, now.plusSeconds(600))));
        assertProblemWithNoStore(404, "ATTACHMENT_NOT_FOUND",
                () -> controller.roomAttachmentContent("bot_1", "r_1", "att_pre_join", null, attReq), attReq);

        // 4. Cleaned-up DELETED + expired attachment -> MUST still return 410 ATTACHMENT_EXPIRED!
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_deleted_exp"))
                .thenReturn(List.of(attachmentRow("att_deleted_exp", "r_1", "DELETED", BigInteger.valueOf(12), "old.md", "text/markdown", 100L, now.minusSeconds(1))));
        assertProblemWithNoStore(410, "ATTACHMENT_EXPIRED",
                () -> controller.roomAttachmentContent("bot_1", "r_1", "att_deleted_exp", null, attReq), attReq);

        // 5. Non-BOUND (DELETED) but NOT expired -> 404 ATTACHMENT_NOT_FOUND.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_deleted_unexp"))
                .thenReturn(List.of(attachmentRow("att_deleted_unexp", "r_1", "DELETED", BigInteger.valueOf(12), "x.md", "text/markdown", 100L, now.plusSeconds(600))));
        assertProblemWithNoStore(404, "ATTACHMENT_NOT_FOUND",
                () -> controller.roomAttachmentContent("bot_1", "r_1", "att_deleted_unexp", null, attReq), attReq);

        verifyNoInteractions(storage);

        // 6. Valid BOUND: HEAD -> 200 without OSS call; GET -> 302 presigned GET.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_ok"))
                .thenReturn(List.of(attachmentRow("att_ok", "r_1", "BOUND", BigInteger.valueOf(15), "spec.png", "image/png", 512L, now.plusSeconds(600))));
        attReq.setMethod("HEAD");
        var headResp = controller.roomAttachmentContent("bot_1", "r_1", "att_ok", null, attReq);
        assertThat(headResp.getStatusCode().value()).isEqualTo(200);
        assertThat(headResp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
        assertThat(headResp.getHeaders().getContentLength()).isEqualTo(512L);
        assertThat(headResp.getHeaders().getFirst("Location")).isNull();
        verifyNoInteractions(storage);

        attReq.setMethod("GET");
        when(storage.presignGet(eq(ATTACHMENTS), eq("att_ok"), eq(Duration.ofSeconds(90)), anyMap()))
                .thenReturn("https://oss.example.com/aichat-v2/attachments/att_ok?sig=ok");
        var getResp = controller.roomAttachmentContent("bot_1", "r_1", "att_ok", "attachment", attReq);
        assertThat(getResp.getStatusCode().value()).isEqualTo(302);
        assertThat(getResp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
        assertThat(getResp.getHeaders().getFirst("Location")).isEqualTo("https://oss.example.com/aichat-v2/attachments/att_ok?sig=ok");

        var paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(storage).presignGet(eq(ATTACHMENTS), eq("att_ok"), eq(Duration.ofSeconds(90)), paramsCaptor.capture());
        assertThat((Map<String, String>) paramsCaptor.getValue())
                .containsEntry("response-content-disposition", "attachment; filename*=UTF-8''spec.png");
    }

    @Test
    void allNineHttpRoutesBindThroughSpringMvcWithExpectedMethodsDefaultsAndErrors() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();
        when(hosts.require(any())).thenReturn(new Hosts.Session("hs_1", "h_1"));
        stubActiveBot("h_1", "bot_1", "u_owner", "PUBLIC", "bot bio");
        stubAccess("bot_1", "r_1", 0L, 5L, false);

        // 1. GET /profile
        mvc.perform(get("/api/v2/host/bots/bot_1/profile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value("bot_1"))
                .andExpect(jsonPath("$.ownerId").value("u_owner"))
                .andExpect(jsonPath("$.enabled").value(true));

        // 2. GET /users/search
        when(db.queryForList(contains("FROM account a LEFT JOIN bot b"), any(Object[].class))).thenReturn(List.of());
        mvc.perform(get("/api/v2/host/bots/bot_1/users/search").param("q", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());

        // 3. POST /users/batch
        mvc.perform(post("/api/v2/host/bots/bot_1/users/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users").isMap());

        // 4. GET /contacts
        when(db.queryForList(contains("FROM friendship f"), any(Object[].class))).thenReturn(List.of());
        mvc.perform(get("/api/v2/host/bots/bot_1/contacts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());

        // 5. GET /rooms
        when(db.queryForList(contains("FROM room r JOIN room_member me"), any(Object[].class))).thenReturn(List.of());
        when(roomSequence.effectiveLastSeqs(anyList(), anyMap())).thenReturn(Map.of());
        when(window.read(anyList())).thenReturn(Map.of());
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.botMode").doesNotExist());

        // 6. GET /rooms/{roomId}/members
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("room_type", "GROUP");
        meta.put("name", "G");
        meta.put("avatar_url", null);
        meta.put("owner_id", "u_owner");
        meta.put("all_muted", 0);
        when(db.queryForMap("SELECT room_type,name,avatar_url,owner_id,all_muted FROM room WHERE id=?", "r_1"))
                .thenReturn(meta);
        when(db.queryForList(contains("LEFT JOIN bot b ON b.bot_id=m.user_id"), eq("r_1"), eq(""), eq(101)))
                .thenReturn(List.of());
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms/r_1/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value("r_1"))
                .andExpect(jsonPath("$.roomType").value("GROUP"))
                .andExpect(jsonPath("$.allMuted").value(false));

        // 7. GET /rooms/{roomId}/messages (default + dual-cursor 400 + afterSeq empty)
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of());
        when(db.queryForList(contains("FROM chat_message"), any(Object[].class))).thenReturn(List.of());
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms/r_1/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomLastSeq").value("5"))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.nextBeforeSeq", nullValue()))
                .andExpect(jsonPath("$.nextAfterSeq", nullValue()));
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms/r_1/messages")
                        .param("beforeSeq", "5").param("afterSeq", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

        // 8. GET /rooms/{roomId}/messages/{messageId}
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms/r_1/messages/m_missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("MESSAGE_NOT_FOUND"));

        // 9. HEAD & GET /rooms/{roomId}/attachments/{attachmentId}/content
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_1"))
                .thenReturn(List.of(attachmentRow("att_1", "r_1", "BOUND", BigInteger.TWO, "a.png", "image/png", 64L, now.plusSeconds(600))));
        when(storage.presignGet(eq(ATTACHMENTS), eq("att_1"), eq(Duration.ofSeconds(90)), anyMap()))
                .thenReturn("https://oss.example.com/aichat-v2/attachments/att_1?sig=1");
        mvc.perform(head("/api/v2/host/bots/bot_1/rooms/r_1/attachments/att_1/content"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"));
        mvc.perform(get("/api/v2/host/bots/bot_1/rooms/r_1/attachments/att_1/content")
                        .param("disposition", "attachment"))
                .andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().string("Location", "https://oss.example.com/aichat-v2/attachments/att_1?sig=1"));
    }

    private void stubActiveBot(String hostId, String botId, String ownerId, String sharePolicy, String description) {
        Map<String, Object> row = accountRow(botId, botId, "Bot " + botId, null, description, "BOT");
        row.put("owner_id", ownerId);
        row.put("share_policy", sharePolicy);
        row.put("enabled", 1);
        when(db.queryForList(contains("FROM bot b JOIN account a"), eq(botId), eq(hostId)))
                .thenReturn(List.of(row));
    }

    @SuppressWarnings("unchecked")
    private void stubAccess(String actor, String room, long joinAfter, long lastSeq, boolean blocked) {
        when(roomSequence.effectiveLastSeq(room, BigInteger.valueOf(lastSeq))).thenReturn(BigInteger.valueOf(lastSeq));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(inv -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(blocked);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn(Long.toString(lastSeq));
            when(rs.getString("membership_version")).thenReturn("2");
            return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }

    private static Map<String, Object> accountRow(String id, String username, String displayName,
                                                  String avatarUrl, String description, String accountType) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("username", username);
        row.put("display_name", displayName);
        row.put("avatar_url", avatarUrl);
        row.put("description", description);
        row.put("account_type", accountType);
        return row;
    }

    private Map<String, Object> roomRow(String id, String type, String peerId, String name, String ownerId,
                                        boolean allMuted, String role, Timestamp mutedUntil, long lastSeq) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("updated_at", LocalDateTime.of(2026, 12, 26, 11, 59, 0));
        row.put("room_type", type);
        row.put("name", name);
        row.put("avatar_url", null);
        row.put("owner_id", ownerId);
        row.put("all_muted", allMuted ? 1 : 0);
        row.put("membership_version", BigInteger.TWO);
        row.put("last_seq", BigInteger.valueOf(lastSeq));
        row.put("role", role);
        row.put("speak_muted_until", mutedUntil);
        row.put("member_epoch", BigInteger.ONE);
        row.put("read_seq", BigInteger.ZERO);
        row.put("join_after_seq", BigInteger.ZERO);
        row.put("pinned", 0);
        row.put("muted", 0);
        row.put("db_now", Timestamp.from(now));
        row.put("peer_id", peerId);
        row.put("remark", null);
        return row;
    }

    private static Map<String, Object> attachmentRow(String id, String roomId, String state, BigInteger seq,
                                                     String fileName, String contentType, long byteSize, Instant expiresAt) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("room_id", roomId);
        map.put("state", state);
        map.put("message_seq", seq);
        map.put("file_name", fileName);
        map.put("content_type", contentType);
        map.put("byte_size", byteSize);
        map.put("expires_at", expiresAt == null ? null : Timestamp.from(expiresAt));
        return map;
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }

    private static void assertProblemWithNoStore(int status, String code, Runnable action, MockHttpServletRequest req) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                    var err = new ChatErrors().chatError(ex, req);
                    assertThat(err.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
                });
    }
}
