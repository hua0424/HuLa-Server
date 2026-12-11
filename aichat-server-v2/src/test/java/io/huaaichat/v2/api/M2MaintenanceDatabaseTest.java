package io.huaaichat.v2.api;

import io.huaaichat.v2.attachment.ObjectStoragePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static io.huaaichat.v2.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
class M2MaintenanceDatabaseTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            System.getenv("V2_M2_DISPOSABLE_JDBC_URL"), System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
            System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD")));
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private final AttachmentsController attachments = mock(AttachmentsController.class);
    private final ChatMaintenance maintenance = new ChatMaintenance(db, storage, attachments);

    @Test
    void exactDatabaseBoundariesAndRetriedCleanup() throws IOException {
        String batch = UUID.randomUUID().toString();
        String actor = "u_" + batch;
        String room = "r_" + batch;
        String old = "att_" + batch;
        String terminal = "ri_" + batch;
        String notice = "n_" + batch;
        String pending = "ri_p_" + batch;
        String pendingNotice = "n_p_" + batch;
        String contact = "cr_" + batch;
        String contactNotice = "n_c_" + batch;
        String unrelatedInviteNotice = "n_ui_" + batch;
        String unrelatedContactNotice = "n_uc_" + batch;
        Timestamp now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        Timestamp trimAt = Timestamp.from(now.toInstant().minus(30, ChronoUnit.MINUTES));
        Timestamp terminalAt = Timestamp.from(now.toInstant().minus(30, ChronoUnit.DAYS));
        db.update("""
                INSERT INTO room(id,room_type,name,owner_id,last_seq,created_at,updated_at)
                VALUES (?,'GROUP','m2-time-fixture',?,211,?,?)
                """, room, actor, now, now);
        try {
            List<Integer> seqs = java.util.stream.IntStream.rangeClosed(1, 211).boxed().toList();
            db.batchUpdate("""
                    INSERT INTO chat_message(id,room_id,seq,sender_id,sender_type,kind,body_json,committed_at)
                    VALUES (?,?,?,?,'HUMAN','TEXT','{"text":"sample"}',?)
                    """, seqs, 100, (statement, seq) -> {
                statement.setString(1, "m_" + batch + "_" + seq);
                statement.setString(2, room);
                statement.setInt(3, seq);
                statement.setString(4, actor);
                statement.setTimestamp(5, seq == 201 ? trimAt : Timestamp.from(trimAt.toInstant().minusMillis(1)));
            });
            db.update("""
                    INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,
                      content_type,byte_size,sha256,state,uploaded_at,expires_at,created_at,updated_at)
                    VALUES (?,?,?,?,1,'sample.bin','application/octet-stream',1,REPEAT('0',64),'UPLOADED',?,?,?,?)
                    """, old, ATTACHMENTS.key(old), room, actor, Timestamp.from(now.toInstant().minus(72, ChronoUnit.HOURS)),
                    now, now, now);
            db.update("""
                    INSERT INTO room_invite(id,room_id,inviter_id,invitee_id,status,decided_at,created_at,updated_at)
                    VALUES (?,?,?,?,'DECLINED',?,?,?),(?,?,?,?,'PENDING',NULL,?,?)
                    """, terminal, room, actor, "u_target", terminalAt, terminalAt, now,
                    pending, room, actor, "u_target", terminalAt, now);
            db.update("""
                    INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,room_id,status,seen_at,created_at,updated_at)
                    VALUES (?,?,'ROOM_INVITE',?,?,?,'DECLINED',?,?,?),(?,?,'ROOM_INVITE',?,?,?,'PENDING',?,?,?)
                    """, notice, "u_target", terminal, actor, room, now, terminalAt, now,
                    pendingNotice, "u_target", pending, actor, room, now, terminalAt, now);

            db.update("""
                    INSERT INTO contact_request(id,requester_id,target_id,pair_low_id,pair_high_id,
                      status,decided_at,created_at,updated_at)
                    VALUES (?,?,?,?,?,'DECLINED',?,?,?)
                    """, contact, actor, "u_target", actor, "u_target", terminalAt, terminalAt, now);
            db.update("""
                    INSERT INTO notification(id,recipient_id,kind,subject_id,actor_id,status,seen_at,created_at,updated_at)
                    VALUES (?,?,'CONTACT_REQUEST',?,?,'DECLINED',?,?,?),
                           (?,?,'CONTACT_REQUEST',?,?,'DECLINED',?,?,?),
                           (?,?,'ROOM_INVITE',?,?,'DECLINED',?,?,?)
                    """, contactNotice, "u_target", contact, actor, now, terminalAt, now,
                    unrelatedContactNotice, "u_other", contact, actor, now, terminalAt, now,
                    unrelatedInviteNotice, "u_other", terminal, actor, now, terminalAt, now);

            maintenance.trim(now);
            assertThat(db.queryForList("SELECT seq FROM chat_message WHERE room_id=? ORDER BY seq", Integer.class, room))
                    .containsExactlyElementsOf(seqs.subList(200, 211));
            maintenance.trim(Timestamp.from(now.toInstant().plusMillis(1)));
            assertThat(db.queryForList("SELECT seq FROM chat_message WHERE room_id=? ORDER BY seq", Integer.class, room))
                    .containsExactlyElementsOf(seqs.subList(201, 211));

            when(storage.listAttachments(anyString(), eq(200))).thenReturn(List.of());
            maintenance.cleanupAttachments(now);
            assertThat(state(old)).isEqualTo("UPLOADED");
            verify(storage, never()).deleteObject(ATTACHMENTS, old);
            doThrow(new IOException("transient mock")).doNothing().when(storage).deleteObject(ATTACHMENTS, old);
            var after = Timestamp.from(now.toInstant().plusMillis(1));
            maintenance.cleanupAttachments(after);
            assertThat(state(old)).isEqualTo("UPLOADED");
            maintenance.cleanupAttachments(after);
            assertThat(state(old)).isEqualTo("DELETED");
            maintenance.cleanupAttachments(after);
            verify(storage, times(2)).deleteObject(ATTACHMENTS, old);

            maintenance.clean(Timestamp.from(now.toInstant().minusMillis(1)));
            assertThat(db.queryForList("SELECT id FROM notification WHERE id=?", notice)).hasSize(1);
            assertThat(db.queryForList("SELECT id FROM contact_request WHERE id=?", contact)).hasSize(1);
            assertThat(db.queryForList("SELECT id FROM notification WHERE id=?", contactNotice)).hasSize(1);
            maintenance.clean(now);
            maintenance.clean(now);
            assertThat(db.queryForList("SELECT id FROM contact_request WHERE id=?", contact)).isEmpty();
            assertThat(db.queryForList("SELECT id FROM notification WHERE id=?", contactNotice)).isEmpty();
            assertThat(db.queryForList("SELECT id FROM notification WHERE recipient_id=? AND id IN (?,?) ORDER BY id",
                    String.class, "u_other", unrelatedContactNotice, unrelatedInviteNotice))
                    .containsExactly(unrelatedContactNotice, unrelatedInviteNotice);
            assertThat(db.queryForList("SELECT id FROM notification WHERE id=?", notice)).isEmpty();
            assertThat(db.queryForList("SELECT id FROM room_invite WHERE id=?", terminal)).isEmpty();
            assertThat(db.queryForList("SELECT id FROM notification WHERE id=?", pendingNotice)).hasSize(1);
            assertThat(db.queryForList("SELECT id FROM room_invite WHERE id=?", pending)).hasSize(1);
        } finally {
            db.update("DELETE FROM notification WHERE id IN (?,?,?,?,?)",
                    notice, pendingNotice, contactNotice, unrelatedContactNotice, unrelatedInviteNotice);
            db.update("DELETE FROM contact_request WHERE id=?", contact);
            db.update("DELETE FROM room_invite WHERE id IN (?,?)", terminal, pending);
            db.update("DELETE FROM attachment WHERE id=?", old);
            db.update("DELETE FROM chat_message WHERE room_id=?", room);
            db.update("DELETE FROM room WHERE id=?", room);
        }
    }

    private String state(String id) {
        return db.queryForObject("SELECT state FROM attachment WHERE id=?", String.class, id);
    }
}
