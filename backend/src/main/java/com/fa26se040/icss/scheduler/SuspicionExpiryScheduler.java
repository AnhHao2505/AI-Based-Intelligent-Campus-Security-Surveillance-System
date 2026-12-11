package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.SuspicionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** V180: mỗi phút chuyển nghi ngờ PENDING quá hạn sang EXPIRED. */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuspicionExpiryScheduler {

    private final SuspicionService suspicionService;

    @Scheduled(cron = "${icss.scheduler.suspicion-expiry-cron:0 */1 * * * *}")
    public void expirePendingSuspicions() {
        try {
            int expired = suspicionService.expirePending();
            if (expired > 0) {
                log.info("Đã chuyển {} nghi ngờ quá hạn sang EXPIRED", expired);
            }
        } catch (Exception e) {
            log.error("Lỗi khi hết hạn nghi ngờ", e);
        }
    }
}
