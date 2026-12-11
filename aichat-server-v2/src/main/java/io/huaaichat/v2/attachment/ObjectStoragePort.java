package io.huaaichat.v2.attachment;

import java.io.IOException;
import java.io.InputStream;

public interface ObjectStoragePort {
    enum Area {
        ATTACHMENTS("attachments/"), AVATARS("avatars/");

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

    void putObject(Area area, String id, InputStream input, long size, String contentType) throws IOException;

    /** The caller closes the returned stream. */
    InputStream getObject(Area area, String id) throws IOException;

    void deleteObject(Area area, String id) throws IOException;
}
