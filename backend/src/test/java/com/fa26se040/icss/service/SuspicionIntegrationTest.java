package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.consumer.SecurityAlertMqttRouter;
import com.fa26se040.icss.dto.suspicion.SuspicionResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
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

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V180 trên DB test thật: tin TAILGATING_SUSPECTED tạo nghi ngờ (không tạo sự cố), chống trùng, gộp, nâng thành sự cố,
 * bỏ qua, hết hạn và phân quyền API.
 */
class SuspicionIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/suspicions";

    @SpyBean
    private SimpMessagingTemplate messagingTemplate;
    @Autowired
    private SecurityAlertMqttRouter router;
    @Autowired
    private SuspicionService suspicionService;
    @Autowired
    private SecurityIncidentService incidentService;
    @Autowired
    private CameraRepository cameraRepository;
    @Autowired
    private AreaRepository areaRepository;
    @Autowired
    private BuildingRepository buildingRepository;
    @Autowired
    private FloorRepository floorRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;

    private String suffix;
    private String topic;
    private Floor floor;
    private Object originalAiServiceUrl;
    private final List<Camera> cameras = new ArrayList<>();
    private final List<Area> areas = new ArrayList<>();
    private final List<User> users = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        topic = "test/suspicion/" + suffix;
        Building building = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build()));
        // Không bắn request ghi hình sang AI service
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterEach
    void cleanUp() {
        ReflectionTestUtils.setField(AopTestUtils.<Object>getUltimateTargetObject(incidentService), "aiServiceUrl",
                originalAiServiceUrl);
        jdbc.update("DELETE FROM incident_dead_letters WHERE topic = ?", topic);
        for (Camera camera : cameras) {
            jdbc.update("DELETE FROM surveillance_suspicions WHERE camera_id = ?", camera.getId());
            jdbc.update("DELETE FROM security_incidents WHERE camera_code = ?", camera.getCameraCode());
            jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
            cameraRepository.deleteById(camera.getId());
        }
        // Nhật ký kiểm toán không xoá được và giữ FK tới khu vực / người thao tác, nên chỉ vô hiệu hoá
        areas.forEach(area -> jdbc.update("UPDATE areas SET is_active = false WHERE id = ?", area.getId()));
        users.forEach(user -> jdbc.update("UPDATE users SET is_active = false WHERE id = ?", user.getId()));
        cameras.clear();
        areas.clear();
        users.clear();
    }

    private Camera camera(AreaLevel level, int accessLevel) {
        String code = suffix + "-" + cameras.size();
        Area area = areaRepository.save(Area.builder()
                .name("Phòng nghi ngờ " + code)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(level)
                .areaAccessLevel(accessLevel)
                .isActive(true)
                .version(0L)
                .build());
        areas.add(area);
        Camera camera = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-SP-" + code)
                .name("Camera nghi ngờ " + code)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(area)
                .build());
        cameras.add(camera);
        return camera;
    }

    private Camera restrictedCamera() {
        return camera(AreaLevel.CONFIDENTIAL, 2);
    }

    private User user(Role role) {
        String code = role.name().substring(0, 3) + "-" + suffix + "-" + users.size();
        User user = userRepository.save(User.builder()
                .userCode("SP-" + code)
                .fullName("Nghi ngờ " + code)
                .email("sp-" + code.toLowerCase() + "@fpt.edu.vn")
                .role(role)
                .accessLevel(3)
                .isActive(true)
                .build());
        users.add(user);
        return user;
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenProvider.generateToken(user);
    }

    private void receive(Map<String, Object> payload) throws Exception {
        router.messageArrived(topic,
                new MqttMessage(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8)));
    }

    private Map<String, Object> event(String eventId, Camera camera, OffsetDateTime detectedAt) {
        return eventWithTrigger(eventId, camera, detectedAt, "OCCLUSION");
    }

    private Map<String, Object> eventWithTrigger(String eventId, Camera camera, OffsetDateTime detectedAt, String trigger) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", eventId);
        payload.put("camera_code", camera.getCameraCode());
        payload.put("event_type", "TAILGATING_SUSPECTED");
        payload.put("trigger", trigger);
        payload.put("track_ids", List.of(1, 2));
        payload.put("front_identity_code", "SE000001");
        payload.put("occlusion_ratio", 0.82);
        payload.put("duration_seconds", 1.2);
        payload.put("image_url", "security-evidence/2026-12-11/" + eventId + ".jpg");
        payload.put("crop_image_url", "security-evidence/2026-12-11/" + eventId + "_crop.jpg");
        payload.put("detected_at", detectedAt.toString());
        return payload;
    }

    private Map<String, Object> resolveEvent(String targetEventId, Camera camera, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", "RES-" + UUID.randomUUID());
        payload.put("camera_code", camera.getCameraCode());
        payload.put("event_type", "TAILGATING_RESOLVED");
        payload.put("target_event_id", targetEventId);
        payload.put("resolution_reason", reason);
        payload.put("user_code", "SE000002");
        payload.put("detected_at", OffsetDateTime.now().toString());
        return payload;
    }

    private List<Map<String, Object>> rows(Camera camera) {
        return jdbc.queryForList("SELECT id, event_id, status, trigger, snapshot_path, crop_path, incident_id, "
                + "dismiss_reason, handled_by, jsonb_array_length(evidence -> 'events') AS events, "
                + "EXTRACT(EPOCH FROM (expires_at - detected_at))::int AS ttl_seconds "
                + "FROM surveillance_suspicions WHERE camera_id = ? ORDER BY detected_at", camera.getId());
    }

    private int incidentCount(Camera camera) {
        return jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE camera_code = ?", Integer.class,
                camera.getCameraCode());
    }

    private UUID pending(Camera camera) throws Exception {
        receive(event("EV-" + suffix + "-" + camera.getCameraCode(), camera, OffsetDateTime.now()));
        return (UUID) rows(camera).get(0).get("id");
    }

    private int auditCount(UUID id, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE target_type = 'SURVEILLANCE_SUSPICION' "
                + "AND target_id = ? AND action = ?", Integer.class, id.toString(), action);
    }

    // ---- Migration ----

    @Test
    @DisplayName("V180 + V191: giữ 2 khoá UI tailgating (COOLDOWN, SUSPICION_TTL); 8 khoá kỹ thuật đã gỡ khỏi system_configurations")
    void migration() {
        for (ConfigKey key : List.of(ConfigKey.AI_TAILGATING_COOLDOWN_SECONDS, ConfigKey.SUSPICION_TTL_MINUTES)) {
            Map<String, Object> row = jdbc.queryForMap("SELECT config_value, min_value, max_value, config_group, editable "
                    + "FROM system_configurations WHERE config_key = ?", key.getKey());
            assertThat(row.get("config_value")).as(key.getKey()).isEqualTo(key.getDefaultValue());
            assertThat(row.get("min_value")).as(key.getKey()).isNotNull();
            assertThat(row.get("max_value")).as(key.getKey()).isNotNull();
            assertThat(row.get("config_group")).isEqualTo("AI_CONFIG");
            assertThat(row.get("editable")).isEqualTo(true);
        }
        Integer technicalCount = jdbc.queryForObject("SELECT count(*) FROM system_configurations WHERE config_key IN ("
                + "'AI_TAILGATING_OCCLUSION_RATIO', 'AI_TAILGATING_MIN_DURATION_SECONDS', 'AI_TAILGATING_MIN_FRAMES', "
                + "'AI_TAILGATING_EDGE_MARGIN_RATIO', 'AI_TAILGATING_REAPPEAR_SECONDS', 'AI_TAILGATING_REAPPEAR_RADIUS_RATIO', "
                + "'AI_TAILGATING_GAP_TOLERANCE_SECONDS', 'SUSPICION_DEDUP_SECONDS')", Integer.class);
        assertThat(technicalCount).isZero();
        assertThat(jdbc.queryForObject("SELECT column_default FROM information_schema.columns WHERE table_name = "
                + "'camera_detection_settings' AND column_name = 'tailgating_alert_enabled'", String.class)).isEqualTo("false");
    }

    // ---- Nhận tin ----

    @Test
    @DisplayName("TAILGATING_SUSPECTED tạo nghi ngờ PENDING hết hạn sau 10 phút, đẩy WebSocket, KHÔNG tạo sự cố")
    void suspicionCreated_noIncident() throws Exception {
        Camera camera = restrictedCamera();

        receive(event("EV-" + suffix, camera, OffsetDateTime.now()));

        assertThat(rows(camera)).hasSize(1);
        Map<String, Object> row = rows(camera).get(0);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("trigger")).isEqualTo("OCCLUSION");
        assertThat((String) row.get("snapshot_path")).endsWith(".jpg");
        assertThat((String) row.get("crop_path")).endsWith("_crop.jpg");
        assertThat(row.get("ttl_seconds")).isEqualTo(600);
        assertThat(incidentCount(camera)).isZero();
        verify(messagingTemplate, atLeastOnce()).convertAndSend(eq("/topic/suspicions"), any(SuspicionResponse.class));
    }

    @Test
    @DisplayName("Trùng event_id không tạo thêm bản ghi, kể cả event_id đã được gộp")
    void duplicateEventId() throws Exception {
        Camera camera = restrictedCamera();
        OffsetDateTime now = OffsetDateTime.now();

        receive(event("EV-" + suffix + "-A", camera, now));
        receive(event("EV-" + suffix + "-A", camera, now));
        receive(event("EV-" + suffix + "-B", camera, now.plusSeconds(5)));
        receive(event("EV-" + suffix + "-B", camera, now.plusSeconds(5)));

        assertThat(rows(camera)).hasSize(1);
        assertThat(rows(camera).get(0).get("events")).isEqualTo(2);
    }

    @Test
    @DisplayName("Trong SUSPICION_DEDUP_SECONDS thì gộp evidence; ngoài cửa sổ thì tạo bản ghi mới")
    void dedupWindow() throws Exception {
        Camera camera = restrictedCamera();
        OffsetDateTime first = OffsetDateTime.now().minusMinutes(2);

        receive(event("EV-" + suffix + "-1", camera, first));
        receive(event("EV-" + suffix + "-2", camera, first.plusSeconds(20)));
        receive(event("EV-" + suffix + "-3", camera, first.plusSeconds(90)));

        assertThat(rows(camera)).extracting(r -> r.get("events")).containsExactly(2, 1);
    }

    @Test
    @DisplayName("Tin nghi ngờ lỗi (camera không tồn tại, trigger lạ) vào dead-letter")
    void badMessage_deadLetter() throws Exception {
        Camera camera = restrictedCamera();
        Map<String, Object> unknownCamera = event("EV-" + suffix + "-X", camera, OffsetDateTime.now());
        unknownCamera.put("camera_code", "CAM-KHONG-CO-" + suffix);
        Map<String, Object> badTrigger = event("EV-" + suffix + "-Y", camera, OffsetDateTime.now());
        badTrigger.put("trigger", "SOMETHING_ELSE");

        receive(unknownCamera);
        receive(badTrigger);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM incident_dead_letters WHERE topic = ?", Integer.class, topic))
                .isEqualTo(2);
        assertThat(rows(camera)).isEmpty();
    }

    @Test
    @DisplayName("Loại cảnh báo khác đi qua router vẫn tạo sự cố như cũ")
    void otherAlertsStillBecomeIncidents() throws Exception {
        Camera camera = restrictedCamera();

        receive(Map.of("event_id", "EV-" + suffix + "-INC", "camera_code", camera.getCameraCode(),
                "event_type", "UNAUTHORIZED_ENTRY", "details", "Kiểm thử phân luồng"));

        assertThat(incidentCount(camera)).isEqualTo(1);
        assertThat(rows(camera)).isEmpty();
    }

    // ---- Xử lý ----

    @Test
    @DisplayName("GUARD nâng thành sự cố: tạo UNKNOWN_PERSON kèm ảnh, set ESCALATED + incident_id, ghi audit; lần sau 409")
    void escalate() throws Exception {
        Camera camera = restrictedCamera();
        User guard = user(Role.GUARD);
        UUID id = pending(camera);

        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(guard)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ESCALATED"))
                .andExpect(jsonPath("$.data.incidentId").isNotEmpty());

        Map<String, Object> row = rows(camera).get(0);
        assertThat(row.get("handled_by")).isEqualTo(guard.getId());
        Map<String, Object> incident = jdbc.queryForMap(
                "SELECT id, event_type, image_url, resolution_notes FROM security_incidents WHERE camera_code = ?",
                camera.getCameraCode());
        assertThat(incident.get("id")).isEqualTo(row.get("incident_id"));
        assertThat(incident.get("event_type")).isEqualTo("UNKNOWN_PERSON");
        assertThat(incident.get("image_url")).isEqualTo(row.get("snapshot_path"));
        assertThat((String) incident.get("resolution_notes"))
                .contains("Nâng cấp từ nghi ngờ người ẩn nấp sau người có quyền")
                .contains(id.toString());
        assertThat(auditCount(id, "ESCALATE")).isEqualTo(1);

        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(guard)))
                .andExpect(status().isConflict());
        mockMvc.perform(post(BASE + "/{id}/dismiss", id).header("Authorization", bearer(guard))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Đã xem\"}"))
                .andExpect(status().isConflict());
        assertThat(incidentCount(camera)).isEqualTo(1);
    }

    @Test
    @DisplayName("after_hours=false (ban ngày) -> nâng thành UNKNOWN_PERSON")
    void escalateDaytime() throws Exception {
        assertThat(escalatedEventType(false)).isEqualTo("UNKNOWN_PERSON");
    }

    @Test
    @DisplayName("after_hours=true (ban đêm) -> nâng thành PERSON_INTRUSION")
    void escalateAtNight() throws Exception {
        assertThat(escalatedEventType(true)).isEqualTo("PERSON_INTRUSION");
    }

    @Test
    @DisplayName("Tin không có after_hours vẫn ingest được, nâng thành UNKNOWN_PERSON")
    void escalateWithoutAfterHoursKey() throws Exception {
        assertThat(escalatedEventType(null)).isEqualTo("UNKNOWN_PERSON");
    }

    /** Gửi tin với after_hours cho trước (null = không có khoá), nâng cấp, trả event_type của sự cố tạo ra. */
    private String escalatedEventType(Boolean afterHours) throws Exception {
        Camera camera = restrictedCamera();
        Map<String, Object> payload = event("EV-" + suffix + "-AH", camera, OffsetDateTime.now());
        if (afterHours != null) {
            payload.put("after_hours", afterHours);
        }
        receive(payload);
        UUID id = (UUID) rows(camera).get(0).get("id");
        assertThat(jdbc.queryForObject("SELECT evidence -> 'events' -> 0 ->> 'after_hours' FROM surveillance_suspicions "
                + "WHERE id = ?", String.class, id)).isEqualTo(afterHours == null ? null : afterHours.toString());

        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(user(Role.GUARD))))
                .andExpect(status().isOk());

        return jdbc.queryForObject("SELECT event_type FROM security_incidents WHERE camera_code = ?", String.class,
                camera.getCameraCode());
    }

    @Test
    @DisplayName("Camera khu công cộng: module sự cố không tạo sự cố -> 409, nghi ngờ vẫn PENDING")
    void escalateInPublicArea() throws Exception {
        Camera camera = camera(AreaLevel.PUBLIC, 1);
        UUID id = pending(camera);

        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(user(Role.GUARD))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Camera đang ngừng hoặc thuộc khu công cộng, không tạo được sự cố"));

        assertThat(rows(camera).get(0).get("status")).isEqualTo("PENDING");
        assertThat(incidentCount(camera)).isZero();
        assertThat(auditCount(id, "ESCALATE")).isZero();
    }

    @Test
    @DisplayName("Bỏ qua: thiếu lý do 400; có lý do -> DISMISSED, ghi audit; thao tác lại 409")
    void dismiss() throws Exception {
        Camera camera = restrictedCamera();
        User guard = user(Role.GUARD);
        UUID id = pending(camera);

        for (String body : List.of("{}", "{\"reason\":\"   \"}")) {
            mockMvc.perform(post(BASE + "/{id}/dismiss", id).header("Authorization", bearer(guard))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        assertThat(rows(camera).get(0).get("status")).isEqualTo("PENDING");

        mockMvc.perform(post(BASE + "/{id}/dismiss", id).header("Authorization", bearer(guard))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"  Hai bạn đi cùng nhau  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISMISSED"))
                .andExpect(jsonPath("$.data.dismissReason").value("Hai bạn đi cùng nhau"));

        assertThat(auditCount(id, "DISMISS")).isEqualTo(1);
        assertThat(incidentCount(camera)).isZero();
        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(guard)))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("Job tự nâng cấp: PENDING quá expires_at -> ESCALATED kèm sự cố mới, bản ghi còn hạn giữ nguyên; thao tác sau đó 409")
    void autoEscalateOverdue() throws Exception {
        Camera overdueCamera = restrictedCamera();
        Camera freshCamera = restrictedCamera();
        receive(event("EV-" + suffix + "-OLD", overdueCamera, OffsetDateTime.now().minusMinutes(11)));
        receive(event("EV-" + suffix + "-NEW", freshCamera, OffsetDateTime.now()));
        UUID overdueId = (UUID) rows(overdueCamera).get(0).get("id");

        assertThat(suspicionService.autoEscalatePending()).isGreaterThanOrEqualTo(1);

        Map<String, Object> overdueRow = rows(overdueCamera).get(0);
        assertThat(overdueRow.get("status")).isEqualTo(SuspicionStatus.ESCALATED.name());
        assertThat(overdueRow.get("incident_id")).isNotNull();
        assertThat(incidentCount(overdueCamera)).isEqualTo(1);
        assertThat(auditCount(overdueId, "ESCALATE")).isEqualTo(1);
        assertThat(rows(freshCamera).get(0).get("status")).isEqualTo(SuspicionStatus.PENDING.name());
        mockMvc.perform(post(BASE + "/{id}/escalate", overdueId).header("Authorization", bearer(user(Role.GUARD))))
                .andExpect(status().isConflict());
    }

    // ---- Phân quyền ----

    @Test
    @DisplayName("Chỉ GUARD xem và xử lý được; ADMIN, FM, người dùng thường và khách bị chặn")
    void permissions() throws Exception {
        Camera camera = restrictedCamera();
        UUID id = pending(camera);
        User guard = user(Role.GUARD);
        User admin = user(Role.ADMIN);
        User fm = user(Role.FACILITY_MANAGER);
        User normal = user(Role.NORMAL_USER);

        mockMvc.perform(get(BASE).param("status", "PENDING").param("cameraId", camera.getId().toString())
                        .header("Authorization", bearer(guard)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1))
                .andExpect(jsonPath("$.data.content[0].snapshotUrl")
                        .value(org.hamcrest.Matchers.startsWith("/api/media/security-evidence/")));
        mockMvc.perform(get(BASE + "/{id}", id).header("Authorization", bearer(guard)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cameraCode").value(camera.getCameraCode()));

        for (User forbiddenViewer : List.of(admin, fm, normal)) {
            mockMvc.perform(get(BASE).header("Authorization", bearer(forbiddenViewer))).andExpect(status().isForbidden());
            mockMvc.perform(get(BASE + "/{id}", id).header("Authorization", bearer(forbiddenViewer)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(forbiddenViewer)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(BASE + "/{id}/dismiss", id).header("Authorization", bearer(forbiddenViewer))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Test\"}"))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        assertThat(rows(camera).get(0).get("status")).isEqualTo("PENDING");
    }

    // ---- V193: Wake triggers & TAILGATING_RESOLVED ----

    @Test
    @DisplayName("V193: chấp nhận đủ 3 trigger mới (TRAILING, SWALLOWED, PEEL_OFF)")
    void v193WakeTriggersAccepted() throws Exception {
        for (String trigger : List.of("TRAILING", "SWALLOWED", "PEEL_OFF")) {
            Camera cam = restrictedCamera();
            receive(eventWithTrigger("EV-" + suffix + "-" + trigger, cam, OffsetDateTime.now(), trigger));
            List<Map<String, Object>> camRows = rows(cam);
            assertThat(camRows).hasSize(1);
            assertThat(camRows.get(0).get("trigger")).isEqualTo(trigger);
        }
    }

    @Test
    @DisplayName("TAILGATING_RESOLVED xoá cứng thẻ PENDING đơn lẻ và đẩy WebSocket DELETED")
    void resolveByAi_deletesSinglePendingCardAndPushesDelete() throws Exception {
        Camera camera = restrictedCamera();
        String eventId = "EV-" + suffix + "-DEL";
        receive(eventWithTrigger(eventId, camera, OffsetDateTime.now(), "TRAILING"));
        UUID suspicionId = (UUID) rows(camera).get(0).get("id");

        receive(resolveEvent(eventId, camera, "AUTHORIZED_LATE"));

        assertThat(rows(camera)).isEmpty();
        assertThat(incidentCount(camera)).isZero();
        verify(messagingTemplate).convertAndSend(eq("/topic/suspicions"), org.mockito.ArgumentMatchers.<Object>argThat(
                arg -> arg instanceof Map<?, ?> payload
                        && suspicionId.equals(payload.get("id"))
                        && "DELETED".equals(payload.get("status"))
                        && Boolean.TRUE.equals(payload.get("deleted"))
        ));
    }

    @Test
    @DisplayName("TAILGATING_RESOLVED trên thẻ gộp 2 người: gỡ đúng 1 người và giữ người còn lại, gỡ hết mới xoá thẻ")
    void resolveByAi_mergedCard_removesSingleEventFirstThenDeletesCardWhenEmpty() throws Exception {
        Camera camera = restrictedCamera();
        OffsetDateTime now = OffsetDateTime.now();
        String e1 = "EV-" + suffix + "-M1";
        String e2 = "EV-" + suffix + "-M2";
        receive(eventWithTrigger(e1, camera, now, "SWALLOWED"));
        receive(eventWithTrigger(e2, camera, now.plusSeconds(3), "PEEL_OFF"));
        assertThat(rows(camera)).hasSize(1);
        assertThat(rows(camera).get(0).get("events")).isEqualTo(2);

        // Gỡ phần tử đầu (e1) -> thẻ vẫn PENDING, event_id & trigger tự chuyển sang e2 (PEEL_OFF)
        receive(resolveEvent(e1, camera, "AUTHORIZED_LATE"));

        List<Map<String, Object>> remainingRows = rows(camera);
        assertThat(remainingRows).hasSize(1);
        assertThat(remainingRows.get(0).get("events")).isEqualTo(1);
        assertThat(remainingRows.get(0).get("event_id")).isEqualTo(e2);
        assertThat(remainingRows.get(0).get("trigger")).isEqualTo("PEEL_OFF");
        assertThat((String) remainingRows.get(0).get("snapshot_path")).contains(e2);

        // Gỡ tiếp phần tử cuối (e2) -> xoá hẳn thẻ khỏi DB
        receive(resolveEvent(e2, camera, "SUPERSEDED_BY_INCIDENT"));
        assertThat(rows(camera)).isEmpty();
    }

    @Test
    @DisplayName("TAILGATING_RESOLVED idempotent khi target_event_id không tồn tại hoặc thẻ đã được xử lý; lỗi validate vào dead-letter")
    void resolveByAi_idempotentAndBadMessageDeadLetter() throws Exception {
        Camera camera = restrictedCamera();
        String eventId = "EV-" + suffix + "-ESC";
        receive(eventWithTrigger(eventId, camera, OffsetDateTime.now(), "TRAILING"));
        UUID id = (UUID) rows(camera).get(0).get("id");

        mockMvc.perform(post(BASE + "/{id}/escalate", id).header("Authorization", bearer(user(Role.GUARD))))
                .andExpect(status().isOk());

        // Thẻ đã ESCALATED -> TAILGATING_RESOLVED không được xoá
        receive(resolveEvent(eventId, camera, "AUTHORIZED_LATE"));
        assertThat(rows(camera)).hasSize(1);
        assertThat(rows(camera).get(0).get("status")).isEqualTo("ESCALATED");

        // target_event_id không tồn tại -> bỏ qua an toàn
        receive(resolveEvent("EV-KHONG-TON-TAI-" + suffix, camera, "AUTHORIZED_LATE"));

        // target_event_id rỗng -> vào dead-letter
        receive(resolveEvent("   ", camera, "AUTHORIZED_LATE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incident_dead_letters WHERE topic = ?", Integer.class, topic))
                .isEqualTo(1);
    }
}
