package io.huaaichat.v2.attachment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.huaaichat.v2.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.v2.attachment.ObjectStoragePort.Area.AVATARS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ObjectStorageTest {
    @Test
    void keysKeepTheTwoNamespacesSeparate() {
        assertEquals("attachments/smoke", ATTACHMENTS.key("smoke"));
        assertEquals("avatars/smoke", AVATARS.key("smoke"));
        assertThrows(IllegalArgumentException.class, () -> AVATARS.key("../attachments/smoke"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AICHAT_STORAGE_ENDPOINT", matches = ".+")
    void writesReadsAndDeletesBothPrefixesInMinio() throws IOException {
        ObjectStoragePort storage = new MinioObjectStorage(System.getenv("AICHAT_STORAGE_ENDPOINT"),
                System.getenv("AICHAT_STORAGE_ACCESS_KEY"), System.getenv("AICHAT_STORAGE_SECRET_KEY"),
                System.getenv("AICHAT_STORAGE_BUCKET"));
        String id = UUID.randomUUID().toString();
        byte[] attachment = "attachment smoke".getBytes(StandardCharsets.UTF_8);
        byte[] avatar = "avatar smoke".getBytes(StandardCharsets.UTF_8);
        try {
            storage.putObject(ATTACHMENTS, id, new ByteArrayInputStream(attachment), attachment.length, "text/plain");
            storage.putObject(AVATARS, id, new ByteArrayInputStream(avatar), avatar.length, "text/plain");
            try (var content = storage.getObject(ATTACHMENTS, id)) {
                assertArrayEquals(attachment, content.readAllBytes());
            }
            try (var content = storage.getObject(AVATARS, id)) {
                assertArrayEquals(avatar, content.readAllBytes());
            }
        } finally {
            storage.deleteObject(ATTACHMENTS, id);
            storage.deleteObject(AVATARS, id);
        }
        assertThrows(IOException.class, () -> storage.getObject(ATTACHMENTS, id).close());
        assertThrows(IOException.class, () -> storage.getObject(AVATARS, id).close());
    }
}
