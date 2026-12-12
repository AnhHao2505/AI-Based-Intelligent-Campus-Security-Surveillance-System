package com.fa26se040.icss.service;

import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.ServerSideEncryptionS3;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.Optional;
import java.util.Set;

/**
 * G4 P2+P3: file model AI trong bucket MinIO riêng tư {@code ai-models}. Dùng thẳng bean {@link MinioClient} (không sửa
 * MinioStorageService, theo cách RecordingRetentionService). Bucket tạo lúc khởi động nếu chưa có, không gán policy
 * (mặc định private), bật mã hoá mặc định SSE-S3; mọi lệnh put gửi kèm SSE-S3 như MinioStorageService (NFR-05).
 * Edge đọc / ghi file qua link ký tạm (presigned) do API nội bộ cấp, không có khoá MinIO.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiModelStorageService {

    private static final Set<String> OBJECT_NOT_FOUND_CODES = Set.of("NoSuchKey", "NoSuchObject");

    private final MinioClient minioClient;

    @Value("${minio.bucket.ai-models:ai-models}")
    private String bucket = "ai-models";

    public String getBucket() {
        return bucket;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initBucket() {
        try {
            ensureBucket();
        } catch (Exception e) {
            log.warn("[AI MODEL] Không kiểm / tạo được bucket MinIO {} lúc khởi động: {}", bucket, e.getMessage());
        }
    }

    void ensureBucket() throws Exception {
        if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            log.info("[AI MODEL] Đã tạo bucket MinIO riêng tư {}", bucket);
        }
        MinioBucketEncryption.ensureDefaultEncryption(minioClient, bucket);
    }

    /** Lưu file (stream, biết trước kích thước) có SSE-S3. */
    public void upload(String objectKey, InputStream stream, long size, String contentType) throws Exception {
        ensureBucket();
        try {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(stream, size, -1)
                    .contentType(contentType != null ? contentType : "application/octet-stream")
                    .sse(new ServerSideEncryptionS3())
                    .build());
        } catch (ErrorResponseException e) {
            throw MinioBucketEncryption.onEncryptedPutFailure(bucket, objectKey, e);
        }
    }

    /** Kích thước object; không có -> empty. Lỗi khác (MinIO không tới được) ném ra. */
    public Optional<Long> sizeOf(String objectKey) throws Exception {
        try {
            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build());
            return Optional.of(stat.size());
        } catch (ErrorResponseException e) {
            if (e.errorResponse() != null && OBJECT_NOT_FOUND_CODES.contains(e.errorResponse().code())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /** Xoá object; lỗi chỉ WARN (file mồ côi, không chặn nghiệp vụ). */
    public boolean removeQuietly(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return true;
        }
        try {
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
            return true;
        } catch (Exception e) {
            log.warn("[AI MODEL] Không xoá được {}/{}: {}", bucket, objectKey, e.getMessage());
            return false;
        }
    }

    public String presignedGetUrl(String objectKey, int ttlSeconds) throws Exception {
        return presign(Method.GET, objectKey, ttlSeconds);
    }

    public String presignedPutUrl(String objectKey, int ttlSeconds) throws Exception {
        return presign(Method.PUT, objectKey, ttlSeconds);
    }

    private String presign(Method method, String objectKey, int ttlSeconds) throws Exception {
        return minioClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                .method(method)
                .bucket(bucket)
                .object(objectKey)
                .expiry(ttlSeconds)
                .build());
    }
}
