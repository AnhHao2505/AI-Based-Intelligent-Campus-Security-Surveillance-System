package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.service.InAppNotificationService;
import com.fa26se040.icss.service.SystemConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IncidentOnSiteEscalationJobTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2047-03-15T10:00:00+07:00");
    private static final OffsetDateTime CUTOFF = NOW.minusMinutes(5);
    @Mock private SecurityIncidentRepository incidents;
    @Mock private IncidentEscalationRepository escalations;
    @Mock private UserRepository users;
    @Mock private SystemConfigService configs;
    @Mock private InAppNotificationService notifications;
    @Mock private SimpMessagingTemplate messages;
    @Mock private PlatformTransactionManager transactions;

    private IncidentOnSiteEscalationJob job;

    @BeforeEach
    void setUp() {
        var legacy = new IncidentEscalationJob(escalations, users, configs, notifications, messages, transactions);
        job = new IncidentOnSiteEscalationJob(incidents, escalations, configs, legacy, transactions);
        when(configs.getIntWithinBounds(ConfigKey.ONSITE_ARRIVAL_DEADLINE_MINUTES)).thenReturn(5);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test
    void notifiesFmOnceAtClaimDeadlineEvenIfTwoScansSelectTheSameIncident() {
        SecurityIncident incident = claimed();
        UUID id = incident.getId();
        User fm = User.builder().id(UUID.randomUUID()).build();
        when(incidents.findOverdueOnSiteIncidentIds(CUTOFF)).thenReturn(List.of(id));
        when(incidents.findForG2Update(id)).thenReturn(Optional.of(incident));
        when(users.findActiveUsersByRole(Role.FACILITY_MANAGER)).thenReturn(List.of(fm));
        when(escalations.markOnSiteEscalatedOnce(id, CUTOFF, NOW, 1)).thenReturn(1, 0);

        assertEquals(1, job.runOnce(NOW));
        assertEquals(0, job.runOnce(NOW));

        verify(notifications).createForUsersInTransaction(eq(List.of(fm)), eq(NotificationType.INCIDENT_ESCALATED),
                anyString(), anyString(), eq(id), eq("SECURITY_INCIDENT"));
        verify(messages).convertAndSend(eq(IncidentEscalationJob.FM_TOPIC), anyMap());
    }

    @Test
    void skipsArrivedReleasedAndRecentlyReclaimedIncidentsAfterAcquiringLock() {
        SecurityIncident arrived = claimed();
        arrived.setOnSiteAt(NOW.minusSeconds(1));
        SecurityIncident released = claimed();
        released.setStatus(IncidentStatus.NEW);
        SecurityIncident reclaimed = claimed();
        reclaimed.setClaimedAt(NOW.minusMinutes(1));
        SecurityIncident optional = claimed();
        optional.setRequiresOnSite(false);
        var stale = List.of(arrived, released, reclaimed, optional);
        when(incidents.findOverdueOnSiteIncidentIds(CUTOFF)).thenReturn(stale.stream().map(SecurityIncident::getId).toList());
        for (SecurityIncident incident : stale) {
            when(incidents.findForG2Update(incident.getId())).thenReturn(Optional.of(incident));
        }

        assertEquals(0, job.runOnce(NOW));
        verifyNoInteractions(escalations, notifications, messages);
    }

    @Test
    void alertsAdminsOnceWhileWaitingForAnActiveFm() {
        SecurityIncident incident = claimed();
        UUID id = incident.getId();
        User admin = User.builder().id(UUID.randomUUID()).build();
        when(incidents.findOverdueOnSiteIncidentIds(CUTOFF)).thenReturn(List.of(id));
        when(incidents.findForG2Update(id)).thenReturn(Optional.of(incident));
        when(users.findActiveUsersByRole(Role.FACILITY_MANAGER)).thenReturn(List.of());
        when(users.findActiveUsersByRole(Role.ADMIN)).thenReturn(List.of(admin));
        when(escalations.markOnSiteNoFmNotifiedOnce(id, CUTOFF, NOW)).thenReturn(1, 0);

        assertEquals(0, job.runOnce(NOW));
        assertEquals(0, job.runOnce(NOW));

        verify(notifications).createForUsersInTransaction(eq(List.of(admin)), eq(NotificationType.INCIDENT_ESCALATION_NO_FM),
                anyString(), anyString(), eq(id), eq("SECURITY_INCIDENT"));
        verifyNoInteractions(messages);
    }

    private static SecurityIncident claimed() {
        return SecurityIncident.builder().id(UUID.randomUUID()).status(IncidentStatus.CLAIMED)
                .requiresOnSite(true).createdAt(NOW.minusDays(1)).claimedAt(CUTOFF)
                .eventType("SUSPICIOUS_MOVING_OBJECT").building("Alpha").build();
    }
}
