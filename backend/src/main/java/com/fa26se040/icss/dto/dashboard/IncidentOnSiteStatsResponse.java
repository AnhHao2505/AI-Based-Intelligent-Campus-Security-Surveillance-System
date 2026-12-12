package com.fa26se040.icss.dto.dashboard;

import com.fa26se040.icss.enums.FalseAlarmReason;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Rates are fractions in [0, 1]. A null reason represents false alarms without a recorded reason. */
public record IncidentOnSiteStatsResponse(
        OffsetDateTime from,
        OffsetDateTime to,
        long resolvedIncidents,
        long falseAlarms,
        double falseAlarmRate,
        List<FalseAlarmReasonRate> falseAlarmsByReason,
        List<GuardManualConfirmations> manualConfirmationsByGuard
) {
    public record FalseAlarmReasonRate(FalseAlarmReason reason, long count, double rateOfResolved,
                                       double shareOfFalseAlarms) {}

    public record GuardManualConfirmations(UUID guardId, String guardCode, String guardName, long count) {}
}
