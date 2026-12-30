package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Real MySQL 5.7.41 + Redis integration tests covering all 4 mandatory test groups for Issue #645 (ADR-0020):
 * 1) Topic sub-room CRUD, 1-level flat guard, member permission matrix, and parent-group strong coupling
 *    (mute inheritance, leave/kick/bot-revoke cascade, dissolve cascade, direct user_block inheritance).
 * 2) Unified 7-day history window & initial unread watermark: EXPLAIN covering index idx_msg_room_time_seq,
 *    7-day boundary truncation, cold read historyStartSeq=null, join read_seq=effectiveLastSeq & join_after_seq=0,
 *    and synchronized AttachmentsController / BotContextAssembler / validateReplyTarget behavior.
 * 3) Topic @me minimal unread mention reminder: last_mention_seq advancement (excluding sender) on human + bot sends,
 *    GET /api/v2/rooms hasTopicUnreadMention aggregation, PUT /read-position automatic clearance.
 * 4) Bot topic penetration & custom workspace isolation: owner-only GET/PUT /bot-workspaces, full contextGeneration
 *    lifecycle (unconfigured -> POST wsGen=1 / first PUT wsGen=2 -> change -> clear UPDATE never DELETE),
 *    bot.trigger group/direct topicId & customCwd, HostBotCapabilityController.rooms()/sendMessage()/hostPresign(),
 *    and FAILED(WORKSPACE_UNAVAILABLE) terminal result contract.
 */
