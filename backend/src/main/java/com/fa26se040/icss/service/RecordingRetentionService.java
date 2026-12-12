package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.CameraRecording;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.RecordingStatus;
import com.fa26se040.icss.enums.RecordingType;
import com.fa26se040.icss.repository.CameraRecordingRepository;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * G1: job dọn video ghi hình / bằng chứng trên MinIO. Backend là nơi quyết định xoá file: xoá object MinIO TRƯỚC, chỉ khi
 * MinIO xác nhận mới đánh dòng {@code camera_recordings} thành DELETED. Trước đây Backend chỉ đánh DELETED theo tin
 * RECORDING_DELETED do edge gửi ({@code CameraRecordingService.markRecordingDeletedByStorageKey}) mà không đụng MinIO, nên
 * có dòng DELETED nhưng file vẫn còn.
 * <p>
 * Quy tắc (mỗi lượt đọc lại cấu hình, đổi trên màn Cấu hình có hiệu lực ở lượt sau):
 * <ul>
 *   <li>Video KHÔNG gắn sự cố: xoá khi quá {@code RECORDING_RETENTION_HOURS} kể từ end_time.</li>
 *   <li>Video gắn sự cố đã đóng (RESOLVED_*): xoá khi quá {@code EVIDENCE_RETENTION_DAYS} kể từ resolved_at. Video bằng chứng
 *       mất liên kết sự cố: tính theo EVIDENCE_RETENTION_DAYS từ end_time (không xoá theo giờ vì có thể là bằng chứng thật).</li>
 *   <li>Video gắn sự cố NEW / CLAIMED: không bao giờ xoá tự động, kể cả quá hạn.</li>
 *   <li>Mỗi video xoá kèm ảnh .jpg cùng tên. Xoá MinIO lỗi (bất kỳ object nào) -> giữ nguyên READY, lần sau thử lại.</li>
 *   <li>File mồ côi (có trong MinIO, không dòng DB nào giữ) quá hạn ở bucket camera-recordings và security-evidence: xoá.
 *       Dòng đã DELETED không còn giữ file. Không bao giờ xoá object mà dòng của sự cố NEW / CLAIMED trỏ tới, hay ảnh
 *       được sự cố tham chiếu (ảnh sự cố do {@link MediaRetentionService} dọn theo INCIDENT_IMAGE_RETENTION_DAYS).</li>
 * </ul>
 * Dùng thẳng bean {@link MinioClient} để xoá (không sửa MinioStorageService); danh sách bucket / listObjects lấy từ
 * {@link MinioStorageService}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecordingRetentionService {

    /** Số dòng camera_recordings xử lý tối đa mỗi lượt cho mỗi loại (định kỳ / bằng chứng). Phần còn lại để lượt sau. */
    static final int MAX_RECORDINGS_PER_RUN = 200;
    /** Số file mồ côi xoá tối đa mỗi lượt (cộng cả hai bucket). */
    static final int MAX_ORPHANS_PER_RUN = 500;
    /**
     * Số object duyệt tối đa mỗi bucket mỗi lượt: MinIO liệt kê theo thứ tự tên nên một bucket cực lớn chỉ được quét phần đầu
     * ở mỗi lượt; bucket này giữ video theo giờ nên thực tế nhỏ. Giới hạn để một lượt không treo khi bucket phình to.
     */
    static final int MAX_SCANNED_PER_BUCKET = 5000;
    /** MinIO lỗi liên tiếp từng này lần thì bỏ lượt (tránh hàng trăm dòng log lỗi khi MinIO sập). */
    static final int MAX_CONSECUTIVE_FAILURES = 5;
    /** Thời gian chờ tối thiểu cho file mồ côi ở bucket camera-recordings: file vừa upload có thể chưa kịp có dòng DB. */
    static final long ORPHAN_MIN_GRACE_MINUTES = 60;

    private static final List<IncidentStatus> CLOSED_STATUSES =
            List.of(IncidentStatus.RESOLVED_VERIFIED, IncidentStatus.RESOLVED_DISMISSED);
    private static final List<IncidentStatus> OPEN_STATUSES = List.of(IncidentStatus.NEW, IncidentStatus.CLAIMED);

    /** Kết quả một lượt, dùng cho log và test. */
    public record RunSummary(int expiredDeleted, int expiredFailed, int expiredKept,
                          int orphansDeleted, int orphansFailed, int orphansScanned) {
    }

    private final CameraRecordingRepository recordingRepository;
    private final MinioClient minioClient;
    private final MinioStorageService minioStorageService;
    private final SystemConfigService systemConfigService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public RunSummary purge(OffsetDateTime now) {
        OffsetDateTime effectiveNow = now != null ? now : OffsetDateTime.now();
        double hours = systemConfigService.getDoubleWithinBounds(ConfigKey.RECORDING_RETENTION_HOURS);
        int days = systemConfigService.getIntWithinBounds(ConfigKey.EVIDENCE_RETENTION_DAYS);

        Counter expired = new Counter();
        try {
            purgeExpiredRecordings(effectiveNow, hours, days, expired);
        } catch (Exception e) {
            log.error("[RECORDING RETENTION] Lỗi khi dọn video quá hạn: {}", e.getMessage(), e);
        }
        Counter orphans = new Counter();
        try {
            purgeOrphans(effectiveNow, hours, days, orphans);
        } catch (Exception e) {
            log.error("[RECORDING RETENTION] Lỗi khi dọn file mồ côi: {}", e.getMessage(), e);
        }
        log.info("[RECORDING RETENTION] Video quá hạn: xoá {}, lỗi MinIO (giữ READY, thử lại) {}, giữ lại {}; "
                        + "file mồ côi: xoá {}, lỗi {}, đã duyệt {} (RECORDING_RETENTION_HOURS={}, EVIDENCE_RETENTION_DAYS={})",
                expired.deleted, expired.failed, expired.kept, orphans.deleted, orphans.failed, orphans.scanned, hours, days);
        return new RunSummary(expired.deleted, expired.failed, expired.kept, orphans.deleted, orphans.failed, orphans.scanned);
    }

    // ------------------------------------------------------------------ video có dòng DB

    private void purgeExpiredRecordings(OffsetDateTime now, double hours, int days, Counter counter) {
        if (hours > 0) {
            OffsetDateTime cutoff = now.minusSeconds(Math.round(hours * 3600));
            deleteRows(recordingRepository.findExpiredPeriodicRecordings(cutoff, PageRequest.of(0, MAX_RECORDINGS_PER_RUN)), counter);
        } else {
            log.warn("RECORDING_RETENTION_HOURS = {} không hợp lệ, bỏ qua dọn video định kỳ", hours);
        }
        if (days >= 1) {
            OffsetDateTime cutoff = now.minusDays(days);
            deleteRows(recordingRepository.findExpiredEvidenceRecordings(cutoff, CLOSED_STATUSES,
                    PageRequest.of(0, MAX_RECORDINGS_PER_RUN)), counter);
        } else {
            log.warn("EVIDENCE_RETENTION_DAYS = {} không hợp lệ, bỏ qua dọn video bằng chứng", days);
        }
    }

    private void deleteRows(List<CameraRecording> rows, Counter counter) {
        int consecutiveFailures = 0;
        for (CameraRecording row : rows) {
            if (isProtected(row)) {
                counter.kept++;
                continue;
            }
            String bucket = resolveBucket(row);
            if (bucket == null) {
                log.warn("[RECORDING RETENTION] Bỏ qua {}: bucket [{}] không phải bucket ghi hình / bằng chứng", row.getStorageKey(),
                        row.getStorageBucket());
                counter.kept++;
                continue;
            }
            if (removeVideoAndThumbnail(bucket, row.getStorageKey())) {
                consecutiveFailures = 0;
                if (markDeleted(row.getId())) {
                    counter.deleted++;
                }
            } else {
                counter.failed++;
                if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.warn("[RECORDING RETENTION] MinIO lỗi {} lần liên tiếp, bỏ phần còn lại của lượt này", consecutiveFailures);
                    return;
                }
            }
        }
    }

    /**
     * Chốt chặn cuối trên dữ liệu đã nạp (ngoài điều kiện của câu truy vấn): gắn sự cố mà sự cố chưa đóng, hoặc đã đóng nhưng
     * thiếu resolved_at, thì không xoá.
     */
    static boolean isProtected(CameraRecording row) {
        SecurityIncident incident = row.getIncident();
        if (incident == null) {
            return false;
        }
        return !CLOSED_STATUSES.contains(incident.getStatus()) || incident.getResolvedAt() == null;
    }

    private String resolveBucket(CameraRecording row) {
        String recordings = minioStorageService.getRecordingsBucket();
        String evidence = minioStorageService.getEvidenceBucket();
        String bucket = row.getStorageBucket();
        if (bucket == null || bucket.isBlank()) {
            bucket = row.getRecordingType() == RecordingType.INCIDENT_EVIDENCE ? evidence : recordings;
        }
        return bucket != null && (bucket.equals(recordings) || bucket.equals(evidence)) ? bucket : null;
    }

    /** Xoá video rồi ảnh .jpg cùng tên; cả hai phải thành công (xoá object không còn tồn tại vẫn tính thành công). */
    private boolean removeVideoAndThumbnail(String bucket, String videoKey) {
        if (!removeObject(bucket, videoKey)) {
            return false;
        }
        String thumb = thumbnailKey(videoKey);
        return thumb == null || removeObject(bucket, thumb);
    }

    static String thumbnailKey(String videoKey) {
        return videoKey != null && videoKey.toLowerCase().endsWith(".mp4")
                ? videoKey.substring(0, videoKey.length() - 4) + ".jpg" : null;
    }

    private boolean markDeleted(UUID id) {
        Boolean done = inNewTx(() -> {
            CameraRecording fresh = recordingRepository.findById(id).orElse(null);
            if (fresh == null || fresh.getStatus() != RecordingStatus.READY) {
                return false;
            }
            fresh.setStatus(RecordingStatus.DELETED);
            recordingRepository.save(fresh);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    // ------------------------------------------------------------------ file mồ côi

    private void purgeOrphans(OffsetDateTime now, double hours, int days, Counter counter) {
        long recordingGraceMinutes = Math.max(Math.round(hours * 60), ORPHAN_MIN_GRACE_MINUTES);
        sweepBucket(minioStorageService.getRecordingsBucket(), now.minusMinutes(recordingGraceMinutes), counter);
        if (days >= 1) {
            sweepBucket(minioStorageService.getEvidenceBucket(), now.minusDays(days), counter);
        }
    }

    private void sweepBucket(String bucket, OffsetDateTime graceCutoff, Counter counter) {
        if (bucket == null || bucket.isBlank() || counter.deleted >= MAX_ORPHANS_PER_RUN) {
            return;
        }
        Iterable<Result<Item>> objects;
        try {
            objects = minioStorageService.listObjects(bucket, "", true);
        } catch (Exception e) {
            log.warn("[RECORDING RETENTION] Không liệt kê được bucket {}: {}", bucket, e.getMessage());
            return;
        }
        if (objects == null) {
            return;
        }
        int scanned = 0;
        int consecutiveFailures = 0;
        for (Result<Item> result : objects) {
            if (scanned >= MAX_SCANNED_PER_BUCKET || counter.deleted >= MAX_ORPHANS_PER_RUN) {
                break;
            }
            Item item;
            try {
                item = result.get();
            } catch (Exception e) {
                log.warn("[RECORDING RETENTION] Lỗi đọc danh sách bucket {}: {}", bucket, e.getMessage());
                break;
            }
            scanned++;
            counter.scanned++;
            String key = item.objectName();
            if (item.isDir() || key == null || key.isBlank() || item.lastModified() == null
                    || item.lastModified().toOffsetDateTime().isAfter(graceCutoff)) {
                continue;
            }
            if (isReferenced(bucket, key)) {
                continue;
            }
            if (removeObject(bucket, key)) {
                consecutiveFailures = 0;
                counter.deleted++;
            } else {
                counter.failed++;
                if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.warn("[RECORDING RETENTION] MinIO lỗi {} lần liên tiếp, bỏ phần còn lại của bucket {}", consecutiveFailures, bucket);
                    return;
                }
            }
        }
    }

    /**
     * Object còn được giữ: dòng chưa DELETED, dòng của sự cố NEW / CLAIMED (kể cả đã DELETED), ảnh sự cố trỏ tới, hoặc ảnh
     * G2 (xác nhận đến nơi, sự kiện gắn sự cố).
     */
    private boolean isReferenced(String bucket, String key) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add(key);
        if (key.toLowerCase().endsWith(".jpg")) {
            keys.add(key.substring(0, key.length() - 4) + ".mp4");
        }
        for (String k : keys) {
            if (recordingRepository.existsByStorageKeyAndStatusNot(k, RecordingStatus.DELETED)
                    || recordingRepository.existsByStorageKeyAndIncident_StatusIn(k, OPEN_STATUSES)) {
                return true;
            }
        }
        return bucket.equals(minioStorageService.getEvidenceBucket()) && (recordingRepository.existsIncidentImageReference(key)
                || recordingRepository.existsOnSiteImageReference(key));
    }

    // ------------------------------------------------------------------ tiện ích

    private boolean removeObject(String bucket, String key) {
        if (bucket == null || bucket.isBlank() || key == null || key.isBlank()) {
            return false;
        }
        try {
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
            log.info("[RECORDING RETENTION] Đã xoá object {}/{}", bucket, key);
            return true;
        } catch (Exception e) {
            log.error("[RECORDING RETENTION] Không xoá được object {}/{}: {}", bucket, key, e.getMessage());
            return false;
        }
    }

    private <T> T inNewTx(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx.execute(status -> action.get());
    }

    private static final class Counter {
        int deleted;
        int failed;
        int kept;
        int scanned;
    }
}
