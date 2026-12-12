package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.entity.AiProfileParamSpec;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraAiRuntimeStatus;
import com.fa26se040.icss.entity.EdgeDeviceStatus;
import com.fa26se040.icss.enums.AiProfileApplyStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.exception.AiProfileException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * G4 P1: tính trạng thái áp dụng AI Profile (AiProfileRuntimeService.evaluate) và kiểm tham số / diff
 * (AiProfileService.validateParams, diff) không cần Spring.
 */
class AiProfileRuntimeEvaluateTest {

    private static final int ACTIVE = 5;
    private static final int TIMEOUT = 30;
    private final OffsetDateTime now = OffsetDateTime.now();

    private static Camera camera(OperationalStatus status) {
        return Camera.builder().id(UUID.randomUUID()).cameraCode("CAM-T").name("Camera T").operationalStatus(status).build();
    }

    private static CameraAiRuntimeStatus runtime(Integer version, String error) {
        return CameraAiRuntimeStatus.builder().cameraId(UUID.randomUUID()).edgeId("edge-1")
                .runningProfileVersion(version).applyError(error).reportedAt(OffsetDateTime.now()).build();
    }

    private EdgeDeviceStatus edge(String status, int secondsAgo) {
        return EdgeDeviceStatus.builder().edgeId("edge-1").status(status).lastSeen(now.minusSeconds(secondsAgo)).build();
    }

    private AiProfileApplyStatus eval(Camera c, CameraAiRuntimeStatus r, EdgeDeviceStatus e, OffsetDateTime since) {
        return AiProfileRuntimeService.evaluate(c, r, e, ACTIVE, since, now, TIMEOUT).status();
    }

    @Test
    @DisplayName("APPLIED: edge ONLINE, camera ONLINE, đang chạy đúng version ACTIVE")
    void applied() {
        assertEquals(AiProfileApplyStatus.APPLIED,
                eval(camera(OperationalStatus.ONLINE), runtime(ACTIVE, null), edge("ONLINE", 5), now.minusHours(1)));
    }

