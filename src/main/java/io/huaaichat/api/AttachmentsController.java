package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.attachment.ObjectStoragePort;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.tomcat.util.http.fileupload.FileUpload;
import org.apache.tomcat.util.http.fileupload.MultipartStream;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.util.UrlPathHelper;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.function.Supplier;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;

@RestController
@ConditionalOnRole(AichatRole.CORE)
@RequestMapping("/api/v2")
class AttachmentsController {
    private final BotPolicy policy;
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(AttachmentsController.class);
    static final long MAX_BYTES = 50L * 1024 * 1024;
    private static final long MAX_REQUEST_BYTES = MAX_BYTES + 2L * 1024 * 1024;
    // Each active MinIO writer can buffer several parts. Bound that cost per instance.
    private final Semaphore uploads = new Semaphore(4);
    private final JdbcTemplate db;
    private final HumanSession sessions;
    private final ObjectStoragePort storage;
    private final TransactionTemplate transactions;
    private final int attachmentTtlSeconds;

    AttachmentsController(JdbcTemplate db, HumanSession sessions, ObjectStoragePort storage,
                          PlatformTransactionManager manager,
                          @Value("${aichat.attachment.ttl-seconds}") String ttlSeconds, BotPolicy policy) {
        this.policy = policy;
        try {
            attachmentTtlSeconds = Integer.parseInt(ttlSeconds);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("aichat.attachment.ttl-seconds must be a positive 32-bit integer", invalid);
        }
        if (attachmentTtlSeconds <= 0) {
            throw new IllegalArgumentException("aichat.attachment.ttl-seconds must be a positive 32-bit integer");
        }
        this.db = db;
        this.sessions = sessions;
        this.storage = storage;
        transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(Isolation.READ_COMMITTED.value());
        transactions.setTimeout(10);
    }

    @PostMapping("/rooms/{room}/attachments")
    ResponseEntity<?> upload(@PathVariable String room, HttpServletRequest request) {
        String actor = sessions.require(request).userId();
        var access = DirectRoomsController.access(db, identifier(room), actor, false, true);
        if (access.botPeer()) requireDirectBotUpload(actor, access);
        if (!uploads.tryAcquire()) throw problem(429, "RATE_LIMITED");
        try {
            return streamUpload(room, actor, access.epoch(), request);
        } finally {
            uploads.release();
        }
    }

    private void requireDirectBotUpload(String actor, DirectRoomsController.Access access) {
        if (!policy.allowsDirect(false)) throw BotPolicy.denied();
        if (!access.botAvailable()) throw problem(404, "USER_NOT_FOUND");
        var botRow = db.queryForList("""
                SELECT bot_id,owner_id,enabled,deleted_at,share_policy FROM bot WHERE bot_id=?
                """, access.peer()).stream().findFirst().orElseGet(Map::of);
        var botInfo = BotPolicy.BotInfo.fromRow(botRow);
        boolean hasFriendship = botInfo.isOwner(actor)
                || ContactsController.isFriend(db, ContactsController.Pair.of(actor, access.peer()));
        policy.requireDirectTrigger(actor, botInfo, hasFriendship, false);
    }

