package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.SecurityIncidentAuditSnapshot;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class IncidentReleaseService {

    private final SecurityIncidentRepository incidentRepository;
    private final SecurityIncidentService incidentService;
    private final AiAccessCacheInvalidationNotifier accessCacheNotifier;

    @Transactional
    public IncidentDetailResponse release(UUID incidentId, String guardEmail) {
        SecurityIncident incident = incidentRepository.findForG2Update(incidentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sự cố an ninh"));
        User guard = incident.getClaimedBy();
        if (guard == null || guard.getRole() != Role.GUARD || !guard.getEmail().equalsIgnoreCase(guardEmail)) {
            throw new AccessDeniedException("Chỉ bảo vệ đang giữ sự cố mới có thể trả lại");
        }
        if (incident.getStatus() != IncidentStatus.CLAIMED) {
            throw new IncidentAlreadyResolvedException();
        }

        SecurityIncidentAuditSnapshot before = SecurityIncidentAuditSnapshot.from(incident);
        incident.setStatus(IncidentStatus.NEW);
        // INCIDENT_RESPONSE is evaluated from the live claim. The next guard has a separate arrival window.
        incident.setClaimedBy(null);
        incident.setClaimedAt(null);
        incident.setOnSiteAt(null);
        incident.setOnSiteBy(null);
        incident.setOnSiteMethod(null);
        incident.setOnSiteManualReason(null);
        incident.setOnSiteManualImageKey(null);
        incident.setOnSiteCrosscheck(null);

        IncidentDetailResponse response = incidentService.redispatchReleasedIncident(incident, before, guard, OffsetDateTime.now());
        accessCacheNotifier.notifyAfterCommit(List.of(guard.getUserCode()));
        return response;
    }

    public static class IncidentAlreadyResolvedException extends RuntimeException {
        public IncidentAlreadyResolvedException() {
            super("Sự cố này đã được xử lý");
        }
    }
}
