package io.huaaichat.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface ObjectStoragePort {
    enum Area {
        STAGING("staging/"), ATTACHMENTS("attachments/"), AVATARS("avatars/");

        private final String prefix;

        Area(String prefix) {
            this.prefix = prefix;
        }

        public String key(String id) {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid object identifier");
            }
            return prefix + id;
        }
    }

    record ObjectStat(long sizeBytes, String contentType) {}

    record StoredObject(String id, Instant modifiedAt) {}

    final class ObjectNotFoundException extends IOException {
        public ObjectNotFoundException(String message) {
            super(message);
        }

        public ObjectNotFoundException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    void putObject(Area area, String id, InputStream input, long size, String contentType) throws IOException;

    /** The caller closes the returned stream. */
    InputStream getObject(Area area, String id) throws IOException;

    InputStream getRange(Area area, String id, long offset, long length) throws IOException;

    ObjectStat statObject(Area area, String id) throws IOException;

    void copyObject(Area sourceArea, String sourceId, Area targetArea, String targetId) throws IOException;

    String presignPut(Area area, String id, long byteSize, String contentType, Duration expiry) throws IOException;

    String presignGet(Area area, String id, Duration expiry, Map<String, String> responseQueryParams) throws IOException;

    List<StoredObject> listAttachments(String after, int limit) throws IOException;

    void deleteObject(Area area, String id) throws IOException;
}
