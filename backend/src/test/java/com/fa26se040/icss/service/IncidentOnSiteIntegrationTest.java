package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessSource;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * G2: xác minh tại chỗ cho sự cố SUSPICIOUS_MOVING_OBJECT trên DB test thật.
 * Sự cố CLAIMED được dựng thẳng bằng repository (không phụ thuộc ca trực); requires_on_site lúc tạo kiểm qua ingest.
 * Audit SECURITY_INCIDENT được chặn ở spy AuditService (bảng audit_logs append-only), chỉ kiểm có gọi.
 * Tắt gọi ghi hình sang AI service (aiServiceUrl rỗng).
 */
class IncidentOnSiteIntegrationTest extends AbstractIntegrationTest {

    @SpyBean
    private AuditService auditService;
    @SpyBean
    private SimpMessagingTemplate messagingTemplate;

    @Autowired private SecurityIncidentService incidentService;
    @Autowired private AccessDecisionService accessDecisionService;
    @Autowired private SecurityIncidentRepository incidentRepository;
    @Autowired private CameraRepository cameraRepository;
    @Autowired private AreaRepository areaRepository;
    @Autowired private BuildingRepository buildingRepository;
    @Autowired private FloorRepository floorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private String suffix;
    private String eventIdPrefix;
    private Floor floor;
    private final List<Area> areas = new ArrayList<>();
    private final List<Camera> cameras = new ArrayList<>();
    private final List<User> users = new ArrayList<>();
    private Object originalAiServiceUrl;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        eventIdPrefix = "G2-" + suffix;
        Building building = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build()));
        doReturn(null).when(auditService).record(eq(AuditTargetType.SECURITY_INCIDENT), any(), any(), any(), any(),
                any(), any(), any(), nullable(AuditActor.class));
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterEach
    void cleanUp() {
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        jdbc.update("DELETE FROM security_incidents WHERE event_id LIKE ?", eventIdPrefix + "%");
        for (Camera camera : cameras) {
            jdbc.update("DELETE FROM security_incidents WHERE camera_code = ?", camera.getCameraCode());
            jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
            cameraRepository.deleteById(camera.getId());
        }
        areas.forEach(area -> areaRepository.deleteById(area.getId()));
        users.forEach(user -> userRepository.deleteById(user.getId()));
        areas.clear();
        cameras.clear();
        users.clear();
    }

    // ------------------------------------------------------------------ TC-G2-01..03

    @Test
    @DisplayName("TC-G2-01: sự cố vật thể khu cấp 2, bác bỏ FALSE_ALARM có lý do -> RESOLVED_DISMISSED, lưu false_alarm_reason; thiếu lý do -> 400 VALIDATION_ERROR { falseAlarmReason }")
    void level2_dismissFalseAlarm_requiresReason() throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("A");
        SecurityIncident incident = claimedG2(camera, guard, false);

        MvcResult missing = resolve(incident.getId(), guard, dismiss(null));
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing)).contains("\"errorCode\":\"VALIDATION_ERROR\"").contains("\"falseAlarmReason\"");
        assertThat(dbStatus(incident.getId())).isEqualTo("CLAIMED");

        MvcResult ok = resolve(incident.getId(), guard, dismiss(FalseAlarmReason.ANIMAL));
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_DISMISSED");
        assertThat(jdbc.queryForObject("SELECT false_alarm_reason FROM security_incidents WHERE id = ?", String.class,
                incident.getId())).isEqualTo("ANIMAL");
    }

    @Test
    @DisplayName("TC-G2-02: sự cố vật thể khu cấp 2, xác nhận có sự cố (VERIFIED) không cần đến nơi -> RESOLVED_VERIFIED")
    void level2_verify_withoutOnSite() throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("B");
        SecurityIncident incident = claimedG2(camera, guard, false);

        MvcResult ok = resolve(incident.getId(), guard, IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.VERIFIED)
                .resolutionCategory(IncidentResolutionCategory.REPORT_FILED)
                .resolutionNotes("Kiểm thử G2 xác nhận từ xa")
                .build());
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_VERIFIED");
        assertThat(jdbc.queryForObject("SELECT false_alarm_reason FROM security_incidents WHERE id = ?", String.class,
                incident.getId())).isNull();
    }

    @Test
    @DisplayName("TC-G2-03: ingest sự cố vật thể khu cấp 3 -> requires_on_site; cấp 2 -> không; resolve trước khi đến nơi -> 409 INCIDENT_ONSITE_REQUIRED")
    void level3_resolveBeforeArrival_conflict() throws Exception {
        Camera level3 = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        Camera level2 = camera(AreaLevel.CONFIDENTIAL);
        incidentService.ingestIncident(event(level3, "L3", "SUSPICIOUS_MOVING_OBJECT"));
        incidentService.ingestIncident(event(level2, "L2", "SUSPICIOUS_MOVING_OBJECT"));
        incidentService.ingestIncident(event(level3, "L3-PERSON", "UNKNOWN_PERSON"));
        assertThat(requiresOnSite(eventIdPrefix + "-L3")).isTrue();
        assertThat(requiresOnSite(eventIdPrefix + "-L2")).isFalse();
        assertThat(requiresOnSite(eventIdPrefix + "-L3-PERSON")).isFalse();

        User guard = guard("C");
        UUID id = incidentRepository.findByEventId(eventIdPrefix + "-L3").orElseThrow().getId();
        jdbc.update("UPDATE security_incidents SET status = 'CLAIMED', claimed_by = ?, claimed_at = now() WHERE id = ?",
                guard.getId(), id);

        MvcResult conflict = resolve(id, guard, dismiss(FalseAlarmReason.LIGHTING));
        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(conflict)).contains("\"errorCode\":\"INCIDENT_ONSITE_REQUIRED\"");
        assertThat(dbStatus(id)).isEqualTo("CLAIMED");
    }

    // ------------------------------------------------------------------ TC-G2-04

    @Test
    @DisplayName("TC-G2-04: khu cấp 3, camera nhận ra bảo vệ đang giữ sự cố (INCIDENT_RESPONSE) -> on_site_at, CAMERA, ghi chú, realtime; bảo vệ khác không ghi; sau đó resolve được")
    void level3_cameraRecognisesGuard_thenResolve() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("D");
        User other = guard("E");
        SecurityIncident incident = claimedG2(camera, holder, true);
        // bảo vệ khác cũng đang giữ một sự cố (người) ở khu này -> có INCIDENT_RESPONSE nhưng không phải sự cố G2 của mình
        SecurityIncident personIncident = claimedG2(camera, other, false);
        jdbc.update("UPDATE security_incidents SET event_type = 'UNKNOWN_PERSON' WHERE id = ?", personIncident.getId());

        CheckCameraEntryResponse otherEntry = accessDecisionService.checkCameraEntry(camera.getCameraCode(),
                other.getUserCode(), OffsetDateTime.now());
        assertThat(otherEntry.getSource()).isEqualTo(AccessSource.INCIDENT_RESPONSE);
        assertThat(onSiteAt(incident.getId())).isNull();

        CheckCameraEntryResponse entry = accessDecisionService.checkCameraEntry(camera.getCameraCode(),
                holder.getUserCode(), OffsetDateTime.now());
        assertThat(entry.isAllowed()).isTrue();
        assertThat(entry.getSource()).isEqualTo(AccessSource.INCIDENT_RESPONSE);

        Map<String, Object> row = jdbc.queryForMap("SELECT on_site_at, on_site_by, on_site_method, resolution_notes, version "
                + "FROM security_incidents WHERE id = ?", incident.getId());
        assertThat(row.get("on_site_at")).isNotNull();
        assertThat(row.get("on_site_by")).isEqualTo(holder.getId());
        assertThat(row.get("on_site_method")).isEqualTo("CAMERA");
        assertThat((String) row.get("resolution_notes")).contains("Phát hiện vật thể").contains("Đến nơi")
                .contains(holder.getUserCode());
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(1);
        verify(messagingTemplate).convertAndSend(eq("/topic/incidents/updates"), argThat((Object p) -> p instanceof Map<?, ?> m
                && incident.getId().equals(m.get("incidentId")) && "CAMERA".equals(m.get("onSiteMethod"))));

        // lần nhận diện sau không ghi lại
        Object firstAt = row.get("on_site_at");
        accessDecisionService.checkCameraEntry(camera.getCameraCode(), holder.getUserCode(), OffsetDateTime.now());
        assertThat(onSiteAt(incident.getId())).isEqualTo(firstAt);

        MvcResult ok = resolve(incident.getId(), holder, dismiss(FalseAlarmReason.HANGING_OBJECT));
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_DISMISSED");
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private Camera camera(AreaLevel level) {
        String tag = suffix + "-" + (areas.size() + 1);
        Area area = areaRepository.save(Area.builder()
                .name("Khu G2 " + tag)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(level)
                .areaAccessLevel(level == AreaLevel.HIGHLY_CONFIDENTIAL ? 3 : level == AreaLevel.CONFIDENTIAL ? 2 : 1)
                .isActive(true)
                .version(0L)
                .build());
        areas.add(area);
        Camera camera = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-G2-" + tag)
                .name("Camera G2 " + tag)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(area)
                .build());
        cameras.add(camera);
        return camera;
    }

    private User guard(String tag) {
        User guard = userRepository.save(User.builder()
                .userCode("G2-" + tag + "-" + suffix)
                .fullName("Bảo vệ G2 " + tag + " " + suffix)
                .email("g2-" + tag.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(2)
                .isActive(true)
                .build());
        users.add(guard);
        return guard;
    }

    private SecurityIncident claimedG2(Camera camera, User guard, boolean requiresOnSite) {
        return incidentRepository.saveAndFlush(SecurityIncident.builder()
                .eventId(eventIdPrefix + "-" + UUID.randomUUID().toString().substring(0, 8))
                .cameraCode(camera.getCameraCode())
                .area(camera.getArea())
                .building("TOA_BETA")
                .eventType(IncidentOnSiteService.G2_EVENT_TYPE)
                .detectedAt(OffsetDateTime.now().minusMinutes(1))
                .status(IncidentStatus.CLAIMED)
                .claimedBy(guard)
                .claimedAt(OffsetDateTime.now().minusSeconds(30))
                .requiresOnSite(requiresOnSite)
                .resolutionNotes("Phát hiện vật thể chuyển động bất thường")
                .version(0)
                .build());
    }

    private IncidentEventDto event(Camera camera, String tag, String eventType) {
        return IncidentEventDto.builder()
                .eventId(eventIdPrefix + "-" + tag)
                .cameraCode(camera.getCameraCode())
                .eventType(eventType)
                .details("Kiểm thử G2")
                .build();
    }

    private static IncidentResolveRequest dismiss(FalseAlarmReason reason) {
        return IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.DISMISSED)
                .resolutionCategory(IncidentResolutionCategory.FALSE_ALARM)
                .resolutionNotes("Kiểm thử G2 báo động giả")
                .falseAlarmReason(reason)
                .build();
    }

    private MvcResult resolve(UUID id, User guard, IncidentResolveRequest request) throws Exception {
        return mockMvc.perform(post("/api/incidents/" + id + "/resolve")
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(guard))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andReturn();
    }

    private boolean requiresOnSite(String eventId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT requires_on_site FROM security_incidents WHERE event_id = ?", Boolean.class, eventId));
    }

    private Object onSiteAt(UUID id) {
        return jdbc.queryForObject("SELECT on_site_at FROM security_incidents WHERE id = ?", Object.class, id);
    }

    private String dbStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM security_incidents WHERE id = ?", String.class, id);
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
