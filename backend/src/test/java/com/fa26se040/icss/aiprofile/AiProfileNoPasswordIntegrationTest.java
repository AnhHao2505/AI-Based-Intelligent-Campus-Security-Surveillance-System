package com.fa26se040.icss.aiprofile;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiModelStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.AiProfileService;
import com.fa26se040.icss.service.EdgeMqttControlService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fa26se040.icss.validation.ReasonCharacters;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Phương án A: lưu version, đổi model và rollback của AI Profile không nhập mật khẩu. Xác nhận bằng lý do: độ dài theo
 * REASON_MIN_LENGTH / REASON_MAX_LENGTH ({@code @ReasonLength}) và ký tự theo {@link ReasonCharacters}. Client cũ còn gửi
 * {@code password}: bị bỏ qua. Model VALIDATED được thêm thẳng vào ai_models (không qua tải lên / edge). Cuối lớp đưa
 * version ACTIVE về model dựng sẵn như AiModelIntegrationTest.
 */
class AiProfileNoPasswordIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/ai-profile";
    /** Mật khẩu đăng nhập của tài khoản test tạo riêng trong lớp này (không phải tài khoản thật); không dùng để xác nhận. */
    private static final String LOGIN_PASSWORD = "aisw-test-password-1";
    private static final String MARKER = "animal_detection_confidence";
    private static final String GOOD_REASON = "Đổi cấu hình AI cho camera cổng chính";

    /** Ba thao tác của AI Profile; SAVE_WITH_MODEL là lưu version vừa đổi tham số vừa đổi model. */
    private enum Op { SAVE_PARAMS, SWITCH_MODEL, SAVE_WITH_MODEL, ROLLBACK }

    private static final List<String> BAD_REASONS = List.of(
            "Đổi cấu hình <script>alert(1)</script> nhẹ hơn",
            "Đổi cấu hình sang bản mới > bản cũ",
            "Đường dẫn C:\\model\\mới đủ dài",
            "Đổi cấu hình dòng một\ndòng hai đủ dài",
            "Đổi cấu hình dòng một\r\ndòng hai đủ dài",
            "Đổi cấu hình có tab\tgiữa chuỗi đủ dài",
            "Đổi cấu hình hợp lệ đủ dài nhưng kết thúc xuống dòng\n",
            "Đổi cấu hình\u0000có byte null đủ dài",
            "Đổi cấu hình gửi mail a@b.com cho nhóm",
            "Đổi cấu hình giá $500 đủ dài",
            "Đổi cấu hình & bản cũ đủ dài",
            "Đổi cấu hình emoji 😀 đủ dài rồi",
            "[[[[[[[[[[[[[[[[[[[[",
            "...............................",
            "- - - - - - - - - - - - -",
            "?! ?! ?! ?! ?! ?! ?! ?!");

    @MockBean private EdgeMqttControlService edgeMqttControlService;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AiModelRepository aiModelRepository;
    @Autowired private AiProfileService aiProfileService;
    @Autowired private SystemConfigService systemConfigService;

    private String suffix;
    private User admin;
    private User fm;
    private User student;
    private Object originalAiServiceUrl;

    @BeforeAll
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        admin = user("ad", Role.ADMIN);
        fm = user("fm", Role.FACILITY_MANAGER);
        student = user("sv", Role.NORMAL_USER);
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterAll
    void restore() {
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        AiModel builtIn = aiModelRepository.findAll().stream()
                .filter(m -> AiModelStatus.BUILT_IN.is(m.getStatus())).findFirst().orElseThrow();
        if (!aiProfileService.getActive().getModel().getId().equals(builtIn.getId())) {
            aiProfileService.createVersion(new AiProfileCreateVersionRequest(aiProfileService.getActive().getVersionNo(),
                    Map.of(), "Kiểm thử AI Profile: đưa về model dựng sẵn", builtIn.getId(),
                    List.of(policy("person", "EVALUATE_ACCESS"))), admin.getEmail());
        }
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
    }

    // ------------------------------------------------------------------ helpers

    private User user(String tag, Role role) {
        return userRepository.save(User.builder()
                .email("aisw." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("AISW-" + tag.toUpperCase() + "-" + suffix)
                .fullName("Test AI Profile " + tag + " " + suffix)
                .password(passwordEncoder.encode(LOGIN_PASSWORD))
                .role(role)
                .accessLevel(3)
                .isActive(true)
                .build());
    }

    private MvcResult call(MockHttpServletRequestBuilder b, User actor, Object body) throws Exception {
        b.header("Authorization", "Bearer " + jwtTokenProvider.generateToken(actor));
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(b).andReturn();
    }

    private JsonNode json(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static Map<String, Object> policy(String cls, String action) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("class_name", cls);
        p.put("action", action);
        return p;
    }

    /** Model đã kiểm đạt (VALIDATED), sha256 ngẫu nhiên để không trùng giữa các lần chạy. */
    private AiModel validatedModel(String tag) {
        byte[] sha = new byte[32];
        new SecureRandom().nextBytes(sha);
        return aiModelRepository.save(AiModel.builder()
                .name("aisw-" + tag + "-" + suffix)
                .format("onnx")
                .sha256(HexFormat.of().formatHex(sha))
                .classNames(new ArrayList<>(List.of("person", "car")))
                .imgsz(640)
                .task("detect")
                .status(AiModelStatus.VALIDATED.name())
                .build());
    }

    private AiProfileVersion active() {
        return aiProfileService.getActive();
    }

    private java.math.BigDecimal activeMarker() {
        return new java.math.BigDecimal(active().getParams().get(MARKER).toString());
    }

    private static java.math.BigDecimal otherMarker(java.math.BigDecimal current) {
        return current.compareTo(new java.math.BigDecimal("0.35")) == 0
                ? new java.math.BigDecimal("0.45")
                : new java.math.BigDecimal("0.35");
    }

    private long versionCount() {
        return jdbc.queryForObject("SELECT count(*) FROM ai_profile_versions", Long.class);
    }

    /** Body của thao tác, KHÔNG có trường password. Rollback về version liền trước version ACTIVE. */
    private Map<String, Object> bodyFor(Op op, String reason) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("baseVersionNo", active().getVersionNo());
        if (reason != null) {
            b.put("reason", reason);
        }
        if (op == Op.ROLLBACK) {
            return b;
        }
        if (op != Op.SWITCH_MODEL) {
            b.put("params", Map.of(MARKER, otherMarker(activeMarker())));
        } else {
            b.put("params", Map.of());
        }
        if (op != Op.SAVE_PARAMS) {
            b.put("modelId", validatedModel(op.name().toLowerCase()).getId());
            b.put("classPolicies", List.of(policy("person", "EVALUATE_ACCESS")));
        }
        return b;
    }

    private String urlFor(Op op) {
        return op == Op.ROLLBACK ? BASE + "/versions/" + (active().getVersionNo() - 1) + "/rollback" : BASE + "/versions";
    }

    private MvcResult run(Op op, User actor, Map<String, Object> body) throws Exception {
        return call(post(urlFor(op)), actor, body);
    }

    private Map<String, Object> auditRow(int versionNo, String action) {
        return jdbc.queryForMap(
                "SELECT reason, changed_by, changed_at, old_value::text AS old_value, new_value::text AS new_value "
                        + "FROM audit_logs WHERE target_type = 'AI_PROFILE' AND action = ? AND target_id = ?",
                action, String.valueOf(versionNo));
    }

    /** Thực hiện một thao tác thành công và kiểm audit đủ: người, version cũ / mới, model cũ / mới, tham số đổi, lý do. */
    private int succeedAndAudit(Op op, String reason, Set<String> expectedChangedKeys) throws Exception {
        AiProfileVersion before = active();
        String oldModel = before.getModel().getName();
        Map<String, Object> body = bodyFor(op, reason);
        UUID newModelId = body.containsKey("modelId") ? (UUID) body.get("modelId") : null;
        Integer rollbackTarget = op == Op.ROLLBACK ? before.getVersionNo() - 1 : null;
        MvcResult r = run(op, admin, body);
        assertEquals(201, r.getResponse().getStatus(), op + " -> " + body(r));
        int created = json(r).path("data").path("versionNo").asInt();
        assertEquals(before.getVersionNo() + 1, created);
        assertEquals(created, active().getVersionNo());
        assertEquals(reason.trim(), active().getChangeReason());
        if (newModelId != null) {
            assertEquals(newModelId, active().getModel().getId());
        }

        Map<String, Object> audit = auditRow(created, op == Op.ROLLBACK ? "ROLLBACK" : "ACTIVATE");
        assertEquals(reason.trim(), audit.get("reason"), "audit.reason");
        assertEquals(admin.getId(), audit.get("changed_by"), "audit.changed_by");
        assertNotNull(audit.get("changed_at"));
        JsonNode oldValue = objectMapper.readTree((String) audit.get("old_value"));
        JsonNode newValue = objectMapper.readTree((String) audit.get("new_value"));
        assertEquals(before.getVersionNo(), oldValue.path("versionNo").asInt(), "audit.old.versionNo");
        assertEquals(created, newValue.path("versionNo").asInt(), "audit.new.versionNo");
        assertEquals(oldModel, oldValue.path("modelName").asText(), "audit.old.modelName");
        assertEquals(active().getModel().getName(), newValue.path("modelName").asText(), "audit.new.modelName");
        if (newModelId != null) {
            assertFalse(oldModel.equals(newValue.path("modelName").asText()));
        }
        if (rollbackTarget != null) {
            assertEquals(rollbackTarget, newValue.path("rollbackOfVersionNo").asInt());
        }
        Set<String> diffKeys = new HashSet<>();
        newValue.path("diff").forEach(change -> diffKeys.add(change.path("key").asText()));
        assertTrue(diffKeys.containsAll(expectedChangedKeys), "audit.new.diff " + diffKeys + " thiếu " + expectedChangedKeys);
        assertFalse(((String) audit.get("old_value")).toLowerCase().contains("password"));
        assertFalse(((String) audit.get("new_value")).toLowerCase().contains("password"));
        return created;
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("Lưu version, đổi model và rollback đều thành công KHÔNG cần mật khẩu; audit đủ người, version cũ / mới, model cũ / mới, tham số đổi, lý do")
    void threeOperations_succeedWithoutPassword_andAudit() throws Exception {
        succeedAndAudit(Op.SAVE_PARAMS, GOOD_REASON + " (lưu tham số)", Set.of(MARKER));
        succeedAndAudit(Op.SWITCH_MODEL, GOOD_REASON + " (đổi model)", Set.of());
        succeedAndAudit(Op.SAVE_WITH_MODEL, GOOD_REASON + " (lưu kèm đổi model)", Set.of(MARKER));
        // rollback về version liền trước (khác model và khác tham số)
        succeedAndAudit(Op.ROLLBACK, GOOD_REASON + " (khôi phục)", Set.of(MARKER));
    }

    @Test
    @DisplayName("Client cũ còn gửi password (đúng, sai, rỗng, null) + trường lạ: bỏ qua, vẫn 201 cho cả ba thao tác; sai nhiều lần không khoá tài khoản")
    void legacyPasswordField_ignored() throws Exception {
        List<Object> legacyValues = new ArrayList<>();
        legacyValues.add("mat-khau-sai-hoan-toan");
        legacyValues.add(LOGIN_PASSWORD);
        legacyValues.add("");
        legacyValues.add(null);
        // ROLLBACK chạy sau cùng: cần version liền trước khác version ACTIVE
        int i = 0;
        for (Op op : List.of(Op.SAVE_PARAMS, Op.SWITCH_MODEL, Op.SAVE_WITH_MODEL, Op.ROLLBACK)) {
            Map<String, Object> body = bodyFor(op, GOOD_REASON + " lần " + (++i));
            body.put("password", legacyValues.get(i - 1));
            body.put("truongLaChuaTungCo", "x");
            MvcResult r = run(op, admin, body);
            assertEquals(201, r.getResponse().getStatus(), op + " -> " + body(r));
        }
        for (int n = 0; n < systemConfigService.getInt(ConfigKey.LOGIN_MAX_FAILED_ATTEMPTS) + 1; n++) {
            Map<String, Object> body = bodyFor(Op.SAVE_PARAMS, GOOD_REASON + " vòng " + n);
            body.put("password", "sai-mat-khau");
            assertEquals(201, run(Op.SAVE_PARAMS, admin, body).getResponse().getStatus());
        }
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ? AND login_locked_until IS NOT NULL",
                Long.class, admin.getId()));
    }

    @Test
    @DisplayName("Lý do thiếu / rỗng / chỉ khoảng trắng / quá ngắn / quá dài / có ký tự cấm -> 400 VALIDATION_ERROR data.reason cho cả ba thao tác, không tạo version")
    void invalidReason_rejectedForAllOperations() throws Exception {
        int min = com.fa26se040.icss.config.TechnicalDefaults.REASON_MIN_LENGTH;
        int max = com.fa26se040.icss.config.TechnicalDefaults.REASON_MAX_LENGTH;
        // đảm bảo có version liền trước để URL rollback hợp lệ (lý do vẫn được kiểm trước mọi thứ khác)
        assertEquals(201, run(Op.SAVE_PARAMS, admin, bodyFor(Op.SAVE_PARAMS, GOOD_REASON + " chuẩn bị")).getResponse().getStatus());

        for (Op op : Op.values()) {
            String subject = op == Op.ROLLBACK ? "Lý do khôi phục" : "Lý do thay đổi";
            String range = subject + " phải có từ " + min + " đến " + max + " ký tự";
            List<String[]> cases = new ArrayList<>();
            cases.add(new String[]{null, null});
            cases.add(new String[]{"", null});
            cases.add(new String[]{" ".repeat(max), null});
            cases.add(new String[]{"a".repeat(min - 1), range});
            cases.add(new String[]{"a".repeat(max + 1), range});
            cases.add(new String[]{"   " + "a".repeat(min - 1) + "   ", range});
            for (String bad : BAD_REASONS) {
                cases.add(new String[]{bad, ReasonCharacters.MESSAGE});
            }
            for (String[] c : cases) {
                int activeBefore = active().getVersionNo();
                long countBefore = versionCount();
                MvcResult r = run(op, admin, bodyFor(op, c[0]));
                String label = op + " lý do " + (c[0] == null ? "null" : "\"" + c[0].replace("\n", "\\n") + "\"");
                assertEquals(400, r.getResponse().getStatus(), label + " -> " + body(r));
                assertEquals("VALIDATION_ERROR", json(r).path("errorCode").asText(), label);
                assertTrue(json(r).path("data").has("reason"), label + " -> " + body(r));
                assertFalse(json(r).path("data").has("password"), label);
                if (c[1] != null) {
                    assertEquals(c[1], json(r).path("data").path("reason").asText(), label);
                }
                assertEquals(activeBefore, active().getVersionNo(), label);
                assertEquals(countBefore, versionCount(), label);
            }
        }
    }

    @Test
    @DisplayName("Lý do hợp lệ có chữ Unicode, số và các dấu cho phép -> 201 và được lưu sau trim (lưu version và rollback)")
    void reasonWithAllowedPunctuation_accepted() throws Exception {
        String reason = "  Thử cấu hình v2 (imgsz 640), giảm tải 30%; xem #123 - ổn? 'tốt' \"nhẹ\" a/b_c + d!  ";
        succeedAndAudit(Op.SAVE_PARAMS, reason, Set.of(MARKER));
        succeedAndAudit(Op.ROLLBACK, reason, Set.of(MARKER));
    }

    @Test
    @DisplayName("Chỉ ADMIN: FACILITY_MANAGER và NORMAL_USER -> 403 cho cả ba thao tác, không tạo version")
    void nonAdmin_forbidden() throws Exception {
        assertEquals(201, run(Op.SAVE_PARAMS, admin, bodyFor(Op.SAVE_PARAMS, GOOD_REASON + " chuẩn bị")).getResponse().getStatus());
        long countBefore = versionCount();
        int activeBefore = active().getVersionNo();
        for (User actor : List.of(fm, student)) {
            for (Op op : Op.values()) {
                MvcResult r = run(op, actor, bodyFor(op, GOOD_REASON));
                assertEquals(403, r.getResponse().getStatus(), actor.getRole() + " " + op + " -> " + body(r));
            }
        }
        assertEquals(countBefore, versionCount());
        assertEquals(activeBefore, active().getVersionNo());
    }

    @Test
    @DisplayName("Kiểm xung đột phiên bản và NO_CHANGE vẫn chạy khi không có mật khẩu")
    void conflictAndNoChange_stillChecked() throws Exception {
        assertEquals(201, run(Op.SAVE_PARAMS, admin, bodyFor(Op.SAVE_PARAMS, GOOD_REASON + " chuẩn bị")).getResponse().getStatus());
        long countBefore = versionCount();
        Map<String, Object> stale = bodyFor(Op.SAVE_PARAMS, GOOD_REASON);
        stale.put("baseVersionNo", active().getVersionNo() - 1);
        MvcResult conflict = run(Op.SAVE_PARAMS, admin, stale);
        assertEquals(409, conflict.getResponse().getStatus(), body(conflict));
        assertEquals("AI_PROFILE_VERSION_CONFLICT", json(conflict).path("errorCode").asText());

        Map<String, Object> same = bodyFor(Op.SAVE_PARAMS, GOOD_REASON);
        same.put("params", Map.of(MARKER, activeMarker()));
        MvcResult noChange = run(Op.SAVE_PARAMS, admin, same);
        assertEquals(400, noChange.getResponse().getStatus(), body(noChange));
        assertEquals("AI_PROFILE_NO_CHANGE", json(noChange).path("errorCode").asText());

        Map<String, Object> staleRollback = bodyFor(Op.ROLLBACK, GOOD_REASON);
        staleRollback.put("baseVersionNo", active().getVersionNo() - 1);
        MvcResult rollbackConflict = run(Op.ROLLBACK, admin, staleRollback);
        assertEquals(409, rollbackConflict.getResponse().getStatus(), body(rollbackConflict));
        assertEquals(countBefore, versionCount());
    }
}
