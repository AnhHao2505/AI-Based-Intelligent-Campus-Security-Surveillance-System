package com.fa26se040.icss.aiprofile;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.aiprofile.AiProfileRuntimeStatusResponse;
import com.fa26se040.icss.dto.aiprofile.CameraAiRuntimeStatusResponse;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraAiRuntimeStatus;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiProfileApplyStatus;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.CameraAiRuntimeStatusRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.AiProfileRuntimeService;
import com.fa26se040.icss.service.AiProfileService;
import com.fa26se040.icss.service.EdgeMqttControlService;
import com.fa26se040.icss.service.EdgeStatusService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * G4 P1: AI Profile có version trên DB test thật (TC-AIP-01..08) và trạng thái áp dụng từ heartbeat.
 * <p>
 * ai_profile_versions chỉ thêm (trigger chặn sửa / xoá) nên version tạo ở đây ở lại DB test; test chỉ đổi
 * unknown_marker_seconds / identity_hold_seconds (không ảnh hưởng ngưỡng khớp mặt mà test khác dựa vào) và assert tương
 * đối theo version ACTIVE lúc chạy. MQTT được mock để bắt payload campus/edge/config/system; ai.service.url để trống để
 * không gửi REST sang tiến trình AI thật của máy dev.
 */
class AiProfileIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/ai-profile";
    /** Mật khẩu của tài khoản test tạo riêng trong lớp này (không phải tài khoản thật). */
    private static final String PASSWORD = "aip-test-password-1";
    private static final List<String> LEGACY_PAYLOAD_KEYS = List.of(
            "face_match_threshold", "detection_confidence", "face_confidence", "after_hour_start", "after_hour_end",
            "night_allowed_access_sources", "unknown_alert_cooldown", "unauthorized_alert_cooldown",
            "suspicious_motion_cooldown", "recording_retention_hours",
            "incident_no_detection_timeout_seconds");

    @MockBean private EdgeMqttControlService edgeMqttControlService;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AiProfileService aiProfileService;
    @Autowired private AiProfileRuntimeService runtimeService;
    @Autowired private EdgeStatusService edgeStatusService;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private CameraRepository cameraRepository;
    @Autowired private CameraAiRuntimeStatusRepository runtimeStatusRepository;
    @Autowired private AiModelRepository aiModelRepository;

    private String suffix;
    private User admin;
    private User fm;
    private User student;
    private Object originalAiServiceUrl;
    private final List<UUID> cameras = new ArrayList<>();
    private final List<String> edges = new ArrayList<>();

    @BeforeAll
    void createUsers() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        admin = user("ad", Role.ADMIN);
        fm = user("fm", Role.FACILITY_MANAGER);
        student = user("sv", Role.NORMAL_USER);
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterAll
    void deactivateUsers() {
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        for (User u : List.of(admin, fm, student)) {
            userRepository.findById(u.getId()).ifPresent(x -> {
                x.setIsActive(false);
                userRepository.save(x);
            });
        }
    }

    @BeforeEach
    void mqttConnected() {
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        clearInvocations(edgeMqttControlService);
    }

    @AfterEach
    void cleanUpCameras() {
        cameras.forEach(cameraRepository::deleteById);
        cameras.clear();
        edges.forEach(e -> jdbc.update("DELETE FROM edge_device_statuses WHERE edge_id = ?", e));
        edges.clear();
    }

    private User user(String tag, Role role) {
        return userRepository.save(User.builder()
                .email("aip." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("AIP-" + tag.toUpperCase() + "-" + suffix)
                .fullName("Test AI Profile " + tag + " " + suffix)
                .password(passwordEncoder.encode(PASSWORD))
                .role(role)
                .accessLevel(3)
                .isActive(true)
                .build());
    }

    // ------------------------------------------------------------------ helpers

    private String bearer(User u) {
        return "Bearer " + jwtTokenProvider.generateToken(u);
    }

    private MvcResult call(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b, User actor, Object body)
            throws Exception {
        b.header("Authorization", bearer(actor));
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(b).andReturn();
    }

    private JsonNode json(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private AiProfileVersion active() {
        return aiProfileService.getActive();
    }

    private static final String TEST_PARAM = "animal_detection_confidence";

    private BigDecimal activeMarker() {
        return new BigDecimal(active().getParams().get(TEST_PARAM).toString());
    }

    private static BigDecimal otherMarker(BigDecimal current) {
        return current.compareTo(new BigDecimal("0.35")) == 0
                ? new BigDecimal("0.45")
                : new BigDecimal("0.35");
    }

    private Map<String, Object> createBody(int base, Map<String, Object> params, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("baseVersionNo", base);
        body.put("params", params);
        body.put("reason", reason);
        return body;
    }

    private int createVersion(Map<String, Object> params) throws Exception {
        MvcResult r = call(post(BASE + "/versions"), admin,
                createBody(active().getVersionNo(), params, "Kiểm thử AI Profile tạo version mới"));
        assertEquals(201, r.getResponse().getStatus(), r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return json(r).path("data").path("versionNo").asInt();
    }

    private long auditCount(String action, int versionNo) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE target_type = 'AI_PROFILE' AND action = ? AND target_id = ?",
                Long.class, action, String.valueOf(versionNo));
    }

    private long notificationCount(User recipient, NotificationType type, UUID referenceId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE recipient_id = ? AND type = ? AND reference_id = ?",
                Long.class, recipient.getId(), type.name(), referenceId);
    }

    // ------------------------------------------------------------------ TC-AIP-01

    @Test
    @DisplayName("TC-AIP-01: ADMIN tạo version -> version + 1 ACTIVE, cũ SUPERSEDED, audit ACTIVATE, FM nhận thông báo, payload MQTT đủ khoá")
    void createVersion_activatesAndPublishes() throws Exception {
        AiProfileVersion before = active();
        BigDecimal nextVal = otherMarker(activeMarker());

        MvcResult r = call(post(BASE + "/versions"), admin, createBody(before.getVersionNo(),
                Map.of(TEST_PARAM, nextVal), "Điều chỉnh ngưỡng phát hiện động vật để kiểm thử"));

        assertEquals(201, r.getResponse().getStatus(), r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode data = json(r).path("data");
        int created = data.path("versionNo").asInt();
        assertEquals(before.getVersionNo() + 1, created);
        assertEquals("ACTIVE", data.path("status").asText());
        assertEquals(before.getVersionNo(), data.path("basedOnVersionNo").asInt());

        AiProfileVersion now = active();
        assertEquals(created, now.getVersionNo());
        assertEquals(0, nextVal.compareTo(new BigDecimal(now.getParams().get(TEST_PARAM).toString())));
        assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT status FROM ai_profile_versions WHERE version_no = ?",
                String.class, before.getVersionNo()));
        assertEquals(1, auditCount("ACTIVATE", created));
        assertEquals(1, notificationCount(fm, NotificationType.AI_PROFILE_ACTIVATED, now.getId()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(edgeMqttControlService, atLeastOnce()).publishSystemConfig(payload.capture());
        Map<String, Object> sent = payload.getValue();
        for (String key : LEGACY_PAYLOAD_KEYS) {
            assertTrue(sent.containsKey(key), "Thiếu khoá cũ " + key + " trong " + sent);
        }
        assertEquals(created, sent.get("ai_profile_version"));
        assertEquals(systemConfigService.getIntWithinBounds(ConfigKey.AI_UNKNOWN_MARKER_SECONDS), sent.get("unknown_marker_seconds"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_IDENTITY_GRACE_SECONDS), sent.get("identity_grace_seconds"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_IDENTITY_HOLD_SECONDS), sent.get("identity_hold_seconds"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_FACE_MATCH_THRESHOLD), sent.get("face_match_threshold"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_FACE_CONFIDENCE), sent.get("face_confidence"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_SUSPICIOUS_MOTION_MIN_DURATION), sent.get("suspicious_motion_min_duration"));
        assertEquals(systemConfigService.getDoubleWithinBounds(ConfigKey.AI_SUSPICIOUS_MOTION_CONFIRM_SECONDS), sent.get("suspicious_motion_confirm_seconds"));
        assertEquals(com.fa26se040.icss.config.TechnicalDefaults.ACCESS_CHECK_TIMEOUT_SECONDS,
                ((Number) sent.get("access_check_timeout_seconds")).doubleValue(), 1e-9);
        assertFalse(sent.containsKey("alert_target_seconds"), sent.toString());
        assertEquals(((Number) now.getParams().get("animal_detection_confidence")).doubleValue(), sent.get("animal_detection_confidence"));
        List<String> tailgatingKeys = sent.keySet().stream()
                .map(String::valueOf).filter(key -> key.startsWith("tailgating_")).toList();
        assertEquals(1, tailgatingKeys.size(), sent.toString());
        assertEquals(LEGACY_PAYLOAD_KEYS.size() + 8 + tailgatingKeys.size() + 2, sent.size(), sent.toString());
        assertEquals(systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS),
                sent.get("model_swap_max_wait_seconds"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sentModel = (Map<String, Object>) sent.get("model");
        assertNotNull(sentModel, sent.toString());
        assertEquals(now.getModel().getId().toString(), sentModel.get("id"));
        assertEquals(now.getClassPolicies(), sentModel.get("class_policies"));
        assertFalse(sent.containsKey("suspicious_motion_enabled"), sent.toString());

        // GET /active (FM): sau V192 chỉ còn 3 param của model; imgsz chỉ đọc lấy theo model
        JsonNode activeJson = json(call(get(BASE + "/active"), fm, null)).path("data");
        assertEquals(created, activeJson.path("versionNo").asInt());
        assertEquals(3, activeJson.path("params").size());
        JsonNode animal = null;
        JsonNode imgsz = null;
        for (JsonNode p : activeJson.path("params")) {
            if ("animal_detection_confidence".equals(p.path("key").asText())) animal = p;
            if ("imgsz".equals(p.path("key").asText())) imgsz = p;
        }
        assertNotNull(animal);
        assertEquals(0.25, animal.path("minValue").asDouble(), 1e-9);
        assertEquals(0.65, animal.path("maxValue").asDouble(), 1e-9);
        assertNotNull(imgsz);
        assertEquals(640, imgsz.path("value").asInt());
        assertEquals(false, imgsz.path("editable").asBoolean());

        // GET /versions/{n} kèm diff với version trước
        JsonNode detail = json(call(get(BASE + "/versions/" + created), fm, null)).path("data");
        assertEquals(before.getVersionNo(), detail.path("previousVersionNo").asInt());
        assertEquals(1, detail.path("diff").size());
        assertEquals(TEST_PARAM, detail.path("diff").get(0).path("key").asText());
        assertEquals(created, json(call(get(BASE + "/versions?size=1"), fm, null))
                .path("data").path("content").get(0).path("versionNo").asInt());
    }

    @Test
    @DisplayName("V192: AI Profile chỉ giữ 3 param model; face_match/face_confidence và tham số hành vi AI nằm ở system_configurations (AI_CONFIG)")
    void migration_movedThresholds() {
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM system_configurations WHERE config_key IN "
                + "('AI_FACE_MATCH_THRESHOLD', 'AI_FACE_CONFIDENCE') AND config_group = 'AI_CONFIG'", Integer.class));
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM ai_profile_param_specs", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_profile_versions WHERE status = 'ACTIVE'", Integer.class));
        Map<String, Object> v1 = jdbc.queryForMap("SELECT change_reason, class_policies::text AS cp FROM ai_profile_versions WHERE version_no = 1");
        assertEquals("Initial version migrated from system configuration", v1.get("change_reason"));
        assertTrue(v1.get("cp").toString().contains("EVALUATE_ACCESS"));
        assertEquals("30", jdbc.queryForObject("SELECT config_value FROM system_configurations WHERE config_key = 'AI_PROFILE_APPLY_TIMEOUT_SECONDS'",
                String.class));
    }

    @Test
    @DisplayName("V184: ngưỡng động vật có spec và version SYSTEM kế tiếp sao chép profile trước đó")
    void migration_animalConfidence() {
        String key = "animal_detection_confidence";
        Map<String, Object> spec = jdbc.queryForMap("""
                SELECT data_type, min_value, max_value, group_code, label_vi, editable
                FROM ai_profile_param_specs WHERE param_key = ?
                """, key);
        assertEquals("DECIMAL", spec.get("data_type"));
        assertEquals(0, new BigDecimal("0.25").compareTo((BigDecimal) spec.get("min_value")));
        assertEquals(0, new BigDecimal("0.65").compareTo((BigDecimal) spec.get("max_value")));
        assertEquals("B", spec.get("group_code"));
        assertEquals("Độ nhạy phát hiện động vật", spec.get("label_vi"));
        assertEquals(true, spec.get("editable"));

        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*)
                FROM ai_profile_versions migrated
                JOIN ai_profile_versions previous ON previous.version_no = migrated.based_on_version_no
                WHERE migrated.change_reason = 'V184: add animal detection confidence'
                  AND migrated.created_by IS NULL
                  AND migrated.version_no = previous.version_no + 1
                  AND previous.status = 'SUPERSEDED'
                  AND migrated.model_id = previous.model_id
                  AND migrated.class_policies = previous.class_policies
                  AND previous.params -> 'animal_detection_confidence' IS NULL
                  AND migrated.params = previous.params || '{"animal_detection_confidence": 0.25}'::jsonb
                """, Integer.class));
    }

    @Test
    @DisplayName("V175-V192: lịch sử G1 vẫn giữ trên versions cũ; tham số hành vi & CAMERA_RECORDING đã tách đúng nhóm")
    void migration_g1() {
        Map<String, Object> g1 = jdbc.queryForMap("SELECT version_no, based_on_version_no, status, params::text AS p FROM ai_profile_versions "
                + "WHERE change_reason = 'G1: add timing parameters' ORDER BY version_no LIMIT 1");
        for (String key : List.of("access_check_timeout_seconds", "alert_target_seconds",
                "suspicious_motion_min_duration", "suspicious_motion_confirm_seconds")) {
            assertTrue(g1.get("p").toString().contains(key), key + " thiếu trong " + g1.get("p"));
        }
        int g1No = ((Number) g1.get("version_no")).intValue();
        assertEquals(0, new BigDecimal("4.0").compareTo(jdbc.queryForObject(
                "SELECT (params ->> 'alert_target_seconds')::numeric FROM ai_profile_versions WHERE version_no = ?",
                BigDecimal.class, g1No)));
        assertEquals(g1No - 1, ((Number) g1.get("based_on_version_no")).intValue());
        assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT status FROM ai_profile_versions WHERE version_no = ?", String.class, g1No - 1));

        // V178 xoá khoá toàn hệ thống AI_SUSPICIOUS_MOTION_ENABLED, V192 chuyển EVIDENCE_RETENTION_DAYS sang CAMERA_RECORDING (display_order = 3)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM system_configurations WHERE config_key = 'AI_SUSPICIOUS_MOTION_ENABLED'", Integer.class));
        Map<String, Object> evidence = jdbc.queryForMap("SELECT data_type, min_value, max_value, config_group, display_order FROM system_configurations "
                + "WHERE config_key = 'EVIDENCE_RETENTION_DAYS'");
        assertEquals("INTEGER", evidence.get("data_type"));
        assertEquals("CAMERA_RECORDING", evidence.get("config_group"));
        assertEquals(3, ((Number) evidence.get("display_order")).intValue());
    }

    @Test
    @DisplayName("V192: gửi tham số hành vi/kỹ thuật đã tách khỏi AI Profile vào POST /versions -> 400 VALIDATION_ERROR theo từng khoá")
    void removedProfileKeys_rejectedOnCreateVersion() throws Exception {
        AiProfileVersion before = active();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("identity_grace_seconds", 1.5);
        params.put("identity_hold_seconds", 1.0);
        params.put("access_check_timeout_seconds", 1.5);
        params.put("alert_target_seconds", 4.0);
        params.put("unknown_marker_seconds", 5);

        MvcResult r = call(post(BASE + "/versions"), admin,
                createBody(before.getVersionNo(), params, "Thử gửi khoá đã tách khỏi AI Profile"));

        assertEquals(400, r.getResponse().getStatus(), r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode body = json(r);
        assertEquals("VALIDATION_ERROR", body.path("errorCode").asText());
        for (String key : params.keySet()) {
            assertTrue(body.path("data").has(key), "Thiếu lỗi khoá " + key);
        }
        assertEquals(before.getVersionNo(), active().getVersionNo());
    }

    @Test
    @DisplayName("V192: sửa detection_confidence và animal_detection_confidence độc lập trong AI Profile thành công")
    void modelConfidenceParams_editableIndependently() throws Exception {
        BigDecimal currentDet = new BigDecimal(active().getParams().get("detection_confidence").toString());
        double newDet = currentDet.compareTo(new BigDecimal("0.45")) == 0 ? 0.50 : 0.45;
        int created = createVersion(Map.of("detection_confidence", newDet));
        assertEquals(created, active().getVersionNo());

        BigDecimal newAnimal = otherMarker(activeMarker());
        assertEquals(created + 1, createVersion(Map.of("animal_detection_confidence", newAnimal)));
    }

    // ------------------------------------------------------------------ TC-AIP-02, 03

    @Test
    @DisplayName("TC-AIP-02: lý do < 10 ký tự -> 400 VALIDATION_ERROR data.reason cho tạo version và rollback; không tạo version, không gửi cấu hình")
    void shortReason_noVersion() throws Exception {
        AiProfileVersion before = active();
        Map<String, Object> params = Map.of(TEST_PARAM, otherMarker(activeMarker()));

        MvcResult shortReason = call(post(BASE + "/versions"), admin,
                createBody(before.getVersionNo(), params, "ngắn"));
        assertEquals(400, shortReason.getResponse().getStatus());
        assertEquals("VALIDATION_ERROR", json(shortReason).path("errorCode").asText());
        assertTrue(json(shortReason).path("data").has("reason"));

        MvcResult shortRollback = call(post(BASE + "/versions/" + before.getVersionNo() + "/rollback"), admin,
                Map.of("baseVersionNo", before.getVersionNo(), "reason", "ngắn"));
        assertEquals(400, shortRollback.getResponse().getStatus());
        assertTrue(json(shortRollback).path("data").has("reason"));

        assertEquals(before.getVersionNo(), active().getVersionNo());
        verify(edgeMqttControlService, never()).publishSystemConfig(anyMap());
    }

    @Test
    @DisplayName("TC-AIP-02c: câu lỗi độ dài lý do lấy TechnicalDefaults.REASON_MIN_LENGTH / REASON_MAX_LENGTH")
    void reasonLengthFollowsConfig() throws Exception {
        AiProfileVersion before = active();
        int min = com.fa26se040.icss.config.TechnicalDefaults.REASON_MIN_LENGTH;
        int max = com.fa26se040.icss.config.TechnicalDefaults.REASON_MAX_LENGTH;
        MvcResult tooLong = call(post(BASE + "/versions/" + before.getVersionNo() + "/rollback"), admin,
                Map.of("baseVersionNo", before.getVersionNo(), "reason", "x".repeat(max + 1)));
        assertEquals(400, tooLong.getResponse().getStatus());
        assertEquals("VALIDATION_ERROR", json(tooLong).path("errorCode").asText());
        assertEquals("Lý do khôi phục phải có từ " + min + " đến " + max + " ký tự",
                json(tooLong).path("data").path("reason").asText());
        assertEquals(before.getVersionNo(), active().getVersionNo());
    }

    @Test
    @DisplayName("TC-AIP-03: tham số ngoài khoảng / khoá lạ / khoá chỉ đọc -> 400 liệt kê theo khoá; không đổi gì -> 400 AI_PROFILE_NO_CHANGE")
    void invalidParams_rejected() throws Exception {
        AiProfileVersion before = active();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("face_match_threshold", 0.9);
        params.put("detection_confidence", 0.1);
        params.put("animal_detection_confidence", 0.24);
        params.put("foo", 1);
        params.put("imgsz", 320);

        MvcResult r = call(post(BASE + "/versions"), admin,
                createBody(before.getVersionNo(), params, "Lý do hợp lệ đủ mười ký tự"));
        assertEquals(400, r.getResponse().getStatus());
        JsonNode body = json(r);
        assertEquals("VALIDATION_ERROR", body.path("errorCode").asText());
        assertTrue(body.path("data").has("face_match_threshold"));
        assertEquals("Giá trị phải từ 0.3 đến 0.65", body.path("data").path("detection_confidence").asText());
        assertEquals("Giá trị phải từ 0.25 đến 0.65", body.path("data").path("animal_detection_confidence").asText());
        assertTrue(body.path("data").has("foo"));
        assertTrue(body.path("data").has("imgsz"));

        MvcResult same = call(post(BASE + "/versions"), admin, createBody(before.getVersionNo(),
                Map.of(TEST_PARAM, activeMarker()), "Lý do hợp lệ đủ mười ký tự"));
        assertEquals(400, same.getResponse().getStatus());
        assertEquals("AI_PROFILE_NO_CHANGE", json(same).path("errorCode").asText());

        assertEquals(before.getVersionNo(), active().getVersionNo());
    }

    // ------------------------------------------------------------------ TC-AIP-04

    @Test
    @DisplayName("TC-AIP-04: rollback -> version mới chép params của version được chọn, rollback_of_version_no ghi lại, audit ROLLBACK")
    void rollback_copiesParams() throws Exception {
        int target = active().getVersionNo();
        Map<String, Object> targetParams = active().getParams();
        BigDecimal det = new BigDecimal(active().getParams().get("detection_confidence").toString());
        BigDecimal newDet = det.compareTo(new BigDecimal("0.45")) == 0 ? new BigDecimal("0.50") : new BigDecimal("0.45");
        int changed = createVersion(Map.of("detection_confidence", newDet));
        assertEquals(target + 1, changed);

        MvcResult r = call(post(BASE + "/versions/" + target + "/rollback"), admin,
                Map.of("baseVersionNo", changed, "reason", "Khôi phục tham số trước khi thử nghiệm"));

        assertEquals(201, r.getResponse().getStatus(), r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode data = json(r).path("data");
        int rolled = data.path("versionNo").asInt();
        assertEquals(changed + 1, rolled);
        assertEquals(target, data.path("rollbackOfVersionNo").asInt());
        assertEquals(changed, data.path("basedOnVersionNo").asInt());

        AiProfileVersion now = active();
        assertEquals(rolled, now.getVersionNo());
        for (Map.Entry<String, Object> e : targetParams.entrySet()) {
            assertEquals(0, new BigDecimal(e.getValue().toString()).compareTo(new BigDecimal(now.getParams().get(e.getKey()).toString())),
                    e.getKey());
        }
        assertEquals(1, auditCount("ROLLBACK", rolled));
        assertEquals(1, notificationCount(fm, NotificationType.AI_PROFILE_ACTIVATED, now.getId()));
    }

    // ------------------------------------------------------------------ TC-AIP-07

    @Test
    @DisplayName("TC-AIP-07: baseVersionNo cũ -> 409 AI_PROFILE_VERSION_CONFLICT; DB chặn UPDATE params và DELETE")
    void staleBase_conflict_andTriggerBlocksChanges() throws Exception {
        int stale = active().getVersionNo();
        createVersion(Map.of(TEST_PARAM, otherMarker(activeMarker())));
        int current = active().getVersionNo();

        MvcResult r = call(post(BASE + "/versions"), admin, createBody(stale,
                Map.of(TEST_PARAM, otherMarker(activeMarker())), "Lý do hợp lệ đủ mười ký tự"));
        assertEquals(409, r.getResponse().getStatus());
        assertEquals("AI_PROFILE_VERSION_CONFLICT", json(r).path("errorCode").asText());
        assertTrue(json(r).path("message").asText().contains("version " + current), json(r).path("message").asText());

        MvcResult rb = call(post(BASE + "/versions/" + stale + "/rollback"), admin,
                Map.of("baseVersionNo", stale, "reason", "Lý do hợp lệ đủ mười ký tự"));
        assertEquals(409, rb.getResponse().getStatus());
        assertEquals(current, active().getVersionNo());

        DataAccessException update = assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE ai_profile_versions SET params = '{}'::jsonb WHERE version_no = ?", current));
        assertTrue(update.getMessage().contains("append-only"), update.getMessage());
        DataAccessException supersededBack = assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE ai_profile_versions SET status = 'ACTIVE' WHERE version_no = ?", stale));
        assertTrue(supersededBack.getMessage().contains("append-only"), supersededBack.getMessage());
        DataAccessException delete = assertThrows(DataAccessException.class, () -> jdbc.update(
                "DELETE FROM ai_profile_versions WHERE version_no = ?", stale));
        assertTrue(delete.getMessage().contains("append-only"), delete.getMessage());
    }

    // ------------------------------------------------------------------ TC-AIP-08

    @Test
    @DisplayName("TC-AIP-08: FM gọi POST (tạo / rollback / republish) -> 403; FM đọc được; NORMAL_USER không đọc được")
    void roles() throws Exception {
        int base = active().getVersionNo();
        assertEquals(403, call(post(BASE + "/versions"), fm, createBody(base,
                Map.of(TEST_PARAM, otherMarker(activeMarker())), "Lý do hợp lệ đủ mười ký tự"))
                .getResponse().getStatus());
        assertEquals(403, call(post(BASE + "/versions"), fm, Map.of("params", "sai-dinh-dang")).getResponse().getStatus());
        assertEquals(403, call(post(BASE + "/versions/" + base + "/rollback"), fm,
                Map.of("baseVersionNo", base, "reason", "Lý do hợp lệ đủ mười ký tự")).getResponse().getStatus());
        assertEquals(403, call(post(BASE + "/republish"), fm, null).getResponse().getStatus());
        assertEquals(base, active().getVersionNo());

        assertEquals(200, call(get(BASE + "/active"), fm, null).getResponse().getStatus());
        assertEquals(200, call(get(BASE + "/versions"), fm, null).getResponse().getStatus());
        assertEquals(200, call(get(BASE + "/runtime-status"), fm, null).getResponse().getStatus());
        assertEquals(403, call(get(BASE + "/active"), student, null).getResponse().getStatus());

        MvcResult republish = call(post(BASE + "/republish"), admin, null);
        assertEquals(200, republish.getResponse().getStatus());
        assertEquals(base, json(republish).path("data").path("versionNo").asInt());
        assertTrue(json(republish).path("data").path("published").asBoolean());
        assertEquals(base, active().getVersionNo());
        verify(edgeMqttControlService, atLeastOnce()).publishSystemConfig(anyMap());
    }

    // ------------------------------------------------------------------ heartbeat + trạng thái

    private Camera newCamera(OperationalStatus status) {
        Camera c = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-AIP-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase())
                .name("Camera AI Profile " + suffix)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(status)
                .build());
        cameras.add(c.getId());
        return c;
    }

    private void heartbeat(String edgeId, Camera camera, Map<String, Object> extra) throws Exception {
        heartbeat(edgeId, camera, true, extra);
    }

    private void heartbeat(String edgeId, Camera camera, boolean connected, Map<String, Object> extra) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("edge_id", edgeId);
        payload.put("status", "ONLINE");
        payload.put("ts", OffsetDateTime.now().toString());
        payload.put("cameras", List.of(Map.of("camera_code", camera.getCameraCode(), "fps", 10.0, "connected", connected)));
        payload.putAll(extra);
        edgeStatusService.processHeartbeat("campus/edge/status/" + edgeId, objectMapper.writeValueAsString(payload));
    }

    private CameraAiRuntimeStatusResponse statusOf(Camera camera) {
        AiProfileRuntimeStatusResponse all = runtimeService.getRuntimeStatus();
        return all.cameras().stream().filter(c -> c.cameraId().equals(camera.getId())).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("Heartbeat: edge cũ (thiếu khoá) -> UNKNOWN_VERSION, job không báo; báo đúng version -> APPLIED, điền sha256 model dựng sẵn")
    void heartbeat_appliedAndLegacy() throws Exception {
        String edgeId = "edge-aip-" + suffix + "-a";
        edges.add(edgeId);
        Camera camera = newCamera(OperationalStatus.ONLINE);

        heartbeat(edgeId, camera, Map.of());
        CameraAiRuntimeStatus legacy = runtimeStatusRepository.findById(camera.getId()).orElseThrow();
        assertEquals(edgeId, legacy.getEdgeId());
        assertNull(legacy.getRunningProfileVersion());
        assertEquals(AiProfileApplyStatus.UNKNOWN_VERSION, statusOf(camera).status());
        runtimeService.checkApplyFailures(OffsetDateTime.now().plusHours(1));
        assertNull(runtimeStatusRepository.findById(camera.getId()).orElseThrow().getFailureNotifiedForVersion());

        int activeNo = active().getVersionNo();
        String sha = "ab".repeat(32);
        AiModel modelBefore = aiModelRepository.findById(active().getModel().getId()).orElseThrow();
        Map<String, Object> model = Map.of("name", "yolo26n.pt", "sha256", sha, "format", "pt", "ultralytics_version", "8.3.0");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("ai_profile_version", activeNo);
        extra.put("apply_error", null);
        extra.put("model", model);
        heartbeat(edgeId, camera, extra);

        CameraAiRuntimeStatusResponse s = statusOf(camera);
        assertEquals(AiProfileApplyStatus.APPLIED, s.status());
        assertEquals(activeNo, s.runningProfileVersion());
        assertEquals("yolo26n.pt", s.runningModelName());
        AiModel modelAfter = aiModelRepository.findById(modelBefore.getId()).orElseThrow();
        assertEquals(modelBefore.getSha256() != null ? modelBefore.getSha256() : sha, modelAfter.getSha256());

        // Edge cũ gửi lại heartbeat thiếu khoá: giữ version đã biết
        heartbeat(edgeId, camera, Map.of());
        assertEquals(activeNo, runtimeStatusRepository.findById(camera.getId()).orElseThrow().getRunningProfileVersion());

        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        cameraRepository.save(camera);
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA, statusOf(camera).status());
    }

    @Test
    @DisplayName("G1: 2 edge cùng khai một camera, chỉ edge A có hình -> dòng trạng thái AI giữ dữ liệu của A; edge B (connected=false) không ghi đè; camera chỉ B báo thì không có dòng")
    void heartbeat_twoEdges_onlyConnectedEdgeWrites() throws Exception {
        String edgeA = "edge-aip-" + suffix + "-m1";
        String edgeB = "edge-aip-" + suffix + "-m2";
        edges.add(edgeA);
        edges.add(edgeB);
        Camera camera = newCamera(OperationalStatus.ONLINE);
        int activeNo = active().getVersionNo();

        Map<String, Object> fromA = new LinkedHashMap<>();
        fromA.put("ai_profile_version", activeNo);
        fromA.put("apply_error", null);
        heartbeat(edgeA, camera, true, fromA);

        Map<String, Object> fromB = new LinkedHashMap<>();
        fromB.put("ai_profile_version", 1);
        fromB.put("apply_error", "Edge B không mở được camera");
        heartbeat(edgeB, camera, false, fromB);
        heartbeat(edgeA, camera, true, fromA);
        heartbeat(edgeB, camera, false, fromB);

        CameraAiRuntimeStatus row = runtimeStatusRepository.findById(camera.getId()).orElseThrow();
        assertEquals(edgeA, row.getEdgeId());
        assertEquals(activeNo, row.getRunningProfileVersion());
        assertNull(row.getApplyError());
        assertEquals(AiProfileApplyStatus.APPLIED, statusOf(camera).status());
        assertEquals(0, runtimeService.checkApplyFailures(OffsetDateTime.now()));

        // Camera mà mọi edge đều báo connected=false -> không tạo dòng
        Camera noVideo = newCamera(OperationalStatus.ONLINE);
        heartbeat(edgeB, noVideo, false, fromB);
        assertTrue(runtimeStatusRepository.findById(noVideo.getId()).isEmpty());
    }

    @Test
    @DisplayName("Heartbeat apply_error -> FAILED (lý do nguyên văn); job audit APPLY_FAILED + 1 thông báo ADMIN, chạy lại không báo nữa")
    void heartbeat_failed_notifiesOnce() throws Exception {
        String edgeId = "edge-aip-" + suffix + "-b";
        edges.add(edgeId);
        Camera camera = newCamera(OperationalStatus.ONLINE);
        AiProfileVersion activeVersion = active();
        int activeNo = activeVersion.getVersionNo();

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("ai_profile_version", activeNo - 1);
        extra.put("apply_error", "Không nạp được model: file hỏng");
        heartbeat(edgeId, camera, extra);

        CameraAiRuntimeStatusResponse s = statusOf(camera);
        assertEquals(AiProfileApplyStatus.FAILED, s.status());
        assertEquals("Không nạp được model: file hỏng", s.reason());

        long auditBefore = auditCount("APPLY_FAILED", activeNo);
        runtimeService.checkApplyFailures(OffsetDateTime.now());
        assertEquals(activeNo, runtimeStatusRepository.findById(camera.getId()).orElseThrow().getFailureNotifiedForVersion());
        assertEquals(1, notificationCount(admin, NotificationType.AI_PROFILE_APPLY_FAILED, activeVersion.getId()));
        assertTrue(auditCount("APPLY_FAILED", activeNo) > auditBefore);
        long auditAfterFirst = auditCount("APPLY_FAILED", activeNo);
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE target_type = 'AI_PROFILE' AND action = 'APPLY_FAILED'"
                + " AND new_value::text LIKE ?", Long.class, "%" + camera.getCameraCode() + "%") == 1);

        runtimeService.checkApplyFailures(OffsetDateTime.now());
        assertEquals(1, notificationCount(admin, NotificationType.AI_PROFILE_APPLY_FAILED, activeVersion.getId()));
        assertEquals(auditAfterFirst, auditCount("APPLY_FAILED", activeNo));
    }

    @Test
    @DisplayName("V190-V192: AI_IDENTITY_GRACE_SECONDS cho phép min_value = 0.0 trong system_configurations (AI_CONFIG)")
    void migration_identityGraceMinZero() {
        Map<String, Object> spec = jdbc.queryForMap(
                "SELECT min_value, max_value, config_group FROM system_configurations WHERE config_key = 'AI_IDENTITY_GRACE_SECONDS'");
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) spec.get("min_value")));
        assertEquals("AI_CONFIG", spec.get("config_group"));
    }
}
