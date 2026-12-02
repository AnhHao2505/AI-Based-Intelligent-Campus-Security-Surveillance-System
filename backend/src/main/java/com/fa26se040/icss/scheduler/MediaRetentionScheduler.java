package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.IncidentDeadLetterRetentionService;
import com.fa26se040.icss.service.MediaRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * V156: Tác vụ hằng ngày dọn ảnh sự cố (INCIDENT_IMAGE_RETENTION_DAYS) và ảnh khuôn mặt của tài khoản đã xóa mềm
 * (DELETED_USER_FACE_RETENTION_DAYS). V161: thêm bước dọn tin MQTT sự cố lỗi đã xem (INCIDENT_DEAD_LETTER_RETENTION_DAYS).
 * Mỗi bước bọc try/catch riêng: một bước lỗi không chặn bước còn lại.
 * Cron vận hành cấu hình ở application.yml (icss.scheduler.media-retention-cron).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MediaRetentionScheduler {

    private final MediaRetentionService mediaRetentionService;
    private final IncidentDeadLetterRetentionService deadLetterRetentionService;

    @Scheduled(cron = "${icss.scheduler.media-retention-cron:0 45 2 * * *}")
    public void purge() {
        OffsetDateTime now = OffsetDateTime.now();
        try {
            mediaRetentionService.purgeExpiredMedia(now);
        } catch (Exception e) {
            log.error("[MEDIA RETENTION] Lỗi khi dọn ảnh sự cố / khuôn mặt quá hạn: {}", e.getMessage(), e);
        }
        try {
            deadLetterRetentionService.purgeExpiredReviewed(now);
        } catch (Exception e) {
            log.error("[DEAD-LETTER RETENTION] Lỗi khi dọn tin MQTT sự cố lỗi đã xem quá hạn: {}", e.getMessage(), e);
        }
    }
}