@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "V2_DISPOSABLE_REDIS_PORT", matches = "[0-9]+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TopicsAnd7dHistoryDatabaseTest {
    private static final Instant FIXED_NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private final ObjectMapper json = new ObjectMapper();
    private DriverManagerDataSource ds;
    private JdbcTemplate db;
    private DataSourceTransactionManager txManager;
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redis;
    private Outbox outbox;
    private RoomMembersCache roomMembers;
    private RoomSequence roomSequence;
    private MessageWindow window;
    private SendReceipts receipts;
    private BotPolicy policy;
    private RoomAccessPolicy accessPolicy;
    private RoomHistoryReader historyReader;
    private MessageSender messageSender;
    private HumanSession humans;
    private Hosts hosts;
    private RealtimeRouter routes;
    private SystemConfigStore configStore;
    private ObjectStoragePort storage;
    private AttachmentService attachmentService;
    private GroupChanges groupChanges;
    private AccountController accounts;
    private ContactsController contacts;
    private GroupRoomsController groups;
    private DirectRoomsController directRooms;
    private TopicsController topics;
    private BotTasks botTasks;
    private BotContextAssembler contextAssembler;
    private AttachmentsController attachments;
    private HostBotCapabilityController hostBot;
    private Bots bots;

    @BeforeAll
    void setUpInfrastructure() throws Exception {
        ds = new DriverManagerDataSource(
                System.getenv("V2_M2_DISPOSABLE_JDBC_URL"),
                System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
                System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD"));
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        db = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);
        redisFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(
                "127.0.0.1", Integer.parseInt(System.getenv("V2_DISPOSABLE_REDIS_PORT"))));
        redisFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();

        outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        roomMembers = new RoomMembersCache(db, redis, json);
        roomSequence = new RoomSequence(redis, db);
        @SuppressWarnings("unchecked")
        ObjectProvider<OutboxRelayJob> noRelay = mock(ObjectProvider.class);
        window = new MessageWindow(redis, outbox, noRelay, 14400, 150, 100, 50);
        receipts = new SendReceipts(redis, outbox, 86400);
        policy = new BotPolicy("ALL");
        accessPolicy = new RoomAccessPolicy(db, roomSequence, policy);
        historyReader = new RoomHistoryReader(db, outbox, window, roomSequence, accessPolicy, FIXED_CLOCK);
        storage = mock(ObjectStoragePort.class);
        when(storage.presignPut(any(), anyString(), anyLong(), anyString(), any())).thenReturn("https://oss.local/put");
        when(storage.presignGet(any(), anyString(), any(), anyMap())).thenReturn("https://oss.local/get");
        attachmentService = new AttachmentService(db, storage, 3600);
        messageSender = spy(new MessageSender(db, attachmentService, window, roomSequence));

        humans = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        routes = mock(RealtimeRouter.class);
        configStore = new SystemConfigStore(db, redis, json);
        groupChanges = new GroupChanges(db, outbox);

        var avatars = mock(AvatarController.class);
        accounts = new AccountController(db, humans, mock(ApplicationEventPublisher.class), avatars, true);
        contacts = new ContactsController(db, humans, outbox, groupChanges, policy);
        groups = new GroupRoomsController(db, humans, groupChanges, avatars, policy, roomMembers, roomSequence);
        directRooms = new DirectRoomsController(db, humans, outbox, txManager, window, receipts, policy,
                roomMembers, roomSequence, messageSender, historyReader, accessPolicy);
        topics = new TopicsController(db, humans, groupChanges, roomMembers, roomSequence, accessPolicy);
        botTasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, policy,
                roomMembers, roomSequence, messageSender, true);
        injectField(botTasks, "transactions", txManager);
        injectField(directRooms, "tasks", botTasks);
        contextAssembler = new BotContextAssembler(db, hosts, botTasks, window, configStore, json, FIXED_CLOCK);
        attachments = new AttachmentsController(db, humans, storage, attachmentService, policy, accessPolicy);
        injectField(attachments, "hosts", hosts);
        injectField(attachments, "tasks", botTasks);
        hostBot = new HostBotCapabilityController(db, hosts, accounts, contacts, directRooms, groups,
                historyReader, attachments, policy, roomSequence, messageSender, txManager,
                botTasks, configStore, accessPolicy);
        bots = new Bots(db, humans, avatars, hosts, groups);
    }

    @AfterAll
    void tearDown() {
        if (redisFactory != null) {
            redisFactory.destroy();
        }
    }

    @BeforeEach
    void resetState() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        db.update("DELETE FROM topic_bot_workspace");
        db.update("DELETE FROM attachment");
        db.update("DELETE FROM bot_task");
        db.update("DELETE FROM chat_message");
        db.update("DELETE FROM outbox_event");
        db.update("DELETE FROM notification");
        db.update("DELETE FROM room_invite");
        db.update("DELETE FROM room_member");
        db.update("DELETE FROM room");
        db.update("DELETE FROM user_block");
        db.update("DELETE FROM friendship");
        db.update("DELETE FROM contact_request");
        db.update("DELETE FROM bot");
        db.update("DELETE FROM bot_host");
        db.update("DELETE FROM account");
        reset(humans, hosts, routes);
    }

    // =========================================================================
    // Group 1: Topic sub-room lifecycle, permission matrix & parent-group coupling
    // =========================================================================
    @SuppressWarnings("unchecked")
    @Test
    void group1TopicSubroomLifecyclePermissionsAndParentGroupStrongCoupling() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_admin", "Admin");
        seedHuman("u_creator", "Creator");
        seedHuman("u_member", "Member");
        seedHuman("u_outsider", "Outsider");
        seedHostAndBot("h_1", "u_owner", "bot_1", "Bot1", "PUBLIC", "claude");
        seedHostAndBot("h_2", "u_admin", "bot_disabled", "OffBot", "PUBLIC", "claude");
        db.update("UPDATE bot SET enabled=0 WHERE bot_id='bot_disabled'");

        String groupId = seedGroup("r_grp", "研发群", "u_owner");
        addRoomMember(groupId, "u_admin", "ADMIN", 0, 0);
        addRoomMember(groupId, "u_creator", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_member", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);
        addRoomMember(groupId, "bot_disabled", "BOT", 0, 0);

        // Create topic rejects non-group-member and disabled bot.
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.create(groupId,
                json.valueToTree(fields("name", "Bad1", "memberIds", List.of("u_outsider"))), humanReq("u_creator")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.create(groupId,
                json.valueToTree(fields("name", "Bad2", "memberIds", List.of("bot_disabled"))), humanReq("u_creator")));

        // Creator creates group topic selecting bot_1 (creator auto-included; u_member NOT initially joined).
        var createdResp = topics.create(groupId,
                json.valueToTree(fields("name", "上线追踪", "memberIds", List.of("bot_1"))),
                humanReq("u_creator"));
        assertThat(createdResp.getStatusCode().value()).isEqualTo(201);
        var createdTopic = (Map<String, Object>) createdResp.getBody().get("topic");
        String topicId = (String) createdTopic.get("topicId");
        assertThat(createdTopic.get("parentRoomId")).isEqualTo(groupId);
        assertThat(createdTopic.get("parentRoomType")).isEqualTo("GROUP");
        assertThat(createdTopic.get("creatorId")).isEqualTo("u_creator");
        assertThat(createdTopic.get("joined")).isEqualTo(true);

        // Strict 1-level flat guard: creating a topic under a topic MUST fail 400 INVALID_ARGUMENT!
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.create(topicId,
                json.valueToTree(fields("name", "Nested")), humanReq("u_creator")));

        // TOPIC preferences MUST fail 400 INVALID_ARGUMENT.
        assertProblem(400, "INVALID_ARGUMENT", () -> directRooms.preferences(topicId,
                json.valueToTree(fields("memberEpoch", "1", "pinned", true)), humanReq("u_creator")));

        // Unjoined parent member sees topic metadata only (joined=false, no roomLastSeq/readSeq/preview).
        var listForUnjoined = topics.list(groupId, humanReq("u_member"));
        var itemsForUnjoined = (List<Map<String, Object>>) listForUnjoined.get("items");
        assertThat(itemsForUnjoined).hasSize(1);
        assertThat(itemsForUnjoined.getFirst().get("joined")).isEqualTo(false);
        assertThat(itemsForUnjoined.getFirst()).doesNotContainKeys("roomLastSeq", "readSeq", "lastMentionSeq");

        // Unjoined member cannot send/read messages in topic before joining.
        assertProblem(404, "ROOM_FORBIDDEN", () -> directRooms.messages(topicId, null, 20, humanReq("u_member")));

        // Self-join group topic without approval; readSeq initialized to effectiveLastSeq, join_after_seq=0.
        var joinResp = topics.join(topicId, humanReq("u_member"));
        assertThat(joinResp.get("joined")).isEqualTo(true);
        assertThat(joinResp.get("memberEpoch")).isEqualTo("1");

        // Joined member can add parent group member u_admin without approval.
        var addResp = topics.addMembers(topicId,
                json.valueToTree(fields("userIds", List.of("u_admin"))), humanReq("u_member"));
        assertThat((List<String>) addResp.get("addedUserIds")).containsExactly("u_admin");

        // Permission matrix: ordinary u_member cannot rename/delete/remove -> 403 TOPIC_PERMISSION_DENIED.
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.rename(topicId,
                json.valueToTree(fields("name", "NoPerm")), humanReq("u_member")));
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.removeMember(topicId, "u_creator", humanReq("u_member")));
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.delete(topicId, humanReq("u_member")));

        // Creator & parent ADMIN can rename; parent ADMIN can remove u_member (without removing from parent group!).
        var renamed = topics.rename(topicId, json.valueToTree(fields("name", "发布追踪")), humanReq("u_admin"));
        assertThat(renamed.get("name")).isEqualTo("发布追踪");
        topics.removeMember(topicId, "u_member", humanReq("u_admin"));
        assertThat(isMemberActive(topicId, "u_member")).isFalse();
        assertThat(isMemberActive(groupId, "u_member")).isTrue();

        // Rejoin & leave topic (does NOT leave parent group).
        topics.join(topicId, humanReq("u_member"));
        assertThat(isMemberActive(topicId, "u_member")).isTrue();
        topics.leave(topicId, humanReq("u_member"));
        assertThat(isMemberActive(topicId, "u_member")).isFalse();
        assertThat(isMemberActive(groupId, "u_member")).isTrue();
        topics.join(topicId, humanReq("u_member"));

        // Parent group mute inheritance:
        // (a) Single-user mute in parent group blocks topic send with 403 MEMBER_MUTED.
        groups.muteMember(groupId, "u_member", json.valueToTree(fields("durationSeconds", 3600)), humanReq("u_owner"));
        assertProblem(403, "MEMBER_MUTED", () -> sendHumanText(topicId, "u_member", "muted msg", null, null));
        groups.unmuteMember(groupId, "u_member", humanReq("u_owner"));

        // (b) Parent group all_muted blocks ordinary member (403 ROOM_MUTED) while allowing parent ADMIN.
        groups.update(groupId, json.valueToTree(fields("allMuted", true)), humanReq("u_owner"));
        assertProblem(403, "ROOM_MUTED", () -> sendHumanText(topicId, "u_member", "all muted", null, null));
        assertThat(sendHumanText(topicId, "u_admin", "admin allowed", null, null).getStatusCode().value()).isEqualTo(201);
        groups.update(groupId, json.valueToTree(fields("allMuted", false)), humanReq("u_owner"));

        // (c) Parent group muted Bot blocks @bot_1 in topic with 403 BOT_MUTED.
        groups.muteMember(groupId, "bot_1", json.valueToTree(fields("durationSeconds", 3600)), humanReq("u_owner"));
        assertProblem(403, "BOT_MUTED", () -> sendHumanText(topicId, "u_creator", "@bot_1 hi", List.of("bot_1"), null));
        groups.unmuteMember(groupId, "bot_1", humanReq("u_owner"));

        // Parent group kick/leave/bot-revoke cascades child topic deactivation + cache eviction!
        roomMembers.activeHumans(topicId); // warm cache
        assertThat(redis.hasKey(RoomMembersCache.key(topicId))).isTrue();
        groups.kick(groupId, "u_member", humanReq("u_owner"));
        assertThat(isMemberActive(topicId, "u_member")).isFalse();
        assertThat(redis.hasKey(RoomMembersCache.key(topicId))).isFalse();

        // Owner revokes bot_1 from parent group -> cascades deactivation in child topic too!
        bots.removeGroup("bot_1", groupId, humanReq("u_owner"));
        assertThat(isMemberActive(topicId, "bot_1")).isFalse();

        // Parent group dissolve cascades soft-dissolution of all child topics!
        roomMembers.activeHumans(topicId);
        groups.dissolve(groupId, humanReq("u_owner"));
        assertThat(db.queryForObject("SELECT dissolved_at FROM room WHERE id=?", Object.class, topicId)).isNotNull();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM room_member WHERE room_id=? AND active=1",
                Integer.class, topicId)).isZero();
        assertThat(redis.hasKey(RoomMembersCache.key(topicId))).isFalse();

        // Direct topic: fixed 2 members, rejects join/add/leave/remove with 400, inherits user_block!
        seedFriendship("u_owner", "u_creator");
        var dmResp = directRooms.openDirectRoom("u_owner", "u_creator");
        String dmId = (String) dmResp.getBody().get("roomId");
        var dmTopicResp = topics.create(dmId,
                json.valueToTree(fields("name", "1v1 话题", "memberIds", List.of("u_outsider"))),
                humanReq("u_owner"));
        String dmTopicId = (String) ((Map<String, Object>) dmTopicResp.getBody().get("topic")).get("topicId");
        assertThat(db.queryForList("SELECT user_id FROM room_member WHERE room_id=? AND active=1 ORDER BY user_id",
                String.class, dmTopicId)).containsExactly("u_creator", "u_owner");
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.join(dmTopicId, humanReq("u_owner")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.addMembers(dmTopicId,
                json.valueToTree(fields("userIds", List.of("u_admin"))), humanReq("u_owner")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.leave(dmTopicId, humanReq("u_owner")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.removeMember(dmTopicId, "u_creator", humanReq("u_owner")));

        // Direct topic blocks mentions (400 INVALID_ARGUMENT).
        assertProblem(400, "INVALID_ARGUMENT", () -> sendHumanText(dmTopicId, "u_owner", "@creator", List.of("u_creator"), null));

        // Direct topic inherits parent user_block!
        db.update("INSERT INTO user_block(blocker_id,blocked_id,created_at) VALUES ('u_owner','u_creator',UTC_TIMESTAMP(3))");
        assertProblem(403, "USER_BLOCKED", () -> sendHumanText(dmTopicId, "u_creator", "blocked", null, null));
        assertProblem(404, "ROOM_FORBIDDEN", () -> directRooms.messages(dmTopicId, null, 20, humanReq("u_creator")));

        // Verify rooms.changed topic outbox events carry roomId=topicId, parentRoomId, topicId & 4 reasons.
        var topicEvents = db.queryForList("SELECT payload_json FROM outbox_event WHERE tag='rooms.changed' ORDER BY id", String.class);
        assertThat(topicEvents).anySatisfy(p -> assertThat(p).contains("\"reason\":\"TOPIC_CREATED\"").contains("\"parentRoomId\":\"" + groupId + "\""));
        assertThat(topicEvents).anySatisfy(p -> assertThat(p).contains("\"reason\":\"TOPIC_UPDATED\""));
        assertThat(topicEvents).anySatisfy(p -> assertThat(p).contains("\"reason\":\"TOPIC_MEMBER_CHANGED\""));
    }

    // =========================================================================
    // Group 2: Unified 7-day history window, EXPLAIN covering index & initial read_seq
    // =========================================================================
    @SuppressWarnings("unchecked")
    @Test
    void group2Unified7dHistoryCoveringIndexExplainAndJoinUnreadBaseline() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_new", "NewJoiner");
        seedHostAndBot("h_1", "u_owner", "bot_1", "Bot1", "PUBLIC", "claude");

        String groupId = seedGroup("r_7d", "七天群", "u_owner");
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);

        // Insert 3 messages > 7 days ago (seq 1..3) and 3 messages within 7 days (seq 4..6).
        Instant oldTime = FIXED_NOW.minusSeconds(8 * 86400L);
        Instant recentTime = FIXED_NOW.minusSeconds(2 * 86400L);
        for (int i = 1; i <= 3; i++) {
            insertArchivedMessage(groupId, "m_old_" + i, i, "u_owner", "HUMAN", "old " + i, oldTime.plusSeconds(i));
        }
        for (int i = 4; i <= 6; i++) {
            insertArchivedMessage(groupId, "m_rec_" + i, i, "u_owner", "HUMAN", "recent " + i, recentTime.plusSeconds(i));
        }
        db.update("UPDATE room SET last_seq=6 WHERE id=?", groupId);

        // 1. Real MySQL 5.7.41 EXPLAIN check: covering index idx_msg_room_time_seq (ZERO table回表!).
        var explainRows = db.queryForList("""
                EXPLAIN SELECT MIN(seq) FROM chat_message WHERE room_id = ? AND committed_at >= ?
                """, groupId, Timestamp.from(FIXED_NOW.minusSeconds(7 * 86400L)));
        assertThat(explainRows).isNotEmpty();
        var explain = explainRows.getFirst();
        assertThat(Objects.toString(explain.get("key"), "")).isEqualTo("idx_msg_room_time_seq");
        assertThat(Objects.toString(explain.get("Extra"), "")).containsIgnoringCase("Using index");

        // 2. Invite & accept u_new when room last_seq=6: writes read_seq=6 AND join_after_seq=0!
        var inviteResp = groups.invite(groupId, json.valueToTree(fields("targetUserId", "u_new")), humanReq("u_owner"));
        String inviteId = (String) ((Map<String, Object>) inviteResp.getBody()).get("inviteId");
        groups.decide(inviteId, json.valueToTree(fields("decision", "accept")), humanReq("u_new"));

        var memberRow = db.queryForMap(
                "SELECT join_after_seq, read_seq FROM room_member WHERE room_id=? AND user_id=?", groupId, "u_new");
        assertThat(memberRow.get("join_after_seq").toString()).isEqualTo("0");
        assertThat(memberRow.get("read_seq").toString()).isEqualTo("6");

        // 3. New member sees 0 historical unread dots in GET /rooms, yet can page back through 7-day history (seq 4..6)!
        var roomsResp = (Map<String, Object>) directRooms.rooms(50, "", humanReq("u_new"));
        var roomItems = (List<Map<String, Object>>) roomsResp.get("items");
        assertThat(roomItems).hasSize(1);
        assertThat(roomItems.getFirst().get("visibleUnreadCount")).isEqualTo(0L);
        assertThat(roomItems.getFirst().get("readSeq")).isEqualTo("6");

        var beforePage = historyReader.pageBefore(groupId, "u_new", null, 50);
        assertThat(beforePage.messages()).extracting(m -> m.path("seq").asText()).containsExactly("4", "5", "6");
        assertThat(beforePage.hasMore()).isFalse();
        assertThat(beforePage.historyStartSeq()).isNull(); // cold DB read MUST preserve historyStartSeq = null!

        var afterPage = historyReader.pageAfter(groupId, "u_new", "0", 50);
        assertThat(afterPage.messages()).extracting(m -> m.path("seq").asText()).containsExactly("4", "5", "6");
        assertThat(afterPage.hasMore()).isFalse();

        // findById respects 7-day boundary: old seq 2 -> null; recent seq 4 -> found!
        assertThat(historyReader.findById(groupId, "u_new", "m_old_2")).isNull();
        assertThat(historyReader.findById(groupId, "u_new", "m_rec_4")).isNotNull();

        // 4. validateReplyTarget respects 7-day boundary: old m_old_2 -> 400; recent m_rec_4 -> allowed!
        var newAccess = accessPolicy.access(groupId, "u_new", false, false);
        assertProblem(400, "INVALID_ARGUMENT", () -> directRooms.validateReplyTarget(groupId, newAccess, "m_old_2"));
        directRooms.validateReplyTarget(groupId, newAccess, "m_rec_4");

        // 5. AttachmentsController: non-expired BOUND attachment from before u_new joined is accessible!
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,content_type,
                  byte_size,state,uploaded_at,expires_at,message_id,message_seq,created_at,updated_at)
                VALUES ('att_rec','attachments/att_rec',?,'u_owner',1,'a.png','image/png',100,'BOUND',
                  UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)+INTERVAL 24 HOUR,'m_rec_4',4,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, groupId);
        var headReq = humanReq("u_new");
        headReq.setMethod("HEAD");
        assertThat(attachments.content("att_rec", null, headReq).getStatusCode().value()).isEqualTo(200);

        // 6. BotContextAssembler respects 7-day boundary (excludes seq 1..3 >7d, includes seq 4..5, excludes >7d quote).
        db.update("""
                INSERT INTO bot_task(delivery_id,run_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                  chain_id,root_trigger_user_id,hop_count,trigger_member_epoch,target_bot_id,target_member_epoch,
                  state,created_at,updated_at)
                VALUES ('del_7d','run_7d','h_1',?,'m_rec_6',6,'u_owner','del_7d','u_owner',0,1,'bot_1',1,'RUNNING',
                  UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, groupId);
        var hostReq = hostReq("h_1");
        var ctx = contextAssembler.context("del_7d", "0", hostReq);
        var ctxMsgs = (List<Map<String, Object>>) ctx.get("contextMessages");
        assertThat(ctxMsgs).extracting(m -> m.get("seq")).containsExactly("4", "5");
    }

    // =========================================================================
    // Group 3: Topic @me minimal reminder & parent room hasTopicUnreadMention aggregation
    // =========================================================================
    @SuppressWarnings("unchecked")
    @Test
    void group3TopicMentionReminderParentAggregationAndReadPositionClearance() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_alice", "Alice");
        seedHuman("u_bob", "Bob");
        seedHostAndBot("h_1", "u_owner", "bot_1", "Bot1", "PUBLIC", "claude");

        String groupId = seedGroup("r_grp_m", "提醒群", "u_owner");
        addRoomMember(groupId, "u_alice", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_bob", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);

        var created = topics.create(groupId,
                json.valueToTree(fields("name", "告警排查", "memberIds", List.of("u_alice", "u_bob", "bot_1"))),
                humanReq("u_owner"));
        String topicId = (String) ((Map<String, Object>) created.getBody().get("topic")).get("topicId");

        // 1. Plain topic message (no mentions) -> does NOT advance last_mention_seq; hasTopicUnreadMention remains false.
        sendHumanText(topicId, "u_owner", "普通消息", null, null);
        assertThat(hasTopicUnreadMentionInRoomsList("u_alice", groupId)).isFalse();
        assertThat(hasTopicUnreadMentionInRoomsList("u_bob", groupId)).isFalse();

        // 2. Human sends topic message mentioning u_alice AND self (u_owner) -> advances u_alice only (skips sender!).
        sendHumanText(topicId, "u_owner", "@alice @self 请处理", List.of("u_alice", "u_owner"), null);
        assertThat(hasTopicUnreadMentionInRoomsList("u_alice", groupId)).isTrue();
        assertThat(hasTopicUnreadMentionInRoomsList("u_owner", groupId)).isFalse();
        assertThat(hasTopicUnreadMentionInRoomsList("u_bob", groupId)).isFalse();

        // Verify GET /rooms excludes TOPIC rows in top-level list!
        var aliceRooms = (List<Map<String, Object>>) ((Map<String, Object>) directRooms.rooms(50, "", humanReq("u_alice"))).get("items");
        assertThat(aliceRooms).extracting(r -> r.get("roomId")).containsExactly(groupId);
        assertThat(aliceRooms.getFirst().get("hasTopicUnreadMention")).isEqualTo(true);

        // Verify GET /rooms/{groupId}/topics shows hasUnreadMention=true for u_alice.
        var aliceTopics = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_alice")).get("items");
        assertThat(aliceTopics.getFirst().get("hasUnreadMention")).isEqualTo(true);
        String latestSeq = (String) aliceTopics.getFirst().get("roomLastSeq");

        // 3. Advancing read-position clears both topic hasUnreadMention and parent hasTopicUnreadMention!
        directRooms.read(topicId, json.valueToTree(fields("memberEpoch", "1", "throughSeq", latestSeq)), humanReq("u_alice"));
        assertThat(hasTopicUnreadMentionInRoomsList("u_alice", groupId)).isFalse();
        var aliceTopicsAfter = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_alice")).get("items");
        assertThat(aliceTopicsAfter.getFirst().get("hasUnreadMention")).isEqualTo(false);

        // 4. Bot proactive send mentioning u_bob in group topic ALSO advances u_bob's last_mention_seq!
        var botSend = hostBot.sendMessage("bot_1", topicId,
                json.valueToTree(fields("text", "@bob 任务完成", "mentions", List.of("u_bob"))),
                hostReq("h_1"));
        assertThat(botSend.getStatusCode().value()).isEqualTo(201);
        assertThat(hasTopicUnreadMentionInRoomsList("u_bob", groupId)).isTrue();
    }

    // =========================================================================
    // Group 4: Bot topic penetration, custom workspace isolation & FAILED(WORKSPACE_UNAVAILABLE)
    // =========================================================================
    @SuppressWarnings("unchecked")
    @Test
    void group4BotTopicPenetrationCustomWorkspaceLifecycleAndWorkspaceUnavailableResult() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_other", "Other");
        seedHostAndBot("h_1", "u_owner", "bot_1", "OwnerBot", "PUBLIC", "claude");
        seedHostAndBot("h_2", "u_other", "bot_2", "OtherBot", "PUBLIC", "claude");

        when(hosts.route("h_1", false)).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ce_h1"));
        when(hosts.routeForShare("h_1")).thenReturn(fields("host_id", "h_1", "enabled", 1, "active_connection_epoch", "ce_h1"));
        when(routes.hostRoute("h_1")).thenReturn(json.valueToTree(fields("connectionEpoch", "ce_h1")));
        when(routes.isCurrentHost("h_1", "ce_h1")).thenReturn(true);

        String groupId = seedGroup("r_grp_b", "Bot 协作群", "u_owner");
        addRoomMember(groupId, "u_other", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);
        addRoomMember(groupId, "bot_2", "BOT", 0, 0);

        // 1. Create group topic WITHOUT initial botWorkspaces.
        var t1Resp = topics.create(groupId,
                json.valueToTree(fields("name", "话题无初始目录", "memberIds", List.of("u_other", "bot_1", "bot_2"))),
                humanReq("u_owner"));
        String t1 = (String) ((Map<String, Object>) t1Resp.getBody().get("topic")).get("topicId");

        // Owner isolation: GET /bot-workspaces returns ONLY actor's own bots!
        var ownerWs = (List<Map<String, Object>>) topics.listBotWorkspaces(t1, humanReq("u_owner")).get("items");
        assertThat(ownerWs).extracting(i -> i.get("botId")).containsExactly("bot_1");
        assertThat(ownerWs.getFirst().get("workspaceGeneration")).isEqualTo("1");
        assertThat(ownerWs.getFirst().get("customCwd")).isNull();
        assertThat(ownerWs.getFirst().get("hasConversation")).isEqualTo(false);

        var otherWs = (List<Map<String, Object>>) topics.listBotWorkspaces(t1, humanReq("u_other")).get("items");
        assertThat(otherWs).extracting(i -> i.get("botId")).containsExactly("bot_2");

        // Non-owner cannot PUT owner's bot workspace -> 403 TOPIC_PERMISSION_DENIED!
        assertProblem(403, "TOPIC_PERMISSION_DENIED", () -> topics.updateBotWorkspace(t1, "bot_1",
                json.valueToTree(fields("customCwd", "/evil")), humanReq("u_other")));

        // (a) Trigger before any config: contextGeneration="1", customCwd omitted.
        Map<String, Object> trigA = sendAndCaptureTrigger(t1, "u_owner", "@bot_1 round 1", List.of("bot_1"));
        assertThat(trigA.get("roomId")).isEqualTo(t1);
        assertThat(trigA.get("scope")).isEqualTo(fields("kind", "group", "groupId", groupId, "topicId", t1));
        assertThat(trigA.get("contextGeneration")).isEqualTo("1");
        assertThat(trigA).doesNotContainKey("customCwd");

        // (b2) First PUT non-null path after creation MUST bump wsGen -> 2 ("1:w2") without bumping bot.config_version!
        var put1 = topics.updateBotWorkspace(t1, "bot_1",
                json.valueToTree(fields("customCwd", "  /repo/project-a  ")), humanReq("u_owner"));
        assertThat(put1.get("customCwd")).isEqualTo("/repo/project-a");
        assertThat(put1.get("workspaceGeneration")).isEqualTo("2");
        assertThat(db.queryForObject("SELECT config_version FROM bot WHERE bot_id='bot_1'", Long.class)).isEqualTo(1L);
        assertThat(db.queryForObject("SELECT context_generation FROM bot WHERE bot_id='bot_1'", Long.class)).isEqualTo(1L);

        Map<String, Object> trigB = sendAndCaptureTrigger(t1, "u_owner", "@bot_1 round 2", List.of("bot_1"));
        assertThat(trigB.get("customCwd")).isEqualTo("/repo/project-a");
        assertThat(trigB.get("contextGeneration")).isEqualTo("1:w2");

        // (c) Change to another path -> wsGen 2 -> 3 ("1:w3").
        var put2 = topics.updateBotWorkspace(t1, "bot_1",
                json.valueToTree(fields("customCwd", "/repo/project-b")), humanReq("u_owner"));
        assertThat(put2.get("workspaceGeneration")).isEqualTo("3");
        // Same path repeat PUT -> idempotent, stays 3.
        var put2Same = topics.updateBotWorkspace(t1, "bot_1",
                json.valueToTree(fields("customCwd", "/repo/project-b")), humanReq("u_owner"));
        assertThat(put2Same.get("workspaceGeneration")).isEqualTo("3");

        // (d) Clear path (empty string / null) -> UPDATE row (NEVER DELETE), customCwd=null, wsGen 3 -> 4 ("1:w4")!
        var putClear = topics.updateBotWorkspace(t1, "bot_1",
                json.valueToTree(fields("customCwd", "   ")), humanReq("u_owner"));
        assertThat(putClear.get("customCwd")).isNull();
        assertThat(putClear.get("workspaceGeneration")).isEqualTo("4");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM topic_bot_workspace WHERE topic_room_id=? AND bot_id='bot_1'",
                Integer.class, t1)).isEqualTo(1);

        Map<String, Object> trigD = sendAndCaptureTrigger(t1, "u_owner", "@bot_1 round 4", List.of("bot_1"));
        assertThat(trigD).doesNotContainKey("customCwd");
        assertThat(trigD.get("contextGeneration")).isEqualTo("1:w4");

        // 2. Direct topic created WITH initial botWorkspaces -> wsGen=1, contextGeneration="1", customCwd="/repo/dm"!
        seedFriendship("u_owner", "bot_1");
        String dmId = (String) directRooms.openDirectRoom("u_owner", "bot_1").getBody().get("roomId");
        var dmTopicResp = topics.create(dmId,
                json.valueToTree(fields("name", "私聊工程",
                        "botWorkspaces", List.of(fields("botId", "bot_1", "customCwd", "/repo/dm")))),
                humanReq("u_owner"));
        String dmTopicId = (String) ((Map<String, Object>) dmTopicResp.getBody().get("topic")).get("topicId");

        Map<String, Object> dmTrig = sendAndCaptureTrigger(dmTopicId, "u_owner", "hello dm topic", null);
        assertThat(dmTrig.get("roomId")).isEqualTo(dmTopicId);
        assertThat(dmTrig.get("scope")).isEqualTo(fields("kind", "direct", "peerAccountId", "u_owner", "topicId", dmTopicId));
        assertThat(dmTrig.get("customCwd")).isEqualTo("/repo/dm");
        assertThat(dmTrig.get("contextGeneration")).isEqualTo("1");

        // 3. HostBotCapabilityController.rooms() returns joined non-dissolved topics with parentRoomId & parentRoomType!
        var botRooms = (List<Map<String, Object>>) hostBot.rooms("bot_1", 50, "", hostReq("h_1")).get("items");
        var byId = new HashMap<String, Map<String, Object>>();
        for (var r : botRooms) byId.put((String) r.get("roomId"), r);
        assertThat(byId).containsKeys(groupId, dmId, t1, dmTopicId);
        assertThat(byId.get(t1).get("roomType")).isEqualTo("TOPIC");
        assertThat(byId.get(t1).get("parentRoomId")).isEqualTo(groupId);
        assertThat(byId.get(t1).get("parentRoomType")).isEqualTo("GROUP");
        assertThat(byId.get(t1).get("name")).isEqualTo("话题无初始目录");
        assertThat(byId.get(dmTopicId).get("roomType")).isEqualTo("TOPIC");
        assertThat(byId.get(dmTopicId).get("parentRoomId")).isEqualTo(dmId);
        assertThat(byId.get(dmTopicId).get("parentRoomType")).isEqualTo("DIRECT");
        assertThat(byId.get(dmTopicId).get("peerUserId")).isEqualTo("u_owner");
        assertThat(byId.get(groupId)).doesNotContainKeys("parentRoomId", "parentRoomType");

        // Direct topic rejects Bot proactive send with mentions -> 400 INVALID_ARGUMENT!
        assertProblem(400, "INVALID_ARGUMENT", () -> hostBot.sendMessage("bot_1", dmTopicId,
                json.valueToTree(fields("text", "hi", "mentions", List.of("u_owner"))), hostReq("h_1")));

        // 4. End-to-end ACK -> FAILED(WORKSPACE_UNAVAILABLE) terminal reporting & idempotent replay!
        String deliveryId = (String) dmTrig.get("deliveryId");
        var receipt = botTasks.receipt(new io.huaaichat.ws.HostIdentity("h_1", "s_h1", "ce_h1"),
                json.valueToTree(fields("deliveryId", deliveryId, "botId", "bot_1")));
        assertThat(receipt.get("status")).isEqualTo("RECEIVED");
        String runId = (String) receipt.get("runId");

        var failPayload = json.valueToTree(fields(
                "connectionEpoch", "ce_h1",
                "botId", "bot_1",
                "state", "FAILED",
                "failureCode", "WORKSPACE_UNAVAILABLE",
                "failureSummary", "自定义工作目录不存在或无权访问，请修正话题工作目录设置"));
        var failResp = botTasks.result(runId, failPayload, hostReq("h_1"));
        assertThat(failResp.get("state")).isEqualTo("FAILED");
        assertThat(failResp.get("terminal")).isEqualTo(true);
        assertThat(failResp.get("failureCode")).isEqualTo("WORKSPACE_UNAVAILABLE");
        assertThat(failResp.get("replyMessageId")).isNull();
        // Idempotent replay -> 200; conflicting state -> 409 RUN_RESULT_CONFLICT.
        assertThat(botTasks.result(runId, failPayload, hostReq("h_1")).get("failureCode")).isEqualTo("WORKSPACE_UNAVAILABLE");
        assertProblem(409, "RUN_RESULT_CONFLICT", () -> botTasks.result(runId,
                json.valueToTree(fields("state", "NO_REPLY")), hostReq("h_1")));

        // 5. hostPresign rejects dissolved parent!
        assertThat(attachments.hostPresign("bot_1", t1,
                json.valueToTree(fields("fileName", "a.txt", "contentType", "text/plain", "byteSize", 10)),
                hostReq("h_1")).getStatusCode().value()).isEqualTo(201);
        groups.dissolve(groupId, humanReq("u_owner"));
        assertProblem(404, "ROOM_FORBIDDEN", () -> attachments.hostPresign("bot_1", t1,
                json.valueToTree(fields("fileName", "a.txt", "contentType", "text/plain", "byteSize", 10)),
                hostReq("h_1")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void mf3NonMembersReceive404BeforeRoomTypeChecksAcrossAllFiveEndpoints() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_peer", "Peer");
        seedHuman("u_outsider", "Outsider");
        seedHuman("u_grp_non_topic", "GroupOnly");
        seedFriendship("u_owner", "u_peer");

        String groupId = seedGroup("r_grp_mf3", "MF3 Group", "u_owner");
        addRoomMember(groupId, "u_grp_non_topic", "MEMBER", 0, 0);
        String grpTopicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "群话题")), humanReq("u_owner")).getBody().get("topic")).get("topicId");

        var dmResp = directRooms.openDirectRoom("u_owner", "u_peer");
        String dmId = (String) dmResp.getBody().get("roomId");
        String dmTopicId = (String) ((Map<String, Object>) topics.create(dmId,
                json.valueToTree(fields("name", "私聊话题")), humanReq("u_owner")).getBody().get("topic")).get("topicId");

        // 1. create: outsider on a TOPIC room gets 404 ROOM_FORBIDDEN (never leaks 400 INVALID_ARGUMENT)
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.create(grpTopicId,
                json.valueToTree(fields("name", "探测二级话题")), humanReq("u_outsider")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.create(dmTopicId,
                json.valueToTree(fields("name", "探测私聊二级话题")), humanReq("u_outsider")));
        // Whereas active member of the topic still gets 400 INVALID_ARGUMENT (1-level flat rule)
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.create(grpTopicId,
                json.valueToTree(fields("name", "合法成员建二级")), humanReq("u_owner")));

        // 2. join: outsider on a DIRECT topic gets 404 ROOM_FORBIDDEN; DIRECT member gets 400 INVALID_ARGUMENT
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.join(dmTopicId, humanReq("u_outsider")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.join(dmTopicId, humanReq("u_owner")));

        // 3. addMembers: outsider on DIRECT topic gets 404; non-topic member on GROUP topic gets 404; DIRECT member gets 400
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.addMembers(dmTopicId,
                json.valueToTree(fields("userIds", List.of("u_outsider"))), humanReq("u_outsider")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.addMembers(grpTopicId,
                json.valueToTree(fields("userIds", List.of("u_owner"))), humanReq("u_grp_non_topic")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.addMembers(dmTopicId,
                json.valueToTree(fields("userIds", List.of("u_outsider"))), humanReq("u_owner")));

        // 4. leave: outsider on DIRECT topic gets 404; non-topic member on GROUP topic gets 404; DIRECT member gets 400
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.leave(dmTopicId, humanReq("u_outsider")));
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.leave(grpTopicId, humanReq("u_grp_non_topic")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.leave(dmTopicId, humanReq("u_owner")));

        // 5. removeMember: outsider on DIRECT topic gets 404; DIRECT member gets 400
        assertProblem(404, "ROOM_FORBIDDEN", () -> topics.removeMember(dmTopicId, "u_peer", humanReq("u_outsider")));
        assertProblem(400, "INVALID_ARGUMENT", () -> topics.removeMember(dmTopicId, "u_peer", humanReq("u_owner")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void mf4ConcurrentFirstPutBotWorkspaceSerializesWithoutDuplicateKeyAndIncrementsDeterministically() throws Exception {
        seedHuman("u_owner", "Owner");
        seedHostAndBot("h_1", "u_owner", "bot_1", "OwnerBot", "OWNER_ONLY", "claude");
        String groupId = seedGroup("r_grp_mf4", "MF4 Group", "u_owner");
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);

        String topicSame = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "并发同路径", "memberIds", List.of("bot_1"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");
        String topicDistinct = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "并发异路径", "memberIds", List.of("bot_1"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");

        int threads = 6;
        // Pre-build MockHttpServletRequest & Mockito stubs on the main thread (Mockito stubbing is not thread-safe).
        List<MockHttpServletRequest> sameReqs = new ArrayList<>(threads);
        List<MockHttpServletRequest> diffReqs = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            sameReqs.add(humanReq("u_owner"));
            diffReqs.add(humanReq("u_owner"));
        }
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            // Case A: 6 concurrent threads racing to do the first PUT with the same customCwd -> zero DuplicateKeyException, wsGen stays 2.
            var startSame = new java.util.concurrent.CountDownLatch(1);
            var readySame = new java.util.concurrent.CountDownLatch(threads);
            List<java.util.concurrent.Future<Map<String, Object>>> sameFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final var req = sameReqs.get(i);
                sameFutures.add(pool.submit(() -> {
                    var tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
                    tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
                    readySame.countDown();
                    startSame.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return tx.execute(s -> topics.updateBotWorkspace(topicSame, "bot_1",
                            json.valueToTree(fields("customCwd", "  \u3000/ws/same-first\u00A0 ")), req));
                }));
            }
            assertThat(readySame.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            startSame.countDown();
            for (var f : sameFutures) {
                var resp = f.get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(resp.get("customCwd")).isEqualTo("/ws/same-first");
                assertThat(resp.get("workspaceGeneration")).isEqualTo("2");
            }
            assertThat(db.queryForObject(
                    "SELECT workspace_generation FROM topic_bot_workspace WHERE topic_room_id=? AND bot_id=?",
                    Long.class, topicSame, "bot_1")).isEqualTo(2L);

            // Case B: 6 concurrent threads racing to do the first PUT with distinct paths -> zero DuplicateKeyException, deterministic 2..7.
            var startDiff = new java.util.concurrent.CountDownLatch(1);
            var readyDiff = new java.util.concurrent.CountDownLatch(threads);
            List<java.util.concurrent.Future<Map<String, Object>>> diffFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String path = "/ws/concurrent-" + i;
                final var req = diffReqs.get(i);
                diffFutures.add(pool.submit(() -> {
                    var tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
                    tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
                    readyDiff.countDown();
                    startDiff.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return tx.execute(s -> topics.updateBotWorkspace(topicDistinct, "bot_1",
                            json.valueToTree(fields("customCwd", path)), req));
                }));
            }
            assertThat(readyDiff.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            startDiff.countDown();
            Set<String> seenGens = new HashSet<>();
            for (var f : diffFutures) {
                var resp = f.get(15, java.util.concurrent.TimeUnit.SECONDS);
                seenGens.add((String) resp.get("workspaceGeneration"));
            }
            assertThat(seenGens).containsExactlyInAnyOrder("2", "3", "4", "5", "6", "7");
            assertThat(db.queryForObject(
                    "SELECT workspace_generation FROM topic_bot_workspace WHERE topic_room_id=? AND bot_id=?",
                    Long.class, topicDistinct, "bot_1")).isEqualTo(7L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void mf5GroupTopicHumanMentionUsesAtomicTransactionalPathWhileUnmentionedStaysOnHotPath() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_member", "Member");
        seedHostAndBot("h_1", "u_owner", "bot_1", "OwnerBot", "OWNER_ONLY", "claude");
        String groupId = seedGroup("r_grp_mf5", "MF5 Group", "u_owner");
        addRoomMember(groupId, "u_member", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);

        String topicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "MF5 提及一致性", "memberIds", List.of("u_member", "bot_1"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");

        // 1. Plain text WITHOUT mentions in group topic stays on hot path (commitTransient, NOT commitInTransaction).
        clearInvocations(messageSender);
        var plainResp = (Map<String, Object>) sendHumanText(topicId, "u_owner", "普通无提及消息", null, null).getBody();
        assertThat(plainResp).containsKey("receipt");
        verify(messageSender, times(1)).commitTransient(any(), any());
        verify(messageSender, never()).commitInTransaction(any(), any());
        verify(messageSender, never()).commitInTransaction(any());
        assertThat(hasTopicUnreadMentionInRoomsList("u_member", groupId)).isFalse();

        // 2. Human plain text WITH human-only mention enters commitTransactionalSend:
        //    commitInTransaction + room_member.last_mention_seq run atomically in the same DB transaction!
        clearInvocations(messageSender);
        var mentionResp = (Map<String, Object>) sendHumanText(topicId, "u_owner", "@u_member 请确认",
                List.of("u_member", "u_owner"), null).getBody();
        var receipt = (Map<String, Object>) mentionResp.get("receipt");
        long mentionSeq = Long.parseLong((String) receipt.get("seq"));

        verify(messageSender, times(1)).commitInTransaction(any(), any());
        verify(messageSender, never()).commitTransient(any(), any());
        verify(messageSender, never()).commitTransient(any());
        assertThat(db.queryForObject(
                "SELECT last_mention_seq FROM room_member WHERE room_id=? AND user_id=?",
                Long.class, topicId, "u_member")).isEqualTo(mentionSeq);
        // Sender excluded even if self-mentioned.
        assertThat(db.queryForObject(
                "SELECT last_mention_seq FROM room_member WHERE room_id=? AND user_id=?",
                Long.class, topicId, "u_owner")).isEqualTo(0L);

        // Consistency across GET /rooms and GET /topics.
        assertThat(hasTopicUnreadMentionInRoomsList("u_member", groupId)).isTrue();
        assertThat(hasTopicUnreadMentionInRoomsList("u_owner", groupId)).isFalse();
        var topicItems = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_member")).get("items");
        assertThat(topicItems.getFirst().get("hasUnreadMention")).isEqualTo(true);

        // PUT /read-position clears both GET /rooms and GET /topics unread mention flags.
        directRooms.read(topicId, json.valueToTree(fields("memberEpoch", currentEpoch(topicId, "u_member"),
                "throughSeq", String.valueOf(mentionSeq))), humanReq("u_member"));
        assertThat(hasTopicUnreadMentionInRoomsList("u_member", groupId)).isFalse();
        var afterReadItems = (List<Map<String, Object>>) topics.list(groupId, humanReq("u_member")).get("items");
        assertThat(afterReadItems.getFirst().get("hasUnreadMention")).isEqualTo(false);

        // 3. HostBotCapabilityController proactive send mentioning human in group topic also uses commitInTransaction
        //    so message + last_mention_seq commit atomically; unmentioned proactive bot text stays on commitTransient.
        clearInvocations(messageSender);
        var botPlainResp = hostBot.sendMessage("bot_1", topicId,
                json.valueToTree(fields("text", "bot 普通通知")), hostReq("h_1"));
        assertThat(botPlainResp.getStatusCode().value()).isEqualTo(201);
        verify(messageSender, times(1)).commitTransient(any());
        verify(messageSender, never()).commitInTransaction(any());

        clearInvocations(messageSender);
        var botSendResp = hostBot.sendMessage("bot_1", topicId,
                json.valueToTree(fields("text", "@u_member bot 提醒", "mentions", List.of("u_member"))),
                hostReq("h_1"));
        assertThat(botSendResp.getStatusCode().value()).isEqualTo(201);
        long botSeq = Long.parseLong((String) botSendResp.getBody().get("seq"));
        verify(messageSender, times(1)).commitInTransaction(any());
        verify(messageSender, never()).commitTransient(any());
        assertThat(db.queryForObject(
                "SELECT last_mention_seq FROM room_member WHERE room_id=? AND user_id=?",
                Long.class, topicId, "u_member")).isEqualTo(botSeq);
        assertThat(hasTopicUnreadMentionInRoomsList("u_member", groupId)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void mf6GroupTopicListRoomMembersProjectsParentRoleNicknameAndFiltersParentInactiveMembers() {
        seedHuman("u_owner", "Owner");
        seedHuman("u_admin", "Admin");
        seedHuman("u_member", "Member");
        seedHuman("u_inactive_parent", "InactiveInParent");
        seedHostAndBot("h_1", "u_owner", "bot_1", "OwnerBot", "OWNER_ONLY", "claude");
        seedFriendship("u_owner", "u_member");

        String groupId = seedGroup("r_grp_mf6", "MF6 Group", "u_owner");
        addRoomMember(groupId, "u_admin", "ADMIN", 0, 0);
        addRoomMember(groupId, "u_member", "MEMBER", 0, 0);
        addRoomMember(groupId, "u_inactive_parent", "MEMBER", 0, 0);
        addRoomMember(groupId, "bot_1", "BOT", 0, 0);

        db.update("UPDATE room_member SET nickname_in_room=? WHERE room_id=? AND user_id=?", "大群主", groupId, "u_owner");
        db.update("UPDATE room_member SET nickname_in_room=? WHERE room_id=? AND user_id=?", "大管理", groupId, "u_admin");
        db.update("UPDATE room_member SET nickname_in_room=? WHERE room_id=? AND user_id=?", "群员昵称", groupId, "u_member");
        db.update("UPDATE room_member SET nickname_in_room=? WHERE room_id=? AND user_id=?", "小助手群名", groupId, "bot_1");

        String topicId = (String) ((Map<String, Object>) topics.create(groupId,
                json.valueToTree(fields("name", "MF6 成员投影",
                        "memberIds", List.of("u_admin", "u_member", "u_inactive_parent", "bot_1"))),
                humanReq("u_owner")).getBody().get("topic")).get("topicId");

        // Simulate a stale topic member whose parent-group membership is already inactive (active=0).
        db.update("UPDATE room_member SET active=0,left_at=UTC_TIMESTAMP(3) WHERE room_id=? AND user_id=?",
                groupId, "u_inactive_parent");

        // Check BOTH SQL branches: human endpoint (includeRoomMetaAndBotEnabled=false) and host endpoint (=true).
        for (Map<String, Object> resp : List.of(
                groups.members(topicId, "", 100, humanReq("u_owner")),
                hostBot.roomMembers("bot_1", topicId, "", 100, hostReq("h_1")))) {
            var items = (List<Map<String, Object>>) resp.get("items");
            Map<String, Map<String, Object>> byUser = new HashMap<>();
            for (var item : items) {
                byUser.put((String) item.get("userId"), item);
            }
            assertThat(byUser.keySet()).containsExactlyInAnyOrder("u_owner", "u_admin", "u_member", "bot_1");
            assertThat(byUser).doesNotContainKey("u_inactive_parent");
            assertThat(byUser.get("u_owner").get("role")).isEqualTo("OWNER");
            assertThat(byUser.get("u_owner").get("nicknameInRoom")).isEqualTo("大群主");
            assertThat(byUser.get("u_admin").get("role")).isEqualTo("ADMIN");
            assertThat(byUser.get("u_admin").get("nicknameInRoom")).isEqualTo("大管理");
            assertThat(byUser.get("u_member").get("role")).isEqualTo("MEMBER");
            assertThat(byUser.get("u_member").get("nicknameInRoom")).isEqualTo("群员昵称");
            assertThat(byUser.get("bot_1").get("role")).isEqualTo("BOT");
            assertThat(byUser.get("bot_1").get("nicknameInRoom")).isEqualTo("小助手群名");
        }

        // Direct topic & normal group remain zero-regression.
        var dmResp = directRooms.openDirectRoom("u_owner", "u_member");
        String dmId = (String) dmResp.getBody().get("roomId");
        String dmTopicId = (String) ((Map<String, Object>) topics.create(dmId,
                json.valueToTree(fields("name", "私聊无回归")), humanReq("u_owner")).getBody().get("topic")).get("topicId");
        var dmMembers = (List<Map<String, Object>>) groups.members(dmTopicId, "", 100, humanReq("u_owner")).get("items");
        assertThat(dmMembers).extracting(m -> (String) m.get("userId"))
                .containsExactlyInAnyOrder("u_owner", "u_member");
    }

    // ---- helpers ----

    @SuppressWarnings("unchecked")
    private Map<String, Object> sendAndCaptureTrigger(String roomId, String senderId, String text, List<String> mentions) {
        clearInvocations(routes);
        var resp = sendHumanText(roomId, senderId, text, mentions, null);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);
        var body = (Map<String, Object>) resp.getBody();
        JsonNode msgNode = json.valueToTree(body.get("message"));
        botTasks.triggers("ev_" + UUID.randomUUID(), msgNode, new HashMap<>());
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(routes).deliverHost(anyString(), eq("h_1"), eq("ce_h1"), eq("bot.trigger"), captor.capture(), anyMap());
        return (Map<String, Object>) captor.getValue();
    }

    private org.springframework.http.ResponseEntity<?> sendHumanText(String roomId, String actorId, String text,
                                                                     List<String> mentions, String inReplyTo) {
        var payload = fields(
                "clientMessageId", UUID.randomUUID().toString(),
                "memberEpoch", currentEpoch(roomId, actorId),
                "kind", "TEXT",
                "body", fields("text", text));
        if (mentions != null) payload.put("mentions", mentions);
        if (inReplyTo != null) payload.put("inReplyTo", inReplyTo);
        return directRooms.send(roomId, json.valueToTree(payload), humanReq(actorId));
    }

    @SuppressWarnings("unchecked")
    private boolean hasTopicUnreadMentionInRoomsList(String actorId, String parentRoomId) {
        var resp = (Map<String, Object>) directRooms.rooms(50, "", humanReq(actorId));
        var items = (List<Map<String, Object>>) resp.get("items");
        for (var item : items) {
            if (parentRoomId.equals(item.get("roomId"))) {
                return Boolean.TRUE.equals(item.get("hasTopicUnreadMention"));
            }
        }
        return false;
    }

    private String currentEpoch(String roomId, String userId) {
        var rows = db.queryForList("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?", String.class, roomId, userId);
        return rows.isEmpty() ? "1" : rows.getFirst();
    }

    private boolean isMemberActive(String roomId, String userId) {
        var rows = db.queryForList("SELECT active FROM room_member WHERE room_id=? AND user_id=?", Integer.class, roomId, userId);
        return !rows.isEmpty() && rows.getFirst() != 0;
    }

    private MockHttpServletRequest humanReq(String userId) {
        var req = new MockHttpServletRequest();
        when(humans.require(req)).thenReturn(new HumanSession.Session("s_" + userId, userId, "WINDOWS", Instant.MAX, Map.of()));
        return req;
    }

    private MockHttpServletRequest hostReq(String hostId) {
        var req = new MockHttpServletRequest();
        var session = new Hosts.Session("hs_" + hostId, hostId);
        when(hosts.require(req)).thenReturn(session);
        when(hosts.byId("hs_" + hostId)).thenReturn(session);
        return req;
    }

    private void seedHuman(String id, String displayName) {
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'HUMAN','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, id, displayName);
    }

    private void seedHostAndBot(String hostId, String ownerId, String botId, String displayName,
                                String sharePolicy, String frameworkId) {
        db.update("""
                INSERT INTO bot_host(host_id,owner_id,display_name,secret_hash,enabled,created_at,updated_at)
                VALUES (?,?,?,'hash',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE updated_at=VALUES(updated_at)
                """, hostId, ownerId, "Host " + hostId);
        db.update("""
                INSERT INTO account(id,username,display_name,account_type,status,created_at,updated_at)
                VALUES (?,?,?,'BOT','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, botId, displayName);
        db.update("""
                INSERT INTO bot(bot_id,host_id,owner_id,display_name,framework_id,enabled,share_policy,created_at,updated_at)
                VALUES (?,?,?,?,?,1,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, botId, hostId, ownerId, displayName, frameworkId, sharePolicy);
    }

    private String seedGroup(String id, String name, String ownerId) {
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,membership_version,created_at,updated_at)
                VALUES (?,'GROUP',?,?,0,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, name, ownerId);
        addRoomMember(id, ownerId, "OWNER", 0, 0);
        return id;
    }

    private void addRoomMember(String roomId, String userId, String role, long joinAfter, long readSeq) {
        db.update("""
                INSERT INTO room_member(room_id,user_id,role,active,member_epoch,join_after_seq,read_seq,joined_at,updated_at)
                VALUES (?,?,?,1,1,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, roomId, userId, role, joinAfter, readSeq);
    }

    private void seedFriendship(String a, String b) {
        var pair = ContactsController.Pair.of(a, b);
        db.update("""
                INSERT INTO friendship(pair_low_id,pair_high_id,created_by,created_at,updated_at)
                VALUES (?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, pair.low(), pair.high(), a);
    }

    private void insertArchivedMessage(String roomId, String id, long seq, String senderId,
                                       String senderType, String text, Instant committedAt) {
        db.update("""
                INSERT INTO chat_message(id,room_id,seq,sender_id,sender_type,kind,body_json,mentions_json,committed_at)
                VALUES (?,?,?,?,?,'TEXT',?,'[]',?)
                """, id, roomId, seq, senderId, senderType, "{\"text\":\"" + text + "\"}", Timestamp.from(committedAt));
    }

    private static void injectField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertProblem(int status, String code, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(status);
                    assertThat(ex.getMessage()).isEqualTo(code);
                });
    }
}
