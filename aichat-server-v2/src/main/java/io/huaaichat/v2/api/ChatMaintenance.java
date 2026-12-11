package io.huaaichat.v2.api;

import io.huaaichat.v2.attachment.ObjectStoragePort;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
class ChatMaintenance {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ChatMaintenance.class);
    private final JdbcTemplate db;
    private final ObjectStoragePort storage;
    private final AttachmentsController attachments;
    private String afterRoom = "";
    private String afterObject = "";

    ChatMaintenance(JdbcTemplate db, ObjectStoragePort storage, AttachmentsController attachments) {
        this.db = db;
        this.storage = storage;
        this.attachments = attachments;
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
    void trim() {
        trim(now());
    }

    void trim(Timestamp now) {
        var rooms = db.queryForList("""
                SELECT id FROM room WHERE id>? AND last_seq>10 ORDER BY id LIMIT 500
                """, String.class, afterRoom);
        for (String room : rooms) {
            db.update("""
                    DELETE FROM chat_message WHERE room_id=?
                      AND seq<=(SELECT last_seq-10 FROM room WHERE id=?)
                      AND committed_at<?-INTERVAL 30 MINUTE ORDER BY seq LIMIT 200
                    """, room, room, now);
        }
        afterRoom = rooms.size() == 500 ? rooms.getLast() : "";
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
    void cleanupAttachments() {
        cleanupAttachments(now());
    }

    void cleanupAttachments(Timestamp now) {
        var expired = db.queryForList("""
                SELECT id FROM attachment WHERE state IN ('UPLOADED','BOUND') AND expires_at<?
                ORDER BY expires_at,id LIMIT 200
                """, String.class, now);
        for (String id : expired) {
            try {
                storage.deleteObject(ObjectStoragePort.Area.ATTACHMENTS, id);
                db.update("""
                        UPDATE attachment SET state='DELETED',updated_at=UTC_TIMESTAMP(3)
                        WHERE id=? AND state IN ('UPLOADED','BOUND') AND expires_at<?
                        """, id, now);
            } catch (IOException | RuntimeException failure) {
                LOG.warn("Attachment expiry cleanup deferred for {}", id, failure);
            }
        }
        try {
            var cutoff = now.toInstant().minus(15, ChronoUnit.MINUTES);
            var objects = storage.listAttachments(afterObject, 200);
            for (var object : objects) {
                if (object.modifiedAt().isBefore(cutoff)
                        && object.id().matches("att_[0-9a-f-]{36}")) {
                    try {
                        attachments.reclaimOrphan(object.id());
                    } catch (RuntimeException failure) {
                        LOG.warn("Attachment orphan cleanup deferred for {}", object.id(), failure);
                    }
                }
            }
            afterObject = objects.size() == 200 ? objects.getLast().id() : "";
        } catch (IOException failure) {
            LOG.warn("Attachment reconciliation listing failed", failure);
        }
    }

    @Scheduled(initialDelay = 3_600_000, fixedDelay = 3_600_000)
    void clean() {
        clean(now());
    }

    void clean(Timestamp now) {
        db.update("DELETE FROM client_send_receipt WHERE expires_at<=UTC_TIMESTAMP(3) LIMIT 5000");
        db.update("""
                DELETE FROM login_session WHERE expires_at<=UTC_TIMESTAMP(3)
                   OR revoked_at<UTC_TIMESTAMP(3)-INTERVAL 1 DAY LIMIT 5000
                """);
        db.update("""
                DELETE FROM outbox_event WHERE status IN ('PUBLISHED','DEAD')
                  AND finished_at<UTC_TIMESTAMP(3)-INTERVAL 24 HOUR LIMIT 5000
                """);
        cleanDecisions("contact_request", "target_id", "CONTACT_REQUEST", now);
        cleanDecisions("room_invite", "invitee_id", "ROOM_INVITE", now);
    }

    private void cleanDecisions(String table, String recipientColumn, String kind, Timestamp now) {
        // Delete the subject and its notification in one statement, backed by the subject's terminal time.
        var ids = db.queryForList("SELECT id FROM " + table
                + " WHERE decided_at<=?-INTERVAL 30 DAY AND status<>'PENDING' ORDER BY decided_at,id LIMIT 200",
                String.class, now);
        for (String id : ids) {
            db.update("DELETE s,n FROM " + table + " s LEFT JOIN notification n"
                    + " ON n.recipient_id=s." + recipientColumn + " AND n.kind=? AND n.subject_id=s.id WHERE s.id=?"
                    + " AND s.status<>'PENDING' AND s.decided_at<=?-INTERVAL 30 DAY", kind, id, now);
        }
    }

    private Timestamp now() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
    }
}
