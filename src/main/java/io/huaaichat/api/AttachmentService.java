package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.attachment.ObjectStoragePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.huaaichat.api.ChatApi.*;
import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;

/**
 * Actor-scoped attachment kernel (presign, out-of-tx verify & stage copy, in-tx ordered bind,
 * and presigned download URL generation). Decoupled from HumanSession for direct reuse by #625/#614.
 */
@Component
@ConditionalOnRole(AichatRole.CORE)
class AttachmentService {
    private static final Logger LOG = LoggerFactory.getLogger(AttachmentService.class);
    static final long MAX_BYTES = 50L * 1024 * 1024;
    static final int DEFAULT_PRESIGN_PUT_SECONDS = 900;
    static final int DEFAULT_PRESIGN_GET_SECONDS = 90;

    private final JdbcTemplate db;
    private final ObjectStoragePort storage;
    private final int attachmentTtlSeconds;
    private final int presignPutSeconds;
    private final int presignGetSeconds;

    AttachmentService(JdbcTemplate db, ObjectStoragePort storage, int attachmentTtlSeconds) {
        this(db, storage, Integer.toString(attachmentTtlSeconds), DEFAULT_PRESIGN_PUT_SECONDS, DEFAULT_PRESIGN_GET_SECONDS);
    }

    @Autowired
    AttachmentService(JdbcTemplate db,
                      ObjectStoragePort storage,
                      @Value("${aichat.attachment.ttl-seconds}") String ttlSeconds,
                      @Value("${aichat.attachment.presign-put-seconds:900}") int presignPutSeconds,
                      @Value("${aichat.attachment.presign-get-seconds:90}") int presignGetSeconds) {
        try {
            this.attachmentTtlSeconds = Integer.parseInt(ttlSeconds);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("aichat.attachment.ttl-seconds must be a positive 32-bit integer", invalid);
        }
        if (this.attachmentTtlSeconds <= 0) {
            throw new IllegalArgumentException("aichat.attachment.ttl-seconds must be a positive 32-bit integer");
        }
        if (presignPutSeconds <= 0) {
            throw new IllegalArgumentException("aichat.attachment.presign-put-seconds must be positive");
        }
        if (presignGetSeconds < 60 || presignGetSeconds > 120) {
            throw new IllegalArgumentException("aichat.attachment.presign-get-seconds must be within 60..120");
        }
        this.db = db;
        this.storage = storage;
        this.presignPutSeconds = presignPutSeconds;
        this.presignGetSeconds = presignGetSeconds;
    }

    record PresignResult(String attachmentId, String uploadUrl, Map<String, String> uploadHeaders, String uploadBy) {
        Map<String, Object> toResponse() {
            return fields("attachmentId", attachmentId, "uploadUrl", uploadUrl,
                    "uploadHeaders", uploadHeaders, "uploadBy", uploadBy);
        }
    }

    record StagedAttachment(String attachmentId, String fileName, String contentType, String kind,
                            long byteSize, String role) {
        StagedAttachment(String attachmentId, String fileName, String contentType, String kind, long byteSize) {
            this(attachmentId, fileName, contentType, kind, byteSize, null);
        }
    }

