package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.MediaRetentionService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * V156: Tác vụ hằng ngày dọn ảnh sự cố (INCIDENT_IMAGE_RETENTION_DAYS) và ảnh khuôn mặt của tài khoản đã xóa mềm
 * (DELETED_USER_FACE_RETENTION_DAYS). Cron vận hành cấu hình ở application.yml (icss.scheduler.media-retention-cron).
 */
@Component
@RequiredArgsConstructor
public class MediaRetentionScheduler {

    private final MediaRetentionService mediaRetentionService;

    @Scheduled(cron = "${icss.scheduler.media-retention-cron:0 45 2 * * *}")
    public void purge() {
        mediaRetentionService.purgeExpiredMedia(OffsetDateTime.now());
    }
}
