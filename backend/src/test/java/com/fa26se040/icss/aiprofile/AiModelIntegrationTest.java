package com.fa26se040.icss.aiprofile;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.aiprofile.AiModelActionResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.dto.aiprofile.AiProfileRollbackRequest;
import com.fa26se040.icss.dto.edge.EdgeRpcReplyDto;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiModelStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.AiProfileException;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.InternalServiceKeyFilter;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.AiModelService;
import com.fa26se040.icss.service.AiModelStorageService;
import com.fa26se040.icss.service.AiProfileRuntimeService;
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
import org.awaitility.Awaitility;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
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
    @Autowired private AiModelStorageService modelStorage;
    @Autowired private AiProfileService aiProfileService;
    @Autowired private AiProfileRuntimeService aiProfileRuntimeService;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private PlatformTransactionManager transactionManager;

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
            aiProfileService.createVersion(new AiProfileCreateVersionRequest(active.getVersionNo(), Map.of(),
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

    private UUID seedLegacyPt(String filename, byte[] content) throws Exception {
        String sha = sha256(content);
        String key = sha + ".pt";
        modelStorage.upload(key, new ByteArrayInputStream(content), content.length, "application/octet-stream");
        AiModel legacy = aiModelRepository.save(AiModel.builder()
                .name("aim-" + suffix + "-" + filename)
                .format(AiModelService.FORMAT_PT)
                .sha256(sha)
                .fileObjectKey(key)
                .sizeBytes((long) content.length)
                .classNames(new ArrayList<>())
                .status(AiModelStatus.UPLOADED.name())
                .uploadedBy(admin.getId())
                .build());
        UUID id = legacy.getId();
        createdModels.add(id);
        MvcResult result = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(200, result.getResponse().getStatus(), body(result));
        return id;
    }

    private AiModel model(UUID id) {
        return aiModelRepository.findById(id).orElseThrow();
    }

    @Test
    void builtInYolo26nHasCocoClassesInModelOrder() {
        AiModel model = builtIn();
        assertEquals("yolo26n", model.getName());
        assertEquals(CocoClasses.NAMES, model.getClassNames());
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
        assertEquals(AiModelService.CHECK_PASSED, validated.getLastCheckStatus());
        assertEquals(EDGE_A, validated.getLastCheckEdgeId());
        assertNotNull(validated.getLastCheckAt());
        assertTrue(validated.getLastCheckMessage().contains("imgsz 640"), validated.getLastCheckMessage());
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
        assertEquals("PASSED", d.path("lastCheckStatus").asText());
        assertEquals(EDGE_A, d.path("lastCheckEdgeId").asText());
        assertFalse(d.path("lastCheckAt").isNull());
        assertFalse(d.path("lastCheckMessage").asText().isBlank());

        MvcResult list = call(get(BASE + "/models"), admin, null);
        assertEquals(200, list.getResponse().getStatus());
        boolean listed = false;
        for (JsonNode m : json(list).path("data")) {
            listed |= id.toString().equals(m.path("id").asText()) && "VALIDATED".equals(m.path("status").asText())
                    && "PASSED".equals(m.path("lastCheckStatus").asText()) && EDGE_A.equals(m.path("lastCheckEdgeId").asText());
        }
        assertTrue(listed);
    }

    // ------------------------------------------------------------------ TC-AIM-02

    @Test
    void uploadPt_rejectedBeforePersistenceOrDispatch() throws Exception {
        byte[] content = randomBytes(2048);
        long count = aiModelRepository.count();
        MvcResult result = upload(admin, "x.pt", content, "new-pt-" + suffix);
        assertEquals(400, result.getResponse().getStatus(), body(result));
        assertEquals("VALIDATION_ERROR", json(result).path("errorCode").asText());
        assertTrue(json(result).path("data").path("file").asText().contains(".onnx"));
        assertEquals(count, aiModelRepository.count());
        verify(minioClient, never()).putObject(any());
        verify(edgeMqttControlService, never()).publishRpcRequest(anyString(), anyMap(), anyString());
    }

    @Test
    @DisplayName("TC-AIM-02: kiểm tra lại .pt cũ -> CONVERTING + CONVERT_MODEL; edge báo đã chuyển (file .onnx có trên MinIO) -> .pt CONVERTED (convertedModelId), model .onnx mới (source_model_id) VALIDATING trên cùng edge -> VALIDATED")
    void revalidateLegacyPt_convertedThenValidated() throws Exception {
        byte[] content = randomBytes(2048);
        UUID ptId = seedLegacyPt("custom.pt", content);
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

        long maxBytes = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_MAX_UPLOAD_MB) * 1024L * 1024L;
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(maxBytes);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);
        String onnxSha = HexFormat.of().formatHex(randomBytes(32));
        clearInvocations(edgeMqttControlService);
        Map<String, Object> converted = new LinkedHashMap<>();
        converted.put("edge_id", EDGE_A);
        converted.put("object_key", outputKey);
        converted.put("sha256", onnxSha);
        converted.put("size_bytes", maxBytes);
        assertTrue(reply(ptId, true, converted, null, null));

        AiModel pt = model(ptId);
        assertEquals("CONVERTED", pt.getStatus());
        assertEquals(AiModelService.CHECK_PASSED, pt.getLastCheckStatus());
        assertEquals(EDGE_A, pt.getLastCheckEdgeId());
        AiModel onnx = aiModelRepository.findFirstBySourceModelIdAndStatusNot(ptId, "RETIRED").orElseThrow();
        createdModels.add(onnx.getId());
        assertEquals("onnx", onnx.getFormat());
        assertEquals(onnxSha, onnx.getSha256());
        assertEquals(outputKey, onnx.getFileObjectKey());
        assertEquals(maxBytes, onnx.getSizeBytes());
        assertEquals("VALIDATING", onnx.getStatus());
        assertEquals(EDGE_A, onnx.getRpcEdgeId());
        Map<String, Object> validatePayload = captureRpc(AiModelService.ACTION_VALIDATE, ArgumentCaptor.forClass(String.class));
        assertEquals(onnx.getId().toString(), validatePayload.get("model_id"));

        // Edge gửi imgsz dạng [w, h] (w = h): nhận, lưu số nguyên
        Map<String, Object> validated = validation(EDGE_A, "detect", List.of("person"), 640, onnxSha);
        validated.put("imgsz", List.of(640, 640));
        assertTrue(reply(onnx.getId(), true, validated, null, null));
        assertEquals("VALIDATED", model(onnx.getId()).getStatus());
        assertEquals(640, model(onnx.getId()).getImgsz());
        assertEquals("CONVERTED", model(ptId).getStatus());

        JsonNode ptDetail = json(call(get(BASE + "/models/" + ptId), admin, null)).path("data");
        assertEquals("CONVERTED", ptDetail.path("status").asText());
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
        UUID ptId = seedLegacyPt("missing.pt", randomBytes(700));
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
        assertEquals(AiModelService.CHECK_FAILED, pt.getLastCheckStatus());
        assertEquals(1, audit("REJECT", ptId));
    }

    @Test
    void convertedObjectAboveUploadLimit_isRejectedUsingStoredSize() throws Exception {
        UUID ptId = seedLegacyPt("oversize.pt", randomBytes(700));
        String key = "converted/" + ptId + "/" + model(ptId).getRpcCorrelationId() + ".onnx";
        int maxMb = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_MAX_UPLOAD_MB);
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(maxMb * 1024L * 1024L + 1);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);

        assertTrue(reply(ptId, true, Map.of("edge_id", EDGE_A, "object_key", key,
                "sha256", sha256(randomBytes(32))), null, null));

        assertConversionRejected(ptId, maxMb + " MB");
        verify(minioClient).statObject(argThat(args -> key.equals(args.object())));
        verify(minioClient).removeObject(argThat(args -> key.equals(args.object())));
    }

    @Test
    void convertedObjectFromAnotherCorrelation_isRejectedBeforeStat() throws Exception {
        UUID ptId = seedLegacyPt("wrong-key.pt", randomBytes(700));
        String oldKey = "converted/" + ptId + "/" + UUID.randomUUID() + ".onnx";
        StatObjectResponse stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(4096L);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat);

        assertTrue(reply(ptId, true, Map.of("edge_id", EDGE_A, "object_key", oldKey,
                "sha256", sha256(randomBytes(32)), "size_bytes", 4096), null, null));

        assertConversionRejected(ptId, "vị trí file .onnx không hợp lệ");
        verify(minioClient, never()).statObject(any(StatObjectArgs.class));
        verify(minioClient, never()).removeObject(any(RemoveObjectArgs.class));
    }

    private void assertConversionRejected(UUID ptId, String reason) {
        var child = aiModelRepository.findFirstBySourceModelIdAndStatusNot(ptId, "RETIRED");
        child.ifPresent(model -> createdModels.add(model.getId()));
        AiModel pt = model(ptId);
        assertEquals("REJECTED", pt.getStatus());
        assertTrue(pt.getRejectReason().contains(reason), pt.getRejectReason());
        assertEquals(AiModelService.CHECK_FAILED, pt.getLastCheckStatus());
        assertTrue(child.isEmpty());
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
        assertEquals(AiModelService.CHECK_FAILED, rejected.getLastCheckStatus());
        assertEquals(rejected.getRejectReason(), rejected.getLastCheckMessage());
        assertEquals(1, audit("REJECT", failed));

        // imgsz [w, h] không vuông -> REJECTED nêu rõ
        byte[] rect = randomBytes(300);
        UUID rectId = uploadOk("rect.onnx", rect);
        Map<String, Object> rectData = validation(EDGE_A, "detect", List.of("person"), 640, sha256(rect));
        rectData.put("imgsz", List.of(640, 480));
        assertTrue(reply(rectId, true, rectData, null, null));
        assertEquals("REJECTED", model(rectId).getStatus());
        assertTrue(model(rectId).getRejectReason().contains("không vuông"), model(rectId).getRejectReason());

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
        assertEquals(AiModelService.CHECK_FAILED, timedOut.getLastCheckStatus());
        assertEquals(EDGE_A, timedOut.getLastCheckEdgeId());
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

    // ------------------------------------------------------------------ kiểm lại model đang dùng

    private int activateModel(UUID modelId) throws Exception {
        int base = aiProfileService.getActive().getVersionNo();
        MvcResult created = call(post(BASE + "/versions"), admin, versionBody(base, modelId,
                List.of(policy("person", "EVALUATE_ACCESS"))));
        assertEquals(201, created.getResponse().getStatus(), body(created));
        assertEquals(modelId, aiProfileService.getActive().getModel().getId());
        return json(created).path("data").path("versionNo").asInt();
    }

    @Test
    @DisplayName("Kiểm lại model version ACTIVE đang dùng: vẫn gửi VALIDATE_MODEL, status giữ VALIDATED; lỗi / quá hạn -> chỉ last_check FAILED; đạt -> PASSED")
    void revalidateActiveModel_keepsStatus() throws Exception {
        byte[] content = randomBytes(520);
        UUID id = uploadOk("active.onnx", content);
        assertTrue(reply(id, true, validation(EDGE_A, "detect", List.of("person", "car"), 640, sha256(content)), null, null));
        activateModel(id);

        clearInvocations(edgeMqttControlService);
        MvcResult re = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(200, re.getResponse().getStatus(), body(re));
        assertEquals("VALIDATED", json(re).path("data").path("model").path("status").asText());
        assertTrue(json(re).path("data").path("model").path("rpcPending").asBoolean());
        verify(edgeMqttControlService, times(1)).publishRpcRequest(eq(AiModelService.ACTION_VALIDATE), anyMap(), anyString());
        assertEquals("VALIDATED", model(id).getStatus());
        MvcResult busy = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(409, busy.getResponse().getStatus(), body(busy));
        assertEquals("AI_MODEL_BUSY", json(busy).path("errorCode").asText());

        // Edge báo lỗi: status giữ VALIDATED, metadata giữ nguyên, last_check FAILED
        assertTrue(reply(id, false, Map.of("edge_id", EDGE_A), "ERR_MODEL_LOAD", "onnxruntime lỗi khi kiểm lại"));
        AiModel failed = model(id);
        assertEquals("VALIDATED", failed.getStatus());
        assertNull(failed.getRejectReason());
        assertNull(failed.getRpcCorrelationId());
        assertEquals(List.of("person", "car"), failed.getClassNames());
        assertEquals(AiModelService.CHECK_FAILED, failed.getLastCheckStatus());
        assertTrue(failed.getLastCheckMessage().contains("onnxruntime lỗi khi kiểm lại"), failed.getLastCheckMessage());
        JsonNode detail = json(call(get(BASE + "/models/" + id), admin, null)).path("data");
        assertEquals("VALIDATED", detail.path("status").asText());
        assertEquals("FAILED", detail.path("lastCheckStatus").asText());
        assertTrue(detail.path("usedByActiveVersion").asBoolean());
        assertEquals(id, aiProfileService.getActive().getModel().getId());

        // Kiểm lại quá hạn: vẫn giữ VALIDATED
        assertEquals(200, call(post(BASE + "/models/" + id + "/revalidate"), admin, null).getResponse().getStatus());
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);
        assertTrue(aiModelService.expireTimedOut(OffsetDateTime.now().plusSeconds(timeout + 1L)) >= 1);
        AiModel timedOut = model(id);
        assertEquals("VALIDATED", timedOut.getStatus());
        assertNull(timedOut.getRpcCorrelationId());
        assertEquals(AiModelService.CHECK_FAILED, timedOut.getLastCheckStatus());
        assertTrue(timedOut.getLastCheckMessage().contains("không phản hồi"), timedOut.getLastCheckMessage());

        // Kiểm lại đạt -> PASSED
        assertEquals(200, call(post(BASE + "/models/" + id + "/revalidate"), admin, null).getResponse().getStatus());
        assertTrue(reply(id, true, validation(EDGE_A, "detect", List.of("person", "car"), 640, sha256(content)), null, null));
        AiModel passed = model(id);
        assertEquals("VALIDATED", passed.getStatus());
        assertEquals(AiModelService.CHECK_PASSED, passed.getLastCheckStatus());
        assertEquals(EDGE_A, passed.getLastCheckEdgeId());
    }

    @Test
    @DisplayName("Kiểm lại model VALIDATED không được version ACTIVE dùng: status đổi như cũ (VALIDATING -> REJECTED, last_check FAILED)")
    void revalidateInactiveModel_changesStatus() throws Exception {
        UUID id = uploadValidated(List.of("person"), 640);
        assertFalse(id.equals(aiProfileService.getActive().getModel().getId()));
        MvcResult re = call(post(BASE + "/models/" + id + "/revalidate"), admin, null);
        assertEquals(200, re.getResponse().getStatus(), body(re));
        assertEquals("VALIDATING", model(id).getStatus());
        assertTrue(reply(id, false, Map.of("edge_id", EDGE_A), "ERR_MODEL_LOAD", "file hỏng"));
        AiModel m = model(id);
        assertEquals("REJECTED", m.getStatus());
        assertEquals(AiModelService.CHECK_FAILED, m.getLastCheckStatus());
        assertTrue(m.getRejectReason().contains("file hỏng"), m.getRejectReason());
    }

    // ------------------------------------------------------------------ rollback về model REJECTED / RETIRED

    private MvcResult rollback(int targetVersionNo) throws Exception {
        Map<String, Object> rb = new LinkedHashMap<>();
        rb.put("baseVersionNo", aiProfileService.getActive().getVersionNo());
        rb.put("reason", "Kiểm thử khôi phục version có model không dùng được");
        return call(post(BASE + "/versions/" + targetVersionNo + "/rollback"), admin, rb);
    }

    @Test
    @DisplayName("Rollback về version có model REJECTED hoặc RETIRED -> 400 AI_MODEL_NOT_USABLE kèm data.modelId, version ACTIVE giữ nguyên")
    void rollbackToUnusableModel_blocked() throws Exception {
        UUID builtInId = builtIn().getId();

        // REJECTED: model của version cũ kiểm lại (khi không còn ACTIVE) bị từ chối
        UUID rejected = uploadValidated(List.of("person"), 640);
        int rejectedVersion = activateModel(rejected);
        activateModel(builtInId);
        assertEquals(200, call(post(BASE + "/models/" + rejected + "/revalidate"), admin, null).getResponse().getStatus());
        assertTrue(reply(rejected, false, Map.of("edge_id", EDGE_A), "ERR_MODEL_LOAD", "file hỏng khi kiểm lại"));
        assertEquals("REJECTED", model(rejected).getStatus());
        int activeNo = aiProfileService.getActive().getVersionNo();
        MvcResult r = rollback(rejectedVersion);
        assertEquals(400, r.getResponse().getStatus(), body(r));
        assertEquals("AI_MODEL_NOT_USABLE", json(r).path("errorCode").asText());
        assertTrue(json(r).path("data").path("modelId").asText().contains("REJECTED"), body(r));
        assertEquals(activeNo, aiProfileService.getActive().getVersionNo());
        assertEquals(builtInId, aiProfileService.getActive().getModel().getId());

        // RETIRED: qua API không xoá được model còn version trỏ tới, nên dựng trạng thái bằng jdbc để kiểm nhánh chặn
        UUID retired = uploadValidated(List.of("person"), 640);
        int retiredVersion = activateModel(retired);
        activateModel(builtInId);
        jdbc.update("UPDATE ai_models SET status = 'RETIRED' WHERE id = ?", retired);
        activeNo = aiProfileService.getActive().getVersionNo();
        MvcResult r2 = rollback(retiredVersion);
        assertEquals(400, r2.getResponse().getStatus(), body(r2));
        assertEquals("AI_MODEL_NOT_USABLE", json(r2).path("errorCode").asText());
        assertTrue(json(r2).path("data").path("modelId").asText().contains("RETIRED"), body(r2));
        assertEquals(activeNo, aiProfileService.getActive().getVersionNo());

        // Model còn VALIDATED: khôi phục được
        UUID usable = uploadValidated(List.of("person"), 640);
        int usableVersion = activateModel(usable);
        activateModel(builtInId);
        MvcResult ok = rollback(usableVersion);
        assertEquals(201, ok.getResponse().getStatus(), body(ok));
        assertEquals(usable, aiProfileService.getActive().getModel().getId());
    }

    @Test
    @DisplayName("Revalidate chờ rollback commit rồi giữ VALIDATED cho model vừa trở thành ACTIVE")
    void revalidateWaitsForRollbackBeforeDecidingStatus() throws Exception {
        UUID id = uploadValidated(List.of("person"), 640);
        int targetVersion = activateModel(id);
        int baseVersion = activateModel(builtIn().getId());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch rollbackReady = new CountDownLatch(1);
        CountDownLatch commitRollback = new CountDownLatch(1);
        CompletableFuture<Integer> revalidatePid = new CompletableFuture<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> rollback = pool.submit(() -> tx.executeWithoutResult(status -> {
                aiProfileService.rollback(targetVersion, new AiProfileRollbackRequest(baseVersion,
                        "Kiểm thử race rollback và kiểm lại model"), admin.getEmail());
                rollbackReady.countDown();
                await(commitRollback);
            }));
            await(rollbackReady);

            Future<AiModelActionResponse> revalidate = pool.submit(() -> tx.execute(status -> {
                revalidatePid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                return aiModelService.revalidate(id);
            }));
            int pid = revalidatePid.get(10, TimeUnit.SECONDS);
            // Mở barrier commit khi PostgreSQL xác nhận revalidate đã chạm khoá dòng model.
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT cardinality(pg_blocking_pids(?)) > 0", Boolean.class, pid)));
            commitRollback.countDown();

            rollback.get(20, TimeUnit.SECONDS);
            AiModelActionResponse response = revalidate.get(20, TimeUnit.SECONDS);
            assertEquals(id, aiProfileService.getActive().getModel().getId());
            assertTrue(response.rpcDispatched());
            assertEquals("VALIDATED", response.model().status());
            assertEquals("VALIDATED", model(id).getStatus());
            assertNotNull(model(id).getRpcCorrelationId());
        } finally {
            commitRollback.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Kiểm lại model chưa ACTIVE -> rollback sang version dùng model đó (VALIDATING không chặn) -> edge báo lỗi / quá hạn -> model vẫn VALIDATED, last_check FAILED")
    void resultAfterRollbackToValidatingModel_keepsValidated() throws Exception {
        UUID builtInId = builtIn().getId();
        UUID id = uploadValidated(List.of("person"), 640);
        int versionOfModel = activateModel(id);
        activateModel(builtInId);

        // Edge báo lỗi sau khi rollback
        assertEquals(200, call(post(BASE + "/models/" + id + "/revalidate"), admin, null).getResponse().getStatus());
        assertEquals("VALIDATING", model(id).getStatus());
        MvcResult rolled = rollback(versionOfModel);
        assertEquals(201, rolled.getResponse().getStatus(), body(rolled));
        assertEquals(id, aiProfileService.getActive().getModel().getId());
        assertTrue(reply(id, false, Map.of("edge_id", EDGE_A), "ERR_MODEL_LOAD", "lỗi sau khi rollback"));
        AiModel afterReply = model(id);
        assertEquals("VALIDATED", afterReply.getStatus());
        assertNull(afterReply.getRejectReason());
        assertNull(afterReply.getRpcCorrelationId());
        assertEquals(AiModelService.CHECK_FAILED, afterReply.getLastCheckStatus());
        assertTrue(afterReply.getLastCheckMessage().contains("lỗi sau khi rollback"), afterReply.getLastCheckMessage());
        assertEquals(List.of("person"), afterReply.getClassNames());

        // Quá hạn sau khi rollback
        activateModel(builtInId);
        assertEquals(200, call(post(BASE + "/models/" + id + "/revalidate"), admin, null).getResponse().getStatus());
        assertEquals("VALIDATING", model(id).getStatus());
        assertEquals(201, rollback(versionOfModel).getResponse().getStatus());
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);
        assertTrue(aiModelService.expireTimedOut(OffsetDateTime.now().plusSeconds(timeout + 1L)) >= 1);
        AiModel afterTimeout = model(id);
        assertEquals("VALIDATED", afterTimeout.getStatus());
        assertEquals(AiModelService.CHECK_FAILED, afterTimeout.getLastCheckStatus());
        assertTrue(afterTimeout.getLastCheckMessage().contains("không phản hồi"), afterTimeout.getLastCheckMessage());
    }

    // ------------------------------------------------------------------ thời hạn PENDING khi đổi model

    @Test
    @DisplayName("Thời hạn PENDING: version đổi model (kể cả rollback) = AI_PROFILE_APPLY_TIMEOUT_SECONDS + AI_MODEL_SWAP_MAX_WAIT_SECONDS; version chỉ đổi tham số giữ nguyên; khoá = 0 -> không cộng")
    void applyTimeout_addsSwapWaitOnlyWhenModelChanges() throws Exception {
        int applyTimeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_PROFILE_APPLY_TIMEOUT_SECONDS);
        int swapWait = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS);
        assertTrue(swapWait > 0, "Kiểm thử cần AI_MODEL_SWAP_MAX_WAIT_SECONDS > 0 (mặc định 120)");
        int versionBeforeSwap = aiProfileService.getActive().getVersionNo();

        // 1. Version đổi model
        UUID id = uploadValidated(List.of("person"), 640);
        activateModel(id);
        assertEquals(applyTimeout + swapWait, aiProfileRuntimeService.applyTimeoutSeconds(aiProfileService.getActive()));
        assertEquals(applyTimeout + swapWait, aiProfileRuntimeService.getRuntimeStatus().applyTimeoutSeconds());

        // 2. Version chỉ đổi tham số (cùng model) -> giữ nguyên thời hạn cũ
        AiProfileVersion current = aiProfileService.getActive();
        java.math.BigDecimal curAnimal = new java.math.BigDecimal(current.getParams().get("animal_detection_confidence").toString());
        double nextAnimal = curAnimal.compareTo(new java.math.BigDecimal("0.35")) == 0 ? 0.45 : 0.35;
        Map<String, Object> paramsOnly = new LinkedHashMap<>();
        paramsOnly.put("baseVersionNo", current.getVersionNo());
        paramsOnly.put("reason", "Kiểm thử version chỉ đổi tham số");
        paramsOnly.put("params", Map.of("animal_detection_confidence", nextAnimal));
        MvcResult paramsVersion = call(post(BASE + "/versions"), admin, paramsOnly);
        assertEquals(201, paramsVersion.getResponse().getStatus(), body(paramsVersion));
        assertEquals(id, aiProfileService.getActive().getModel().getId());
        assertEquals(applyTimeout, aiProfileRuntimeService.applyTimeoutSeconds(aiProfileService.getActive()));
        assertEquals(applyTimeout, aiProfileRuntimeService.getRuntimeStatus().applyTimeoutSeconds());

        // 3. Rollback về version dùng model khác -> cũng là đổi model
        MvcResult rolled = rollback(versionBeforeSwap);
        assertEquals(201, rolled.getResponse().getStatus(), body(rolled));
        assertFalse(id.equals(aiProfileService.getActive().getModel().getId()));
        assertEquals(applyTimeout + swapWait, aiProfileRuntimeService.applyTimeoutSeconds(aiProfileService.getActive()));

        // 4. AI_MODEL_SWAP_MAX_WAIT_SECONDS = 0 -> version đổi model không được cộng thêm
        String original = systemConfigService.getString(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS);
        try {
            systemConfigService.update(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS.getKey(), "0",
                    "Kiểm thử thay model ngay", admin.getEmail());
            assertEquals(applyTimeout, aiProfileRuntimeService.applyTimeoutSeconds(aiProfileService.getActive()));
            assertEquals(applyTimeout, aiProfileRuntimeService.getRuntimeStatus().applyTimeoutSeconds());
        } finally {
            systemConfigService.update(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS.getKey(), original,
                    "Kiểm thử: trả thời gian chờ thay model", admin.getEmail());
        }
        assertEquals(applyTimeout + swapWait, aiProfileRuntimeService.applyTimeoutSeconds(aiProfileService.getActive()));
    }

    // ------------------------------------------------------------------ race xoá model vs tạo version

    @Test
    @DisplayName("Race: tạo version giữ khoá dòng model -> xoá đồng thời phải chờ rồi 409 AI_MODEL_IN_USE; xoá giữ khoá trước -> tạo version chờ rồi 400 AI_MODEL_RETIRED")
    void deleteVsCreateVersion_race() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. Tạo version trước (chưa commit), xoá chạy sau
            UUID used = uploadValidated(List.of("person"), 640);
            int base = aiProfileService.getActive().getVersionNo();
            CountDownLatch versionCreated = new CountDownLatch(1);
            CountDownLatch commitVersion = new CountDownLatch(1);
            Future<Integer> creator = pool.submit(() -> tx.execute(status -> {
                int no = aiProfileService.createVersion(new AiProfileCreateVersionRequest(base, Map.of(),
                        "Kiểm thử race xoá model và tạo version", used, List.of(policy("person", "EVALUATE_ACCESS"))),
                        admin.getEmail()).versionNo();
                versionCreated.countDown();
                await(commitVersion);
                return no;
            }));
            assertTrue(versionCreated.await(20, TimeUnit.SECONDS));
            Future<?> deleter = pool.submit(() -> aiModelService.delete(used, admin.getEmail()));
            Thread.sleep(1000);
            assertFalse(deleter.isDone(), "Xoá phải chờ khoá dòng ai_models của luồng tạo version");
            commitVersion.countDown();
            assertTrue(creator.get(20, TimeUnit.SECONDS) > base);
            AiProfileException inUse = cause(deleter);
            assertEquals(AiProfileException.MODEL_IN_USE, inUse.getErrorCode());
            assertEquals("VALIDATED", model(used).getStatus());
            assertEquals(used, aiProfileService.getActive().getModel().getId());

            // Tuần tự: xoá model đang được version mới tham chiếu -> 409
            MvcResult inUseHttp = call(delete(BASE + "/models/" + used), admin, null);
            assertEquals(409, inUseHttp.getResponse().getStatus(), body(inUseHttp));
            assertEquals("AI_MODEL_IN_USE", json(inUseHttp).path("errorCode").asText());

            // 2. Xoá trước (chưa commit), tạo version chạy sau
            UUID unused = uploadValidated(List.of("person"), 640);
            int base2 = aiProfileService.getActive().getVersionNo();
            CountDownLatch deleted = new CountDownLatch(1);
            CountDownLatch commitDelete = new CountDownLatch(1);
            Future<?> deleter2 = pool.submit(() -> tx.execute(status -> {
                aiModelService.delete(unused, admin.getEmail());
                deleted.countDown();
                await(commitDelete);
                return null;
            }));
            assertTrue(deleted.await(20, TimeUnit.SECONDS));
            Future<?> creator2 = pool.submit(() -> aiProfileService.createVersion(new AiProfileCreateVersionRequest(base2,
                    Map.of(), "Kiểm thử race tạo version với model đang bị xoá", unused,
                    List.of(policy("person", "EVALUATE_ACCESS"))), admin.getEmail()));
            Thread.sleep(1000);
            assertFalse(creator2.isDone(), "Tạo version phải chờ khoá dòng ai_models của luồng xoá");
            commitDelete.countDown();
            deleter2.get(20, TimeUnit.SECONDS);
            AiProfileException retired = cause(creator2);
            assertEquals(AiProfileException.MODEL_RETIRED, retired.getErrorCode());
            assertEquals("RETIRED", model(unused).getStatus());
            assertEquals(base2, aiProfileService.getActive().getVersionNo());

            // Tuần tự: tạo version với model đã RETIRED -> 400 AI_MODEL_RETIRED, data.modelId
            MvcResult retiredHttp = call(post(BASE + "/versions"), admin, versionBody(base2, unused,
                    List.of(policy("person", "EVALUATE_ACCESS"))));
            assertEquals(400, retiredHttp.getResponse().getStatus(), body(retiredHttp));
            assertEquals("AI_MODEL_RETIRED", json(retiredHttp).path("errorCode").asText());
            assertTrue(json(retiredHttp).path("data").path("modelId").asText().contains("đã bị xoá"), body(retiredHttp));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Hết thời gian chờ latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static AiProfileException cause(Future<?> future) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> future.get(20, TimeUnit.SECONDS));
        assertTrue(e.getCause() instanceof AiProfileException, String.valueOf(e.getCause()));
        return (AiProfileException) e.getCause();
    }
}