    PresignResult presign(String actorId, String roomId, BigInteger uploaderMemberEpoch,
                          String rawFileName, String rawContentType, long byteSize) {
        String fileName = normalizeFileName(rawFileName);
        if (byteSize < 1) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (byteSize > MAX_BYTES) {
            throw problem(413, "ATTACHMENT_TOO_LARGE");
        }
        String contentType = normalizeDeclaredContentType(rawContentType);
        String attachmentId = id("att_");
        String objectKey = ATTACHMENTS.key(attachmentId);
        String uploadUrl;
        try {
            uploadUrl = storage.presignPut(STAGING, attachmentId, byteSize, contentType,
                    Duration.ofSeconds(presignPutSeconds));
        } catch (IOException failure) {
            LOG.warn("Presign PUT failed for {}", attachmentId, failure);
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
        Timestamp now = dbNow();
        Instant uploadBy = now.toInstant().plusSeconds(presignPutSeconds);
        Timestamp uploadByTs = Timestamp.from(uploadBy);
        db.update("""
                INSERT INTO attachment(id,object_key,room_id,uploader_id,uploader_member_epoch,file_name,
                  content_type,byte_size,state,upload_by,uploaded_at,expires_at,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,'PENDING',?,NULL,NULL,?,?)
                """, attachmentId, objectKey, roomId, actorId,
                uploaderMemberEpoch == null ? BigInteger.ZERO : uploaderMemberEpoch,
                fileName, contentType, byteSize, uploadByTs, now, now);
        return new PresignResult(attachmentId, uploadUrl, Map.of("Content-Type", contentType), HumanSession.time(uploadBy));
    }

    /**
     * Runs strictly OUTSIDE any MySQL transaction or row lock:
     * 1) verifies ownership/room/epoch/expiry/state in DB,
     * 2) calls strong-consistency S3 statObject(staging/<id>) and verifies byteSize == declared,
     * 3) sniffs first 12 bytes via Range GET when declared contentType is image/* (downgrading non-bitmaps),
     * 4) performs server-side copyObject(staging/<id> -> attachments/<id>) without deleting staging source.
     */
    List<StagedAttachment> verifyAndStage(List<String> attachmentIds, String roomId, String actorId,
                                          BigInteger uploaderMemberEpoch) {
        return verifyAndStage(attachmentIds, Map.of(), roomId, actorId, uploaderMemberEpoch);
    }

    List<StagedAttachment> verifyAndStage(List<String> attachmentIds, Map<String, String> rolesByAttachmentId,
                                          String roomId, String actorId, BigInteger uploaderMemberEpoch) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return List.of();
        }
        if (attachmentIds.size() > MessageBody.MAX_ATTACHMENTS) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        Instant now = dbNow().toInstant();
        List<Map<String, Object>> rows = new ArrayList<>(attachmentIds.size());
        for (String attachmentId : attachmentIds) {
            var row = db.queryForList("SELECT * FROM attachment WHERE id=?", attachmentId)
                    .stream().findFirst().orElseThrow(() -> problem(404, "ATTACHMENT_NOT_FOUND"));
            validateAttachmentRow(row, roomId, actorId, uploaderMemberEpoch, now);
            rows.add(row);
        }

        List<StagedAttachment> staged = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            String attachmentId = (String) row.get("id");
            String fileName = (String) row.get("file_name");
            String declaredContentType = (String) row.get("content_type");
            long declaredByteSize = ((Number) row.get("byte_size")).longValue();

            ObjectStoragePort.ObjectStat stat;
            try {
                stat = storage.statObject(STAGING, attachmentId);
            } catch (ObjectStoragePort.ObjectNotFoundException missing) {
                throw problem(400, "INVALID_ARGUMENT");
            } catch (IOException failure) {
                LOG.warn("Staging statObject failed for {}", attachmentId, failure);
                throw problem(503, "ATTACHMENT_UNAVAILABLE");
            }
            if (stat == null || stat.sizeBytes() != declaredByteSize) {
                throw problem(400, "INVALID_ARGUMENT");
            }

