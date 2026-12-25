package io.huaaichat.attachment;

import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import io.minio.http.Method;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnRole(AichatRole.CORE)
class MinioObjectStorage implements ObjectStoragePort {
    private final MinioClient client;
    private final String bucket;

    MinioObjectStorage(String endpoint, String accessKey, String secretKey, String bucket) {
        this(endpoint, accessKey, secretKey, bucket, "us-east-1");
    }

    @Autowired
    MinioObjectStorage(@Value("${aichat.storage.endpoint}") String endpoint,
                       @Value("${aichat.storage.access-key}") String accessKey,
                       @Value("${aichat.storage.secret-key}") String secretKey,
                       @Value("${aichat.storage.bucket}") String bucket,
                       @Value("${aichat.storage.region:us-east-1}") String region) {
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("aichat.storage.region must not be blank");
        }
        this.client = MinioClient.builder()
                .endpoint(endpoint)
                .region(region.trim())
                .credentials(accessKey, secretKey)
                .build();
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
        } catch (ErrorResponseException failure) {
            if (isNotFound(failure)) {
                throw new ObjectNotFoundException("Object not found: " + key, failure);
            }
            throw new IOException("Object storage download failed", failure);
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage download failed", failure);
        }
    }

    @Override
    public InputStream getRange(Area area, String id, long offset, long length) throws IOException {
        String key = area.key(id);
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(key)
                    .offset(offset).length(length).build());
        } catch (ErrorResponseException failure) {
            if (isNotFound(failure)) {
                throw new ObjectNotFoundException("Object not found: " + key, failure);
            }
            throw new IOException("Object storage range download failed", failure);
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage range download failed", failure);
        }
    }

    @Override
    public ObjectStat statObject(Area area, String id) throws IOException {
        String key = area.key(id);
        try {
            var response = client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            return new ObjectStat(response.size(), response.contentType());
        } catch (ErrorResponseException failure) {
            if (isNotFound(failure)) {
                throw new ObjectNotFoundException("Object not found: " + key, failure);
            }
            throw new IOException("Object storage metadata failed", failure);
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage metadata failed", failure);
        }
    }

    @Override
    public void copyObject(Area sourceArea, String sourceId, Area targetArea, String targetId) throws IOException {
        String sourceKey = sourceArea.key(sourceId);
        String targetKey = targetArea.key(targetId);
        try {
            client.copyObject(CopyObjectArgs.builder()
                    .bucket(bucket)
                    .object(targetKey)
                    .source(CopySource.builder().bucket(bucket).object(sourceKey).build())
                    .build());
        } catch (ErrorResponseException failure) {
            if (isNotFound(failure)) {
                throw new ObjectNotFoundException("Source object not found: " + sourceKey, failure);
            }
            throw new IOException("Object storage copy failed", failure);
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage copy failed", failure);
        }
    }

    @Override
    public String presignPut(Area area, String id, long byteSize, String contentType, Duration expiry) throws IOException {
        String key = area.key(id);
        int seconds = expirySeconds(expiry);
        var headers = new LinkedHashMap<String, String>();
        headers.put("Content-Type", contentType);
        headers.put("Content-Length", Long.toString(byteSize));
        try {
            return client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.PUT)
                    .bucket(bucket)
                    .object(key)
                    .expiry(seconds, TimeUnit.SECONDS)
                    .extraHeaders(headers)
                    .build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage presign PUT failed", failure);
        }
    }

    @Override
    public String presignGet(Area area, String id, Duration expiry, Map<String, String> responseQueryParams) throws IOException {
        String key = area.key(id);
        int seconds = expirySeconds(expiry);
        var builder = GetPresignedObjectUrlArgs.builder()
                .method(Method.GET)
                .bucket(bucket)
                .object(key)
                .expiry(seconds, TimeUnit.SECONDS);
        if (responseQueryParams != null && !responseQueryParams.isEmpty()) {
            builder.extraQueryParams(responseQueryParams);
        }
        try {
            return client.getPresignedObjectUrl(builder.build());
        } catch (MinioException | GeneralSecurityException failure) {
            throw new IOException("Object storage presign GET failed", failure);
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
            throw new IOException("Object storage delete failed", failure);
        }
    }

    private static int expirySeconds(Duration expiry) {
        if (expiry == null || expiry.isZero() || expiry.isNegative()) {
            throw new IllegalArgumentException("Presign expiry must be positive");
        }
        long seconds = expiry.toSeconds();
        if (seconds < 1 || seconds > 7 * 24 * 3600) {
            throw new IllegalArgumentException("Presign expiry out of bounds");
        }
        return (int) seconds;
    }

    private static boolean isNotFound(ErrorResponseException failure) {
        if (failure.response() != null && failure.response().code() == 404) {
            return true;
        }
        String code = failure.errorResponse() == null ? null : failure.errorResponse().code();
        return "NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NotFound".equals(code);
    }
}