    private ResponseEntity<?> streamUpload(String room, String actor, BigInteger epoch, HttpServletRequest request) {
        long deadline = System.nanoTime() + 300_000_000_000L;
        String attachment = id("att_");
        String objectKey = ATTACHMENTS.key(attachment);
        var parser = new FileUpload();
        var digest = sha256();
        boolean attempted = false;
        try {
            if (request.getContentLengthLong() > MAX_REQUEST_BYTES) throw problem(413, "ATTACHMENT_TOO_LARGE");
            if (request.getContentType() == null
                    || !request.getContentType().toLowerCase(java.util.Locale.ROOT).startsWith("multipart/form-data;")) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            byte[] boundary = parser.getBoundary(request.getContentType());
            if (boundary == null || boundary.length == 0 || boundary.length > 70) throw problem(400, "INVALID_ARGUMENT");
            var raw = new LimitedInput(new DeadlineInput(request.getInputStream(), deadline), MAX_REQUEST_BYTES);
            var parts = new MultipartStream(raw, boundary, null);
            parts.setPartHeaderSizeMax(4096);
            parts.setHeaderEncoding("UTF-8");
            if (!parts.skipPreamble()) throw problem(400, "INVALID_ARGUMENT");
            var headers = parser.getParsedHeaders(parts.readHeaders());
            if (!"file".equals(parser.getFieldName(headers))) throw problem(400, "INVALID_ARGUMENT");
            String filename = fileName(parser.getFileName(headers));
            // The servlet owns the request stream. Avoid draining the item on upload failure.
            var file = new LimitedInput(parts.newInputStream(), MAX_BYTES);
            var input = new BufferedInputStream(file, 8192);
            input.mark(12);
            byte[] header = input.readNBytes(12);
            input.reset();
            if (header.length == 0) throw problem(400, "INVALID_ARGUMENT");
            String mediaType = contentType(header, headers.getHeader("Content-Type"));
            var hashed = new DigestInputStream(input, digest);
            attempted = true;
            storage.putObject(ATTACHMENTS, attachment, hashed, -1, mediaType);
            if (parts.readBoundary()) throw problem(400, "INVALID_ARGUMENT");
            String hash = HexFormat.of().formatHex(digest.digest());
            return objectTransaction(attachment, () -> {
                if (System.nanoTime() - deadline >= 0) throw problem(400, "INVALID_ARGUMENT");
                var current = DirectRoomsController.access(db, room, actor, true, true);
                if (!epoch.equals(current.epoch())) throw problem(409, "MEMBER_EPOCH_STALE");
                if (current.botPeer()) requireDirectBotUpload(actor, current);
                db.update("""
                        INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,
                          content_type,byte_size,sha256,state,uploaded_at,expires_at,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,?,?,?,'UPLOADED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)+INTERVAL ? SECOND,
                          UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        """, attachment, objectKey, room, actor, epoch, filename, mediaType, file.count, hash,
                        attachmentTtlSeconds);
                var record = db.queryForMap("SELECT * FROM attachment WHERE id=?", attachment);
                return ResponseEntity.status(201).body(projection(record));
            });
        } catch (IOException invalid) {
            if (attempted) compensate(attachment);
            for (Throwable cause = invalid; cause != null; cause = cause.getCause()) {
                if (cause instanceof UploadTooLarge) {
                    throw problem(413, "ATTACHMENT_TOO_LARGE");
                }
                if (cause instanceof MultipartStream.MalformedStreamException
                        || cause instanceof org.apache.tomcat.util.http.fileupload.FileUploadException || cause instanceof UploadInterrupted) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
            }
            LOG.warn("Attachment stream failed for {}", attachment, invalid);
            throw problem(attempted ? 503 : 400, attempted ? "ATTACHMENT_UNAVAILABLE" : "INVALID_ARGUMENT");
        } catch (RuntimeException failure) {
            if (attempted) compensate(attachment);
            if (failure instanceof Problem) throw failure;
            LOG.warn("Attachment registration failed for {}", attachment, failure);
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
    }

    private void compensate(String attachment) {
        try {
            reclaimOrphan(attachment);
        } catch (RuntimeException failure) {
            LOG.warn("Attachment compensation deferred for {}", attachment, failure);
        }
    }

    void reclaimOrphan(String attachment) {
        objectTransaction(attachment, () -> {
            if (!registered(db, attachment)) {
                try {
                    storage.deleteObject(ATTACHMENTS, attachment);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }
            return null;
        });
    }

    private <T> T objectTransaction(String attachment, Supplier<T> work) {
        return transactions.execute(status -> {
            String lock = "v2:" + attachment;
            if (!Integer.valueOf(1).equals(db.queryForObject("SELECT GET_LOCK(?, 2)", Integer.class, lock))) {
                throw problem(503, "ATTACHMENT_UNAVAILABLE");
            }
            // MySQL advisory locks survive transactions. Release on the same session after commit or rollback.
            var connection = DataSourceUtils.getConnection(java.util.Objects.requireNonNull(db.getDataSource()));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int completion) {
                    try (var release = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                        release.setString(1, lock);
                        release.execute();
                    } catch (SQLException failure) {
                        LOG.warn("Could not release attachment lock {}", lock, failure);
                        try {
                            connection.abort(Runnable::run);
                        } catch (SQLException abortFailure) {
                            LOG.warn("Could not close attachment lock connection {}", lock, abortFailure);
                        }
                    } finally {
                        DataSourceUtils.releaseConnection(connection, db.getDataSource());
                    }
                }
            });
            return work.get();
        });
    }

    static boolean registered(JdbcTemplate db, String attachment) {
        return !db.queryForList("SELECT id FROM attachment WHERE object_key=?", ATTACHMENTS.key(attachment)).isEmpty();
    }

    static Map<String, Object> bind(JdbcTemplate db, String attachment, String room, String actor, BigInteger epoch,
                                    String kind, String message, BigInteger seq) {
        var row = db.queryForList("SELECT * FROM attachment WHERE id=? FOR UPDATE", attachment)
                .stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
        if (!room.equals(row.get("room_id")) || !actor.equals(row.get("uploader_id"))
                || !epoch.toString().equals(row.get("uploader_member_epoch").toString())) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        // Evaluate expiry after acquiring the row and rechecking ownership.
        if (expired(db, row)) throw problem(410, "ATTACHMENT_EXPIRED");
        if (!"UPLOADED".equals(row.get("state"))) throw problem(409, "ATTACHMENT_ALREADY_BOUND");
        if ("IMAGE".equals(kind) && !row.get("content_type").toString().matches("image/(png|jpeg|gif|webp)")) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        db.update("""
                UPDATE attachment SET state='BOUND',message_id=?,message_seq=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, message, seq, attachment);
        return projection(row);
    }

    @RequestMapping(path = "/attachments/{attachment}/content", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<StreamingResponseBody> content(@PathVariable String attachment, HttpServletRequest request) throws IOException {
        request.setAttribute("attachmentContent", true);
        String actor = sessions.require(request).userId();
        var row = db.queryForList("SELECT * FROM attachment WHERE id=?",
                        identifier(attachment)).stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
        String room = (String) row.get("room_id");
        var uploader = (String) row.get("uploader_id");
        DirectRoomsController.Access access;
        try {
            access = DirectRoomsController.access(db, room, actor, false, false);
        } catch (Problem failure) {
            if (failure.status == 404) throw problem(404, "ATTACHMENT_NOT_FOUND");
            throw failure;
        }
        Object messageSeq = row.get("message_seq");
        boolean visible = messageSeq == null
                ? actor.equals(uploader) && access.epoch().toString().equals(row.get("uploader_member_epoch").toString())
                : sequence(messageSeq.toString()).compareTo(access.joinAfter()) > 0;
        if (!visible) throw problem(404, "ATTACHMENT_NOT_FOUND");
        return stream(attachment, request, row);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private Hosts hosts;

    @org.springframework.beans.factory.annotation.Autowired
    private BotTasks tasks;

    @RequestMapping(path = "/host/deliveries/{delivery}/attachments/{attachment}/content",
            method = {RequestMethod.GET, RequestMethod.HEAD})
    @org.springframework.transaction.annotation.Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    ResponseEntity<StreamingResponseBody> hostContent(@PathVariable String delivery, @PathVariable String attachment,
                                                        HttpServletRequest request) throws IOException {
        request.setAttribute("attachmentContent", true);
        String actor = hosts.require(request).actor();
        var task = tasks.findDelivery(identifier(delivery));
        if (!actor.equals(task.get("host_id")) || !tasks.canReadInput(task)) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        var row = db.queryForList("""
                SELECT a.*
                FROM attachment a
                JOIN room_member bm
                  ON bm.room_id = a.room_id
                 AND bm.user_id = ?
                 AND bm.active = 1
                 AND bm.member_epoch = ?
                WHERE a.id = ?
                  AND a.room_id = ?
                  AND a.state = 'BOUND'
                  AND a.message_seq IS NOT NULL
                  AND a.message_seq > bm.join_after_seq
                  AND a.message_seq <= ?
                """, task.get("target_bot_id"), task.get("target_member_epoch"),
                identifier(attachment), task.get("room_id"), task.get("message_seq"))
                .stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
        return stream(attachment, request, row);
    }

    private ResponseEntity<StreamingResponseBody> stream(String attachment, HttpServletRequest request,
                                                         Map<String, Object> row) throws IOException {
        if (expired(db, row)) throw problem(410, "ATTACHMENT_EXPIRED");

        boolean head = "HEAD".equals(request.getMethod());
        long size = ((Number) row.get("byte_size")).longValue();
        Range range = head ? null : Range.parse(request.getHeader("Range"), size);
        if (range != null && range.length == 0) {
            throw new Problem(416, "RANGE_NOT_SATISFIABLE", "bytes */" + size);
        }
        var response = ResponseEntity.status(range == null ? 200 : 206)
                .header("Cache-Control", "private, no-store").header("Accept-Ranges", "bytes")
                .header("X-Content-Type-Options", "nosniff")
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                        .filename((String) row.get("file_name"), StandardCharsets.UTF_8).build()))
                .contentType(MediaType.parseMediaType((String) row.get("content_type")))
                .contentLength(range == null ? size : range.length);
        if (range != null) response.header("Content-Range", "bytes " + range.start + "-"
                + (range.start + range.length - 1) + "/" + size);
        try {
            if (head) {
                storage.statObject(ATTACHMENTS, attachment);
                return response.build();
            }
            InputStream input = range == null ? storage.getObject(ATTACHMENTS, attachment)
                    : storage.getRange(ATTACHMENTS, attachment, range.start, range.length);
            StreamingResponseBody body = output -> {
                try (input) {
                    input.transferTo(output);
                } catch (IOException failure) {
                    LOG.warn("Attachment output interrupted for {}", attachment, failure);
                    throw failure;
                }
            };
            return response.body(body);
        } catch (IOException failure) {
            LOG.warn("Attachment content unavailable for {}", attachment, failure);
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
    }

    static Map<String, Object> projection(Map<String, Object> row) {
        return fields("attachmentId", row.get("id"), "fileName", row.get("file_name"),
                "contentType", row.get("content_type"), "byteSize", row.get("byte_size"),
                "sha256", row.get("sha256"), "expiresAt", DirectRoomsController.time(row.get("expires_at")));
    }

    private static boolean expired(JdbcTemplate db, Map<String, Object> row) {
        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
        return !now.toInstant().isBefore(Instant.parse(DirectRoomsController.time(row.get("expires_at"))));
    }

    private static String fileName(String name) {
        if (name == null) throw problem(400, "INVALID_ARGUMENT");
        String cleaned = name.replaceAll("[\\p{Cc}/\\\\]", "_");
        if (cleaned.isBlank() || cleaned.codePointCount(0, cleaned.length()) > 255) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return cleaned;
    }

    private static String contentType(byte[] header, String supplied) {
        String magic = HexFormat.of().formatHex(header);
        if (magic.startsWith("89504e470d0a1a0a")) return "image/png";
        if (magic.startsWith("ffd8ff")) return "image/jpeg";
        if (magic.startsWith("474946383761") || magic.startsWith("474946383961")) return "image/gif";
        if (header.length == 12 && magic.startsWith("52494646") && magic.endsWith("57454250")) return "image/webp";
        if (supplied == null || supplied.isBlank()) return "application/octet-stream";
        try {
            if (supplied.length() > 128) throw problem(400, "INVALID_ARGUMENT");
            var media = MediaType.parseMediaType(supplied);
            if (media.isWildcardType() || media.isWildcardSubtype()) throw problem(400, "INVALID_ARGUMENT");
            // Do not preserve a client declaration of a supported image type for non-image data.
            return "image".equals(media.getType()) ? "application/octet-stream" : media.toString();
        } catch (IllegalArgumentException invalid) {
            throw problem(400, "INVALID_ARGUMENT");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class UploadTooLarge extends IOException {}

    private static final class LimitedInput extends FilterInputStream {
        private final long max;
        private long count;

        LimitedInput(InputStream input, long max) {
            super(input);
            this.max = max;
        }

        @Override
        public int read(byte[] bytes, int offset, int len) throws IOException {
            int read = super.read(bytes, offset, len);
            check(read);
            return read;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            check(value == -1 ? -1 : 1);
            return value;
        }

        private void check(int read) throws IOException {
            if (read > 0 && (count += read) > max) throw new UploadTooLarge();
        }
    }

    private static final class UploadInterrupted extends IOException {
        UploadInterrupted(IOException cause) { super(cause); }
    }

    private static final class DeadlineInput extends FilterInputStream {
        private final long deadline;

        DeadlineInput(InputStream input, long deadline) {
            super(input);
            this.deadline = deadline;
        }

        @Override
        public int read() throws IOException {
            try {
                if (System.nanoTime() - deadline >= 0) throw new IOException("Upload timed out");
                return super.read();
            } catch (IOException failure) {
                throw new UploadInterrupted(failure);
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int len) throws IOException {
            try {
                if (System.nanoTime() - deadline >= 0) throw new IOException("Upload timed out");
                return super.read(bytes, offset, len);
            } catch (IOException failure) {
                throw new UploadInterrupted(failure);
            }
        }
    }

    record Range(long start, long length) {
        private static final Pattern SINGLE = Pattern.compile("bytes=([0-9]*)-([0-9]*)");

        static Range parse(String header, long size) {
            if (header == null) return null;
            var match = SINGLE.matcher(header);
            if (!match.matches() || (match.group(1).isEmpty() && match.group(2).isEmpty())) return null;
            BigInteger total = BigInteger.valueOf(size);
            String first = match.group(1);
            String last = match.group(2);
            if (first.isEmpty()) {
                long length = new BigInteger(last).min(total).longValueExact();
                return new Range(size - length, length);
            }
            BigInteger start = new BigInteger(first);
            BigInteger end = last.isEmpty() ? total.subtract(BigInteger.ONE) : new BigInteger(last);
            if (!last.isEmpty() && end.compareTo(start) < 0) return null;
            if (start.compareTo(total) >= 0) return new Range(0, 0);
            return new Range(start.longValueExact(), end.min(total.subtract(BigInteger.ONE))
                    .subtract(start).longValueExact() + 1);
        }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(AichatRole.CORE)
class StreamingMultipartConfiguration {
    @Bean
    StandardServletMultipartResolver multipartResolver() {
        return new StandardServletMultipartResolver() {
            @Override
            public boolean isMultipart(HttpServletRequest request) {
                String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
                if (path.matches("/api/v2/rooms/[^/]+/attachments/?")) return false;
                return super.isMultipart(request);
            }
        };
    }
}
