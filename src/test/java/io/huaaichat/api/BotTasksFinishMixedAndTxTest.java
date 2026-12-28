package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.api.ChatApi.hash;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BotTasksFinishMixedAndTxTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private RealtimeRouter routes;
    private HumanSession humans;
    private Hosts hosts;
    private Outbox outbox;
    private StringRedisTemplate redis;
    private MessageWindow window;
    private RoomMembersCache roomMembers;
    private RoomSequence roomSequence;
    private ObjectStoragePort storage;
    private AttachmentService attachmentService;
    private MessageSender messageSender;
    private PlatformTransactionManager txManager;
    private BotTasks tasks;
    private MockHttpServletRequest hostReq;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        routes = mock(RealtimeRouter.class);
        humans = mock(HumanSession.class);
        hosts = mock(Hosts.class);
        outbox = spy(new Outbox(db, json, mock(ApplicationEventPublisher.class), "events"));
        redis = mock(StringRedisTemplate.class);
        window = mock(MessageWindow.class);
        roomMembers = mock(RoomMembersCache.class);
        roomSequence = mock(RoomSequence.class);
        storage = mock(ObjectStoragePort.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        attachmentService = new AttachmentService(db, storage, "259200", 900, 90);
        messageSender = new MessageSender(db, attachmentService, window, roomSequence);
        tasks = new BotTasks(db, routes, humans, hosts, outbox, redis, window, new BotPolicy("ALL"),
                roomMembers, roomSequence, messageSender, true);
        ReflectionTestUtils.setField(tasks, "transactions", txManager);

        hostReq = new MockHttpServletRequest("POST", "/api/v2/host/runs/run_1/result");
        var session = new Hosts.Session("hs_1", "h_1");
        when(hosts.require(hostReq)).thenReturn(session);
        when(hosts.byId("hs_1")).thenReturn(session);
        when(hosts.routeForShare("h_1")).thenReturn(fields("host_id", "h_1", "enabled", 1, "deleted_at", null));
        when(db.queryForList("SELECT * FROM bot WHERE bot_id=? FOR UPDATE", "bot_1"))
                .thenReturn(List.of(fields("bot_id", "bot_1", "host_id", "h_1", "enabled", 1, "deleted_at", null)));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(true);

        now = Instant.parse("2026-12-26T08:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.valueOf(11));
    }

    @Test
    void resultHasNoOuterTransactionalAndStagesOutsideShortTxBeforePublishingMixedFullText() throws Exception {
        Method resultMethod = BotTasks.class.getDeclaredMethod(
                "result", String.class, JsonNode.class, jakarta.servlet.http.HttpServletRequest.class);
        assertThat(resultMethod.isAnnotationPresent(Transactional.class)).isFalse();

        var running = taskRow("RUNNING", 2, null, null, null);
        var done = taskRow("COMPLETED", 3, "m_reply", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));

        var attRow = pendingAttachmentRow("att_md", "reply-abcd1234.md", "text/markdown; charset=utf-8", 120_000L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_md")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_md")).thenReturn(new ObjectStoragePort.ObjectStat(120_000L, "text/markdown; charset=utf-8"));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_md"))).thenReturn(List.of(attRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview summary…",
                                "attachments", List.of(fields("attachmentId", "att_md", "role", "FULL_TEXT"))))));

        var outcome = tasks.result("run_1", input, hostReq);
        assertThat(outcome.get("state")).isEqualTo("COMPLETED");
        assertThat(outcome.get("terminal")).isEqualTo(true);

        // Strict ordering: verifyAndStage (statObject + copyObject) MUST execute BEFORE txManager.getTransaction!
        var ordered = inOrder(storage, txManager, window);
        ordered.verify(storage).statObject(STAGING, "att_md");
        ordered.verify(storage).copyObject(STAGING, "att_md", ATTACHMENTS, "att_md");
        ordered.verify(txManager).getTransaction(any());
        ordered.verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), anyMap(), eq("run_1"), eq(false));
        ordered.verify(txManager).commit(any(TransactionStatus.class));

        // Verify staged message body has kind=MIXED, authoritative metadata, and role=FULL_TEXT on attachments[0].
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), msgCaptor.capture(), eq("run_1"), eq(false));
        JsonNode publishedMsg = json.valueToTree(msgCaptor.getValue());
        assertThat(publishedMsg.path("kind").asText()).isEqualTo("MIXED");
        assertThat(publishedMsg.at("/body/text").asText()).isEqualTo("Preview summary…");
        assertThat(publishedMsg.at("/body/attachments").size()).isEqualTo(1);
        JsonNode att0 = publishedMsg.at("/body/attachments/0");
        assertThat(att0.path("kind").asText()).isEqualTo("FILE");
        assertThat(att0.path("attachmentId").asText()).isEqualTo("att_md");
        assertThat(att0.path("fileName").asText()).isEqualTo("reply-abcd1234.md");
        assertThat(att0.path("contentType").asText()).isEqualTo("text/markdown; charset=utf-8");
        assertThat(att0.path("byteSize").asLong()).isEqualTo(120_000L);
        assertThat(att0.path("role").asText()).isEqualTo("FULL_TEXT");

        // Verify both archive (MessageArchiveConsumer) and broadcast (OutboxRelayJob) preserve MIXED + role.
        verifyArchiveAndBroadcast(publishedMsg, "MIXED", "FULL_TEXT", true);
    }

    @Test
    void mixedSingleFullTextWithoutTextProjectsAsFileWithTopLevelRoleInArchiveAndBroadcast() throws Exception {
        var running = taskRow("RUNNING", 2, null, null, null);
        var done = taskRow("COMPLETED", 3, "m_reply_file", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));

        var attRow = pendingAttachmentRow("att_blank_preview", "reply-11223344.md", "text/markdown; charset=utf-8", 90_000L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_blank_preview")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_blank_preview"))
                .thenReturn(new ObjectStoragePort.ObjectStat(90_000L, "text/markdown; charset=utf-8"));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_blank_preview"))).thenReturn(List.of(attRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        // Host omits text when the first 2048B are blank.
        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "attachments", List.of(fields("attachmentId", "att_blank_preview", "role", "FULL_TEXT"))))));

        var outcome = tasks.result("run_1", input, hostReq);
        assertThat(outcome.get("state")).isEqualTo("COMPLETED");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), msgCaptor.capture(), eq("run_1"), eq(false));
        JsonNode publishedMsg = json.valueToTree(msgCaptor.getValue());
        // Per ruling: single FULL_TEXT attachment with omitted text -> kind=FILE and top-level body.role=FULL_TEXT.
        assertThat(publishedMsg.path("kind").asText()).isEqualTo("FILE");
        assertThat(publishedMsg.at("/body/attachmentId").asText()).isEqualTo("att_blank_preview");
        assertThat(publishedMsg.at("/body/fileName").asText()).isEqualTo("reply-11223344.md");
        assertThat(publishedMsg.at("/body/role").asText()).isEqualTo("FULL_TEXT");
        assertThat(publishedMsg.at("/body").has("attachments")).isFalse();

        verifyArchiveAndBroadcast(publishedMsg, "FILE", "FULL_TEXT", false);

        // Also verify whitespace-only text + single FULL_TEXT attachment behaves identically (kind=FILE + top-level body.role=FULL_TEXT).
        reset(window);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        var blankTextInput = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "   \n\t  ",
                                "attachments", List.of(fields("attachmentId", "att_blank_preview", "role", "FULL_TEXT"))))));
        assertThat(tasks.result("run_1", blankTextInput, hostReq).get("state")).isEqualTo("COMPLETED");
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), msgCaptor.capture(), eq("run_1"), eq(false));
        JsonNode blankPublished = json.valueToTree(msgCaptor.getValue());
        assertThat(blankPublished.path("kind").asText()).isEqualTo("FILE");
        assertThat(blankPublished.at("/body/role").asText()).isEqualTo("FULL_TEXT");
        verifyArchiveAndBroadcast(blankPublished, "FILE", "FULL_TEXT", false);
    }

    @Test
    void terminalReplayReturns200Or409BeforeVerifyAndStageAndNeverReentersTransaction() {
        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview",
                                "attachments", List.of(fields("attachmentId", "att_bound", "role", "FULL_TEXT"))))));

        String expectedCanonical = outbox.encode(fields("kind", "MIXED", "body", fields(
                "text", "Preview",
                "attachments", List.of(fields("attachmentId", "att_bound", "role", "FULL_TEXT")))));
        String expectedDigest = hash("COMPLETED\n" + expectedCanonical);

        var completed = taskRow("COMPLETED", 3, "m_done", BigInteger.valueOf(11), expectedDigest);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(completed));

        // 1. Same digest replay -> 200 outcome without verifyAndStage or DB transaction.
        var replayed = tasks.result("run_1", input, hostReq);
        assertThat(replayed.get("state")).isEqualTo("COMPLETED");
        assertThat(replayed.get("terminal")).isEqualTo(true);
        assertThat(replayed.get("replyMessageId")).isEqualTo("m_done");
        assertThat(replayed.get("replySeq")).isEqualTo("11");
        verifyNoInteractions(storage);
        verifyNoInteractions(txManager);

        // 2. Different attachmentId (different digest) -> 409 RUN_RESULT_CONFLICT without verifyAndStage or tx.
        var differentAtt = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview",
                                "attachments", List.of(fields("attachmentId", "att_other", "role", "FULL_TEXT"))))));
        assertThatThrownBy(() -> tasks.result("run_1", differentAtt, hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(409);
                    assertThat(ex.getMessage()).isEqualTo("RUN_RESULT_CONFLICT");
                });
        verifyNoInteractions(storage);
        verifyNoInteractions(txManager);
    }

    @Test
    void concurrentCompletionIsDeduplicatedInsideShortTxAndRecoversFromAlreadyBoundDuringStage() throws Exception {
        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview",
                                "attachments", List.of(fields("attachmentId", "att_race", "role", "FULL_TEXT"))))));
        String expectedCanonical = outbox.encode(fields("kind", "MIXED", "body", fields(
                "text", "Preview",
                "attachments", List.of(fields("attachmentId", "att_race", "role", "FULL_TEXT")))));
        String expectedDigest = hash("COMPLETED\n" + expectedCanonical);

        // Case 1: Step 1 sees RUNNING, stages outside tx, then Step 3 FOR UPDATE sees COMPLETED with same digest -> 200, no duplicate bind/message!
        var running = taskRow("RUNNING", 2, null, null, null);
        var completed = taskRow("COMPLETED", 3, "m_winner", BigInteger.valueOf(11), expectedDigest);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(running));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1")).thenReturn(List.of(completed));
        var attRow = pendingAttachmentRow("att_race", "reply.md", "text/markdown", 100L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_race")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_race")).thenReturn(new ObjectStoragePort.ObjectStat(100L, "text/markdown"));

        var deduped = tasks.result("run_1", input, hostReq);
        assertThat(deduped.get("replyMessageId")).isEqualTo("m_winner");
        verify(window, never()).stage(anyString(), any(), anyMap(), any(), anyBoolean());
        verify(db, never()).update(contains("SET state='BOUND'"), any(Object[].class));

        // Case 2: Step 1 sees RUNNING, concurrent winner binds att_race before Step 2 reads attachment ->
        // verifyAndStage throws 409 ATTACHMENT_ALREADY_BOUND -> re-read bot_task sees COMPLETED with same digest -> 200!
        reset(storage, txManager);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(completed));
        var boundRow = pendingAttachmentRow("att_race", "reply.md", "text/markdown", 100L);
        boundRow.put("state", "BOUND");
        boundRow.put("expires_at", Timestamp.from(now.plusSeconds(3600)));
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_race")).thenReturn(List.of(boundRow));

        var recovered = tasks.result("run_1", input, hostReq);
        assertThat(recovered.get("replyMessageId")).isEqualTo("m_winner");
        verifyNoInteractions(storage);
        verifyNoInteractions(txManager);
    }

    @Test
    void permissionDenialCommitsRejectedPermissionWithoutRollbackAndThrows404RunNotFound() {
        var running = taskRow("RUNNING", 2, null, null, null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(running));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1")).thenReturn(List.of(running));
        when(db.queryForList("SELECT * FROM bot_task WHERE delivery_id=?", "del_1")).thenReturn(List.of(running));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(false);

        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview",
                                "attachments", List.of(fields("attachmentId", "att_denied", "role", "FULL_TEXT"))))));

        assertThatThrownBy(() -> tasks.result("run_1", input, hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("RUN_NOT_FOUND");
                });

        // Must NOT call verifyAndStage, MUST commit REJECTED_PERMISSION (never rollback), MUST NOT publish reply.
        verifyNoInteractions(storage);
        verify(db).update(contains("SET state='REJECTED_PERMISSION'"), eq("del_1"));
        verify(txManager).commit(any(TransactionStatus.class));
        verify(txManager, never()).rollback(any(TransactionStatus.class));
        verifyNoInteractions(window);
    }

    @Test
    void permissionRestoredBetweenStep2AndStep3Throws503AttachmentUnavailableWithoutPublishing() {
        var running = taskRow("RUNNING", 2, null, null, null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(running));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1")).thenReturn(List.of(running));
        // Step 2 canExecute(base) returns false (skips verifyAndStage), then Step 3 canExecute(task) recovers to true.
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM room_member p"), eq(Boolean.class), any(Object[].class)))
                .thenReturn(false, true);

        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "Preview that must not drop attachments",
                                "attachments", List.of(fields("attachmentId", "att_unstaged", "role", "FULL_TEXT"))))));

        assertThatThrownBy(() -> tasks.result("run_1", input, hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(503);
                    assertThat(ex.getMessage()).isEqualTo("ATTACHMENT_UNAVAILABLE");
                });

        verifyNoInteractions(storage);
        verifyNoInteractions(window);
        verify(db, never()).update(contains("UPDATE bot_task"), any(Object[].class));
        verify(txManager).rollback(any(TransactionStatus.class));
    }

    @Test
    void mixedAttachmentWithExplicitNullRoleIsAcceptedAndOmitsRoleInProjection() throws Exception {
        var running = taskRow("RUNNING", 2, null, null, null);
        var done = taskRow("COMPLETED", 3, "m_null_role", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));

        var attRow = pendingAttachmentRow("att_null_role", "notes.txt", "text/plain", 42L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_null_role")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_null_role")).thenReturn(new ObjectStoragePort.ObjectStat(42L, "text/plain"));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_null_role"))).thenReturn(List.of(attRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var input = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "text", "with explicit null role",
                                "attachments", List.of(fields("attachmentId", "att_null_role", "role", null))))));

        var outcome = tasks.result("run_1", input, hostReq);
        assertThat(outcome.get("state")).isEqualTo("COMPLETED");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), msgCaptor.capture(), eq("run_1"), eq(false));
        JsonNode published = json.valueToTree(msgCaptor.getValue());
        assertThat(published.path("kind").asText()).isEqualTo("MIXED");
        assertThat(published.at("/body/attachments/0/attachmentId").asText()).isEqualTo("att_null_role");
        assertThat(published.at("/body/attachments/0").has("role")).isFalse();
    }

    @Test
    void validatesMixedAttachmentCountRolesFullTextMustBeFileAndAcceptsFiveAttachments() throws Exception {
        var running = taskRow("RUNNING", 2, null, null, null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1")).thenReturn(List.of(running));

        // 1. 0 attachments -> 400
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "text", "hi", "attachments", List.of()))));

        // 2. 6 attachments -> 400
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "attachments", List.of(
                        fields("attachmentId", "att_1"), fields("attachmentId", "att_2"),
                        fields("attachmentId", "att_3"), fields("attachmentId", "att_4"),
                        fields("attachmentId", "att_5"), fields("attachmentId", "att_6"))))));

        // 3. Duplicate attachmentId -> 400
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "attachments", List.of(fields("attachmentId", "att_1"), fields("attachmentId", "att_1"))))));

        // 4. Unknown role -> 400
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "attachments", List.of(fields("attachmentId", "att_1", "role", "PREVIEW"))))));

        // 5. Two FULL_TEXT roles -> 400
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "attachments", List.of(
                        fields("attachmentId", "att_1", "role", "FULL_TEXT"),
                        fields("attachmentId", "att_2", "role", "FULL_TEXT"))))));

        // 6. FULL_TEXT whose magic bytes sniff as real PNG IMAGE -> 400 BEFORE copyObject!
        byte[] realPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_png"))
                .thenReturn(List.of(pendingAttachmentRow("att_png", "fake.md", "image/png", 12L)));
        when(storage.statObject(STAGING, "att_png")).thenReturn(new ObjectStoragePort.ObjectStat(12L, "image/png"));
        when(storage.getRange(STAGING, "att_png", 0L, 12L)).thenReturn(new ByteArrayInputStream(realPng));
        assertInvalidResult(fields("state", "COMPLETED", "result", fields("kind", "MIXED", "body", fields(
                "text", "preview",
                "attachments", List.of(fields("attachmentId", "att_png", "role", "FULL_TEXT"))))));
        verify(storage, never()).copyObject(any(), any(), any(), any());
        verifyNoInteractions(txManager);

        // 6b. Spoofed image/png containing plain markdown bytes -> magic sniff downgrades to FILE -> FULL_TEXT accepted!
        byte[] markdownBytes = "# Hello World\n".getBytes(StandardCharsets.UTF_8);
        var doneDowngraded = taskRow("COMPLETED", 3, "m_down", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(doneDowngraded));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));
        var spoofedRow = pendingAttachmentRow("att_spoof_md", "reply.md", "image/png", markdownBytes.length);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_spoof_md")).thenReturn(List.of(spoofedRow));
        when(storage.statObject(STAGING, "att_spoof_md"))
                .thenReturn(new ObjectStoragePort.ObjectStat(markdownBytes.length, "image/png"));
        when(storage.getRange(STAGING, "att_spoof_md", 0L, 12L))
                .thenReturn(new ByteArrayInputStream(Arrays.copyOf(markdownBytes, 12)));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_spoof_md"))).thenReturn(List.of(spoofedRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var downgradedOutcome = tasks.result("run_1", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "MIXED", "body", fields(
                        "text", "preview",
                        "attachments", List.of(fields("attachmentId", "att_spoof_md", "role", "FULL_TEXT")))))), hostReq);
        assertThat(downgradedOutcome.get("state")).isEqualTo("COMPLETED");
        reset(window);

        // 7. 5 attachments (1 FULL_TEXT FILE + 1 real PNG IMAGE without role + 3 plain FILEs without role) -> 200!
        var done = taskRow("COMPLETED", 3, "m_5", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));

        List<Map<String, Object>> fiveRows = List.of(
                pendingAttachmentRow("att_1", "reply.md", "text/markdown", 100L),
                pendingAttachmentRow("att_2", "chart.png", "image/png", 12L),
                pendingAttachmentRow("att_3", "a.txt", "text/plain", 10L),
                pendingAttachmentRow("att_4", "b.txt", "text/plain", 10L),
                pendingAttachmentRow("att_5", "c.txt", "text/plain", 10L));
        for (var row : fiveRows) {
            String id = (String) row.get("id");
            long size = ((Number) row.get("byte_size")).longValue();
            String ct = (String) row.get("content_type");
            when(db.queryForList("SELECT * FROM attachment WHERE id=?", id)).thenReturn(List.of(row));
            when(storage.statObject(STAGING, id)).thenReturn(new ObjectStoragePort.ObjectStat(size, ct));
        }
        when(storage.getRange(STAGING, "att_2", 0L, 12L)).thenReturn(new ByteArrayInputStream(realPng));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_1"), eq("att_2"), eq("att_3"), eq("att_4"), eq("att_5")))
                .thenReturn(fiveRows);
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var fiveInput = json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields(
                        "kind", "MIXED",
                        "body", fields(
                                "attachments", List.of(
                                        fields("attachmentId", "att_1", "role", "FULL_TEXT"),
                                        fields("attachmentId", "att_2"),
                                        fields("attachmentId", "att_3"),
                                        fields("attachmentId", "att_4"),
                                        fields("attachmentId", "att_5"))))));
        var fiveOutcome = tasks.result("run_1", fiveInput, hostReq);
        assertThat(fiveOutcome.get("state")).isEqualTo("COMPLETED");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> msgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(window).stage(eq("r_1"), eq(BigInteger.valueOf(11)), msgCaptor.capture(), eq("run_1"), eq(false));
        JsonNode fiveMsg = json.valueToTree(msgCaptor.getValue());
        assertThat(fiveMsg.path("kind").asText()).isEqualTo("MIXED");
        assertThat(fiveMsg.at("/body/attachments").size()).isEqualTo(5);
        assertThat(fiveMsg.at("/body/attachments/0/role").asText()).isEqualTo("FULL_TEXT");
        assertThat(fiveMsg.at("/body/attachments/1/kind").asText()).isEqualTo("IMAGE");
        assertThat(fiveMsg.at("/body/attachments/1").has("role")).isFalse();
        assertThat(fiveMsg.at("/body/attachments/2").has("role")).isFalse();
    }

    @Test
    void enforcesStatic262144Utf8HardCapRegardlessOfHotLoweredInlineThreshold() throws Exception {
        // Even if system_config bot.reply.inline_max_bytes is hot-lowered to 256, BotTasks.finish() does NOT consult it;
        // both TEXT and MIXED.text enforce ONLY the 262_144 UTF-8 byte static hard cap (eliminating in-flight 400 race).
        String exact262144 = "a".repeat(262_144);
        String over262144 = exact262144 + "a";
        // 3-byte CJK char * 87381 = 262_143 bytes + 'a' = exact 262_144 bytes; +1 byte -> 262_145 bytes.
        String exactMultiByte = "中".repeat(87_381) + "a";
        assertThat(exactMultiByte.getBytes(StandardCharsets.UTF_8).length).isEqualTo(262_144);

        var running = taskRow("RUNNING", 2, null, null, null);
        var done = taskRow("COMPLETED", 3, "m_big", BigInteger.valueOf(11), null);
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=? FOR UPDATE", "run_1"))
                .thenReturn(List.of(running));

        // 1. TEXT at exact 262_144 UTF-8 bytes succeeds.
        var okText = tasks.result("run_1", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", exactMultiByte)))), hostReq);
        assertThat(okText.get("state")).isEqualTo("COMPLETED");

        // 2. TEXT at 262_145 UTF-8 bytes fails with 400 INVALID_ARGUMENT.
        assertInvalidResult(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", over262144))));
        assertInvalidResult(fields(
                "state", "COMPLETED",
                "result", fields("kind", "TEXT", "body", fields("text", exactMultiByte + "b"))));

        // 3. MIXED.text at exact 262_144 UTF-8 bytes succeeds.
        when(db.queryForList("SELECT * FROM bot_task WHERE run_id=?", "run_1"))
                .thenReturn(List.of(running), List.of(done));
        var attRow = pendingAttachmentRow("att_cap", "reply.md", "text/markdown", 10L);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_cap")).thenReturn(List.of(attRow));
        when(storage.statObject(STAGING, "att_cap")).thenReturn(new ObjectStoragePort.ObjectStat(10L, "text/markdown"));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_cap"))).thenReturn(List.of(attRow));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var okMixed = tasks.result("run_1", json.valueToTree(fields(
                "state", "COMPLETED",
                "result", fields("kind", "MIXED", "body", fields(
                        "text", exactMultiByte,
                        "attachments", List.of(fields("attachmentId", "att_cap", "role", "FULL_TEXT")))))), hostReq);
        assertThat(okMixed.get("state")).isEqualTo("COMPLETED");

        // 4. MIXED.text at 262_145 UTF-8 bytes fails with 400 INVALID_ARGUMENT.
        assertInvalidResult(fields(
                "state", "COMPLETED",
                "result", fields("kind", "MIXED", "body", fields(
                        "text", exactMultiByte + "b",
                        "attachments", List.of(fields("attachmentId", "att_cap", "role", "FULL_TEXT"))))));
    }

    private void verifyArchiveAndBroadcast(JsonNode publishedMsg, String expectedKind,
                                           String expectedRole, boolean expectMixedArray) throws Exception {
        JsonNode mqEvent = json.valueToTree(fields(
                "eventId", "ev_bot_1",
                "roomId", "r_1",
                "sourceRunId", "run_1",
                "hasTasks", false,
                "deliverUntil", System.currentTimeMillis() + 60_000,
                "message", publishedMsg));

        // 1. Archive persistence path (MessageArchiveConsumer.parseEvent)
        var archive = new MessageArchiveConsumer(db, txManager, outbox, null, "events", "archive", 30_000, 500, "core-1");
        var record = archive.parseEvent(mqEvent);
        assertThat(record).isNotNull();
        assertThat(record.kind()).isEqualTo(expectedKind);
        JsonNode archivedBody = json.readTree(record.bodyJson());
        if (expectMixedArray) {
            assertThat(archivedBody.at("/attachments/0/role").asText()).isEqualTo(expectedRole);
        } else {
            assertThat(archivedBody.path("role").asText()).isEqualTo(expectedRole);
        }

        // 2. Broadcast path (OutboxRelayJob.consume)
        var broadcastRoutes = mock(RealtimeRouter.class);
        var broadcastMembers = mock(RoomMembersCache.class);
        when(broadcastMembers.activeHumans("r_1")).thenReturn(List.of(
                new RoomMembersCache.Member("u_1", "1", BigInteger.ZERO)));
        when(broadcastRoutes.onlineBatch(anyCollection())).thenReturn(Map.of(
                "u_1", Map.of("ce_1", json.valueToTree(fields("sessionId", "s_1", "podUid", "gw-1")))));
        var relay = new OutboxRelayJob(db, broadcastRoutes, outbox, broadcastMembers,
                "namesrv:9876", "events", "ws", "core-1");
        relay.consume("chat.message.committed", mqEvent);

        var payloadCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(broadcastRoutes).deliverToRoutes(eq("ev_bot_1"), eq("u_1"), anyMap(), isNull(), eq("chat.message"),
                payloadCaptor.capture(), anyMap());
        JsonNode broadcastMsg = payloadCaptor.getValue().path("message");
        assertThat(broadcastMsg.path("kind").asText()).isEqualTo(expectedKind);
        if (expectMixedArray) {
            assertThat(broadcastMsg.at("/body/attachments/0/role").asText()).isEqualTo(expectedRole);
        } else {
            assertThat(broadcastMsg.at("/body/role").asText()).isEqualTo(expectedRole);
        }
    }

    private void assertInvalidResult(Map<String, Object> payload) {
        assertThatThrownBy(() -> tasks.result("run_1", json.valueToTree(payload), hostReq))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
    }

    private Map<String, Object> taskRow(String state, int version, String replyId, BigInteger replySeq, String digest) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("delivery_id", "del_1");
        row.put("run_id", "run_1");
        row.put("host_id", "h_1");
        row.put("room_id", "r_1");
        row.put("message_id", "m_trigger");
        row.put("message_seq", BigInteger.TEN);
        row.put("trigger_user_id", "u_1");
        row.put("trigger_member_epoch", BigInteger.ONE);
        row.put("target_bot_id", "bot_1");
        row.put("target_member_epoch", BigInteger.TWO);
        row.put("state", state);
        row.put("state_version", version);
        row.put("reply_message_id", replyId);
        row.put("reply_seq", replySeq);
        row.put("result_digest", digest);
        row.put("failure_code", null);
        row.put("failure_summary", null);
        return row;
    }

    private Map<String, Object> pendingAttachmentRow(String id, String fileName, String contentType, long byteSize) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("room_id", "r_1");
        row.put("uploader_id", "bot_1");
        row.put("uploader_member_epoch", BigInteger.TWO);
        row.put("file_name", fileName);
        row.put("content_type", contentType);
        row.put("byte_size", byteSize);
        row.put("state", "PENDING");
        row.put("upload_by", Timestamp.from(now.plusSeconds(300)));
        row.put("uploaded_at", null);
        row.put("expires_at", null);
        return row;
    }
}
