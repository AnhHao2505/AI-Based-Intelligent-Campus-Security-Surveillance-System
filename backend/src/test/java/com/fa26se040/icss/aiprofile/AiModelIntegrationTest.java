package com.fa26se040.icss.aiprofile;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.dto.edge.EdgeRpcReplyDto;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiModelStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.InternalServiceKeyFilter;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.AiModelService;
import com.fa26se040.icss.service.AiProfileService;
import com.fa26se040.icss.service.EdgeMqttControlService;
import com.fa26se040.icss.service.EdgeStatusService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * G4 P2+P3: tải model YOLO lên và đổi model qua AI Profile version trên DB test thật (TC-AIM-01..10).
 * <p>
 * MinioClient, MQTT (EdgeMqttControlService) và danh sách edge trực tuyến (EdgeStatusService) được mock; reply của edge
 * gọi thẳng AiModelService.handleRpcReply như listener MQTT. Mỗi lần tải dùng nội dung ngẫu nhiên (sha256 không trùng giữa
 * các lần chạy). ai_profile_versions chỉ thêm: test đổi model rồi khôi phục, @AfterAll đưa version ACTIVE về model dựng sẵn.
 */
class AiModelIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/ai-profile";
    private static final String PASSWORD = "aim-test-password-1";
    private static final String EDGE_A = "edge-aim-a";
    private static final String EDGE_B = "edge-aim-b";
    private static final String SIGNED_URL = "http://minio.test/ai-models/signed";
    private static final SecureRandom RANDOM = new SecureRandom();

    @MockBean private EdgeMqttControlService edgeMqttControlService;
    @MockBean private EdgeStatusService edgeStatusService;
    @MockBean private MinioClient minioClient;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AiModelRepository aiModelRepository;
    @Autowired private AiModelService aiModelService;
    @Autowired private AiProfileService aiProfileService;
    @Autowired private SystemConfigService systemConfigService;

    @Value("${icss.internal.service-key}")
    private String serviceKey;

    private String suffix;
    private User admin;
    private User fm;
    private Object originalAiServiceUrl;
    private final List<UUID> createdModels = new ArrayList<>();

    @BeforeAll
    void createUsers() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        admin = user("ad", Role.ADMIN);
        fm = user("fm", Role.FACILITY_MANAGER);
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterAll
    void restore() {
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        AiProfileVersion active = aiProfileService.getActive();
        AiModel builtIn = builtIn();
        if (!active.getModel().getId().equals(builtIn.getId())) {
            aiProfileService.createVersion(new AiProfileCreateVersionRequest(active.getVersionNo(), Map.of(), PASSWORD,
                    "Kiểm thử model AI: đưa AI Profile về model dựng sẵn", builtIn.getId(),
                    List.of(policy("person", "EVALUATE_ACCESS"))), admin.getEmail());
        }
        // Model không version nào trỏ tới: xoá dòng test (model có version trỏ tới phải giữ, FK của bảng chỉ thêm)
        for (UUID id : createdModels) {
            jdbc.update("UPDATE ai_models SET source_model_id = NULL WHERE source_model_id = ?", id);
        }
        for (UUID id : createdModels) {
            jdbc.update("DELETE FROM ai_models WHERE id = ? AND NOT EXISTS (SELECT 1 FROM ai_profile_versions v WHERE v.model_id = ?)",
                    id, id);
        }
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        for (User u : List.of(admin, fm)) {
            userRepository.findById(u.getId()).ifPresent(x -> {
                x.setIsActive(false);
                userRepository.save(x);
            });
        }
    }

    @BeforeEach
    void mocks() throws Exception {
        clearInvocations(edgeMqttControlService, minioClient);
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeMqttControlService.publishRpcRequest(anyString(), anyMap(), anyString())).thenReturn(true);
        when(edgeStatusService.findOnlineEdgeIds()).thenReturn(List.of(EDGE_A, EDGE_B));
        when(minioClient.bucketExists(any())).thenReturn(true);
        when(minioClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class))).thenReturn(SIGNED_URL);
    }

    private User user(String tag, Role role) {
        return userRepository.save(User.builder()
                .email("aim." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("AIM-" + tag.toUpperCase() + "-" + suffix)
                .fullName("Test AI Model " + tag + " " + suffix)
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

    private MvcResult call(MockHttpServletRequestBuilder b, User actor, Object body) throws Exception {
        b.header("Authorization", bearer(actor));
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

    private static byte[] randomBytes(int size) {
        byte[] b = new byte[size];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private MvcResult upload(User actor, String filename, byte[] content, String name) throws Exception {
        MockHttpServletRequestBuilder b = multipart(BASE + "/models")
                .file(new MockMultipartFile("file", filename, "application/octet-stream", content))
                .param("name", name)
                .param("note", "Model kiểm thử " + suffix)
                .header("Authorization", bearer(actor));
        MvcResult r = mockMvc.perform(b).andReturn();
        if (r.getResponse().getStatus() == 201) {
            createdModels.add(UUID.fromString(json(r).path("data").path("model").path("id").asText()));
        }
        return r;
    }

    private UUID uploadOk(String filename, byte[] content) throws Exception {
        MvcResult r = upload(admin, filename, content, "aim-" + suffix + "-" + filename);
        assertEquals(201, r.getResponse().getStatus(), body(r));
        return UUID.fromString(json(r).path("data").path("model").path("id").asText());
    }

    private AiModel model(UUID id) {
        return aiModelRepository.findById(id).orElseThrow();
    }

    private AiModel builtIn() {
        return aiModelRepository.findAll().stream().filter(m -> AiModelStatus.BUILT_IN.is(m.getStatus())).findFirst().orElseThrow();
    }

    private boolean reply(UUID modelId, boolean success, Map<String, Object> data, String errorCode, String errorMessage) {
        String corr = model(modelId).getRpcCorrelationId();
        return aiModelService.handleRpcReply(EdgeRpcReplyDto.builder().correlationId(corr).success(success)
                .errorCode(errorCode).errorMessage(errorMessage).data(data).build());
    }

    private static Map<String, Object> validation(String edgeId, String task, List<String> classes, int imgsz, String sha) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("edge_id", edgeId);
        data.put("task", task);
        data.put("class_names", classes);
        data.put("imgsz", imgsz);
        data.put("infer_ms", 12.5);
        data.put("ultralytics_version", "8.3.40");
        if (sha != null) {
            data.put("sha256", sha);
        }
        return data;
    }

    private UUID uploadValidated(List<String> classes, int imgsz) throws Exception {
        byte[] content = randomBytes(512);
        UUID id = uploadOk("valid.onnx", content);
        assertTrue(reply(id, true, validation(EDGE_A, "detect", classes, imgsz, sha256(content)), null, null));
        assertEquals("VALIDATED", model(id).getStatus());
        return id;
    }

    private static Map<String, Object> policy(String cls, String action) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("class_name", cls);
        p.put("action", action);
        return p;
    }

    private long audit(String action, UUID modelId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE target_type = 'AI_MODEL' AND action = ? AND target_id = ?",
                Long.class, action, modelId.toString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureRpc(String action, ArgumentCaptor<String> corr) {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(edgeMqttControlService, atLeastOnce()).publishRpcRequest(eq(action), payload.capture(), corr.capture());
        return payload.getValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lastSystemPayload() {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(edgeMqttControlService, atLeastOnce()).publishSystemConfig(payload.capture());
        return payload.getValue();
    }

    private Map<String, Object> versionBody(int base, UUID modelId, List<Map<String, Object>> policies) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("baseVersionNo", base);
        b.put("password", PASSWORD);
        b.put("reason", "Kiểm thử đổi model AI qua version mới");
        if (modelId != null) {
            b.put("modelId", modelId);
        }
        if (policies != null) {
            b.put("classPolicies", policies);
        }
        return b;
    }

    // ------------------------------------------------------------------ TC-AIM-01

    @Test
    @DisplayName("TC-AIM-01: tải .onnx -> VALIDATING, gửi VALIDATE_MODEL cho 1 edge ONLINE (target_edge_id), lưu ai-models/<sha256>.onnx; reply đạt -> VALIDATED, audit UPLOAD + VALIDATE; reply trùng bị bỏ qua")
    void uploadOnnx_validated() throws Exception {
        byte[] content = randomBytes(1024);
        String sha = sha256(content);
        MvcResult r = upload(admin, "people.onnx", content, "people-" + suffix);
        assertEquals(201, r.getResponse().getStatus(), body(r));
        JsonNode data = json(r).path("data");
        assertTrue(data.path("rpcDispatched").asBoolean());
        assertEquals(EDGE_A, data.path("targetEdgeId").asText());
        assertEquals("VALIDATING", data.path("model").path("status").asText());
        assertEquals(sha, data.path("model").path("sha256").asText());
        UUID id = UUID.fromString(data.path("model").path("id").asText());

        ArgumentCaptor<PutObjectArgs> put = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(minioClient, atLeastOnce()).putObject(put.capture());
        PutObjectArgs stored = put.getAllValues().stream().filter(a -> "ai-models".equals(a.bucket())).findFirst().orElseThrow();
        assertEquals(sha + ".onnx", stored.object());
        assertNotNull(stored.sse(), "File model phải lưu có SSE");

        ArgumentCaptor<String> corr = ArgumentCaptor.forClass(String.class);
        Map<String, Object> payload = captureRpc(AiModelService.ACTION_VALIDATE, corr);
        assertEquals(EDGE_A, payload.get("target_edge_id"));
        assertEquals(id.toString(), payload.get("model_id"));
        assertEquals(sha + ".onnx", payload.get("object_key"));
        assertEquals(sha, payload.get("sha256"));
        assertEquals(systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS), payload.get("timeout_s"));
        AiModel pending = model(id);
        assertEquals(corr.getValue(), pending.getRpcCorrelationId());
        assertEquals(EDGE_A, pending.getRpcEdgeId());
        assertEquals(1, audit("UPLOAD", id));

        assertTrue(reply(id, true, validation(EDGE_A, "detect", List.of("person", "car"), 640, sha), null, null));
        AiModel validated = model(id);
        assertEquals("VALIDATED", validated.getStatus());
        assertEquals(List.of("person", "car"), validated.getClassNames());
        assertEquals(640, validated.getImgsz());
        assertEquals("detect", validated.getTask());
        assertEquals(12.5, validated.getInferMs());
        assertEquals("8.3.40", validated.getUltralyticsVersion());
        assertEquals(EDGE_A, validated.getValidatedByEdgeId());
        assertNull(validated.getRpcCorrelationId());
        assertEquals(1, audit("VALIDATE", id));

        // Reply trùng (cùng correlationId) sau khi đã ghi kết quả: bỏ qua
        assertFalse(aiModelService.handleRpcReply(EdgeRpcReplyDto.builder().correlationId(corr.getValue()).success(false)
                .errorMessage("muộn").data(Map.of("edge_id", EDGE_A)).build()));
        assertEquals("VALIDATED", model(id).getStatus());

        MvcResult detail = call(get(BASE + "/models/" + id), admin, null);
        assertEquals(200, detail.getResponse().getStatus());
        JsonNode d = json(detail).path("data");
        assertEquals(640, d.path("imgsz").asInt());
        assertEquals(12.5, d.path("inferMs").asDouble());
        assertEquals("person", d.path("classNames").get(0).asText());
        assertEquals(0, d.path("versionCount").asLong());

        MvcResult list = call(get(BASE + "/models"), admin, null);
        assertEquals(200, list.getResponse().getStatus());
        boolean listed = false;
        for (JsonNode m : json(list).path("data")) {
            listed |= id.toString().equals(m.path("id").asText()) && "VALIDATED".equals(m.path("status").asText());
        }
        assertTrue(listed);
    }

    // ------------------------------------------------------------------ TC-AIM-02

    @Test
    @DisplayName("TC-AIM-02: tải .pt -> CONVERTING + CONVERT_MODEL; edge báo đã chuyển (file .onnx có trên MinIO) -> model .onnx mới (source_model_id) VALIDATING trên cùng edge -> VALIDATED; file .pt về UPLOADED")
    void uploadPt_convertedThenValidated() throws Exception {
        byte[] content = randomBytes(2048);
        MvcResult r = upload(admin, "custom.pt", content, "custom-pt-" + suffix);
        assertEquals(201, r.getResponse().getStatus(), body(r));
        UUID ptId = UUID.fromString(json(r).path("data").path("model").path("id").asText());
        assertEquals("CONVERTING", model(ptId).getStatus());

        ArgumentCaptor<String> corr = ArgumentCaptor.forClass(String.class);
        Map<String, Object> payload = captureRpc(AiModelService.ACTION_CONVERT, corr);
        assertEquals(EDGE_A, payload.get("target_edge_id"));
        assertEquals(sha256(content) + ".pt", payload.get("source_object_key"));
        String outputKey = (String) payload.get("output_object_key");
        assertEquals("converted/" + ptId + "/" + corr.getValue() + ".onnx", outputKey);

        // Edge xin link PUT qua API nội bộ (X-Service-Key)
        MvcResult upUrl = mockMvc.perform(post("/api/internal/ai-models/" + ptId + "/converted-upload-url")
                .param("correlation_id", corr.getValue())
                .header(InternalServiceKeyFilter.HEADER, serviceKey)).andReturn();
        assertEquals(200, upUrl.getResponse().getStatus(), body(upUrl));
        assertEquals(outputKey, json(upUrl).path("data").path("object_key").asText());
        assertEquals(SIGNED_URL, json(upUrl).path("data").path("url").asText());

        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(4096L);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);
        String onnxSha = HexFormat.of().formatHex(randomBytes(32));
        clearInvocations(edgeMqttControlService);
        Map<String, Object> converted = new LinkedHashMap<>();
        converted.put("edge_id", EDGE_A);
        converted.put("object_key", outputKey);
        converted.put("sha256", onnxSha);
        converted.put("size_bytes", 4096);
        assertTrue(reply(ptId, true, converted, null, null));

        AiModel pt = model(ptId);
        assertEquals("UPLOADED", pt.getStatus());
        AiModel onnx = aiModelRepository.findFirstBySourceModelIdAndStatusNot(ptId, "RETIRED").orElseThrow();
        createdModels.add(onnx.getId());
        assertEquals("onnx", onnx.getFormat());
        assertEquals(onnxSha, onnx.getSha256());
        assertEquals(outputKey, onnx.getFileObjectKey());
        assertEquals(4096L, onnx.getSizeBytes());
        assertEquals("VALIDATING", onnx.getStatus());
        assertEquals(EDGE_A, onnx.getRpcEdgeId());
        Map<String, Object> validatePayload = captureRpc(AiModelService.ACTION_VALIDATE, ArgumentCaptor.forClass(String.class));
        assertEquals(onnx.getId().toString(), validatePayload.get("model_id"));

        assertTrue(reply(onnx.getId(), true, validation(EDGE_A, "detect", List.of("person"), 640, onnxSha), null, null));
        assertEquals("VALIDATED", model(onnx.getId()).getStatus());

        JsonNode ptDetail = json(call(get(BASE + "/models/" + ptId), admin, null)).path("data");
        assertEquals(onnx.getId().toString(), ptDetail.path("convertedModelId").asText());
        // .pt đã có bản .onnx: kiểm tra lại -> 409 kèm id bản .onnx
        MvcResult again = call(post(BASE + "/models/" + ptId + "/revalidate"), admin, null);
        assertEquals(409, again.getResponse().getStatus(), body(again));
        assertEquals("AI_MODEL_ALREADY_CONVERTED", json(again).path("errorCode").asText());
        assertEquals(onnx.getId().toString(), json(again).path("data").path("convertedModelId").asText());

        // Link tải cho edge
        MvcResult dl = mockMvc.perform(get("/api/internal/ai-models/" + onnx.getId() + "/download-url")
                .header(InternalServiceKeyFilter.HEADER, serviceKey)).andReturn();
        assertEquals(200, dl.getResponse().getStatus(), body(dl));
        assertEquals(SIGNED_URL, json(dl).path("data").path("url").asText());
        assertEquals(300, json(dl).path("data").path("expires_in_seconds").asInt());
        MvcResult noKey = mockMvc.perform(get("/api/internal/ai-models/" + onnx.getId() + "/download-url")).andReturn();
        assertEquals(401, noKey.getResponse().getStatus());
        MvcResult builtInDl = mockMvc.perform(get("/api/internal/ai-models/" + builtIn().getId() + "/download-url")
                .header(InternalServiceKeyFilter.HEADER, serviceKey)).andReturn();
        assertEquals(404, builtInDl.getResponse().getStatus());
    }

    @Test
    @DisplayName("TC-AIM-02b: kết quả chuyển đổi qua API nội bộ /converted; correlation_id sai -> 409; file .onnx không có trên MinIO -> .pt REJECTED")
    void convertedReport_viaInternalApi() throws Exception {
        UUID ptId = uploadOk("missing.pt", randomBytes(700));
        String corr = model(ptId).getRpcCorrelationId();

        Map<String, Object> wrong = Map.of("correlation_id", UUID.randomUUID().toString(), "success", true, "data", Map.of());
        MvcResult mismatch = mockMvc.perform(post("/api/internal/ai-models/" + ptId + "/converted")
                .header(InternalServiceKeyFilter.HEADER, serviceKey)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(wrong))).andReturn();
        assertEquals(409, mismatch.getResponse().getStatus(), body(mismatch));
        assertEquals("AI_MODEL_RPC_MISMATCH", json(mismatch).path("errorCode").asText());

        io.minio.errors.ErrorResponseException notFound = mock(io.minio.errors.ErrorResponseException.class);
        io.minio.messages.ErrorResponse er = mock(io.minio.messages.ErrorResponse.class);
        when(er.code()).thenReturn("NoSuchKey");
        when(notFound.errorResponse()).thenReturn(er);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenThrow(notFound);
        Map<String, Object> report = Map.of("correlation_id", corr, "success", true, "data", Map.of(
                "edge_id", EDGE_A, "object_key", "converted/" + ptId + "/" + corr + ".onnx",
                "sha256", HexFormat.of().formatHex(randomBytes(32))));
        MvcResult ok = mockMvc.perform(post("/api/internal/ai-models/" + ptId + "/converted")
                .header(InternalServiceKeyFilter.HEADER, serviceKey)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(report))).andReturn();
        assertEquals(200, ok.getResponse().getStatus(), body(ok));
        assertTrue(json(ok).path("data").path("accepted").asBoolean());
        AiModel pt = model(ptId);
        assertEquals("REJECTED", pt.getStatus());
        assertTrue(pt.getRejectReason().contains("Không thấy file .onnx"), pt.getRejectReason());
        assertEquals(1, audit("REJECT", ptId));
    }

    // ------------------------------------------------------------------ TC-AIM-03

    @Test
    @DisplayName("TC-AIM-03: sai đuôi -> 400 data.file; quá AI_MODEL_MAX_UPLOAD_MB -> 400 nêu giới hạn đang cấu hình; đổi cấu hình có hiệu lực ngay")
    void upload_invalidExtensionAndSize() throws Exception {
        MvcResult txt = upload(admin, "model.txt", randomBytes(100), "bad-ext");
        assertEquals(400, txt.getResponse().getStatus(), body(txt));
        assertEquals("VALIDATION_ERROR", json(txt).path("errorCode").asText());
        assertTrue(json(txt).path("data").path("file").asText().contains(".onnx"));
        verify(minioClient, never()).putObject(any());

        byte[] big = randomBytes(10 * 1024 * 1024 + 1);
        String original = systemConfigService.getString(ConfigKey.AI_MODEL_MAX_UPLOAD_MB);
        try {
            systemConfigService.update(ConfigKey.AI_MODEL_MAX_UPLOAD_MB.getKey(), "10", "Kiểm thử giới hạn tải model AI",
                    admin.getEmail());
            MvcResult tooBig = upload(admin, "big.onnx", big, "big-" + suffix);
            assertEquals(400, tooBig.getResponse().getStatus(), body(tooBig));
            assertTrue(json(tooBig).path("data").path("file").asText().contains("10 MB"), body(tooBig));
            verify(minioClient, never()).putObject(any());

            systemConfigService.update(ConfigKey.AI_MODEL_MAX_UPLOAD_MB.getKey(), "11", "Kiểm thử giới hạn tải model AI",
                    admin.getEmail());
            MvcResult fits = upload(admin, "big.onnx", big, "big-" + suffix);
            assertEquals(201, fits.getResponse().getStatus(), body(fits));
        } finally {
            systemConfigService.update(ConfigKey.AI_MODEL_MAX_UPLOAD_MB.getKey(), original, "Kiểm thử: trả giới hạn tải model AI",
                    admin.getEmail());
        }
    }

    // ------------------------------------------------------------------ TC-AIM-04

    @Test
    @DisplayName("TC-AIM-04: reply lỗi -> REJECTED (nguyên văn lỗi edge); quá AI_MODEL_CONVERT_TIMEOUT_SECONDS -> REJECTED 'không phản hồi', reply muộn bị bỏ qua; reply edge khác / edge cũ không hỗ trợ lệnh bị bỏ qua")
    void replyErrorAndTimeout() throws Exception {
        UUID failed = uploadOk("broken.onnx", randomBytes(300));
        assertFalse(reply(failed, false, Map.of("edge_id", EDGE_B), "ERR_MODEL_LOAD", "Edge B không phải edge đích"));
        assertFalse(reply(failed, false, null, "ERR_RPC_UNKNOWN_ACTION", "Không hỗ trợ lệnh RPC: VALIDATE_MODEL"));
        assertEquals("VALIDATING", model(failed).getStatus());
        assertTrue(reply(failed, false, Map.of("edge_id", EDGE_A), "ERR_MODEL_LOAD", "onnxruntime không mở được file"));
        AiModel rejected = model(failed);
        assertEquals("REJECTED", rejected.getStatus());
        assertTrue(rejected.getRejectReason().contains("onnxruntime không mở được file"), rejected.getRejectReason());
        assertEquals(1, audit("REJECT", failed));

        UUID silent = uploadOk("silent.onnx", randomBytes(300));
        String corr = model(silent).getRpcCorrelationId();
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);
        aiModelService.expireTimedOut(OffsetDateTime.now().plusSeconds(timeout - 30L));
        assertEquals("VALIDATING", model(silent).getStatus());
        assertTrue(aiModelService.expireTimedOut(OffsetDateTime.now().plusSeconds(timeout + 1L)) >= 1);
        AiModel timedOut = model(silent);
        assertEquals("REJECTED", timedOut.getStatus());
        assertTrue(timedOut.getRejectReason().contains("không phản hồi"), timedOut.getRejectReason());
        assertNull(timedOut.getRpcCorrelationId());
        assertEquals(1, audit("REJECT", silent));
        assertFalse(aiModelService.handleRpcReply(EdgeRpcReplyDto.builder().correlationId(corr).success(true)
                .data(validation(EDGE_A, "detect", List.of("person"), 640, null)).build()));
        assertEquals("REJECTED", model(silent).getStatus());

        // Kiểm tra lại model đã REJECTED: gửi lệnh mới
        MvcResult re = call(post(BASE + "/models/" + silent + "/revalidate"), admin, null);
        assertEquals(200, re.getResponse().getStatus(), body(re));
        assertEquals("VALIDATING", model(silent).getStatus());
        MvcResult busy = call(post(BASE + "/models/" + silent + "/revalidate"), admin, null);
        assertEquals(409, busy.getResponse().getStatus());
        assertEquals("AI_MODEL_BUSY", json(busy).path("errorCode").asText());
    }

    // ------------------------------------------------------------------ TC-AIM-05

    @Test
    @DisplayName("TC-AIM-05: model không có person / task khác detect -> REJECTED (BR-AIM-07); tạo version với model đó -> 400 AI_MODEL_NOT_USABLE")
    void noPerson_rejected_cannotBeUsed() throws Exception {
        byte[] content = randomBytes(400);
        UUID id = uploadOk("cars.onnx", content);
        assertTrue(reply(id, true, validation(EDGE_A, "detect", List.of("car", "truck"), 640, sha256(content)), null, null));
        AiModel m = model(id);
        assertEquals("REJECTED", m.getStatus());
        assertTrue(m.getRejectReason().contains("person"), m.getRejectReason());

        byte[] seg = randomBytes(400);
        UUID segId = uploadOk("seg.onnx", seg);
        assertTrue(reply(segId, true, validation(EDGE_A, "segment", List.of("person"), 640, sha256(seg)), null, null));
        assertTrue(model(segId).getRejectReason().contains("segment"));

        int base = aiProfileService.getActive().getVersionNo();
        MvcResult r = call(post(BASE + "/versions"), admin,
                versionBody(base, id, List.of(policy("person", "EVALUATE_ACCESS"))));
        assertEquals(400, r.getResponse().getStatus(), body(r));
        assertEquals("AI_MODEL_NOT_USABLE", json(r).path("errorCode").asText());
        assertTrue(json(r).path("data").path("modelId").asText().contains("REJECTED"));
        assertEquals(base, aiProfileService.getActive().getVersionNo());
    }

    // ------------------------------------------------------------------ TC-AIM-06, 08, 09

    @Test
    @DisplayName("TC-AIM-06/08/09: version mới với model VALIDATED -> payload config/system có model (onnx, imgsz theo model, class_policies); class policy sai -> 400; rollback -> payload model dựng sẵn; xoá model có version trỏ tới -> 409")
    void versionWithModel_payload_rollback_delete() throws Exception {
        UUID id = uploadValidated(List.of("person", "car", "dog"), 320);
        AiModel uploaded = model(id);
        AiProfileVersion before = aiProfileService.getActive();
        int base = before.getVersionNo();

        // class policy sai: lớp không có trong model, person sai hành động
        MvcResult badClass = call(post(BASE + "/versions"), admin, versionBody(base, id,
                List.of(policy("person", "EVALUATE_ACCESS"), policy("truck", "ALERT"))));
        assertEquals(400, badClass.getResponse().getStatus(), body(badClass));
        assertTrue(json(badClass).path("data").has("classPolicies.truck"));
        MvcResult badPerson = call(post(BASE + "/versions"), admin, versionBody(base, id, List.of(policy("person", "LOG_ONLY"))));
        assertEquals(400, badPerson.getResponse().getStatus());
        assertTrue(json(badPerson).path("data").has("classPolicies.person"));
        assertEquals(base, aiProfileService.getActive().getVersionNo());

        clearInvocations(edgeMqttControlService);
        MvcResult created = call(post(BASE + "/versions"), admin, versionBody(base, id,
                List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT"), policy("dog", "IGNORE"))));
        assertEquals(201, created.getResponse().getStatus(), body(created));
        int newNo = json(created).path("data").path("versionNo").asInt();
        AiProfileVersion active = aiProfileService.getActive();
        assertEquals(newNo, active.getVersionNo());
        assertEquals(id, active.getModel().getId());
        assertEquals(320, ((Number) active.getParams().get("imgsz")).intValue());
        assertEquals(base, active.getBasedOnVersionNo());

        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) lastSystemPayload().get("model");
        assertNotNull(model, "Payload config/system phải có khối model");
        assertEquals(id.toString(), model.get("id"));
        assertEquals(uploaded.getSha256(), model.get("sha256"));
        assertEquals("onnx", model.get("format"));
        assertEquals(320, model.get("imgsz"));
        assertEquals(false, model.get("built_in"));
        assertEquals(List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT"), policy("dog", "IGNORE")),
                model.get("class_policies"));
        assertEquals(newNo, lastSystemPayload().get("ai_profile_version"));

        // Chi tiết version: imgsz (chỉ đọc) theo model mới
        JsonNode params = json(call(get(BASE + "/active"), admin, null)).path("data").path("params");
        boolean imgszListed = false;
        for (JsonNode p : params) {
            if ("imgsz".equals(p.path("key").asText())) {
                assertEquals(320, p.path("value").asInt());
                imgszListed = true;
            }
        }
        assertTrue(imgszListed, params.toString());

        // TC-AIM-09: model đang được version trỏ tới -> 409 (BR-AIM-06); model dựng sẵn -> 400
        MvcResult inUse = call(delete(BASE + "/models/" + id), admin, null);
        assertEquals(409, inUse.getResponse().getStatus(), body(inUse));
        assertEquals("AI_MODEL_IN_USE", json(inUse).path("errorCode").asText());
        MvcResult builtInDelete = call(delete(BASE + "/models/" + builtIn().getId()), admin, null);
        assertEquals(400, builtInDelete.getResponse().getStatus());
        assertEquals("AI_MODEL_BUILT_IN", json(builtInDelete).path("errorCode").asText());

        // TC-AIM-08: rollback về version trước -> version mới trỏ model cũ, payload model cũ
        clearInvocations(edgeMqttControlService);
        Map<String, Object> rb = new LinkedHashMap<>();
        rb.put("baseVersionNo", newNo);
        rb.put("password", PASSWORD);
        rb.put("reason", "Kiểm thử khôi phục model AI cũ");
        MvcResult rolled = call(post(BASE + "/versions/" + base + "/rollback"), admin, rb);
        assertEquals(201, rolled.getResponse().getStatus(), body(rolled));
        AiProfileVersion afterRollback = aiProfileService.getActive();
        assertEquals(before.getModel().getId(), afterRollback.getModel().getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> oldModel = (Map<String, Object>) lastSystemPayload().get("model");
        assertEquals(before.getModel().getId().toString(), oldModel.get("id"));
        assertEquals(before.getModel().getFormat(), oldModel.get("format"));
        assertEquals(before.getModel().getSha256(), oldModel.get("sha256"));

        // Vẫn có version (cũ) trỏ tới model đã tải: không xoá được
        assertEquals(409, call(delete(BASE + "/models/" + id), admin, null).getResponse().getStatus());
        JsonNode detail = json(call(get(BASE + "/models/" + id), admin, null)).path("data");
        assertEquals(1, detail.path("versionCount").asLong());
        assertFalse(detail.path("usedByActiveVersion").asBoolean());
    }

    @Test
    @DisplayName("TC-AIM-09b: xoá model không version nào trỏ tới -> RETIRED, audit DELETE, xoá file MinIO; tải lại cùng file sau khi xoá được")
    void deleteUnused_retired() throws Exception {
        byte[] content = randomBytes(600);
        UUID id = uploadValidated(List.of("person"), 640);
        UUID other = uploadOk("again.onnx", content);
        MvcResult r = call(delete(BASE + "/models/" + other), admin, null);
        assertEquals(200, r.getResponse().getStatus(), body(r));
        assertEquals("RETIRED", model(other).getStatus());
        assertNull(model(other).getRpcCorrelationId());
        assertEquals(1, audit("DELETE", other));
        String expectedKey = sha256(content) + ".onnx";
        ArgumentCaptor<RemoveObjectArgs> removed = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient, atLeastOnce()).removeObject(removed.capture());
        assertTrue(removed.getAllValues().stream().anyMatch(a -> "ai-models".equals(a.bucket())
                && expectedKey.equals(a.object())));

        assertEquals(400, call(delete(BASE + "/models/" + other), admin, null).getResponse().getStatus());
        assertEquals(201, upload(admin, "again.onnx", content, "again-" + suffix).getResponse().getStatus());
        assertEquals("VALIDATED", model(id).getStatus());
    }

    // ------------------------------------------------------------------ TC-AIM-10, trùng sha256, không có edge

    @Test
    @DisplayName("TC-AIM-10: FM tải lên / xem / xoá / kiểm tra lại model -> 403; trùng sha256 -> 409 kèm id model cũ")
    void forbiddenAndDuplicate() throws Exception {
        byte[] content = randomBytes(800);
        MvcResult fmUpload = upload(fm, "fm.onnx", content, "fm-" + suffix);
        assertEquals(403, fmUpload.getResponse().getStatus());
        verify(minioClient, never()).putObject(any());
        assertEquals(403, call(get(BASE + "/models"), fm, null).getResponse().getStatus());
        assertEquals(403, call(get(BASE + "/models/" + builtIn().getId()), fm, null).getResponse().getStatus());
        assertEquals(403, call(delete(BASE + "/models/" + builtIn().getId()), fm, null).getResponse().getStatus());
        assertEquals(403, call(post(BASE + "/models/" + builtIn().getId() + "/revalidate"), fm, null).getResponse().getStatus());

        UUID first = uploadOk("dup.onnx", content);
        clearInvocations(minioClient);
        MvcResult dup = upload(admin, "dup-copy.onnx", content, "dup-" + suffix);
        assertEquals(409, dup.getResponse().getStatus(), body(dup));
        assertEquals("AI_MODEL_DUPLICATE", json(dup).path("errorCode").asText());
        assertEquals(first.toString(), json(dup).path("data").path("existingModelId").asText());
        verify(minioClient, never()).putObject(any());
    }

    @Test
    @DisplayName("Không có edge trực tuyến: tải lên vẫn lưu (201, UPLOADED, rpcDispatched=false); kiểm tra lại -> 503 giữ trạng thái; có edge -> gửi lệnh")
    void noEdgeOnline_keepsUploaded() throws Exception {
        when(edgeStatusService.findOnlineEdgeIds()).thenReturn(List.of());
        MvcResult r = upload(admin, "offline.onnx", randomBytes(900), "offline-" + suffix);
        assertEquals(201, r.getResponse().getStatus(), body(r));
        assertFalse(json(r).path("data").path("rpcDispatched").asBoolean());
        UUID id = UUID.fromString(json(r).path("data").path("model").path("id").asText());
        assertEquals("UPLOADED", model(id).getStatus());
        verify(edgeMqttControlService, never()).publishRpcRequest(anyString(), anyMap(), anyString());

        MvcResult re = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(503, re.getResponse().getStatus(), body(re));
        assertEquals("AI_MODEL_NO_EDGE_ONLINE", json(re).path("errorCode").asText());
        assertEquals("UPLOADED", model(id).getStatus());

        when(edgeStatusService.findOnlineEdgeIds()).thenReturn(List.of(EDGE_B));
        MvcResult ok = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(200, ok.getResponse().getStatus(), body(ok));
        assertEquals(EDGE_B, json(ok).path("data").path("targetEdgeId").asText());
        assertEquals("VALIDATING", model(id).getStatus());
        verify(edgeMqttControlService, times(1)).publishRpcRequest(eq(AiModelService.ACTION_VALIDATE), anyMap(), anyString());
    }
}
