package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.FaceData;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.repository.FaceDataRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * V156: Dọn dẹp định kỳ ảnh bằng chứng sự cố (INCIDENT_IMAGE_RETENTION_DAYS) và ảnh / sinh trắc khuôn mặt
 * của tài khoản đã xóa mềm quá hạn (DELETED_USER_FACE_RETENTION_DAYS).
 * <p>
 * Quy tắc an toàn:
 * <ul>
 *   <li>Mỗi lần chạy đọc lại thời hạn qua {@link SystemConfigService#getIntWithinBounds(ConfigKey)}; giá trị &lt; 1 thì bỏ qua.</li>
 *   <li>Xóa object trên MinIO trước; chỉ khi xóa MinIO thành công mới xóa cột URL / dòng {@code face_data} trong DB
 *       (nếu MinIO mất kết nối tạm thời thì giữ nguyên để lần quét sau tự thử lại, không để sót file mồ côi).</li>
 *   <li>Đối với sự cố: chỉ xóa {@code image_url} và {@code evidence_image_url}, giữ nguyên bản ghi sự cố phục vụ báo cáo / thống kê.</li>
 *   <li>Đối với khuôn mặt: chỉ xóa khi tài khoản đã xóa mềm quá hạn và không có tài khoản đang hoạt động nào mang cùng {@code user_code}.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaRetentionService {

    static final int BATCH_SIZE = 200;

    private final SecurityIncidentRepository incidentRepository;
    private final FaceDataRepository faceDataRepository;
    private final MinioStorageService minioStorageService;
    private final SystemConfigService systemConfigService;

    @Autowired(required = false)
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public void purgeExpiredMedia(OffsetDateTime now) {
        OffsetDateTime effectiveNow = now != null ? now : OffsetDateTime.now();
        try {
            purgeExpiredIncidentImages(effectiveNow);
        } catch (Exception e) {
            log.error("[MEDIA RETENTION] Lỗi khi dọn ảnh bằng chứng sự cố quá hạn: {}", e.getMessage(), e);
        }
        try {
            purgeExpiredDeletedUserFaces(effectiveNow);
        } catch (Exception e) {
            log.error("[MEDIA RETENTION] Lỗi khi dọn ảnh khuôn mặt tài khoản đã xóa quá hạn: {}", e.getMessage(), e);
        }
    }

    public int purgeExpiredIncidentImages(OffsetDateTime now) {
        int retentionDays = systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_IMAGE_RETENTION_DAYS);
        if (retentionDays < 1) {
            log.warn("INCIDENT_IMAGE_RETENTION_DAYS = {} không hợp lệ, bỏ qua lần dọn ảnh sự cố", retentionDays);
            return 0;
        }
        OffsetDateTime cutoff = now.minusDays(retentionDays);
        List<SecurityIncident> candidates = incidentRepository.findIncidentsWithImagesBefore(
                cutoff, PageRequest.of(0, BATCH_SIZE));
        int cleaned = 0;
        for (SecurityIncident candidate : candidates) {
            boolean clearMain = candidate.getImageUrl() != null
                    && minioStorageService.deleteEvidenceObjectByUrl(candidate.getImageUrl());
            boolean clearEvidence = candidate.getEvidenceImageUrl() != null
                    && minioStorageService.deleteEvidenceObjectByUrl(candidate.getEvidenceImageUrl());
            if (!clearMain && !clearEvidence) {
                continue;
            }
            UUID incidentId = candidate.getId();
            Boolean updated = inNewTx(() -> {
                SecurityIncident fresh = incidentRepository.findById(incidentId).orElse(null);
                if (fresh == null) {
                    return false;
                }
                boolean changed = false;
                if (clearMain && fresh.getImageUrl() != null) {
                    fresh.setImageUrl(null);
                    changed = true;
                }
                if (clearEvidence && fresh.getEvidenceImageUrl() != null) {
                    fresh.setEvidenceImageUrl(null);
                    changed = true;
                }
                if (changed) {
                    incidentRepository.save(fresh);
                }
                return changed;
            });
            if (Boolean.TRUE.equals(updated)) {
                cleaned++;
            }
        }
        log.info("[MEDIA RETENTION] Đã dọn ảnh của {} sự cố cũ hơn {} ngày (trước {})", cleaned, retentionDays, cutoff);
        return cleaned;
    }

    public int purgeExpiredDeletedUserFaces(OffsetDateTime now) {
        int retentionDays = systemConfigService.getIntWithinBounds(ConfigKey.DELETED_USER_FACE_RETENTION_DAYS);
        if (retentionDays < 1) {
            log.warn("DELETED_USER_FACE_RETENTION_DAYS = {} không hợp lệ, bỏ qua lần dọn ảnh khuôn mặt", retentionDays);
            return 0;
        }
        OffsetDateTime cutoff = now.minusDays(retentionDays);
        List<FaceData> expiredFaces = faceDataRepository.findExpiredDeletedUserFaces(
                cutoff, PageRequest.of(0, BATCH_SIZE));
        int deleted = 0;
        for (FaceData face : expiredFaces) {
            String code = face.getCode();
            if (code == null || code.isBlank()) {
                continue;
            }
            if (!minioStorageService.deleteFaceImage(code)) {
                continue;
            }
            UUID faceId = face.getId();
            Boolean removed = inNewTx(() -> {
                if (!faceDataRepository.existsById(faceId)) {
                    return false;
                }
                faceDataRepository.deleteById(faceId);
                return true;
            });
            if (Boolean.TRUE.equals(removed)) {
                deleted++;
            }
        }
        if (deleted > 0 && aiFaceCacheRefreshNotifier != null) {
            aiFaceCacheRefreshNotifier.notifyAfterCommit();
        }
        log.info("[MEDIA RETENTION] Đã xóa {} hồ sơ khuôn mặt của tài khoản xóa mềm quá {} ngày (trước {})",
                deleted, retentionDays, cutoff);
        return deleted;
    }

    private <T> T inNewTx(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx.execute(status -> action.get());
    }
}
