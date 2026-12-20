package com.fa26se040.icss.service;

import com.fa26se040.icss.aiprofile.CocoClasses;
import com.fa26se040.icss.dto.edge.AiModelConvertedReport;
import com.fa26se040.icss.dto.edge.EdgeRpcReplyDto;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileParamSpec;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraAiRuntimeStatus;
import com.fa26se040.icss.entity.EdgeDeviceStatus;
import com.fa26se040.icss.enums.AiProfileApplyStatus;
import com.fa26se040.icss.enums.AiProfileVersionStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.exception.AiProfileException;
import com.fa26se040.icss.repository.AiModelRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * G4 P2+P3: luật model (BR-AIM-07), class_policies, đọc metadata edge báo, payload "model" và trạng thái APPLIED theo
 * sha256 — không cần Spring.
 */
class AiModelRulesTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    private static AiModel model(List<String> classes) {
        return AiModel.builder().id(UUID.randomUUID()).name("custom-yolo").format("onnx").sha256(SHA_A).classNames(classes)
                .imgsz(320).task("detect").status("VALIDATED").build();
    }

    private static Map<String, Object> policy(String cls, String action) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("class_name", cls);
        p.put("action", action);
        return p;
    }

    @Test
    @DisplayName("Hợp đồng backend-edge (docs/ai-model-rpc-contract.md) có đủ mã lỗi edge / API nội bộ và khoá model_swap_max_wait_seconds")
    void rpcContractDocumentsEdgeAndCallbackBehavior() throws IOException {
        String contract = Files.readString(Path.of("..", "docs", "ai-model-rpc-contract.md"));
        assertAll(Stream.of("ERR_MODEL_SHA_MISMATCH", "ERR_MODEL_LOAD", "ERR_MODEL_CONVERT", "ERR_MODEL_TIMEOUT",
                        "ERR_MODEL_BAD_REQUEST", "AI_MODEL_BUILT_IN", "AI_MODEL_NO_FILE", "AI_MODEL_RPC_MISMATCH",
                        "AI_MODEL_STORAGE_ERROR", "model_swap_max_wait_seconds")
                .map(term -> () -> assertTrue(contract.contains(term), "Tài liệu hợp đồng thiếu " + term)));
    }

    @Test
    @DisplayName("BR-AIM-07: task khác detect / thiếu person / thiếu dữ liệu -> có lỗi; detect + person -> đạt")
    void ruleViolations() {
        assertTrue(AiModelService.ruleViolations("detect", List.of("person", "car")).isEmpty());
        assertTrue(AiModelService.ruleViolations("DETECT", List.of("person")).isEmpty());
        assertTrue(AiModelService.ruleViolations("detect", List.of("PeRsOn")).isEmpty());
        assertEquals(1, AiModelService.ruleViolations("segment", List.of("person")).size());
        assertTrue(AiModelService.ruleViolations("detect", List.of("car")).get(0).contains("person"));
        assertEquals(2, AiModelService.ruleViolations(null, null).size());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"edge-other", " edge-target "})
    void ignoresMqttReplyAndHttpCallbackFromUnassignedEdge(String edgeId) {
        AiModelRepository repository = mock(AiModelRepository.class);
        AiModelService service = new AiModelService(repository, null, null, null, null, null, null, null, null);
        UUID modelId = UUID.randomUUID();
        String correlationId = UUID.randomUUID().toString();
        AiModel pending = AiModel.builder().id(modelId).status("CONVERTING")
                .rpcCorrelationId(correlationId).rpcEdgeId("edge-target").build();
        when(repository.findByRpcCorrelationId(correlationId)).thenReturn(Optional.of(pending));
        when(repository.findById(modelId)).thenReturn(Optional.of(pending));
        Map<String, Object> data = edgeId == null ? Map.of() : Map.of("edge_id", edgeId);

        assertFalse(service.handleRpcReply(EdgeRpcReplyDto.builder().correlationId(correlationId)
                .success(true).data(data).build()));
        verify(repository, never()).claimRpcResult(modelId, correlationId, "CONVERTING");

        assertFalse(service.handleConvertedReport(modelId,
                new AiModelConvertedReport(correlationId, true, null, null, data)));
        verify(repository, never()).claimRpcResult(modelId, correlationId, "CONVERTING");

        Map<String, Object> assigned = Map.of("edge_id", "edge-target");
        service.handleRpcReply(EdgeRpcReplyDto.builder().correlationId(correlationId)
                .success(true).data(assigned).build());
        service.handleConvertedReport(modelId,
                new AiModelConvertedReport(correlationId, true, null, null, assigned));
        verify(repository, times(2)).claimRpcResult(modelId, correlationId, "CONVERTING");
    }

    @Test
    @DisplayName("class_names nhận list hoặc map {chỉ số: tên} (sắp theo chỉ số); imgsz nhận số hoặc [w, h] với w = h; sai -> null")
    void parseEdgeMetadata() {
        assertEquals(List.of("person", "car"), AiModelService.classNamesOf(List.of("person", "car")));
        assertEquals(List.of("person", "bicycle", "car"),
                AiModelService.classNamesOf(Map.of("2", "car", "0", "person", "1", "bicycle")));
        assertNull(AiModelService.classNamesOf("person"));
        assertEquals(640, AiModelService.imgszOf(640));
        assertEquals(640, AiModelService.imgszOf("640"));
        assertEquals(640, AiModelService.imgszOf(List.of(640, 640)));
        assertEquals(320, AiModelService.imgszOf(List.of("320", 320.0)));
        assertNull(AiModelService.imgszOf(List.of(480, 640)));
        assertNull(AiModelService.imgszOf(List.of(640)));
        assertNull(AiModelService.imgszOf(List.of(640, 640, 3)));
        assertNull(AiModelService.imgszOf(0));
        assertNull(AiModelService.imgszOf(320.5));
        assertNull(AiModelService.imgszOf(List.of(640, "x")));
        assertTrue(AiModelService.imgszProblem(List.of(480, 640)).contains("không vuông"));
        assertTrue(AiModelService.imgszProblem(null).contains("không báo"));
        assertTrue(AiModelService.imgszProblem(List.of(640, "x")).contains("không hợp lệ"));

        // Reply VALIDATE_MODEL: imgsz [w, h] vuông -> đạt, lưu số nguyên; không vuông -> lỗi nêu rõ
        Map<String, Object> square = new LinkedHashMap<>();
        square.put("task", "detect");
        square.put("class_names", List.of("person"));
        square.put("imgsz", List.of(320, 320));
        AiModelService.ValidationResult ok = AiModelService.evaluateValidation("edge-1", true, null, null, square, null);
        assertTrue(ok.problems().isEmpty(), ok.problems().toString());
        assertEquals(320, ok.imgsz());
        square.put("imgsz", List.of(640, 480));
        AiModelService.ValidationResult bad = AiModelService.evaluateValidation("edge-1", true, null, null, square, null);
        assertNull(bad.imgsz());
        assertTrue(bad.problems().stream().anyMatch(x -> x.contains("không vuông")), bad.problems().toString());
        assertEquals("onnx", AiModelService.extensionOf("dir/My.Model.ONNX"));
        assertEquals("", AiModelService.extensionOf("model"));
    }

    @Test
    @DisplayName("class_policies hợp lệ được chuẩn hoá (className, action viết thường); sai từng kiểu -> VALIDATION_ERROR theo lớp")
    void classPolicies() {
        AiModel m = model(List.of("person", "car", "dog"));
        Map<String, Object> camel = new LinkedHashMap<>();
        camel.put("className", "car");
        camel.put("action", "alert");
        List<Map<String, Object>> ok = AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), camel, policy("dog", "IGNORE")), m);
        assertEquals(List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT"), policy("dog", "IGNORE")), ok);

        AiProfileException unknown = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), policy("truck", "ALERT")), m));
        assertEquals(AiProfileException.VALIDATION_ERROR, unknown.getErrorCode());
        assertTrue(unknown.getData().get("classPolicies.truck").contains("không có lớp"));

        AiProfileException personWrong = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "IGNORE")), m));
        assertTrue(personWrong.getData().get("classPolicies.person").contains("EVALUATE_ACCESS"));

        AiProfileException otherEvaluate = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "EVALUATE_ACCESS")), m));
        assertTrue(otherEvaluate.getData().containsKey("classPolicies.car"));

        AiProfileException missingPerson = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("car", "ALERT")), m));
        assertTrue(missingPerson.getData().containsKey("classPolicies.person"));

        AiProfileException duplicate = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT"), policy("car", "IGNORE")), m));
        assertTrue(duplicate.getData().get("classPolicies.car").contains("trùng"));

        AiProfileException noName = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), policy(" ", "ALERT")), m));
        assertTrue(noName.getData().containsKey("classPolicies[1]"));
    }

    @Test
    @DisplayName("min_conf theo lớp: giữ trong payload khi trong khoảng spec; ngoài khoảng, sai kiểu hoặc đặt cho person -> lỗi theo lớp")
    void classPolicyMinConf() {
        AiModel m = model(List.of("person", "car", "dog"));
        AiProfileParamSpec spec = AiProfileParamSpec.builder()
                .paramKey("animal_detection_confidence").minValue(new BigDecimal("0.25")).maxValue(new BigDecimal("0.65")).build();
        Map<String, Object> dog = policy("dog", "ALERT");
        dog.put("min_conf", 0.4);
        Map<String, Object> carCamel = policy("car", "ALERT");
        carCamel.put("minConf", "0.25");
        List<Map<String, Object>> ok = AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), dog, carCamel), m, spec);
        assertEquals(0.4, ok.get(1).get("min_conf"));
        assertEquals(0.25, ok.get(2).get("min_conf"));
        assertTrue(!ok.get(0).containsKey("min_conf"));

        Map<String, Object> tooLow = policy("dog", "ALERT");
        tooLow.put("min_conf", 0.24);
        AiProfileException low = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), tooLow), m, spec));
        assertTrue(low.getData().get("classPolicies.dog").contains("0.25"));

        Map<String, Object> tooHigh = policy("dog", "ALERT");
        tooHigh.put("min_conf", 0.66);
        assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), tooHigh), m, spec));

        Map<String, Object> text = policy("dog", "ALERT");
        text.put("min_conf", "abc");
        assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(policy("person", "EVALUATE_ACCESS"), text), m, spec));

        Map<String, Object> person = policy("person", "EVALUATE_ACCESS");
        person.put("min_conf", 0.4);
        AiProfileException personConf = assertThrows(AiProfileException.class, () -> AiProfileService.validateClassPolicies(
                List.of(person), m, spec));
        assertTrue(personConf.getData().containsKey("classPolicies.person"));
    }

    @Test
    @DisplayName("Payload model: id, sha256, format, built_in, imgsz theo params (ghi khi đổi model) rồi tới model, class_policies")
    void modelPayload() {
        AiModel m = model(List.of("person", "car"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("imgsz", 320);
        AiProfileVersion v = AiProfileVersion.builder().versionNo(9).status(AiProfileVersionStatus.ACTIVE).model(m)
                .params(params).classPolicies(List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT"))).build();
        Map<String, Object> part = AiProfileService.runtimePartOf(v);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) part.get("model");
        assertEquals(m.getId().toString(), payload.get("id"));
        assertEquals(SHA_A, payload.get("sha256"));
        assertEquals("onnx", payload.get("format"));
        assertEquals(false, payload.get("built_in"));
        assertEquals(320, payload.get("imgsz"));
        assertEquals(List.of(policy("person", "EVALUATE_ACCESS"), policy("car", "ALERT")), payload.get("class_policies"));
        assertEquals(9, part.get("ai_profile_version"));
        assertFalse(part.containsKey("imgsz"), "imgsz chỉ nằm trong khối model");

        AiModel builtIn = AiModel.builder().id(UUID.randomUUID()).name("yolo26n").format("pt").classNames(CocoClasses.NAMES)
                .imgsz(640).task("detect").status("BUILT_IN").build();
        AiProfileVersion old = AiProfileVersion.builder().versionNo(3).status(AiProfileVersionStatus.SUPERSEDED).model(builtIn)
                .params(Map.of("face_match_threshold", 0.5)).classPolicies(List.of(policy("person", "EVALUATE_ACCESS"))).build();
        @SuppressWarnings("unchecked")
        Map<String, Object> builtInPayload = (Map<String, Object>) AiProfileService.runtimePartOf(old).get("model");
        assertEquals("pt", builtInPayload.get("format"));
        assertEquals(true, builtInPayload.get("built_in"));
        assertEquals(640, builtInPayload.get("imgsz"));
        assertNull(builtInPayload.get("sha256"));
        assertFalse(AiProfileService.fallbackRuntimePart().containsKey("model"));
    }

    @Test
    @DisplayName("APPLIED cần đúng version và sha256 model khớp; khác sha256 -> PENDING rồi FAILED; thiếu sha256 -> xét version như P1")
    void appliedRequiresModelSha() {
        OffsetDateTime now = OffsetDateTime.now();
        Camera camera = Camera.builder().id(UUID.randomUUID()).cameraCode("CAM-M").name("Camera M")
                .operationalStatus(OperationalStatus.ONLINE).build();
        EdgeDeviceStatus edge = EdgeDeviceStatus.builder().edgeId("edge-1").status("ONLINE").lastSeen(now.minusSeconds(5)).build();
        CameraAiRuntimeStatus sameSha = CameraAiRuntimeStatus.builder().cameraId(camera.getId()).edgeId("edge-1")
                .runningProfileVersion(7).runningModelSha256(SHA_A).reportedAt(now).build();
        CameraAiRuntimeStatus otherSha = CameraAiRuntimeStatus.builder().cameraId(camera.getId()).edgeId("edge-1")
                .runningProfileVersion(7).runningModelSha256(SHA_B).reportedAt(now).build();
        CameraAiRuntimeStatus noSha = CameraAiRuntimeStatus.builder().cameraId(camera.getId()).edgeId("edge-1")
                .runningProfileVersion(7).reportedAt(now).build();

        assertEquals(AiProfileApplyStatus.APPLIED,
                AiProfileRuntimeService.evaluate(camera, sameSha, edge, 7, SHA_A, now.minusSeconds(5), now, 30).status());
        assertEquals(AiProfileApplyStatus.APPLIED,
                AiProfileRuntimeService.evaluate(camera, sameSha, edge, 7, SHA_A.toUpperCase(), now.minusSeconds(5), now, 30).status());
        assertEquals(AiProfileApplyStatus.PENDING,
                AiProfileRuntimeService.evaluate(camera, otherSha, edge, 7, SHA_A, now.minusSeconds(5), now, 30).status());
        var failed = AiProfileRuntimeService.evaluate(camera, otherSha, edge, 7, SHA_A, now.minusSeconds(60), now, 30);
        assertEquals(AiProfileApplyStatus.FAILED, failed.status());
        assertTrue(failed.reason().contains(SHA_B));
        assertEquals(AiProfileApplyStatus.APPLIED,
                AiProfileRuntimeService.evaluate(camera, noSha, edge, 7, SHA_A, now.minusSeconds(60), now, 30).status());
        assertEquals(AiProfileApplyStatus.APPLIED,
                AiProfileRuntimeService.evaluate(camera, otherSha, edge, 7, null, now.minusSeconds(60), now, 30).status());
    }

    @Test
    @DisplayName("Đổi model cho thời hạn PENDING: so sha256 khi cả hai có, model dựng sẵn chưa có sha256 thì so id")
    void modelDiffers() {
        AiModel a = model(List.of("person"));
        a.setId(UUID.randomUUID());
        a.setSha256("aa");
        AiModel sameSha = model(List.of("person"));
        sameSha.setId(UUID.randomUUID());
        sameSha.setSha256("AA");
        AiModel other = model(List.of("person"));
        other.setId(UUID.randomUUID());
        other.setSha256("bb");
        AiModel builtIn = model(List.of("person"));
        builtIn.setId(UUID.randomUUID());
        builtIn.setSha256(null);
        assertFalse(AiProfileRuntimeService.modelDiffers(a, sameSha));
        assertTrue(AiProfileRuntimeService.modelDiffers(a, other));
        assertTrue(AiProfileRuntimeService.modelDiffers(builtIn, a));
        assertFalse(AiProfileRuntimeService.modelDiffers(builtIn, builtIn));
        assertFalse(AiProfileRuntimeService.modelDiffers(null, a));
    }
}
