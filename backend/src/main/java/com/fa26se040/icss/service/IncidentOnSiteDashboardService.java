package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.dashboard.IncidentOnSiteStatsResponse;
import com.fa26se040.icss.dto.dashboard.IncidentOnSiteStatsResponse.FalseAlarmReasonRate;
import com.fa26se040.icss.dto.dashboard.IncidentOnSiteStatsResponse.GuardManualConfirmations;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.repository.IncidentOnSiteStatsRepository;
import com.fa26se040.icss.repository.IncidentOnSiteStatsRepository.ResolutionCount;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class IncidentOnSiteDashboardService {

    private final IncidentOnSiteStatsRepository stats;

    public IncidentOnSiteStatsResponse getStats(OffsetDateTime from, OffsetDateTime to) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("Thời điểm bắt đầu phải trước thời điểm kết thúc");
        }

        List<ResolutionCount> outcomes = stats.countResolvedByReason(from, to, IncidentOnSiteService.G2_EVENT_TYPES);
        long resolved = outcomes.stream().mapToLong(ResolutionCount::getTotal).sum();
        List<ResolutionCount> falseAlarms = outcomes.stream()
                .filter(row -> row.getCategory() == IncidentResolutionCategory.FALSE_ALARM)
                .toList();
        long totalFalseAlarms = falseAlarms.stream().mapToLong(ResolutionCount::getTotal).sum();
        List<FalseAlarmReasonRate> reasonRates = falseAlarms.stream()
                .map(row -> new FalseAlarmReasonRate(row.getReason(), row.getTotal(),
                        rate(row.getTotal(), resolved), rate(row.getTotal(), totalFalseAlarms)))
                .toList();
        List<GuardManualConfirmations> confirmations = stats.countManualConfirmationsByGuard(from, to).stream()
                .map(row -> new GuardManualConfirmations(row.getGuardId(), row.getGuardCode(), row.getGuardName(), row.getTotal()))
                .toList();
        return new IncidentOnSiteStatsResponse(from, to, resolved, totalFalseAlarms, rate(totalFalseAlarms, resolved),
                reasonRates, confirmations);
    }

    private static double rate(long count, long total) {
        return total == 0 ? 0 : (double) count / total;
    }
}
