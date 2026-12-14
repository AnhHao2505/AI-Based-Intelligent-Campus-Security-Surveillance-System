package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.SuspicionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** V180/V188: mỗi 15 giây tự động nâng nghi ngờ PENDING quá hạn chờ xác minh thành sự cố. */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuspicionExpiryScheduler {

    private final SuspicionService suspicionService;

    @Scheduled(cron = "${icss.scheduler.suspicion-expiry-cron:*/15 * * * * *}")
    public void autoEscalatePendingSuspicions() {
        try {
            int escalated = suspicionService.autoEscalatePending();
            if (escalated > 0) {
                log.info("Đã tự động xử lý {} nghi ngờ quá thời gian chờ xác minh", escalated);
            }
        } catch (Exception e) {
            log.error("Lỗi khi tự nâng nghi ngờ quá hạn thành sự cố", e);
        }
    }
}
