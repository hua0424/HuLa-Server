package io.huaaichat.v2.api;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class M2BoundaryTest {
    private static final String NOTICE = "n_00000000-0000-4000-8000-000000000540";

    @Test
    void notificationCursorRoundTripsMillisecondsAndIsRecipientScoped() {
        String time = "2026-01-04T11:59:59.999Z";
        String cursor = NotificationsController.Cursor.encode("u_alice", time, NOTICE);
        var decoded = NotificationsController.Cursor.decode(cursor, "u_alice");
        assertThat(decoded.time().toInstant()).isEqualTo(Instant.parse(time));
        assertThat(decoded.id()).isEqualTo(NOTICE);
        assertThatThrownBy(() -> NotificationsController.Cursor.decode(cursor, "u_bob"))
                .hasMessage("INVALID_ARGUMENT");
        assertThatThrownBy(() -> NotificationsController.Cursor.decode(cursor + "=", "u_alice"))
                .hasMessage("INVALID_ARGUMENT");
    }

    @Test
    void aValidZeroSuffixIsUnsatisfiableAndInvalidOrMultipleRangesAreIgnored() {
        assertThat(AttachmentsController.Range.parse("bytes=-0", 100).length()).isZero();
        assertThat(AttachmentsController.Range.parse("bytes=100-", 100).length()).isZero();
        assertThat(AttachmentsController.Range.parse("bytes=999999999999999999999-", 100).length()).isZero();
        assertThat(AttachmentsController.Range.parse("bytes=90-200", 100))
                .isEqualTo(new AttachmentsController.Range(90, 10));
        assertThat(AttachmentsController.Range.parse("bytes=-10", 100))
                .isEqualTo(new AttachmentsController.Range(90, 10));
        assertThat(AttachmentsController.Range.parse("bytes=2-1", 100)).isNull();
        assertThat(AttachmentsController.Range.parse("bytes=0-1,2-3", 100)).isNull();
    }

    @Test
    void attachmentEligibilityPrecedesExpiryWhichPrecedesBindingAndImageType() {
        var db = mock(JdbcTemplate.class);
        var expiry = Timestamp.from(Instant.parse("2026-01-04T12:00:00Z"));
        var before = Timestamp.from(expiry.toInstant().minusMillis(1));
        var row = new java.util.HashMap<String, Object>(Map.of("room_id", "r_1", "uploader_id", "u_1",
                "uploader_member_epoch", 1, "expires_at", expiry, "state", "BOUND",
                "content_type", "application/octet-stream"));
        when(db.queryForList("SELECT * FROM attachment WHERE id=? FOR UPDATE", "att_1")).thenReturn(List.of(row));

        assertThatThrownBy(() -> bind(db, "u_2", expiry)).hasMessage("ATTACHMENT_NOT_FOUND");
        assertThatThrownBy(() -> bind(db, "u_1", expiry)).hasMessage("ATTACHMENT_EXPIRED");
        assertThatThrownBy(() -> bind(db, "u_1", before)).hasMessage("ATTACHMENT_ALREADY_BOUND");
        row.put("state", "UPLOADED");
        assertThatThrownBy(() -> bind(db, "u_1", before)).hasMessage("INVALID_ARGUMENT");
        verify(db, never()).update(anyString(), any(), any(), any());
    }

    private static void bind(JdbcTemplate db, String actor, Timestamp now) {
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class)).thenReturn(now);
        AttachmentsController.bind(db, "att_1", "r_1", actor, BigInteger.ONE, "IMAGE", "m_1", BigInteger.ONE);
    }
}
