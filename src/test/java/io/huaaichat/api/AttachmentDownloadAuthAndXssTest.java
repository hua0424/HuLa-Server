package io.huaaichat.api;

import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AttachmentDownloadAuthAndXssTest {
    private JdbcTemplate db;
    private HumanSession sessions;
    private ObjectStoragePort storage;
    private AttachmentsController controller;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        sessions = mock(HumanSession.class);
        storage = mock(ObjectStoragePort.class);
        controller = new AttachmentsController(db, sessions, storage, "259200", new BotPolicy("ALL"));
        now = Instant.parse("2026-12-25T12:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
    }

    @Test
    void rejectsPendingUnboundPreJoinAndUnauthorizedWith404AndExpiredWith410() {
        var req = authRequest("GET", "u_1");
        // 1. PENDING row MUST return 404 (even for uploader).
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_pending"))
                .thenReturn(List.of(row("att_pending", "r_1", "PENDING", null, "a.png", "image/png", 10L, null)));
        assertProblem(404, "ATTACHMENT_NOT_FOUND", () -> controller.content("att_pending", req), req);

        // 2. Non-member / ROOM_FORBIDDEN -> 404 ATTACHMENT_NOT_FOUND.
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_bound"))
                .thenReturn(List.of(row("att_bound", "r_1", "BOUND", BigInteger.TEN, "a.png", "image/png", 10L, now.plusSeconds(600))));
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq("u_1"), eq("r_1"))).thenReturn(List.of());
        assertProblem(404, "ATTACHMENT_NOT_FOUND", () -> controller.content("att_bound", req), req);

        // 3. Under unified 7-day history (#645), non-expired BOUND attachment is accessible regardless of legacy join_after_seq.
        stubAccess("u_1", "r_1", 10L, false);
        var headReq = authRequest("HEAD", "u_1");
        assertThat(controller.content("att_bound", headReq).getStatusCode().value()).isEqualTo(200);

        // 4. DIRECT blocked -> 404 ATTACHMENT_NOT_FOUND.
        stubAccess("u_1", "r_1", 0L, true);
        assertProblem(404, "ATTACHMENT_NOT_FOUND", () -> controller.content("att_bound", req), req);

        // 5. Authorized member, expired (both BOUND and DELETED) -> 410 ATTACHMENT_EXPIRED.
        stubAccess("u_1", "r_1", 0L, false);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_exp_bound"))
                .thenReturn(List.of(row("att_exp_bound", "r_1", "BOUND", BigInteger.TEN, "old.pdf", "application/pdf", 10L, now.minusSeconds(1))));
        assertProblem(410, "ATTACHMENT_EXPIRED", () -> controller.content("att_exp_bound", req), req);

        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_exp_deleted"))
                .thenReturn(List.of(row("att_exp_deleted", "r_1", "DELETED", BigInteger.TEN, "old.pdf", "application/pdf", 10L, now.minusSeconds(1))));
        assertProblem(410, "ATTACHMENT_EXPIRED", () -> controller.content("att_exp_deleted", req), req);

        verifyNoInteractions(storage);
    }

    @Test
    void headReturns200DirectlyWithout302OrOssCall() {
        stubAccess("u_1", "r_1", 0L, false);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_html"))
                .thenReturn(List.of(row("att_html", "r_1", "BOUND", BigInteger.TWO, "page.html", "text/html", 2048L, now.plusSeconds(600))));

        var headReq = authRequest("HEAD", "u_1");
        var resp = controller.content("att_html", headReq);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
        assertThat(resp.getHeaders().getFirst("Location")).isNull();
        assertThat(resp.getHeaders().getContentLength()).isEqualTo(2048L);
        assertThat(resp.getHeaders().getFirst("Content-Type")).isEqualTo("application/octet-stream");
        verifyNoInteractions(storage);
    }

    @SuppressWarnings("unchecked")
    @Test
    void get302ForcesAttachmentAndOctetStreamForAllFilesAndAllowsInlineOnlyForSafeBitmaps() throws Exception {
        stubAccess("u_1", "r_1", 0L, false);
        when(storage.presignGet(eq(ATTACHMENTS), anyString(), eq(Duration.ofSeconds(90)), anyMap()))
                .thenReturn("https://oss.example.com/aichat-v2/attachments/signed");

        // 1. HTML file WITHOUT ?disposition=attachment -> STILL forced attachment + application/octet-stream!
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_xss"))
                .thenReturn(List.of(row("att_xss", "r_1", "BOUND", BigInteger.TWO, "报告 (1).html", "text/html", 512L, now.plusSeconds(600))));
        var htmlReq = authRequest("GET", "u_1");
        var htmlResp = controller.content("att_xss", htmlReq);
        assertThat(htmlResp.getStatusCode().value()).isEqualTo(302);
        assertThat(htmlResp.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
        assertThat(htmlResp.getHeaders().getFirst("Location")).isEqualTo("https://oss.example.com/aichat-v2/attachments/signed");

        var paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(storage).presignGet(eq(ATTACHMENTS), eq("att_xss"), eq(Duration.ofSeconds(90)), paramsCaptor.capture());
        Map<String, String> htmlParams = paramsCaptor.getValue();
        assertThat(htmlParams.get("response-content-type")).isEqualTo("application/octet-stream");
        assertThat(htmlParams.get("response-content-disposition"))
                .startsWith("attachment; filename*=UTF-8''")
                .contains("%20")
                .doesNotContain("+");

        // 2. SVG / downgraded fake image WITHOUT ?disposition=attachment -> STILL forced attachment + octet-stream!
        clearInvocations(storage);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_svg"))
                .thenReturn(List.of(row("att_svg", "r_1", "BOUND", BigInteger.TWO, "vector.svg", "image/svg+xml", 256L, now.plusSeconds(600))));
        controller.content("att_svg", authRequest("GET", "u_1"));
        verify(storage).presignGet(eq(ATTACHMENTS), eq("att_svg"), eq(Duration.ofSeconds(90)), paramsCaptor.capture());
        Map<String, String> svgParams = paramsCaptor.getValue();
        assertThat(svgParams.get("response-content-type")).isEqualTo("application/octet-stream");
        assertThat(svgParams.get("response-content-disposition")).isEqualTo("attachment; filename*=UTF-8''vector.svg");

        // 3. Safe bitmap (image/png) WITHOUT ?disposition=attachment -> inline preview (no attachment disposition).
        clearInvocations(storage);
        when(db.queryForList("SELECT * FROM attachment WHERE id=?", "att_png"))
                .thenReturn(List.of(row("att_png", "r_1", "BOUND", BigInteger.TWO, "photo.png", "image/png", 4096L, now.plusSeconds(600))));
        var inlineResp = controller.content("att_png", authRequest("GET", "u_1"));
        assertThat(inlineResp.getStatusCode().value()).isEqualTo(302);
        verify(storage).presignGet(eq(ATTACHMENTS), eq("att_png"), eq(Duration.ofSeconds(90)), paramsCaptor.capture());
        Map<String, String> inlineParams = paramsCaptor.getValue();
        assertThat(inlineParams.get("response-content-type")).isEqualTo("image/png");
        assertThat(inlineParams).doesNotContainKey("response-content-disposition");

        // 4. Safe bitmap WITH ?disposition=attachment -> forced attachment download!
        clearInvocations(storage);
        var dlReq = authRequest("GET", "u_1");
        dlReq.setParameter("disposition", "attachment");
        var dlResp = controller.content("att_png", dlReq);
        assertThat(dlResp.getStatusCode().value()).isEqualTo(302);
        verify(storage).presignGet(eq(ATTACHMENTS), eq("att_png"), eq(Duration.ofSeconds(90)), paramsCaptor.capture());
        Map<String, String> dlParams = paramsCaptor.getValue();
        assertThat(dlParams.get("response-content-disposition")).isEqualTo("attachment; filename*=UTF-8''photo.png");
    }

    private MockHttpServletRequest authRequest(String method, String userId) {
        var req = new MockHttpServletRequest(method, "/api/v2/attachments/att/content");
        req.setAttribute(RequestIdFilter.ATTRIBUTE, "req_dl");
        when(sessions.require(req)).thenReturn(new HumanSession.Session("s_1", userId, "H5", Instant.MAX, Map.of()));
        return req;
    }

    @SuppressWarnings("unchecked")
    private void stubAccess(String actor, String room, long joinAfter, boolean blocked) {
        when(db.query(contains("JOIN room_member m"), any(RowMapper.class), eq(actor), eq(room))).thenAnswer(call -> {
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getBoolean("blocked")).thenReturn(blocked);
            when(rs.getString("member_epoch")).thenReturn("1");
            when(rs.getString("join_after_seq")).thenReturn(Long.toString(joinAfter));
            when(rs.getString("read_seq")).thenReturn("0");
            when(rs.getString("last_seq")).thenReturn("100");
            when(rs.getString("membership_version")).thenReturn("1");
            return List.of(call.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
        });
    }

    private static Map<String, Object> row(String id, String roomId, String state, BigInteger seq,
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

    private static void assertProblem(int status, String code, Runnable action, MockHttpServletRequest req) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ChatApi.Problem.class)
                .satisfies(ex -> {
                    var p = (ChatApi.Problem) ex;
                    assertThat(p.status).isEqualTo(status);
                    assertThat(p.getMessage()).isEqualTo(code);
                    var err = new ChatErrors().chatError(p, req);
                    assertThat(err.getHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
                });
    }
}
