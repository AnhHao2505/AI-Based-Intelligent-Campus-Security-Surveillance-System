package com.fa26se040.icss.dto.accesscontrol.snapshot;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;

import java.time.OffsetDateTime;
import java.util.UUID;

/** G2: audit SECURITY_INCIDENT / CONFIRM_ON_SITE (trạng thái xác minh tại chỗ trước / sau). */
public record IncidentOnSiteAuditSnapshot(
        UUID incidentId,
        String eventType,
        boolean requiresOnSite,
        OffsetDateTime onSiteAt,
        UUID onSiteById,
        OnSiteMethod onSiteMethod,
        OnSiteManualReason onSiteManualReason,
        String onSiteManualImageKey,
        OnSiteCrosscheck onSiteCrosscheck
) implements AuditSnapshot {

    public static IncidentOnSiteAuditSnapshot from(SecurityIncident incident) {
        return new IncidentOnSiteAuditSnapshot(
                incident.getId(),
                incident.getEventType(),
                incident.isRequiresOnSite(),
                incident.getOnSiteAt(),
                incident.getOnSiteBy() != null ? incident.getOnSiteBy().getId() : null,
                incident.getOnSiteMethod(),
                incident.getOnSiteManualReason(),
                incident.getOnSiteManualImageKey(),
                incident.getOnSiteCrosscheck()
        );
    }
}
