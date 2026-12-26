package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.attachment.ObjectStoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.huaaichat.api.ChatApi.fields;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostBotAttachmentPresignTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession humans;
    private ObjectStoragePort storage;
    private Hosts hosts;
    private BotTasks tasks;
    private AttachmentService attachmentService;
    private AttachmentsController controller;
    private MockHttpServletRequest request;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        humans = mock(HumanSession.class);
        storage = mock(ObjectStoragePort.class);
        hosts = mock(Hosts.class);
        tasks = mock(BotTasks.class);
        attachmentService = new AttachmentService(db, storage, "259200", 900, 90);
        controller = new AttachmentsController(db, humans, storage, attachmentService, new BotPolicy("DIRECT_ONLY"));
        ReflectionTestUtils.setField(controller, "hosts", hosts);
        ReflectionTestUtils.setField(controller, "tasks", tasks);

        request = new MockHttpServletRequest("POST", "/api/v2/host/bots/bot_1/rooms/r_1/attachments/presign");
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        now = Instant.parse("2026-12-26T08:00:00Z");
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(Timestamp.from(now));
    }

    @Test
    void hostPresignReusesExactFourFieldDtoPassesMemberEpochAndSkipsMuteAndUserBlock() throws Exception {
        when(db.queryForList(contains("SELECT bm.member_epoch"), eq("r_1"), eq("bot_1"), eq("h_1")))
                .thenReturn(List.of(Map.of("member_epoch", BigInteger.valueOf(3))));
        when(storage.presignPut(eq(STAGING), anyString(), eq(2048L), eq("text/markdown;charset=utf-8"), eq(Duration.ofSeconds(900))))
                .thenReturn("https://oss.example.com/aichat-v2/staging/att_md?sig=put");

        var resp = controller.hostPresign("bot_1", "r_1", json.valueToTree(fields(
                "fileName", "reply-8f3a1c2d.md",
                "contentType", "text/markdown; charset=utf-8",
                "byteSize", 2048)), request);

        assertThat(resp.getStatusCode().value()).isEqualTo(201);
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) resp.getBody();
        // Exact #624 human presign DTO: strictly 4 fields, NO uploadMethod, NO sha256.
        assertThat(body).containsOnlyKeys("attachmentId", "uploadUrl", "uploadHeaders", "uploadBy");
        assertThat((String) body.get("attachmentId")).startsWith("att_");
        assertThat(body.get("uploadUrl")).isEqualTo("https://oss.example.com/aichat-v2/staging/att_md?sig=put");
        assertThat(body.get("uploadBy")).isEqualTo("2026-12-26T08:15:00.000Z");
        @SuppressWarnings("unchecked")
        var headers = (Map<String, String>) body.get("uploadHeaders");
        assertThat(headers).containsEntry("Content-Type", "text/markdown;charset=utf-8");

        // Auth SQL checks host ownership, enabled/non-deleted bot, ACTIVE account, active room member, non-dissolved room;
        // MUST NOT check group all_muted, speak_muted_until, user_block, friendship, or share_policy.
        var authSqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).queryForList(authSqlCaptor.capture(), eq("r_1"), eq("bot_1"), eq("h_1"));
        assertThat(authSqlCaptor.getValue())
                .contains("FROM bot b")
                .contains("JOIN account a ON a.id = b.bot_id AND a.status = 'ACTIVE'")
                .contains("JOIN room r ON r.id = ? AND r.dissolved_at IS NULL")
                .contains("JOIN room_member bm ON bm.room_id = r.id AND bm.user_id = b.bot_id AND bm.active = 1")
                .contains("b.bot_id = ?")
                .contains("b.host_id = ?")
                .contains("b.enabled = 1")
                .contains("b.deleted_at IS NULL")
                .doesNotContain("all_muted")
                .doesNotContain("speak_muted_until")
                .doesNotContain("user_block")
                .doesNotContain("friendship")
                .doesNotContain("share_policy");

        // Insert passes botId as uploader_id, roomId, and member_epoch=3.
        var insertArgsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db).update(contains("INSERT INTO attachment"), insertArgsCaptor.capture());
        Object[] args = insertArgsCaptor.getValue();
        assertThat(args[2]).isEqualTo("r_1");
        assertThat(args[3]).isEqualTo("bot_1");
        assertThat(args[4]).isEqualTo(BigInteger.valueOf(3));
        assertThat(args[5]).isEqualTo("reply-8f3a1c2d.md");
        assertThat(args[7]).isEqualTo(2048L);
    }

    @Test
    void hostPresignRejectsUnauthorizedHostMissingOwnershipInactiveBotDissolvedRoomOrBadSize() {
        // 1. Invalid Host credentials -> 401 AUTH_EXPIRED.
        when(hosts.require(request)).thenThrow(ChatApi.problem(401, "AUTH_EXPIRED"));
        assertThatThrownBy(() -> controller.hostPresign("bot_1", "r_1", json.valueToTree(fields(
                "fileName", "a.md", "contentType", "text/markdown", "byteSize", 10)), request))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(401);
                    assertThat(ex.getMessage()).isEqualTo("AUTH_EXPIRED");
                });
        verifyNoInteractions(storage);

        // 2. Wrong host / disabled or deleted bot / inactive account / dissolved room / non-member -> 404 ROOM_FORBIDDEN.
        reset(hosts);
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_other", "h_other"));
        when(db.queryForList(contains("SELECT bm.member_epoch"), eq("r_1"), eq("bot_1"), eq("h_other")))
                .thenReturn(List.of());
        assertThatThrownBy(() -> controller.hostPresign("bot_1", "r_1", json.valueToTree(fields(
                "fileName", "a.md", "contentType", "text/markdown", "byteSize", 10)), request))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(404);
                    assertThat(ex.getMessage()).isEqualTo("ROOM_FORBIDDEN");
                });
        verifyNoInteractions(storage);

        // 3. Invalid byteSize (0 -> 400; > 50 MiB -> 413).
        when(hosts.require(request)).thenReturn(new Hosts.Session("hs_1", "h_1"));
        when(db.queryForList(contains("SELECT bm.member_epoch"), eq("r_1"), eq("bot_1"), eq("h_1")))
                .thenReturn(List.of(Map.of("member_epoch", BigInteger.ONE)));
        assertThatThrownBy(() -> controller.hostPresign("bot_1", "r_1", json.valueToTree(fields(
                "fileName", "empty.md", "contentType", "text/markdown", "byteSize", 0)), request))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(400);
                    assertThat(ex.getMessage()).isEqualTo("INVALID_ARGUMENT");
                });
        assertThatThrownBy(() -> controller.hostPresign("bot_1", "r_1", json.valueToTree(fields(
                "fileName", "huge.md", "contentType", "text/markdown", "byteSize", AttachmentService.MAX_BYTES + 1)), request))
                .isInstanceOfSatisfying(ChatApi.Problem.class, ex -> {
                    assertThat(ex.status).isEqualTo(413);
                    assertThat(ex.getMessage()).isEqualTo("ATTACHMENT_TOO_LARGE");
                });
        verifyNoInteractions(storage);
    }
}
