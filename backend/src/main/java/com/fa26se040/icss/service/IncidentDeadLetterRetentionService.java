package com.fa26se040.icss.service;

import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * Gọi từ tác vụ hằng ngày MediaRetentionScheduler.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentDeadLetterRetentionService {

    private final IncidentDeadLetterRepository deadLetterRepository;
    private final SystemConfigService systemConfigService;

    @Transactional
    public int purgeExpiredReviewed(OffsetDateTime now) {
        int retentionDays = systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS);
        if (retentionDays < 1) {
            log.warn("INCIDENT_DEAD_LETTER_RETENTION_DAYS = {} không hợp lệ, bỏ qua lần dọn tin MQTT sự cố lỗi", retentionDays);
            return 0;
        }
        OffsetDateTime cutoff = (now != null ? now : OffsetDateTime.now()).minusDays(retentionDays);
        int deleted = deadLetterRepository.deleteReviewedBefore(cutoff);
        log.info("[DEAD-LETTER RETENTION] Đã xóa {} tin MQTT sự cố lỗi đã xem cũ hơn {} ngày (trước {})",
                deleted, retentionDays, cutoff);
        return deleted;
    }
}
