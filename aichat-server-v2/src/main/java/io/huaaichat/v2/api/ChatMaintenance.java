package io.huaaichat.v2.api;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
class ChatMaintenance {
    private final JdbcTemplate db;
    private String afterRoom = "";

    ChatMaintenance(JdbcTemplate db) {
        this.db = db;
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
    void trim() {
        var rooms = db.queryForList("""
                SELECT id FROM room WHERE id>? AND last_seq>10 ORDER BY id LIMIT 500
                """, String.class, afterRoom);
        for (String room : rooms) {
            db.update("""
                    DELETE FROM chat_message WHERE room_id=?
                      AND seq<=(SELECT last_seq-10 FROM room WHERE id=?)
                      AND committed_at<UTC_TIMESTAMP(3)-INTERVAL 30 MINUTE ORDER BY seq LIMIT 200
                    """, room, room);
        }
        afterRoom = rooms.size() == 500 ? rooms.getLast() : "";
    }

    @Scheduled(initialDelay = 3_600_000, fixedDelay = 3_600_000)
    void clean() {
        db.update("DELETE FROM client_send_receipt WHERE expires_at<=UTC_TIMESTAMP(3) LIMIT 5000");
        db.update("""
                DELETE FROM login_session WHERE expires_at<=UTC_TIMESTAMP(3)
                   OR revoked_at<UTC_TIMESTAMP(3)-INTERVAL 1 DAY LIMIT 5000
                """);
        db.update("""
                DELETE FROM outbox_event WHERE status IN ('PUBLISHED','DEAD')
                  AND finished_at<UTC_TIMESTAMP(3)-INTERVAL 24 HOUR LIMIT 5000
                """);
    }
}