    @Test
    @DisplayName("PENDING: chạy version cũ, chưa quá thời gian chờ kể từ lúc kích hoạt")
    void pending() {
        assertEquals(AiProfileApplyStatus.PENDING,
                eval(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, null), edge("ONLINE", 5), now.minusSeconds(10)));
        assertEquals(AiProfileApplyStatus.PENDING,
                eval(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, null), edge("ONLINE", 5), now.minusSeconds(TIMEOUT)));
    }

    @Test
    @DisplayName("UNKNOWN_VERSION: edge chưa báo ai_profile_version, kể cả quá thời gian chờ -> không FAILED")
    void unknownVersion() {
        assertEquals(AiProfileApplyStatus.UNKNOWN_VERSION,
                eval(camera(OperationalStatus.ONLINE), runtime(null, null), edge("ONLINE", 5), now.minusSeconds(10)));
        assertEquals(AiProfileApplyStatus.UNKNOWN_VERSION,
                eval(camera(OperationalStatus.ONLINE), runtime(null, null), edge("ONLINE", 5), now.minusHours(1)));
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA,
                eval(camera(OperationalStatus.OFFLINE), runtime(null, null), edge("ONLINE", 5), now.minusHours(1)));
    }

    @Test
    @DisplayName("WAITING_CAMERA: chưa có heartbeat, edge OFFLINE / quá 90 s không heartbeat, camera OFFLINE (kể cả có lỗi cũ)")
    void waitingCamera() {
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA,
                eval(camera(OperationalStatus.ONLINE), null, null, now.minusHours(1)));
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA,
                eval(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, null), edge("OFFLINE", 5), now.minusHours(1)));
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA,
                eval(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, null), edge("ONLINE", 120), now.minusHours(1)));
        assertEquals(AiProfileApplyStatus.WAITING_CAMERA,
                eval(camera(OperationalStatus.OFFLINE), runtime(ACTIVE - 1, "lỗi cũ"), edge("ONLINE", 5), now.minusHours(1)));
    }

    @Test
    @DisplayName("FAILED: edge báo apply_error (lý do nguyên văn), hoặc quá thời gian chờ vẫn chạy version cũ")
    void failed() {
        var withError = AiProfileRuntimeService.evaluate(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, "CUDA out of memory"),
                edge("ONLINE", 5), ACTIVE, now.minusSeconds(5), now, TIMEOUT);
        assertEquals(AiProfileApplyStatus.FAILED, withError.status());
        assertEquals("CUDA out of memory", withError.reason());

        var timedOut = AiProfileRuntimeService.evaluate(camera(OperationalStatus.ONLINE), runtime(ACTIVE - 1, null),
                edge("ONLINE", 5), ACTIVE, now.minusSeconds(TIMEOUT + 1), now, TIMEOUT);
        assertEquals(AiProfileApplyStatus.FAILED, timedOut.status());
        assertEquals("Edge không xác nhận sau 30 s", timedOut.reason());
    }

    @Test
    @DisplayName("Tên model heartbeat khớp model dựng sẵn: bỏ đường dẫn và phần mở rộng")
    void modelNameMatching() {
        assertTrue(AiProfileRuntimeService.sameModelName("yolo26n", "yolo26n"));
        assertTrue(AiProfileRuntimeService.sameModelName("yolo26n", "yolo26n.pt"));
        assertTrue(AiProfileRuntimeService.sameModelName("yolo26n", "models/yolo26n.onnx"));
        assertFalse(AiProfileRuntimeService.sameModelName("yolo26n", "yolo11n.pt"));
        assertFalse(AiProfileRuntimeService.sameModelName("yolo26n", null));
    }

    // ------------------------------------------------------------------ validateParams / diff

    private static Map<String, AiProfileParamSpec> specs() {
        Map<String, AiProfileParamSpec> m = new LinkedHashMap<>();
        m.put("face_match_threshold", spec("face_match_threshold", "DECIMAL", "0.50", "0.65", "A", 1, true));
        m.put("unknown_marker_seconds", spec("unknown_marker_seconds", "INTEGER", "1", "10", "A", 5, true));
        m.put("imgsz", spec("imgsz", "INTEGER", null, null, "B", 2, false));
        return m;
    }

    private static AiProfileParamSpec spec(String key, String type, String min, String max, String group, int order, boolean editable) {
        return AiProfileParamSpec.builder().paramKey(key).dataType(type)
                .minValue(min != null ? new BigDecimal(min) : null).maxValue(max != null ? new BigDecimal(max) : null)
                .groupCode(group).displayOrder(order).labelVi("Nhãn " + key).editable(editable).build();
    }

    private static AiProfileService service() {
        return new AiProfileService(null, null, null, null, null, null, mock(SystemConfigService.class));
    }

    @Test
    @DisplayName("TC-AIP-03: khoá lạ, khoá chỉ đọc, sai kiểu, số lẻ cho INTEGER, ngoài khoảng -> VALIDATION_ERROR liệt kê theo khoá")
    void validateParams_listsErrorsPerKey() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("face_match_threshold", 0.70);
        input.put("unknown_marker_seconds", 2.5);
        input.put("imgsz", 320);
        input.put("foo", 1);
        AiProfileException ex = assertThrows(AiProfileException.class, () -> service().validateParams(input, specs()));
        assertEquals(AiProfileException.VALIDATION_ERROR, ex.getErrorCode());
        assertEquals(400, ex.getStatus().value());
        assertEquals("Giá trị phải từ 0.5 đến 0.65", ex.getData().get("face_match_threshold"));
        assertEquals("Giá trị phải là số nguyên", ex.getData().get("unknown_marker_seconds"));
        assertEquals("Tham số chỉ đọc, không sửa trong AI Profile", ex.getData().get("imgsz"));
        assertEquals("Tham số không tồn tại", ex.getData().get("foo"));

        AiProfileException notNumber = assertThrows(AiProfileException.class,
                () -> service().validateParams(Map.of("face_match_threshold", "abc"), specs()));
        assertEquals("Giá trị phải là số", notNumber.getData().get("face_match_threshold"));
    }

    @Test
    @DisplayName("validateParams nhận biên min / max, chuẩn hoá INTEGER về Integer")
    void validateParams_acceptsBounds() {
        Map<String, Object> ok = service().validateParams(Map.of("face_match_threshold", 0.65, "unknown_marker_seconds", 10.0), specs());
        assertEquals(0, new BigDecimal("0.65").compareTo((BigDecimal) ok.get("face_match_threshold")));
        assertEquals(10, ok.get("unknown_marker_seconds"));
    }

    @Test
    void animalConfidenceFromCreateRequestIsValidatedAndPublished() {
        String key = AiProfileService.PARAM_ANIMAL_DETECTION_CONFIDENCE;
        var specs = Map.of(key, spec(key, "DECIMAL", "0.25", "0.65", "B", 5, true));
        for (double threshold : List.of(0.24, 0.66)) {
            var request = new AiProfileCreateVersionRequest(ACTIVE, Map.of(key, threshold), null, null);
            var error = assertThrows(AiProfileException.class, () -> service().validateParams(request.params(), specs));
            assertEquals("Giá trị phải từ 0.25 đến 0.65", error.getData().get(key));
        }
        for (double threshold : List.of(0.25, 0.65)) {
            var request = new AiProfileCreateVersionRequest(ACTIVE, Map.of(key, threshold), null, null);
            var params = service().validateParams(request.params(), specs);
            assertEquals(BigDecimal.valueOf(threshold), params.get(key));
            var version = AiProfileVersion.builder().versionNo(ACTIVE + 1).params(params).build();
            assertEquals(threshold, AiProfileService.runtimePartOf(version).get(key));
        }
        var legacyVersion = AiProfileVersion.builder().versionNo(ACTIVE).params(Map.of()).build();
        assertEquals(0.25, AiProfileService.runtimePartOf(legacyVersion).get(key));
    }

    @Test
    @DisplayName("diff so số theo giá trị (0.5 = 0.50), liệt kê khoá đổi / thêm / bớt")
    void diff_comparesNumerically() {
        Map<String, Object> before = Map.of("face_match_threshold", 0.5, "unknown_marker_seconds", 3);
        Map<String, Object> same = Map.of("face_match_threshold", new BigDecimal("0.50"), "unknown_marker_seconds", 3);
        assertTrue(AiProfileService.diff(before, same, specs()).isEmpty());

        var changes = AiProfileService.diff(before, Map.of("face_match_threshold", 0.55, "identity_hold_seconds", 1.0), specs());
        assertEquals(List.of("face_match_threshold", "unknown_marker_seconds", "identity_hold_seconds"),
                changes.stream().map(c -> c.key()).toList());
        assertNull(changes.get(1).newValue());
        assertEquals("Nhãn face_match_threshold", changes.get(0).label());
    }
}
