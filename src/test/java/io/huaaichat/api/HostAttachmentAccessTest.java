package io.huaaichat.api;

import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostAttachmentAccessTest {
    private JdbcTemplate db;
    private HumanSession humans;
    private ObjectStoragePort storage;
    private Hosts hosts;
    private BotTasks tasks;
    private AttachmentsController controller;
    private MockHttpServletRequest request;
    private Map<String, Object> activeTask;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        humans = mock(HumanSession.class);
        storage = mock(ObjectStoragePort.class);
        hosts = mock(Hosts.class);
        tasks = mock(BotTasks.class);
        controller = new AttachmentsController(db, humans, storage, mock(PlatformTransactionManager.class),
                "259200", new BotPolicy("ALL"));
        ReflectionTestUtils.setField(controller, "hosts", hosts);
        ReflectionTestUtils.setField(controller, "tasks", tasks);

        request = new MockHttpServletRequest("GET", "/api/v2/host/deliveries/del_1/attachments/att_quoted/content");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "req_test_1");
        when(hosts.require(request)).thenReturn(new Hosts.Session("s_host", "h_1"));

        activeTask = new LinkedHashMap<>();
        activeTask.put("delivery_id", "del_1");
        activeTask.put("host_id", "h_1");
        activeTask.put("room_id", "r_group");
        activeTask.put("message_id", "m_100");
        activeTask.put("message_seq", BigInteger.valueOf(100));
        activeTask.put("target_bot_id", "bot_1");
        activeTask.put("target_member_epoch", BigInteger.TWO);
        when(tasks.findDelivery("del_1")).thenReturn(activeTask);
        when(tasks.canReadInput(activeTask)).thenReturn(true);
    }

    @Test
    void allowsBoundRoomAttachmentWithinVisibleRangeWithoutChatMessageArchive() throws Exception {
        byte[] content = "png-bytes".getBytes(StandardCharsets.UTF_8);
        when(storage.getObject(ATTACHMENTS, "att_quoted")).thenReturn(new ByteArrayInputStream(content));

        Instant now = Instant.parse("2026-12-25T02:00:00Z");
        Map<String, Object> attRow = attachmentRow("att_quoted", "design.png", "image/png",
                content.length, Timestamp.from(now.plusSeconds(3600)));
        when(db.queryForList(contains("FROM attachment a"), any(Object[].class))).thenReturn(List.of(attRow));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));

        var response = controller.hostContent("del_1", "att_quoted", request);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
        assertThat(response.getHeaders().getContentLength()).isEqualTo(content.length);

        var out = new ByteArrayOutputStream();
        response.getBody().writeTo(out);
        assertThat(out.toByteArray()).isEqualTo(content);

        // Verify SQL joins room_member with active=1, member_epoch, state='BOUND', join_after_seq < seq <= task.message_seq
        // and does NOT touch chat_message or user_block.
        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        var argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db).queryForList(sqlCaptor.capture(), argsCaptor.capture());
        assertThat(sqlCaptor.getValue())
                .contains("JOIN room_member bm")
                .contains("bm.active = 1")
                .contains("bm.member_epoch = ?")
                .contains("a.state = 'BOUND'")
                .contains("a.message_seq IS NOT NULL")
                .contains("a.message_seq > bm.join_after_seq")
                .contains("a.message_seq <= ?")
                .doesNotContain("chat_message")
                .doesNotContain("user_block");
        assertThat(argsCaptor.getValue()).containsExactly(
                "bot_1", BigInteger.TWO, "att_quoted", "r_group", BigInteger.valueOf(100));
    }

    @Test
    void returns404AttachmentNotFoundWhenOutOfRangeUnboundCrossRoomStaleEpochOrWrongHost() {
        // 1. SQL returns empty (covers cross-room, seq <= join_after_seq, seq > task.message_seq, state='UPLOADED', stale epoch).
        when(db.queryForList(contains("FROM attachment a"), any(Object[].class))).thenReturn(List.of());
        assertThatThrownBy(() -> controller.hostContent("del_1", "att_other", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(404);
                    assertThat(problem.getMessage()).isEqualTo("ATTACHMENT_NOT_FOUND");
                    var errResp = new ChatErrors().chatError(problem, request);
                    assertThat(errResp.getStatusCode().value()).isEqualTo(404);
                    assertThat(errResp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
                    assertThat(errResp.getBody().requestId()).isEqualTo("req_test_1");
                    assertThat(errResp.getBody().error().code()).isEqualTo("ATTACHMENT_NOT_FOUND");
                    assertThat(errResp.getBody().error().message()).isEqualTo("ATTACHMENT_NOT_FOUND");
                });

        // 2. Wrong host rejected before querying attachment.
        when(hosts.require(request)).thenReturn(new Hosts.Session("s_other", "h_other"));
        assertThatThrownBy(() -> controller.hostContent("del_1", "att_quoted", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(404);
                    assertThat(problem.getMessage()).isEqualTo("ATTACHMENT_NOT_FOUND");
                });

        // 3. Task not readable rejected with 404 ATTACHMENT_NOT_FOUND.
        when(hosts.require(request)).thenReturn(new Hosts.Session("s_host", "h_1"));
        when(tasks.canReadInput(activeTask)).thenReturn(false);
        assertThatThrownBy(() -> controller.hostContent("del_1", "att_quoted", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(404);
                    assertThat(problem.getMessage()).isEqualTo("ATTACHMENT_NOT_FOUND");
                });
    }

    @Test
    void returns410AttachmentExpiredWhenVisibleAttachmentPassed72hTtl() {
        Instant now = Instant.parse("2026-12-28T03:00:00Z");
        Map<String, Object> expiredRow = attachmentRow("att_old", "old.pdf", "application/pdf",
                1024, Timestamp.from(now.minusSeconds(1)));
        when(db.queryForList(contains("FROM attachment a"), any(Object[].class))).thenReturn(List.of(expiredRow));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));

        assertThatThrownBy(() -> controller.hostContent("del_1", "att_old", request))
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var problem = (ChatApi.Problem) ex;
                    assertThat(problem.status).isEqualTo(410);
                    assertThat(problem.getMessage()).isEqualTo("ATTACHMENT_EXPIRED");
                    var errResp = new ChatErrors().chatError(problem, request);
                    assertThat(errResp.getStatusCode().value()).isEqualTo(410);
                    assertThat(errResp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
                    assertThat(errResp.getBody().requestId()).isEqualTo("req_test_1");
                    assertThat(errResp.getBody().error().code()).isEqualTo("ATTACHMENT_EXPIRED");
                    assertThat(errResp.getBody().error().message()).isEqualTo("ATTACHMENT_EXPIRED");
                });
    }

    private static Map<String, Object> attachmentRow(String id, String fileName, String contentType,
                                                     long byteSize, Timestamp expiresAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("file_name", fileName);
        row.put("content_type", contentType);
        row.put("byte_size", byteSize);
        row.put("sha256", "0".repeat(64));
        row.put("expires_at", expiresAt);
        return row;
    }
}
