package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface IncidentOnSiteStatsRepository extends Repository<SecurityIncident, UUID> {

    interface ResolutionCount {
        IncidentResolutionCategory getCategory();

        FalseAlarmReason getReason();

        long getTotal();
    }

    interface GuardCount {
        UUID getGuardId();

        String getGuardCode();

        String getGuardName();

        long getTotal();
    }

    /** Cohort by detectedAt, like the incident counts in the security dashboard. */
    @Query("""
            SELECT i.resolutionCategory AS category, i.falseAlarmReason AS reason, COUNT(i) AS total
            FROM SecurityIncident i
            WHERE i.eventType IN :eventTypes AND i.status IN ('RESOLVED_VERIFIED', 'RESOLVED_DISMISSED')
                AND i.detectedAt >= :from AND i.detectedAt < :to
            GROUP BY i.resolutionCategory, i.falseAlarmReason
            ORDER BY i.resolutionCategory, i.falseAlarmReason
            """)
    List<ResolutionCount> countResolvedByReason(@Param("from") OffsetDateTime from, @Param("to") OffsetDateTime to,
                                                @Param("eventTypes") List<String> eventTypes);

    /** Count completed actions from the audit trail across releases and reclaims of the same incident. */
    @Query(value = """
            SELECT u.id AS "guardId", u.user_code AS "guardCode", u.full_name AS "guardName", COUNT(*) AS total
            FROM audit_logs a
            JOIN users u ON u.id = a.changed_by
            WHERE a.target_type = 'SECURITY_INCIDENT' AND a.action = 'CONFIRM_ON_SITE'
                AND a.actor_type = 'USER' AND a.new_value ->> 'onSiteMethod' = 'MANUAL'
                AND a.changed_at >= :from AND a.changed_at < :to
            GROUP BY u.id, u.user_code, u.full_name
            ORDER BY COUNT(*) DESC, u.user_code, u.id
            """, nativeQuery = true)
    List<GuardCount> countManualConfirmationsByGuard(@Param("from") OffsetDateTime from, @Param("to") OffsetDateTime to);
}
