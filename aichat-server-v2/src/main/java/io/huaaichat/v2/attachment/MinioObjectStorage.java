package io.huaaichat.v2.attachment;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.MinioException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;

@Component
class MinioObjectStorage implements ObjectStoragePort {
    private final MinioClient client;
    private final String bucket;

    MinioObjectStorage(@Value("${aichat.storage.endpoint}") String endpoint,
                       @Value("${aichat.storage.access-key}") String accessKey,
                       @Value("${aichat.storage.secret-key}") String secretKey,
                       @Value("${aichat.storage.bucket}") String bucket) {
        this.client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        this.bucket = bucket;
    }

    @Override
    public void putObject(Area area, String id, InputStream input, long size, String contentType) throws IOException {
        if (size < 0) {
            throw new IllegalArgumentException("Object size must be known");
        }
        String key = area.key(id);
        try {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .stream(input, size, -1).contentType(contentType).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage upload failed");
        }
    }

    @Override
    public InputStream getObject(Area area, String id) throws IOException {
        String key = area.key(id);
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage download failed");
        }
    }

    @Override
    public void deleteObject(Area area, String id) throws IOException {
        String key = area.key(id);
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage delete failed");
        }
    }
}
