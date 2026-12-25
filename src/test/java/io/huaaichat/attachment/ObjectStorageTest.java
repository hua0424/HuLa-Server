package io.huaaichat.attachment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.huaaichat.attachment.ObjectStoragePort.Area.ATTACHMENTS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.AVATARS;
import static io.huaaichat.attachment.ObjectStoragePort.Area.STAGING;
import static org.junit.jupiter.api.Assertions.*;

class ObjectStorageTest {
    @Test
    void keysKeepTheThreeNamespacesSeparateAndPresignIsOfflineWithStaticRegion() throws IOException {
        assertEquals("staging/smoke", STAGING.key("smoke"));
        assertEquals("attachments/smoke", ATTACHMENTS.key("smoke"));
        assertEquals("avatars/smoke", AVATARS.key("smoke"));
        assertThrows(IllegalArgumentException.class, () -> AVATARS.key("../attachments/smoke"));
        assertThrows(IllegalArgumentException.class, () -> STAGING.key("../attachments/smoke"));

        // Unreachable endpoint + static region: presignPut and presignGet MUST compute SigV4 purely offline (zero network I/O).
        ObjectStoragePort offline = new MinioObjectStorage(
                "http://127.0.0.1:1", "ak-test", "sk-test", "aichat-v2", "us-east-1");
        String putUrl = offline.presignPut(STAGING, "att_offline", 128L, "image/png", Duration.ofSeconds(900));
        assertTrue(putUrl.startsWith("http://127.0.0.1:1/aichat-v2/staging/att_offline?"));
        assertTrue(putUrl.contains("X-Amz-Credential=ak-test%2F"));
        assertTrue(putUrl.contains("%2Fus-east-1%2Fs3%2Faws4_request"));
        assertTrue(putUrl.contains("X-Amz-SignedHeaders=content-length%3Bcontent-type%3Bhost"));
        assertFalse(putUrl.contains("x-amz-checksum-sha256"));

        String getUrl = offline.presignGet(ATTACHMENTS, "att_offline", Duration.ofSeconds(90), Map.of(
                "response-content-disposition", "attachment; filename*=UTF-8''doc.html",
                "response-content-type", "application/octet-stream"));
        assertTrue(getUrl.startsWith("http://127.0.0.1:1/aichat-v2/attachments/att_offline?"));
        assertTrue(getUrl.contains("response-content-disposition="));
        assertTrue(getUrl.contains("response-content-type=application%2Foctet-stream"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AICHAT_STORAGE_ENDPOINT", matches = ".+")
    void presignPutStagingCopyAndPresignGetWorkAgainstMinio() throws Exception {
        String region = System.getenv().getOrDefault("AICHAT_STORAGE_REGION", "us-east-1");
        ObjectStoragePort storage = new MinioObjectStorage(System.getenv("AICHAT_STORAGE_ENDPOINT"),
                System.getenv("AICHAT_STORAGE_ACCESS_KEY"), System.getenv("AICHAT_STORAGE_SECRET_KEY"),
                System.getenv("AICHAT_STORAGE_BUCKET"), region);
        String id = "att_" + UUID.randomUUID();
        byte[] attachment = "attachment smoke via presigned put".getBytes(StandardCharsets.UTF_8);
        byte[] avatar = "avatar smoke".getBytes(StandardCharsets.UTF_8);
        var http = HttpClient.newHttpClient();
        try {
            // 1. Presigned PUT to staging/
            String putUrl = storage.presignPut(STAGING, id, attachment.length, "text/plain", Duration.ofSeconds(300));
            var putResp = http.send(HttpRequest.newBuilder(URI.create(putUrl))
                    .header("Content-Type", "text/plain")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(attachment))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, putResp.statusCode());

            // 2. statObject + copyObject(STAGING -> ATTACHMENTS)
            var stat = storage.statObject(STAGING, id);
            assertEquals(attachment.length, stat.sizeBytes());
            storage.copyObject(STAGING, id, ATTACHMENTS, id);

            // 3. Presigned GET from attachments/ with forced attachment & octet-stream headers
            String getUrl = storage.presignGet(ATTACHMENTS, id, Duration.ofSeconds(90), Map.of(
                    "response-content-disposition", "attachment; filename*=UTF-8''smoke.txt",
                    "response-content-type", "application/octet-stream"));
            var getResp = http.send(HttpRequest.newBuilder(URI.create(getUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, getResp.statusCode());
            assertArrayEquals(attachment, getResp.body());
            assertEquals("application/octet-stream", getResp.headers().firstValue("Content-Type").orElse(""));
            assertTrue(getResp.headers().firstValue("Content-Disposition").orElse("").contains("attachment"));

            // 4. Avatar direct put/get remains functional
            storage.putObject(AVATARS, id, new ByteArrayInputStream(avatar), avatar.length, "image/png");
            try (var content = storage.getObject(AVATARS, id)) {
                assertArrayEquals(avatar, content.readAllBytes());
            }
        } finally {
            storage.deleteObject(STAGING, id);
            storage.deleteObject(ATTACHMENTS, id);
            storage.deleteObject(AVATARS, id);
        }
        assertThrows(ObjectStoragePort.ObjectNotFoundException.class, () -> storage.statObject(ATTACHMENTS, id));
        assertThrows(ObjectStoragePort.ObjectNotFoundException.class, () -> storage.getObject(AVATARS, id).close());
    }
}