            String resolvedContentType = declaredContentType;
            if (declaredContentType != null && declaredContentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                byte[] header = readMagicHeader(attachmentId, Math.min(12L, declaredByteSize));
                String sniffed = sniffMagic(header);
                resolvedContentType = sniffed != null ? sniffed : "application/octet-stream";
            }
            String kind = attachmentKindForContentType(resolvedContentType);
            String role = rolesByAttachmentId == null ? null : rolesByAttachmentId.get(attachmentId);
            if (MessageBody.ROLE_FULL_TEXT.equals(role) && !"FILE".equals(kind)) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            staged.add(new StagedAttachment(attachmentId, fileName, resolvedContentType, kind, declaredByteSize, role));
        }

        // Copy to persistent attachments/ ONLY after every attachment passes statObject & magic validation.
        for (StagedAttachment item : staged) {
            try {
                storage.copyObject(STAGING, item.attachmentId(), ATTACHMENTS, item.attachmentId());
            } catch (ObjectStoragePort.ObjectNotFoundException missing) {
                throw problem(400, "INVALID_ARGUMENT");
            } catch (IOException failure) {
                LOG.warn("Staging copyObject failed for {}", item.attachmentId(), failure);
                throw problem(503, "ATTACHMENT_UNAVAILABLE");
            }
        }
        return staged;
    }

    private byte[] readMagicHeader(String attachmentId, long length) {
        try (InputStream in = storage.getRange(STAGING, attachmentId, 0L, length)) {
            if (in == null) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            return in.readNBytes((int) length);
        } catch (ObjectStoragePort.ObjectNotFoundException missing) {
            throw problem(400, "INVALID_ARGUMENT");
        } catch (IOException failure) {
            LOG.warn("Staging magic header read failed for {}", attachmentId, failure);
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
    }

    /**
     * Runs strictly INSIDE a short MySQL transaction:
     * acquires row locks in lexicographical ID order (ORDER BY id ASC FOR UPDATE) to prevent deadlocks,
     * re-validates ownership/expiry/state, and atomically transitions PENDING -> BOUND.
     */
    List<MessageBody.AttachmentMeta> bindStaged(List<StagedAttachment> staged, String roomId, String actorId,
                                                BigInteger uploaderMemberEpoch, String messageId,
                                                BigInteger messageSeq, Timestamp committedAt) {
        if (staged == null || staged.isEmpty()) {
            return List.of();
        }
        List<String> sortedIds = staged.stream().map(StagedAttachment::attachmentId).sorted().toList();
        String placeholders = String.join(",", Collections.nCopies(sortedIds.size(), "?"));
        var lockedRows = db.queryForList(
                "SELECT * FROM attachment WHERE id IN (" + placeholders + ") ORDER BY id ASC FOR UPDATE",
                sortedIds.toArray());
        if (lockedRows.size() != sortedIds.size()) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        Instant now = committedAt.toInstant();
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>(lockedRows.size());
        for (Map<String, Object> row : lockedRows) {
            validateAttachmentRow(row, roomId, actorId, uploaderMemberEpoch, now);
            byId.put((String) row.get("id"), row);
        }

        Instant expiresAt = now.plusSeconds(attachmentTtlSeconds);
        Timestamp expiresAtTs = Timestamp.from(expiresAt);
        String expiresAtIso = HumanSession.time(expiresAt);

        List<MessageBody.AttachmentMeta> bound = new ArrayList<>(staged.size());
        for (StagedAttachment item : staged) {
            Map<String, Object> row = byId.get(item.attachmentId());
            if (row == null) {
                throw problem(404, "ATTACHMENT_NOT_FOUND");
            }
            int updated = db.update("""
                    UPDATE attachment
                    SET state='BOUND',message_id=?,message_seq=?,content_type=?,
                        uploaded_at=?,expires_at=?,updated_at=?
                    WHERE id=? AND state='PENDING'
                    """, messageId, messageSeq, item.contentType(), committedAt, expiresAtTs, committedAt,
                    item.attachmentId());
            if (updated != 1) {
                throw problem(409, "ATTACHMENT_ALREADY_BOUND");
            }
            bound.add(new MessageBody.AttachmentMeta(
                    item.kind(), item.attachmentId(), item.fileName(), item.contentType(),
                    item.byteSize(), expiresAtIso, item.role()));
        }
        return bound;
    }

    String presignDownloadUrl(String attachmentId, String fileName, String contentType, boolean forceAttachment) {
        boolean safeBitmap = isSafeBitmap(contentType);
        Map<String, String> queryParams = new LinkedHashMap<>();
        if (!safeBitmap) {
            // Hard anti-XSS rule: ALL non-safe-bitmap FILE attachments MUST force attachment + octet-stream.
            queryParams.put("response-content-disposition", "attachment; filename*=UTF-8''" + rfc5987Encode(fileName));
            queryParams.put("response-content-type", "application/octet-stream");
        } else {
            queryParams.put("response-content-type", contentType);
            if (forceAttachment) {
                queryParams.put("response-content-disposition", "attachment; filename*=UTF-8''" + rfc5987Encode(fileName));
            }
        }
        try {
            return storage.presignGet(ATTACHMENTS, attachmentId, Duration.ofSeconds(presignGetSeconds), queryParams);
        } catch (IOException failure) {
            LOG.warn("Presign GET failed for {}", attachmentId, failure);
            throw problem(503, "ATTACHMENT_UNAVAILABLE");
        }
    }

    static String responseContentTypeForHead(String contentType) {
        return isSafeBitmap(contentType) ? contentType : "application/octet-stream";
    }

    static boolean isSafeBitmap(String contentType) {
        return contentType != null && MessageBody.SAFE_IMAGE_TYPES.contains(contentType);
    }

    static String attachmentKindForContentType(String contentType) {
        return isSafeBitmap(contentType) ? "IMAGE" : "FILE";
    }

    static String sniffMagic(byte[] header) {
        if (header == null || header.length == 0) return null;
        String magic = HexFormat.of().formatHex(header);
        if (magic.startsWith("89504e470d0a1a0a")) return "image/png";
        if (magic.startsWith("ffd8ff")) return "image/jpeg";
        if (magic.startsWith("474946383761") || magic.startsWith("474946383961")) return "image/gif";
        if (header.length == 12 && magic.startsWith("52494646") && magic.endsWith("57454250")) return "image/webp";
        return null;
    }

    static String normalizeFileName(String name) {
        if (name == null) throw problem(400, "INVALID_ARGUMENT");
        String cleaned = name.replaceAll("[\\p{Cc}/\\\\]", "_");
        if (cleaned.isBlank() || cleaned.codePointCount(0, cleaned.length()) > 255) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return cleaned;
    }

    static String normalizeDeclaredContentType(String supplied) {
        if (supplied == null || supplied.isBlank()) {
            return "application/octet-stream";
        }
        String trimmed = supplied.trim();
        if (trimmed.length() > 128) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        try {
            var media = MediaType.parseMediaType(trimmed);
            if (media.isWildcardType() || media.isWildcardSubtype()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            return media.toString();
        } catch (IllegalArgumentException invalid) {
            throw problem(400, "INVALID_ARGUMENT");
        }
    }

    static String rfc5987Encode(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if (isRfc5987AttrChar(unsigned)) {
                out.append((char) unsigned);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(Character.forDigit((unsigned >> 4) & 0xF, 16)));
                out.append(Character.toUpperCase(Character.forDigit(unsigned & 0xF, 16)));
            }
        }
        return out.toString();
    }

    private static boolean isRfc5987AttrChar(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '!' || c == '#' || c == '$' || c == '&' || c == '+'
                || c == '-' || c == '.' || c == '^' || c == '_' || c == '`'
                || c == '|' || c == '~';
    }

    static void validateAttachmentRow(Map<String, Object> row, String roomId, String actorId,
                                      BigInteger uploaderMemberEpoch, Instant now) {
        if (!roomId.equals(row.get("room_id")) || !actorId.equals(row.get("uploader_id"))) {
            throw problem(404, "ATTACHMENT_NOT_FOUND");
        }
        if (uploaderMemberEpoch != null) {
            Object rowEpoch = row.get("uploader_member_epoch");
            if (rowEpoch == null || !uploaderMemberEpoch.toString().equals(rowEpoch.toString())) {
                throw problem(404, "ATTACHMENT_NOT_FOUND");
            }
        }
        String state = (String) row.get("state");
        if ("PENDING".equals(state)) {
            Instant uploadBy = DirectRoomsController.toUtcInstant(row.get("upload_by"));
            if (uploadBy == null || !now.isBefore(uploadBy)) {
                throw problem(410, "ATTACHMENT_EXPIRED");
            }
            return;
        }
        Instant expiresAt = DirectRoomsController.toUtcInstant(row.get("expires_at"));
        if (expiresAt != null && !now.isBefore(expiresAt)) {
            throw problem(410, "ATTACHMENT_EXPIRED");
        }
        throw problem(409, "ATTACHMENT_ALREADY_BOUND");
    }

    private Timestamp dbNow() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(3)", Timestamp.class);
    }
}
