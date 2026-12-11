package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.RecordingRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * G1: dọn video ghi hình / bằng chứng quá hạn và file mồ côi trên MinIO (RecordingRetentionService). Thời hạn đọc từ
 * RECORDING_RETENTION_HOURS (mặc định 0,5 giờ) và EVIDENCE_RETENTION_DAYS nên chạy dày hơn tác vụ hằng ngày của
 * {@link MediaRetentionScheduler}. Cron vận hành ở application.yml (icss.scheduler.recording-retention-cron).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecordingRetentionScheduler {

    private final RecordingRetentionService recordingRetentionService;

    @Scheduled(cron = "${icss.scheduler.recording-retention-cron:0 */10 * * * *}")
    public void purge() {
        try {
            recordingRetentionService.purge(OffsetDateTime.now());
        } catch (Exception e) {
            log.error("[RECORDING RETENTION] Lỗi khi dọn video quá hạn: {}", e.getMessage(), e);
        }
    }
}
