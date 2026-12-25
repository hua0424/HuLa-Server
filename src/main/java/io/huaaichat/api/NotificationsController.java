package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/notifications")
class NotificationsController {
    private static final Pattern NOTICE_ID = Pattern.compile("n_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final GroupChanges changes;
    private final boolean n2Enabled;

    NotificationsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                            @Value("${aichat.notifications.v2-enabled:false}") boolean n2Enabled) {
        this.db = db;
        this.sessions = sessions;
        this.changes = changes;
        this.n2Enabled = n2Enabled;
    }

    @GetMapping
    Map<String, Object> notifications(@RequestParam(defaultValue = "") String cursor,
                                      @RequestParam(defaultValue = "30") int limit, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 100);
        boolean newer = cursor.startsWith("n2.") || cursor.isEmpty() && n2Enabled;
        List<Map<String, Object>> rows;
        if (cursor.startsWith("n2.")) {
            Cursor key = Cursor.decode(cursor, actor);
            rows = db.queryForList("""
                    SELECT * FROM notification WHERE recipient_id=? AND (created_at<? OR (created_at=? AND id<?))
                    ORDER BY created_at DESC,id DESC LIMIT ?
                    """, actor, key.time, key.time, key.id, limit + 1);
        } else if (newer) {
            rows = db.queryForList("""
                    SELECT * FROM notification WHERE recipient_id=? ORDER BY created_at DESC,id DESC LIMIT ?
                    """, actor, limit + 1);
        } else {
            if (!cursor.isEmpty() && !NOTICE_ID.matcher(cursor).matches()) throw problem(400, "INVALID_ARGUMENT");
            rows = db.queryForList("""
                    SELECT * FROM notification WHERE recipient_id=? AND id>? ORDER BY id LIMIT ?
                    """, actor, cursor, limit + 1);
        }
        var page = rows.subList(0, Math.min(rows.size(), limit));
        String next = null;
        if (rows.size() > limit) {
            var last = page.getLast();
            next = last.get("id").toString();
            if (newer) next = Cursor.encode(actor, DirectRoomsController.time(last.get("created_at")), next);
        }
        return fields("items", page.stream().map(this::projection).toList(), "nextCursor", next);
    }

    private Map<String, Object> projection(Map<String, Object> row) {
        var item = fields("notificationId", row.get("id"), "kind", row.get("kind"),
                "subjectId", row.get("subject_id"), "actorId", row.get("actor_id"), "status", row.get("status"),
                "version", row.get("version").toString(), "createdAt", DirectRoomsController.time(row.get("created_at")),
                "seenAt", row.get("seen_at") == null ? null : DirectRoomsController.time(row.get("seen_at")));
        if ("ROOM_INVITE".equals(row.get("kind"))) item.put("roomId", row.get("room_id"));
        Object rawPayload = row.get("payload_json");
        if (rawPayload instanceof String text && !text.isBlank()) {
            item.put("payload", changes.parse(text));
        }
        return item;
    }

    record Cursor(Timestamp time, String id) {
        static String encode(String actor, String time, String id) {
            String value = actor + "," + time + "," + id;
            return "n2." + Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.US_ASCII));
        }

        static Cursor decode(String cursor, String actor) {
            if (!cursor.matches("n2\\.[A-Za-z0-9_-]{1,256}")) throw problem(400, "INVALID_ARGUMENT");
            try {
                var raw = Base64.getUrlDecoder().decode(cursor.substring(3));
                String[] parts = new String(raw, StandardCharsets.US_ASCII).split(",", -1);
                if (parts.length != 3 || !actor.equals(parts[0]) || !NOTICE_ID.matcher(parts[2]).matches()) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
                var instant = Instant.parse(parts[1]);
                if (!HumanSession.time(instant).equals(parts[1]) || !encode(actor, parts[1], parts[2]).equals(cursor)) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
                return new Cursor(Timestamp.from(instant), parts[2]);
            } catch (IllegalArgumentException | DateTimeException invalid) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }
    }

    @PutMapping("/{notice}/seen")
    @Transactional
    Map<String, Object> seen(@PathVariable String notice, HttpServletRequest request) {
        var session = sessions.require(request);
        String actor = session.userId();
        identifier(notice);
        int changed = db.update("""
                UPDATE notification SET seen_at=UTC_TIMESTAMP(3),version=version+1,updated_at=UTC_TIMESTAMP(3)
                WHERE recipient_id=? AND id=? AND seen_at IS NULL
                """, actor, notice);
        var row = db.queryForList("SELECT seen_at,version,kind,status FROM notification WHERE recipient_id=? AND id=?", actor, notice)
                .stream().findFirst().orElseThrow(() -> problem(404, "NOTIFICATION_NOT_FOUND"));
        String version = row.get("version").toString();
        if (changed != 0) changes.notice(notice, actor, row.get("kind").toString(), row.get("status").toString(),
                version, session.id());
        return fields("notificationId", notice, "seenAt", DirectRoomsController.time(row.get("seen_at")),
                "version", version);
    }
}
