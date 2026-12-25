package io.huaaichat.api;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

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
    void attachmentEligibilityPrecedesExpiryWhichPrecedesAlreadyBoundState() {
        Instant expiry = Instant.parse("2026-01-04T12:00:00Z");
        Instant before = expiry.minusMillis(1);
        var row = new HashMap<String, Object>(Map.of(
                "room_id", "r_1",
                "uploader_id", "u_1",
                "uploader_member_epoch", 1,
                "expires_at", Timestamp.from(expiry),
                "state", "BOUND",
                "content_type", "application/octet-stream"));

        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_2", BigInteger.ONE, expiry))
                .hasMessage("ATTACHMENT_NOT_FOUND");
        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_2", "u_1", BigInteger.ONE, expiry))
                .hasMessage("ATTACHMENT_NOT_FOUND");
        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_1", BigInteger.TWO, expiry))
                .hasMessage("ATTACHMENT_NOT_FOUND");
        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_1", BigInteger.ONE, expiry))
                .hasMessage("ATTACHMENT_EXPIRED");
        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_1", BigInteger.ONE, before))
                .hasMessage("ATTACHMENT_ALREADY_BOUND");

        row.put("state", "PENDING");
        row.put("expires_at", null);
        row.put("upload_by", Timestamp.from(expiry));
        assertThatThrownBy(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_1", BigInteger.ONE, expiry))
                .hasMessage("ATTACHMENT_EXPIRED");
        assertThatCode(() -> AttachmentService.validateAttachmentRow(row, "r_1", "u_1", BigInteger.ONE, before))
                .doesNotThrowAnyException();
    }
}
