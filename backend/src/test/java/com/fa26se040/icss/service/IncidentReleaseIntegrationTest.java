package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.IncidentDispatchOffer;
import com.fa26se040.icss.entity.IncidentDispatchPolicy;
import com.fa26se040.icss.entity.IncidentEscalation;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.DispatchOfferResponse;
import com.fa26se040.icss.enums.EscalationCloseReason;
import com.fa26se040.icss.enums.IncidentSeverity;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OnSiteMethod;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.AuditLogRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.GuardIncidentAccessRepository;
import com.fa26se040.icss.repository.IncidentDispatchOfferRepository;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Transactional
class IncidentReleaseIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenProvider jwt;
    @Autowired private EntityManager em;
    @Autowired private UserRepository users;
    @Autowired private AreaRepository areas;
    @Autowired private BuildingRepository buildings;
    @Autowired private FloorRepository floors;
    @Autowired private SecurityIncidentRepository incidents;
    @Autowired private GuardIncidentAccessRepository incidentAccess;
    @Autowired private IncidentDispatchOfferRepository offers;
    @Autowired private IncidentEscalationRepository escalations;
    @Autowired private AuditLogRepository audits;
    @SpyBean private IncidentDispatchService dispatch;
    @MockBean private AiAccessCacheInvalidationNotifier accessCache;

    @Test
    void releaseRevokesAccessAuditsAndOffersAgainWithoutErasingHistory() throws Exception {
        User guard = guard();
        SecurityIncident incident = incident(guard, IncidentStatus.CLAIMED);
        OffsetDateTime claimed = incident.getClaimedAt();
        UUID id = incident.getId();
        UUID areaId = incident.getArea().getId();
        incident.setOnSiteAt(claimed.plusSeconds(30));
        incident.setOnSiteBy(guard);
        incident.setOnSiteMethod(OnSiteMethod.MANUAL);
        UUID priorOfferId = offers.saveAndFlush(IncidentDispatchOffer.builder().incident(incident).guard(guard)
                .offeredAt(claimed.minusSeconds(1)).expiresAt(claimed.plusSeconds(30))
                .response(DispatchOfferResponse.ACCEPTED).respondedAt(claimed).build()).getId();
        escalations.saveAndFlush(IncidentEscalation.builder().incident(incident).guardsNotifiedAt(claimed)
                .guardRecipientCount(1).closedAt(claimed).closeReason(EscalationCloseReason.CLAIMED).build());
        IncidentDispatchPolicy policy = IncidentDispatchPolicy.builder().step1Size((short) 1).step1TimeoutSeconds(30).build();
        doReturn(true).when(dispatch).isEnabled();
        doReturn(Optional.of(policy)).when(dispatch).policyFor(IncidentSeverity.MEDIUM);
        doReturn(List.of(guard)).when(dispatch).selectStep1Guards(any(), eq(policy), any());
        assertThat(incidentAccess.findLatestClaimedByUserInArea(guard.getId(), areaId, PageRequest.of(0, 1))).hasSize(1);

        release(id, guard).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NEW"))
                .andExpect(jsonPath("$.data.dispatchStage").value("STEP1"));

        em.clear();
        SecurityIncident released = incidents.findById(id).orElseThrow();
        assertThat(released.getClaimedBy()).isNull();
        assertThat(released.getClaimedAt()).isNull();
        assertThat(released.getOnSiteAt()).isNull();
        assertThat(released.getOnSiteMethod()).isNull();
        assertThat(released.isRequiresOnSite()).isTrue();
        assertThat(incidentAccess.findLatestClaimedByUserInArea(guard.getId(), areaId, PageRequest.of(0, 1))).isEmpty();
        assertThat(offers.findById(priorOfferId).orElseThrow().getResponse()).isEqualTo(DispatchOfferResponse.ACCEPTED);
        assertThat(offers.findPendingByIncidentId(id)).singleElement()
                .satisfies(offer -> assertThat(offer.getGuard().getId()).isEqualTo(guard.getId()));
        assertThat(escalations.findByIncidentId(id).orElseThrow().getClosedAt()).isNull();
        assertThat(audits.findByTargetTypeAndActionAndTargetIdIn(AuditTargetType.SECURITY_INCIDENT,
                AuditAction.REVOKE, List.of(id.toString()))).singleElement()
                .satisfies(audit -> assertThat(audit.getChangedBy().getId()).isEqualTo(guard.getId()));
        verify(accessCache).notifyAfterCommit(List.of(guard.getUserCode()));
    }

    @Test
    void rejectsOtherGuardAndRejectsResolvedIncidentForItsOwner() throws Exception {
        User holder = guard();
        User other = guard();
        SecurityIncident open = incident(holder, IncidentStatus.CLAIMED);
        SecurityIncident resolved = incident(holder, IncidentStatus.RESOLVED_VERIFIED);

        release(open.getId(), other).andExpect(status().isForbidden());
        release(resolved.getId(), holder).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INCIDENT_ALREADY_RESOLVED"));
        assertThat(incidents.findById(open.getId()).orElseThrow().getClaimedBy().getId()).isEqualTo(holder.getId());
    }

    private ResultActions release(UUID id, User user) throws Exception {
        return mvc.perform(post("/api/incidents/{id}/release", id)
                .header("Authorization", "Bearer " + jwt.generateToken(user)));
    }

    private User guard() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return users.save(User.builder().email("release-" + suffix + "@fpt.edu.vn").userCode("REL-" + suffix)
                .fullName("Release test guard").isActive(true).accessLevel(2).role(Role.GUARD).build());
    }

    private SecurityIncident incident(User guard, IncidentStatus status) {
        String name = "Release-" + UUID.randomUUID().toString().substring(0, 8);
        Building building = buildings.save(Building.builder().name(name).build());
        Floor floor = floors.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build());
        Area area = areas.save(Area.builder().name(name).building(name).floor(floor.getName()).floorEntity(floor)
                .areaLevel(AreaLevel.HIGHLY_CONFIDENTIAL).build());
        OffsetDateTime now = OffsetDateTime.now();
        return incidents.saveAndFlush(SecurityIncident.builder().cameraCode("CAM-REL").area(area).building(name)
                .eventType("SUSPICIOUS_MOVING_OBJECT").requiresOnSite(true).severity(IncidentSeverity.MEDIUM)
                .status(status).detectedAt(now.minusMinutes(2)).claimedAt(now.minusMinutes(1)).claimedBy(guard)
                .resolvedBy(status == IncidentStatus.RESOLVED_VERIFIED ? guard : null)
                .resolvedAt(status == IncidentStatus.RESOLVED_VERIFIED ? now : null).build());
    }
}
