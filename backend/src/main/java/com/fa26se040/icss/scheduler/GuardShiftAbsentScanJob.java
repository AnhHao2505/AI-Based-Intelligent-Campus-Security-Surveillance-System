package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.service.GuardScheduleService;
import com.fa26se040.icss.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

/**
 * L4 (V154): job nền tự đánh VẮNG MẶT cho ca SCHEDULED đã quá giờ bắt đầu + GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES, kể cả
 * khi không ai mở lịch trực (trước đây chỉ đánh khi FM / bảo vệ tải danh sách ca).
 *
 * <p>Làm theo {@link NotificationScanScheduler}: nhịp kỹ thuật mỗi 60 giây; mỗi nhịp đọc lại
 * GUARD_SHIFT_ABSENT_SCAN_MINUTES (1–5 phút) bằng {@code getIntWithinBounds} nên sửa trên màn Cấu hình có hiệu lực từ nhịp
 * kế, không restart. Chỉ quét khi (now − lần quét trước) ≥ chu kỳ; lần quét trước giữ trong bộ nhớ, làm tròn xuống phút.
 * Lần quét được ghi lại kể cả khi lỗi (thử lại ở chu kỳ sau); lỗi chỉ ghi log ERROR, không làm chết nhịp.</p>
 *
 * <p>Cron của nhịp là tham số vận hành ({@code icss.scheduler.guard-shift-absent-scan-tick-cron}, mặc định mỗi phút);
 * profile test đặt "-" để tắt, test gọi thẳng {@link #tick(OffsetDateTime)}.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GuardShiftAbsentScanJob {

    private final GuardScheduleService guardScheduleService;
    private final SystemConfigService systemConfigService;

    @Value("${icss.technical.guard-shift-absent-scan-minutes:1}")
    private int absentScanMinutes = TechnicalDefaults.GUARD_SHIFT_ABSENT_SCAN_MINUTES;

    private OffsetDateTime lastRun;

    @Scheduled(cron = "${icss.scheduler.guard-shift-absent-scan-tick-cron:0 * * * * *}")
    public void scheduledTick() {
        tick(OffsetDateTime.now());
    }

    /** Một nhịp. Trả về true nếu nhịp này có quét. */
    public synchronized boolean tick(OffsetDateTime now) {
        OffsetDateTime tickMinute = now.truncatedTo(ChronoUnit.MINUTES);
        if (lastRun != null && Duration.between(lastRun, tickMinute).toMinutes() < intervalMinutes()) {
            return false;
        }
        lastRun = tickMinute;
        try {
            int marked = guardScheduleService.markOverdueShiftsAbsent(now);
            if (marked > 0) {
                log.info("[GUARD-ABSENT-SCAN] đã ghi nhận vắng mặt {} ca trực quá giờ nhận ca", marked);
            }
        } catch (Exception e) {
            log.error("[GUARD-ABSENT-SCAN] quét ca vắng mặt lỗi: {}", e.getMessage(), e);
        }
        try {
            int autoClosed = guardScheduleService.completeOverdueCheckedInShifts(now);
            if (autoClosed > 0) {
                log.info("[GUARD-ABSENT-SCAN] đã tự động đóng {} ca trực quá giờ check-out", autoClosed);
            }
        } catch (Exception e) {
            log.error("[GUARD-ABSENT-SCAN] tự đóng ca quá giờ check-out lỗi: {}", e.getMessage(), e);
        }
        return true;
    }

    private int intervalMinutes() {
        return Math.max(1, absentScanMinutes);
    }
}
