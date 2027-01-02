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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2/notifications")
class NotificationsController {
    private static final Pattern NOTICE_ID = Pattern.compile("n_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Set<String> ALLOWED_KINDS = Set.of("CONTACT_REQUEST", "ROOM_INVITE");
    private static final Set<String> ALLOWED_STATUSES = Set.of("PENDING", "ACCEPTED", "DECLINED", "EXPIRED");
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final GroupChanges changes;
    private final boolean n2Enabled;

    NotificationsController(JdbcTemplate db, HumanSession sessions, GroupChanges changes,
                            @Value("${aichat.notifications.v2-enabled:true}") boolean n2Enabled) {
        this.db = db;
        this.sessions = sessions;
        this.changes = changes;
        this.n2Enabled = n2Enabled;
    }

    Map<String, Object> notifications(String cursor, int limit, HttpServletRequest request) {
        return notifications(cursor, limit, null, null, request);
    }

    @GetMapping
    Map<String, Object> notifications(@RequestParam(defaultValue = "") String cursor,
                                      @RequestParam(defaultValue = "30") int limit,
                                      @RequestParam(required = false) String kind,
                                      @RequestParam(required = false) String status,
                                      HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        limit(limit, 100);
        String safeCursor = cursor == null ? "" : cursor;
        String kindFilter = (kind == null || kind.isEmpty()) ? null : kind;
        if (kindFilter != null && !ALLOWED_KINDS.contains(kindFilter)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String statusFilter = (status == null || status.isEmpty()) ? null : status;
        if (statusFilter != null && !ALLOWED_STATUSES.contains(statusFilter)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        boolean filtered = kindFilter != null || statusFilter != null;
        if (filtered && !safeCursor.isEmpty() && !safeCursor.startsWith("n2.")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        boolean newer = filtered || safeCursor.startsWith("n2.") || (safeCursor.isEmpty() && n2Enabled);
        List<Map<String, Object>> rows;
        if (newer) {
            var sql = new StringBuilder("SELECT * FROM notification WHERE recipient_id=?");
            var args = new ArrayList<Object>(7);
            args.add(actor);
            if (kindFilter != null) {
                sql.append(" AND kind=?");
                args.add(kindFilter);
            }
            if (statusFilter != null) {
                sql.append(" AND status=?");
                args.add(statusFilter);
            }
            if (safeCursor.startsWith("n2.")) {
                Cursor key = Cursor.decode(safeCursor, actor);
                sql.append(" AND (created_at<? OR (created_at=? AND id<?))");
                args.add(key.time);
                args.add(key.time);
                args.add(key.id);
            }
            sql.append(" ORDER BY created_at DESC,id DESC LIMIT ?");
            args.add(limit + 1);
            rows = db.queryForList(sql.toString(), args.toArray());
        } else {
            if (!safeCursor.isEmpty() && !NOTICE_ID.matcher(safeCursor).matches()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            rows = db.queryForList("""
                    SELECT * FROM notification WHERE recipient_id=? AND id>? ORDER BY id LIMIT ?
                    """, actor, safeCursor, limit + 1);
        }
        var page = rows.subList(0, Math.min(rows.size(), limit));
        String next = null;
        if (rows.size() > limit) {
            var last = page.getLast();
            next = last.get("id").toString();
            if (newer) next = Cursor.encode(actor, RoomAccessPolicy.time(last.get("created_at")), next);
        }
        return fields("items", page.stream().map(this::projection).toList(), "nextCursor", next);
    }

    private Map<String, Object> projection(Map<String, Object> row) {
        var item = fields("notificationId", row.get("id"), "kind", row.get("kind"),
                "subjectId", row.get("subject_id"), "actorId", row.get("actor_id"), "status", row.get("status"),
                "version", row.get("version").toString(), "createdAt", RoomAccessPolicy.time(row.get("created_at")),
                "seenAt", row.get("seen_at") == null ? null : RoomAccessPolicy.time(row.get("seen_at")));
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
        return fields("notificationId", notice, "seenAt", RoomAccessPolicy.time(row.get("seen_at")),
                "version", version);
    }
}
