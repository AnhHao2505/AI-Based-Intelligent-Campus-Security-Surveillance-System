package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.context.AuditContext;
import com.fa26se040.icss.dto.accesscontrol.snapshot.IncidentDeadLetterPurgeAuditSnapshot;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * V161: dọn tin MQTT sự cố lỗi (dead-letter, V157) đã được ADMIN xem quá INCIDENT_DEAD_LETTER_RETENTION_DAYS ngày.
 * <ul>
 *   <li>Chỉ xóa bản ghi REVIEWED; mốc tính là reviewed_at, thiếu thì received_at.</li>
 *   <li>Bản ghi NEW (chưa ai xem) không bao giờ bị xóa, dù cũ đến đâu.</li>
 *   <li>Thời hạn đọc lại mỗi lần chạy qua {@link SystemConfigService#getIntWithinBounds(ConfigKey)}; giá trị &lt; 1 thì bỏ qua.</li>
 * </ul>
 * Mỗi lần chạy có xoá được ít nhất một bản ghi thì ghi MỘT bản ghi audit PURGE (actor hệ thống: số bản ghi đã xoá, thời hạn
 * lưu, mốc cắt) cùng transaction với lệnh xoá; ghi audit lỗi thì lệnh xoá cũng rollback. Không xoá gì thì không ghi audit.
 * Gọi từ tác vụ hằng ngày MediaRetentionScheduler.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentDeadLetterRetentionService {

    private final IncidentDeadLetterRepository deadLetterRepository;
    private final SystemConfigService systemConfigService;
    private final AuditService auditService;

    /** Nguồn (actor_source) của bản ghi audit do tác vụ dọn dẹp ghi. */
    static final String AUDIT_SOURCE = "INCIDENT_DEAD_LETTER_RETENTION";

    @Value("${icss.technical.incident-dead-letter-retention-days:30}")
    private int retentionDaysConfig = TechnicalDefaults.INCIDENT_DEAD_LETTER_RETENTION_DAYS;

    @Transactional
    public int purgeExpiredReviewed(OffsetDateTime now) {
        int configured = retentionDaysConfig;
        if (configured < 1) {
            log.warn("icss.technical.incident-dead-letter-retention-days = {} không hợp lệ, bỏ qua lần dọn tin MQTT sự cố lỗi", configured);
            return 0;
        }
        final int retentionDays;
        if (configured < 7 || configured > 365) {
            log.warn("icss.technical.incident-dead-letter-retention-days = {} ngoài khoảng [7, 365], dùng mặc định {}",
                    configured, TechnicalDefaults.INCIDENT_DEAD_LETTER_RETENTION_DAYS);
            retentionDays = TechnicalDefaults.INCIDENT_DEAD_LETTER_RETENTION_DAYS;
        } else {
            retentionDays = configured;
        }
        OffsetDateTime cutoff = (now != null ? now : OffsetDateTime.now()).minusDays(retentionDays);
        int deleted = deadLetterRepository.deleteReviewedBefore(cutoff);
        if (deleted > 0) {
            // Không có một đối tượng duy nhất để ghi target_id: dùng tên nguồn tác vụ; chi tiết nằm ở snapshot
            AuditContext.runAsSystem(AUDIT_SOURCE, () -> {
                auditService.record(AuditTargetType.INCIDENT_DEAD_LETTER, AuditAction.PURGE, AUDIT_SOURCE, null, null,
                        null, new IncidentDeadLetterPurgeAuditSnapshot(deleted, retentionDays, cutoff), null,
                        com.fa26se040.icss.dto.audit.AuditActor.system(AUDIT_SOURCE));
            });
        }
        log.info("[DEAD-LETTER RETENTION] Đã xóa {} tin MQTT sự cố lỗi đã xem cũ hơn {} ngày (trước {})",
                deleted, retentionDays, cutoff);
        return deleted;
    }
}
