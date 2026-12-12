package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class IncidentOnSiteEscalationJob implements SchedulingConfigurer {

    private final SecurityIncidentRepository incidentRepository;
    private final IncidentEscalationRepository escalationRepository;
    private final SystemConfigService systemConfigService;
    private final IncidentEscalationJob escalationJob;
    private final PlatformTransactionManager transactionManager;

    @Value("${icss.scheduler.incident-escalation-enabled:true}")
    private boolean enabled;

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (enabled) {
            registrar.addTriggerTask(() -> runOnce(OffsetDateTime.now()), escalationJob::nextExecution);
        }
    }

    public int runOnce(OffsetDateTime now) {
        int minutes = systemConfigService.getIntWithinBounds(ConfigKey.ONSITE_ARRIVAL_DEADLINE_MINUTES);
        OffsetDateTime cutoff = now.minusMinutes(minutes);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        int escalated = 0;
        for (UUID id : incidentRepository.findOverdueOnSiteIncidentIds(cutoff)) {
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> escalateIfStillOverdue(id, cutoff, now)))) {
                    escalated++;
                }
            } catch (RuntimeException ex) {
                log.error("[INCIDENT-ESCALATION] incident={}: lỗi xử lý quá hạn đến nơi", id, ex);
            }
        }
        return escalated;
    }

    private boolean escalateIfStillOverdue(UUID id, OffsetDateTime cutoff, OffsetDateTime now) {
        SecurityIncident incident = incidentRepository.findForG2Update(id).orElse(null);
        if (incident == null || incident.getStatus() != IncidentStatus.CLAIMED || !incident.isRequiresOnSite()
                || incident.getOnSiteAt() != null || incident.getClaimedAt() == null
                || incident.getClaimedAt().isAfter(cutoff)) {
            return false;
        }
        escalationRepository.ensureForIncident(id, now, 0);
        return escalationJob.escalateOverdueArrival(incident, now);
    }
}
