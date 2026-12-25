package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DirectOssAttachmentPipelineTest {
    private static final String CLIENT_ID = "22222222-3333-4444-8555-666666666666";
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession sessions;
    private ObjectStoragePort storage;
    private PlatformTransactionManager txManager;
    private MessageWindow window;
    private SendReceipts receipts;
    private RoomSequence roomSequence;
    private AttachmentService attachmentService;
    private AttachmentsController attachmentsController;
    private DirectRoomsController roomsController;
    private MockHttpServletRequest request;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        sessions = mock(HumanSession.class);
        storage = mock(ObjectStoragePort.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        window = mock(MessageWindow.class);
        receipts = mock(SendReceipts.class);
        roomSequence = mock(RoomSequence.class);
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "events");
        attachmentService = new AttachmentService(db, storage, "259200", 900, 90);
        var sender = new MessageSender(db, attachmentService, window, roomSequence);
        attachmentsController = new AttachmentsController(db, sessions, storage, attachmentService, new BotPolicy("ALL"));
        roomsController = new DirectRoomsController(db, sessions, outbox, txManager, window, receipts,
                new BotPolicy("ALL"), null, roomSequence, sender);
        request = new MockHttpServletRequest();
        when(sessions.require(request)).thenReturn(new HumanSession.Session("s_1", "u_1", "H5", Instant.MAX, Map.of()));
        now = Instant.parse("2026-12-25T10:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
    }

    @Test
    void presignValidatesSizeWritesPendingAndSignsStagingWithoutSha256() throws Exception {
        stubHumanGroupAccess("u_1", "r_1");
        when(storage.presignPut(eq(STAGING), anyString(), eq(1024L), eq("image/png"), eq(Duration.ofSeconds(900))))
                .thenReturn("https://oss.example.com/aichat-v2/staging/att_x?sig=put");

        var resp = attachmentsController.presign("r_1", json.valueToTree(fields(
                "fileName", "photo.png", "contentType", "image/png", "byteSize", 1024)), request);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);
        var body = json.valueToTree(resp.getBody());
        assertThat(body.path("attachmentId").asText()).startsWith("att_");
        assertThat(body.path("uploadUrl").asText()).isEqualTo("https://oss.example.com/aichat-v2/staging/att_x?sig=put");
        assertThat(body.at("/uploadHeaders/Content-Type").asText()).isEqualTo("image/png");
        assertThat(body.at("/uploadHeaders").has("x-amz-checksum-sha256")).isFalse();
        assertThat(body.path("uploadBy").asText()).isEqualTo("2026-12-25T10:15:00.000Z");
        assertThat(body.has("sha256")).isFalse();

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).update(sqlCaptor.capture(), any(Object[].class));
        assertThat(sqlCaptor.getValue())
                .contains("INSERT INTO attachment")
                .contains("'PENDING'")
                .contains("upload_by")
                .doesNotContain("sha256");

        // Boundary validation: 0 bytes -> 400; > 50 MiB -> 413
        assertThatThrownBy(() -> attachmentsController.presign("r_1", json.valueToTree(fields(
                "fileName", "empty.bin", "contentType", "application/octet-stream", "byteSize", 0)), request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> assertThat(((ChatApi.Problem) ex).status).isEqualTo(400));

        assertThatThrownBy(() -> attachmentsController.presign("r_1", json.valueToTree(fields(
                "fileName", "huge.bin", "contentType", "application/octet-stream", "byteSize", AttachmentService.MAX_BYTES + 1)), request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var p = (ChatApi.Problem) ex;
                    assertThat(p.status).isEqualTo(413);
                    assertThat(p.getMessage()).isEqualTo("ATTACHMENT_TOO_LARGE");
                });
    }

    @Test
    void verifyAndStageRejectsMissingOrSizeMismatchDowngradesSpoofedImageAndCopiesWithoutDeletingStaging() throws Exception {
        // 1. Missing staging object -> 400 INVALID_ARGUMENT
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_missing"))
                .thenReturn(List.of(pendingRow("att_missing", "r_1", "u_1", 1, "a.txt", "text/plain", 10L, now.plusSeconds(300))));
        when(storage.statObject(STAGING, "att_missing"))
                .thenThrow(new ObjectStoragePort.ObjectNotFoundException("missing"));
        assertThatThrownBy(() -> attachmentService.verifyAndStage(List.of("att_missing"), "r_1", "u_1", BigInteger.ONE))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        verify(storage, never()).copyObject(any(), any(), any(), any());

        // 2. Size mismatch -> 400 INVALID_ARGUMENT
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_wrong_size"))
                .thenReturn(List.of(pendingRow("att_wrong_size", "r_1", "u_1", 1, "a.txt", "text/plain", 100L, now.plusSeconds(300))));
        when(storage.statObject(STAGING, "att_wrong_size"))
                .thenReturn(new ObjectStoragePort.ObjectStat(99L, "text/plain"));
        assertThatThrownBy(() -> attachmentService.verifyAndStage(List.of("att_wrong_size"), "r_1", "u_1", BigInteger.ONE))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });

        // 3. Spoofed image (.png containing HTML) -> 12B magic sniff downgrades to application/octet-stream & FILE;
        //    Valid WebP -> stays image/webp & IMAGE; copyObject called for both, deleteObject NEVER called!
        byte[] fakePng = "<html><scrip".getBytes();
        byte[] realWebp = new byte[]{0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50};
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_fake"))
                .thenReturn(List.of(pendingRow("att_fake", "r_1", "u_1", 1, "xss.png", "image/png", 12L, now.plusSeconds(300))));
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_webp"))
                .thenReturn(List.of(pendingRow("att_webp", "r_1", "u_1", 1, "pic.webp", "image/webp", 12L, now.plusSeconds(300))));
        when(storage.statObject(STAGING, "att_fake")).thenReturn(new ObjectStoragePort.ObjectStat(12L, "image/png"));
        when(storage.statObject(STAGING, "att_webp")).thenReturn(new ObjectStoragePort.ObjectStat(12L, "image/webp"));
        when(storage.getRange(STAGING, "att_fake", 0L, 12L)).thenReturn(new ByteArrayInputStream(fakePng));
        when(storage.getRange(STAGING, "att_webp", 0L, 12L)).thenReturn(new ByteArrayInputStream(realWebp));

        var staged = attachmentService.verifyAndStage(List.of("att_fake", "att_webp"), "r_1", "u_1", BigInteger.ONE);
        assertThat(staged).hasSize(2);
        assertThat(staged.get(0).contentType()).isEqualTo("application/octet-stream");
        assertThat(staged.get(0).kind()).isEqualTo("FILE");
        assertThat(staged.get(1).contentType()).isEqualTo("image/webp");
        assertThat(staged.get(1).kind()).isEqualTo("IMAGE");

        verify(storage).copyObject(STAGING, "att_fake", ATTACHMENTS, "att_fake");
        verify(storage).copyObject(STAGING, "att_webp", ATTACHMENTS, "att_webp");
        verify(storage, never()).deleteObject(any(), any());
    }

    @Test
    void bindStagedLocksInLexicographicalIdOrderAndRejectsExpiredUploadByWith410() {
        // Request order is [att_z, att_a], lock query MUST order lexicographically [att_a, att_z] with ORDER BY id ASC FOR UPDATE.
        var staged = List.of(
                new AttachmentService.StagedAttachment("att_z", "z.pdf", "application/pdf", "FILE", 50L),
                new AttachmentService.StagedAttachment("att_a", "a.png", "image/png", "IMAGE", 60L));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_a"), eq("att_z")))
                .thenReturn(List.of(
                        pendingRow("att_a", "r_1", "u_1", 1, "a.png", "image/png", 60L, now.plusSeconds(100)),
                        pendingRow("att_z", "r_1", "u_1", 1, "z.pdf", "application/pdf", 50L, now.plusSeconds(100))));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var bound = attachmentService.bindStaged(staged, "r_1", "u_1", BigInteger.ONE,
                "m_1", BigInteger.TEN, Timestamp.from(now));
        // Output preserves original request order [att_z, att_a].
        assertThat(bound).extracting(MessageBody.AttachmentMeta::attachmentId).containsExactly("att_z", "att_a");
        assertThat(bound.get(0).expiresAt()).isEqualTo("2026-12-28T10:00:00.000Z");

        // Expired upload_by returns 410 ATTACHMENT_EXPIRED.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_expired"))
                .thenReturn(List.of(pendingRow("att_expired", "r_1", "u_1", 1, "old.txt", "text/plain", 10L, now.minusSeconds(1))));
        assertThatThrownBy(() -> attachmentService.verifyAndStage(List.of("att_expired"), "r_1", "u_1", BigInteger.ONE))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(410);
                    assertThat(ex.getMessage()).isEqualTo("ATTACHMENT_EXPIRED");
                });
    }

    @Test
    void sendReceiptsIdempotencyRunsBeforeAttachmentVerifyAndNeverMisreports409OnRetry() {
        stubHumanGroupAccess("u_1", "r_1");
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ONE);
        var committedReceipt = json.valueToTree(fields(
                "state", "COMMITTED", "messageId", "m_existing", "seq", "1", "committedAt", "2026-12-25T09:59:00.000Z"));
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString()))
                .thenReturn(new SendReceipts.Claim("k", null, "d", committedReceipt));
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of());

        var reqBody = json.valueToTree(fields(
                "clientMessageId", CLIENT_ID,
                "memberEpoch", "1",
                "body", fields("text", "with bound attachment", "attachmentIds", List.of("att_already_bound"))));

        // Even though att_already_bound is already BOUND in DB, SendReceipts hits first -> 200 replay, ZERO OSS calls, ZERO DB tx!
        var retryResp = roomsController.send("r_1", reqBody, request);
        assertThat(retryResp.getStatusCode().value()).isEqualTo(200);
        assertThat(json.valueToTree(retryResp.getBody()).at("/receipt/messageId").asText()).isEqualTo("m_existing");
        verifyNoInteractions(storage);
        verifyNoInteractions(txManager);
        verify(db, never()).queryForList(contains("FROM attachment"), any(Object[].class));
    }

    @Test
    void transactionalSendRegistersReceiptOnCommitBeforeWindowStage() throws Exception {
        stubHumanGroupAccess("u_1", "r_1");
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.ZERO);
        when(roomSequence.nextSeq("r_1")).thenReturn(BigInteger.ONE);
        var claim = new SendReceipts.Claim("k", "owner", "d", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());
        var row = pendingRow("att_1", "r_1", "u_1", 1, "doc.txt", "text/plain", 10L, now.plusSeconds(300));
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_1")).thenReturn(List.of(row));
        when(storage.statObject(STAGING, "att_1")).thenReturn(new ObjectStoragePort.ObjectStat(10L, "text/plain"));
        when(db.queryForList(contains("ORDER BY id ASC FOR UPDATE"), eq("att_1"))).thenReturn(List.of(row));
        when(db.update(contains("SET state='BOUND'"), any(Object[].class))).thenReturn(1);

        var reqBody = json.valueToTree(fields(
                "clientMessageId", CLIENT_ID,
                "memberEpoch", "1",
                "body", fields("attachmentIds", List.of("att_1"))));
        var resp = roomsController.send("r_1", reqBody, request);
        assertThat(resp.getStatusCode().value()).isEqualTo(201);

        // MF-2: receipts.onCommit MUST be registered BEFORE window.stage so receipt upgrades before MQ publish.
        var ordered = inOrder(receipts, window);
        ordered.verify(receipts).onCommit(eq(claim), eq("r_1"), eq("1"), anyString(), eq("1"), anyString());
        ordered.verify(window).stage(eq("r_1"), eq(BigInteger.ONE), anyMap(), isNull(), eq(false));
    }

    @Test
    void multiAttachmentSecondFailureInvalidReplyAndExpiredPendingPreventPermanentOrphans() throws Exception {
        // 1. Multi-attachment where 2nd fails statObject size check -> ZERO copyObject even for 1st valid attachment.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_ok"))
                .thenReturn(List.of(pendingRow("att_ok", "r_1", "u_1", 1, "ok.txt", "text/plain", 10L, now.plusSeconds(300))));
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_bad"))
                .thenReturn(List.of(pendingRow("att_bad", "r_1", "u_1", 1, "bad.txt", "text/plain", 20L, now.plusSeconds(300))));
        when(storage.statObject(STAGING, "att_ok")).thenReturn(new ObjectStoragePort.ObjectStat(10L, "text/plain"));
        when(storage.statObject(STAGING, "att_bad")).thenReturn(new ObjectStoragePort.ObjectStat(99L, "text/plain"));

        assertThatThrownBy(() -> attachmentService.verifyAndStage(List.of("att_ok", "att_bad"), "r_1", "u_1", BigInteger.ONE))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        verify(storage, never()).copyObject(any(), any(), any(), any());

        // 2. Invalid inReplyTo fails BEFORE stageAttachments -> ZERO statObject / copyObject calls.
        clearInvocations(storage);
        stubHumanGroupAccess("u_1", "r_1");
        when(roomSequence.effectiveLastSeq("r_1", BigInteger.ZERO)).thenReturn(BigInteger.TEN);
        var claim = new SendReceipts.Claim("k", "owner", "d", null);
        when(receipts.acquire(eq("u_1"), eq(CLIENT_ID), anyString())).thenReturn(claim);
        when(db.queryForList(contains("FROM bot_task WHERE trigger_user_id=?"), eq("u_1"), eq(CLIENT_ID)))
                .thenReturn(List.of());
        when(window.read(any(MessageWindow.Range.class))).thenReturn(List.of());
        when(db.queryForList(contains("FROM chat_message WHERE room_id=?"), eq(String.class),
                eq("r_1"), eq("m_missing"), eq(BigInteger.ZERO), eq(BigInteger.TEN))).thenReturn(List.of());

        var badReplyBody = json.valueToTree(fields(
                "clientMessageId", CLIENT_ID,
                "memberEpoch", "1",
                "inReplyTo", "m_missing",
                "body", fields("attachmentIds", List.of("att_ok"))));
        assertThatThrownBy(() -> roomsController.send("r_1", badReplyBody, request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    assertThat(((ChatApi.Problem) ex).status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        verifyNoInteractions(storage);
        verify(receipts).release(claim);

        // 3. AttachmentsController.registered() excludes expired PENDING rows so reclaimOrphan cleans orphan objects.
        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(db.queryForList(sqlCaptor.capture(), eq("attachments/att_expired_pending"))).thenReturn(List.of());
        attachmentsController.reclaimOrphan("att_expired_pending");
        assertThat(sqlCaptor.getValue())
                .contains("WHERE object_key=?")
                .contains("state IN ('UPLOADED','BOUND')")
                .contains("state='PENDING' AND upload_by>UTC_TIMESTAMP(3)");
        verify(storage).deleteObject(ATTACHMENTS, "att_expired_pending");
    }

    @SuppressWarnings("unchecked")
    private void stubHumanGroupAccess(String actor, String room) {
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(call -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("room_type")).thenReturn("GROUP");
            when(rs.getString("role")).thenReturn("MEMBER");
            when(rs.getBoolean("all_muted")).thenReturn(false);
            when(rs.getBoolean("blocked")).thenReturn(false);
            when(rs.getBoolean("bot_peer")).thenReturn(false);
            when(rs.getString("direct_peer")).thenReturn(null);
            when(rs.getString("last_seq")).thenReturn("0");
            when(rs.getString("membership_version")).thenReturn("1");
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn("0");
            when(rs.getString("read_seq")).thenReturn("0");
            return List.of(call.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }

    private static Map<String, Object> pendingRow(String id, String roomId, String uploaderId, int epoch,
                                                  String fileName, String contentType, long byteSize, Instant uploadBy) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("room_id", roomId);
        row.put("uploader_id", uploaderId);
        row.put("uploader_member_epoch", epoch);
        row.put("file_name", fileName);
        row.put("content_type", contentType);
        row.put("byte_size", byteSize);
        row.put("state", "PENDING");
        row.put("upload_by", Timestamp.from(uploadBy));
        row.put("uploaded_at", null);
        row.put("expires_at", null);
        return row;
    }
}
