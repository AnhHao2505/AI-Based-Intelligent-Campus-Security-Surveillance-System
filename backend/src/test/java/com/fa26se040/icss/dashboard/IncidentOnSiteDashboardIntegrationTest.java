package com.fa26se040.icss.dashboard;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.dashboard.IncidentOnSiteStatsResponse.FalseAlarmReasonRate;
import com.fa26se040.icss.dto.dashboard.IncidentOnSiteStatsResponse.GuardManualConfirmations;
import com.fa26se040.icss.entity.AuditLog;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AuditLogRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.IncidentOnSiteDashboardService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

import static com.fa26se040.icss.enums.IncidentResolutionCategory.FALSE_ALARM;
import static com.fa26se040.icss.enums.IncidentResolutionCategory.OTHER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Transactional
class IncidentOnSiteDashboardIntegrationTest extends AbstractIntegrationTest {

    private static final OffsetDateTime FROM = OffsetDateTime.parse("2047-07-21T00:00:00+07:00");
    private static final OffsetDateTime TO = FROM.plusDays(1);
    private static final String PATH = "/api/dashboard/incident-onsite-stats";

    @Autowired private UserRepository users;
    @Autowired private SecurityIncidentRepository incidents;
    @Autowired private AuditLogRepository audits;
    @Autowired private IncidentOnSiteDashboardService dashboard;
    @Autowired private JwtTokenProvider jwt;
    @Autowired private MockMvc mvc;

    @Test
    void aggregatesBothG2TypesAndHistoricalManualConfirmationsInTimeRange() {
        User first = user(Role.GUARD);
        User second = user(Role.GUARD);
        String g2 = "SUSPICIOUS_MOVING_OBJECT";
        SecurityIncident alarm = incident(g2, IncidentStatus.RESOLVED_DISMISSED, FALSE_ALARM, FalseAlarmReason.ANIMAL, FROM);
        incident("ANIMAL_INTRUSION", IncidentStatus.RESOLVED_DISMISSED, FALSE_ALARM, FalseAlarmReason.ANIMAL, FROM.plusHours(1));
        incident(g2, IncidentStatus.RESOLVED_DISMISSED, FALSE_ALARM, null, FROM.plusHours(1));
        incident(g2, IncidentStatus.RESOLVED_VERIFIED, OTHER, null, FROM.plusHours(1));
        incident(g2, IncidentStatus.NEW, null, null, FROM.plusHours(1));
        incident(g2, IncidentStatus.RESOLVED_DISMISSED, FALSE_ALARM, FalseAlarmReason.LIGHTING, TO);
        incident("UNKNOWN_PERSON", IncidentStatus.RESOLVED_DISMISSED, FALSE_ALARM, null, FROM);

        // Three confirmations of one incident across separate claims, with only their audit history retained.
        confirmation(alarm, first, "MANUAL", FROM);
        confirmation(alarm, first, "MANUAL", FROM.plusHours(1));
        confirmation(alarm, second, "MANUAL", FROM.plusHours(2));
        confirmation(alarm, second, "CAMERA", FROM.plusHours(2));
        confirmation(alarm, second, "MANUAL", TO);

        var stats = dashboard.getStats(FROM, TO);
        assertThat(stats.resolvedIncidents()).isEqualTo(4);
        assertThat(stats.falseAlarms()).isEqualTo(3);
        assertThat(stats.falseAlarmRate()).isEqualTo(0.75);
        assertThat(stats.falseAlarmsByReason()).containsExactlyInAnyOrder(
                new FalseAlarmReasonRate(FalseAlarmReason.ANIMAL, 2, 0.5, 2.0 / 3),
                new FalseAlarmReasonRate(null, 1, 0.25, 1.0 / 3));
        assertThat(stats.manualConfirmationsByGuard()).containsExactly(
                new GuardManualConfirmations(first.getId(), first.getUserCode(), first.getFullName(), 2),
                new GuardManualConfirmations(second.getId(), second.getUserCode(), second.getFullName(), 1));
    }

    @Test
    void grantsDashboardReadToFmAndAdminAndValidatesRange() throws Exception {
        User fm = user(Role.FACILITY_MANAGER);
        getStats(fm, FROM, TO).andExpect(status().isOk()).andExpect(jsonPath("$.data.falseAlarmRate").value(0));
        getStats(user(Role.ADMIN), FROM, TO).andExpect(status().isOk());
        getStats(user(Role.GUARD), FROM, TO).andExpect(status().isForbidden());
        getStats(fm, TO, FROM).andExpect(status().isBadRequest());
    }

    private ResultActions getStats(User user, OffsetDateTime from, OffsetDateTime to) throws Exception {
        return mvc.perform(get(PATH).param("from", from.toString()).param("to", to.toString())
                .header("Authorization", "Bearer " + jwt.generateToken(user)));
    }

    private SecurityIncident incident(String eventType, IncidentStatus status, IncidentResolutionCategory category,
                                      FalseAlarmReason reason, OffsetDateTime detectedAt) {
        IncidentOutcome outcome = switch (status) {
            case RESOLVED_DISMISSED -> IncidentOutcome.DISMISSED;
            case RESOLVED_VERIFIED -> IncidentOutcome.VERIFIED;
            default -> null;
        };
        return incidents.save(SecurityIncident.builder().cameraCode("CAM-ONSITE-STATS").building("Test")
                .eventType(eventType).status(status).outcome(outcome).resolutionCategory(category).falseAlarmReason(reason)
                .detectedAt(detectedAt).resolvedAt(outcome == null ? null : detectedAt.plusMinutes(5)).build());
    }

    private void confirmation(SecurityIncident incident, User guard, String method, OffsetDateTime at) {
        audits.saveAndFlush(AuditLog.builder().targetType(AuditTargetType.SECURITY_INCIDENT)
                .action(AuditAction.CONFIRM_ON_SITE).targetId(incident.getId().toString()).actorType("USER")
                .changedBy(guard).changedAt(at).correlationId(UUID.randomUUID())
                .newValue("{\"onSiteMethod\":\"" + method + "\"}").build());
    }

    private User user(Role role) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return users.save(User.builder().email("onsite-stats-" + suffix + "@fpt.edu.vn")
                .userCode("OSS-" + suffix).fullName("On-site dashboard test").isActive(true)
                .accessLevel(2).role(role).build());
    }
}
