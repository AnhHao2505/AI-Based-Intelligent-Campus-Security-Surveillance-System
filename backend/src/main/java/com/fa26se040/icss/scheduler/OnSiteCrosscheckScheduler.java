package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.IncidentOnSiteService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * G2: đối chiếu camera cho xác nhận đến nơi thủ công khi cửa sổ ±ONSITE_CROSSCHECK_SECONDS đã qua. Đọc DB mỗi nhịp,
 * không giữ hẹn giờ trong bộ nhớ (khởi động lại không mất việc). Nhịp đặt ở icss.scheduler.onsite-crosscheck-cron.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OnSiteCrosscheckScheduler {

    private final IncidentOnSiteService incidentOnSiteService;

    @Scheduled(cron = "${icss.scheduler.onsite-crosscheck-cron:*/15 * * * * *}")
    public void completeDueCrosschecks() {
        try {
            int completed = incidentOnSiteService.completeDueCrosschecks(OffsetDateTime.now());
            if (completed > 0) {
                log.info("[G2] Đã đối chiếu {} xác nhận đến nơi", completed);
            }
        } catch (Exception e) {
            log.error("[G2] Lỗi job đối chiếu xác nhận đến nơi", e);
        }
    }
}
