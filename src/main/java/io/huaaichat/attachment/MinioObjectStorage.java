package io.huaaichat.attachment;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.ListObjectsArgs;
import io.minio.StatObjectArgs;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.MinioException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.security.GeneralSecurityException;

@Component
@ConditionalOnRole(AichatRole.CORE)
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
        String key = area.key(id);
        try {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .stream(input, size, size < 0 ? 5L * 1024 * 1024 : -1).contentType(contentType).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage upload failed", failure);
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
    public InputStream getRange(Area area, String id, long offset, long length) throws IOException {
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(area.key(id))
                    .offset(offset).length(length).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage range download failed", failure);
        }
    }

    @Override
    public void statObject(Area area, String id) throws IOException {
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(area.key(id)).build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage metadata failed", failure);
        }
    }

    @Override
    public List<StoredObject> listAttachments(String after, int limit) throws IOException {
        String prefix = "attachments/";
        var args = ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).maxKeys(limit);
        if (!after.isEmpty()) args.startAfter(prefix + after);
        var objects = new ArrayList<StoredObject>();
        try {
            for (var result : client.listObjects(args.build())) {
                var item = result.get();
                if (item.objectName().startsWith(prefix)) {
                    objects.add(new StoredObject(item.objectName().substring(prefix.length()), item.lastModified().toInstant()));
                }
                if (objects.size() == limit) break;
            }
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage listing failed", failure);
        }
        return objects;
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
