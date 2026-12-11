package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.AiProfileApplyFailedAuditSnapshot;
import com.fa26se040.icss.dto.aiprofile.AiProfileRuntimeStatusResponse;
import com.fa26se040.icss.dto.aiprofile.CameraAiRuntimeStatusResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraAiRuntimeStatus;
import com.fa26se040.icss.entity.EdgeDeviceStatus;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiProfileApplyStatus;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.AiProfileVersionRepository;
import com.fa26se040.icss.repository.CameraAiRuntimeStatusRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.EdgeDeviceStatusRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * G4 P1: trạng thái áp dụng AI Profile trên từng camera.
 * <ul>
 *   <li>Heartbeat campus/edge/status/{edge_id} (EdgeStatusService gọi {@link #recordHeartbeat}) có thêm
 *   {@code ai_profile_version}, {@code apply_error}, {@code model{name, sha256, format, ultralytics_version}}. Edge cũ không
 *   gửi: khoá vắng mặt = "không rõ", giữ giá trị đang lưu, không lỗi.</li>
 *   <li>Trạng thái APPLIED / PENDING / WAITING_CAMERA / FAILED / UNKNOWN_VERSION tính lúc đọc ({@link #getRuntimeStatus}).</li>
 *   <li>Job {@link #checkApplyFailures} báo ADMIN một lần cho mỗi (camera, version) FAILED.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AiProfileRuntimeService {

    public static final String REF_TYPE_AI_PROFILE = AiProfileService.REF_TYPE_AI_PROFILE;
    private static final int MAX_ERROR_LENGTH = 2000;

    private final CameraAiRuntimeStatusRepository runtimeStatusRepository;
    private final CameraRepository cameraRepository;
    private final EdgeDeviceStatusRepository edgeDeviceStatusRepository;
    private final AiModelRepository aiModelRepository;
    private final AiProfileVersionRepository aiProfileVersionRepository;
    private final AiProfileService aiProfileService;
    private final SystemConfigService systemConfigService;
    private final AuditService auditService;
    private final InAppNotificationService inAppNotificationService;
    private final UserRepository userRepository;

    // ------------------------------------------------------------------ heartbeat

    /**
     * Ghi trạng thái AI cho các camera edge báo trong {@code cameras[].camera_code} với {@code connected=true} (camera
     * không có hình trên edge này thì không ghi, giữ dòng của edge đang có hình). Transaction riêng: lỗi ở đây không làm
     * hỏng việc lưu trạng thái edge của EdgeStatusService.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordHeartbeat(String edgeId, JsonNode payload) {
        if (edgeId == null || payload == null || !payload.isObject()) {
            return;
        }
        JsonNode cameras = payload.get("cameras");
        if (cameras == null || !cameras.isArray() || cameras.isEmpty()) {
            return;
        }
        // G1: chỉ camera edge báo connected=true (đang có hình). Nhiều edge cùng khai một camera: edge không có hình
        // (connected=false hoặc thiếu khoá, cùng cách EdgeStatusService.getOnlineEdgeCameraStatuses đọc) không được ghi đè
        // edgeId / version / lỗi / model mà edge đang có hình đã báo, nếu không dòng trạng thái nhảy qua lại giữa hai edge.
        Set<String> codes = new LinkedHashSet<>();
        for (JsonNode item : cameras) {
            JsonNode code = item != null ? item.get("camera_code") : null;
            if (code != null && code.isTextual() && !code.asText().isBlank() && isConnected(item)) {
                codes.add(code.asText().trim().toUpperCase(Locale.ROOT));
            }
        }
        if (codes.isEmpty()) {
            return;
        }

        boolean hasVersion = payload.has("ai_profile_version");
        Integer version = hasVersion ? intOrNull(payload.get("ai_profile_version")) : null;
        boolean hasError = payload.has("apply_error");
        String applyError = hasError ? textOrNull(payload.get("apply_error")) : null;
        if (applyError != null && applyError.length() > MAX_ERROR_LENGTH) {
            applyError = applyError.substring(0, MAX_ERROR_LENGTH);
        }
        JsonNode model = payload.get("model");
        boolean hasModel = model != null && model.isObject();
        String modelName = hasModel ? truncate(textOrNull(model.get("name")), 100) : null;
        String modelSha = hasModel ? truncate(textOrNull(model.get("sha256")), 64) : null;

        OffsetDateTime now = OffsetDateTime.now();
        List<Camera> found = cameraRepository.findByCameraCodeIn(codes);
        Map<UUID, CameraAiRuntimeStatus> existing = runtimeStatusRepository
                .findAllById(found.stream().map(Camera::getId).toList()).stream()
                .collect(Collectors.toMap(CameraAiRuntimeStatus::getCameraId, Function.identity()));
        List<CameraAiRuntimeStatus> toSave = new ArrayList<>();
        for (Camera camera : found) {
            if (camera.getDeletedAt() != null) {
                continue;
            }
            CameraAiRuntimeStatus row = existing.getOrDefault(camera.getId(),
                    CameraAiRuntimeStatus.builder().cameraId(camera.getId()).build());
            row.setEdgeId(edgeId);
            row.setReportedAt(now);
            if (hasVersion) {
                row.setRunningProfileVersion(version);
            }
            if (hasError) {
                row.setApplyError(applyError);
            }
            if (hasModel) {
                row.setRunningModelName(modelName);
                row.setRunningModelSha256(modelSha);
            }
            toSave.add(row);
        }
        runtimeStatusRepository.saveAll(toSave);

        if (modelSha != null && modelName != null) {
            fillModelSha256(modelName, modelSha);
        }
    }

    private static boolean isConnected(JsonNode cameraItem) {
        JsonNode connected = cameraItem.get("connected");
        return connected != null && connected.isBoolean() && connected.asBoolean();
    }

    /** Model của version ACTIVE chưa có sha256 (model dựng sẵn) mà heartbeat báo cùng tên -> điền sha256 lần đầu. */
    private void fillModelSha256(String reportedName, String sha256) {
        Optional<AiProfileVersion> active = aiProfileService.findActive();
        if (active.isEmpty()) {
            return;
        }
        AiModel model = aiModelRepository.findById(active.get().getModel().getId()).orElse(null);
        if (model == null || model.getSha256() != null) {
            return;
        }
        if (sameModelName(model.getName(), reportedName)) {
            model.setSha256(sha256);
            aiModelRepository.save(model);
            log.info("AI Profile: điền sha256 cho model [{}] từ heartbeat edge", model.getName());
        }
    }

    /** "yolo26n" khớp "yolo26n", "yolo26n.pt", "models/yolo26n.onnx". */
    static boolean sameModelName(String stored, String reported) {
        if (stored == null || reported == null) {
            return false;
        }
        String r = reported.trim();
        int slash = Math.max(r.lastIndexOf('/'), r.lastIndexOf('\\'));
        if (slash >= 0) {
            r = r.substring(slash + 1);
        }
        int dot = r.lastIndexOf('.');
        String base = dot > 0 ? r.substring(0, dot) : r;
        return stored.equalsIgnoreCase(r) || stored.equalsIgnoreCase(base);
    }

    // ------------------------------------------------------------------ trạng thái

    /** Kết quả tính trạng thái của một camera. */
    record Evaluation(Camera camera, CameraAiRuntimeStatus runtime, AiProfileApplyStatus status, String reason) {
    }

    @Transactional(readOnly = true)
    public AiProfileRuntimeStatusResponse getRuntimeStatus() {
        OffsetDateTime now = OffsetDateTime.now();
        AiProfileVersion active = aiProfileService.getActive();
        int timeout = applyTimeoutSeconds(active);
        List<Evaluation> evaluations = evaluateAll(active, now, timeout);
        Map<AiProfileApplyStatus, Long> summary = new EnumMap<>(AiProfileApplyStatus.class);
        for (AiProfileApplyStatus s : AiProfileApplyStatus.values()) {
            summary.put(s, 0L);
        }
        List<CameraAiRuntimeStatusResponse> cameras = new ArrayList<>();
        for (Evaluation e : evaluations) {
            summary.merge(e.status(), 1L, Long::sum);
            CameraAiRuntimeStatus r = e.runtime();
            cameras.add(new CameraAiRuntimeStatusResponse(e.camera().getId(), e.camera().getCameraCode(), e.camera().getName(),
                    r != null ? r.getEdgeId() : null, e.status(), e.reason(),
                    r != null ? r.getRunningProfileVersion() : null,
                    r != null ? r.getRunningModelName() : null,
                    r != null ? r.getRunningModelSha256() : null,
                    r != null ? r.getReportedAt() : null));
        }
        return new AiProfileRuntimeStatusResponse(active.getVersionNo(), active.getActivatedAt(), timeout, summary, cameras);
    }

    List<Evaluation> evaluateAll(AiProfileVersion active, OffsetDateTime now, int timeoutSeconds) {
        List<Camera> cameras = cameraRepository.findByStatusAndDeletedAtIsNullOrderByCameraCodeAsc(CameraStatus.ACTIVE);
        Map<UUID, CameraAiRuntimeStatus> runtimes = runtimeStatusRepository
                .findAllById(cameras.stream().map(Camera::getId).toList()).stream()
                .collect(Collectors.toMap(CameraAiRuntimeStatus::getCameraId, Function.identity()));
        Map<String, EdgeDeviceStatus> edges = new HashMap<>();
        for (EdgeDeviceStatus edge : edgeDeviceStatusRepository.findAll()) {
            edges.put(edge.getEdgeId(), edge);
        }
        OffsetDateTime since = applyWindowStart(active);
        String expectedSha = active.getModel() != null ? active.getModel().getSha256() : null;
        List<Evaluation> result = new ArrayList<>();
        for (Camera camera : cameras) {
            CameraAiRuntimeStatus runtime = runtimes.get(camera.getId());
            EdgeDeviceStatus edge = runtime != null && runtime.getEdgeId() != null ? edges.get(runtime.getEdgeId()) : null;
            result.add(evaluate(camera, runtime, edge, active.getVersionNo(), expectedSha, since, now, timeoutSeconds));
        }
        return result;
    }

    /**
     * Thời hạn PENDING của version ACTIVE (giây): AI_PROFILE_APPLY_TIMEOUT_SECONDS; version có model (sha256) khác version
     * trước nó (based_on_version_no, gồm cả rollback) cộng thêm AI_MODEL_SWAP_MAX_WAIT_SECONDS vì edge chỉ thay model ở
     * khung không còn phát hiện. Version chỉ đổi tham số giữ nguyên thời hạn cũ.
     */
    public int applyTimeoutSeconds(AiProfileVersion active) {
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_PROFILE_APPLY_TIMEOUT_SECONDS);
        if (modelSwapped(active)) {
            timeout += systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS);
        }
        return timeout;
    }

    private boolean modelSwapped(AiProfileVersion active) {
        if (active == null || active.getBasedOnVersionNo() == null) {
            return false;
        }
        return aiProfileVersionRepository.findByVersionNo(active.getBasedOnVersionNo())
                .map(previous -> modelDiffers(previous.getModel(), active.getModel()))
                .orElse(false);
    }

    /** Khác model: so sha256 khi cả hai có; model dựng sẵn chưa có sha256 thì so id. */
    static boolean modelDiffers(AiModel previous, AiModel current) {
        if (previous == null || current == null) {
            return false;
        }
        if (previous.getSha256() != null && current.getSha256() != null) {
            return !previous.getSha256().equalsIgnoreCase(current.getSha256());
        }
        return !Objects.equals(previous.getId(), current.getId());
    }

    /** Mốc bắt đầu thời gian chờ: lúc kích hoạt version, hoặc lúc ADMIN gửi lại cấu hình nếu muộn hơn. */
    private OffsetDateTime applyWindowStart(AiProfileVersion active) {
        OffsetDateTime since = active.getActivatedAt() != null ? active.getActivatedAt() : active.getCreatedAt();
        OffsetDateTime republished = aiProfileService.getLastRepublishedAt();
        if (republished != null && (since == null || republished.isAfter(since))) {
            since = republished;
        }
        return since;
    }

    /**
     * Thứ tự: chưa có heartbeat / edge hoặc camera ngoại tuyến -> WAITING_CAMERA; edge báo lỗi -> FAILED (nguyên văn);
     * edge chưa từng báo ai_profile_version (bản cũ) -> UNKNOWN_VERSION (không phải lỗi, job không báo);
     * chạy đúng version -> APPLIED; còn trong thời gian chờ -> PENDING; quá thời gian -> FAILED.
     */
    static Evaluation evaluate(Camera camera, CameraAiRuntimeStatus runtime, EdgeDeviceStatus edge, int activeVersion,
                               OffsetDateTime since, OffsetDateTime now, int timeoutSeconds) {
        return evaluate(camera, runtime, edge, activeVersion, null, since, now, timeoutSeconds);
    }

    /**
     * G4 P2+P3: APPLIED khi edge báo đúng version VÀ sha256 model khớp model của version ACTIVE. Không so được (model dựng
     * sẵn chưa có sha256, hoặc edge chưa báo sha256 model) thì chỉ xét version như G4 P1. Đúng version mà khác sha256 ->
     * PENDING trong thời gian chờ, quá thời gian -> FAILED (nêu sha256 edge đang chạy).
     */
    static Evaluation evaluate(Camera camera, CameraAiRuntimeStatus runtime, EdgeDeviceStatus edge, int activeVersion,
                               String expectedModelSha256, OffsetDateTime since, OffsetDateTime now, int timeoutSeconds) {
        if (runtime == null) {
            return new Evaluation(camera, null, AiProfileApplyStatus.WAITING_CAMERA, "Chưa có heartbeat từ edge cho camera này");
        }
        boolean edgeOnline = edge != null && "ONLINE".equalsIgnoreCase(edge.getStatus()) && edge.getLastSeen() != null
                && edge.getLastSeen().isAfter(now.minusSeconds(EdgeStatusService.EDGE_OFFLINE_AFTER_SECONDS));
        if (!edgeOnline) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.WAITING_CAMERA, "Edge đang ngoại tuyến");
        }
        if (camera.getOperationalStatus() != OperationalStatus.ONLINE) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.WAITING_CAMERA, "Camera đang ngoại tuyến");
        }
        if (runtime.getApplyError() != null && !runtime.getApplyError().isBlank()) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.FAILED, runtime.getApplyError());
        }
        if (runtime.getRunningProfileVersion() == null) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.UNKNOWN_VERSION,
                    "Edge chưa báo version AI Profile đang chạy (bản edge chưa hỗ trợ)");
        }
        boolean versionMatches = runtime.getRunningProfileVersion() == activeVersion;
        String runningSha = runtime.getRunningModelSha256();
        boolean modelMismatch = expectedModelSha256 != null && runningSha != null
                && !expectedModelSha256.equalsIgnoreCase(runningSha);
        if (versionMatches && !modelMismatch) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.APPLIED, null);
        }
        if (since == null || !now.isAfter(since.plusSeconds(timeoutSeconds))) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.PENDING, null);
        }
        if (versionMatches) {
            return new Evaluation(camera, runtime, AiProfileApplyStatus.FAILED,
                    "Edge chạy đúng version nhưng model khác (sha256 đang chạy " + runningSha + ") sau " + timeoutSeconds + " s");
        }
        return new Evaluation(camera, runtime, AiProfileApplyStatus.FAILED,
                "Edge không xác nhận sau " + timeoutSeconds + " s");
    }

    // ------------------------------------------------------------------ job

    @Scheduled(cron = "${icss.scheduler.ai-profile-apply-check-cron:*/15 * * * * *}")
    public void scheduledCheck() {
        try {
            checkApplyFailures(OffsetDateTime.now());
        } catch (Exception e) {
            log.warn("AI Profile: lỗi job kiểm tra áp dụng: {}", e.getMessage());
        }
    }

    /**
     * Camera FAILED mà chưa báo cho version ACTIVE: audit AI_PROFILE / APPLY_FAILED cho từng camera, một thông báo gộp cho
     * ADMIN, đánh dấu failure_notified_for_version. Trả số camera vừa báo.
     */
    @Transactional
    public int checkApplyFailures(OffsetDateTime now) {
        Optional<AiProfileVersion> activeOpt = aiProfileService.findActive();
        if (activeOpt.isEmpty()) {
            return 0;
        }
        AiProfileVersion active = activeOpt.get();
        int timeout = applyTimeoutSeconds(active);
        List<Evaluation> newlyFailed = new ArrayList<>();
        for (Evaluation e : evaluateAll(active, now, timeout)) {
            if (e.status() == AiProfileApplyStatus.FAILED && e.runtime() != null
                    && !Integer.valueOf(active.getVersionNo()).equals(e.runtime().getFailureNotifiedForVersion())) {
                newlyFailed.add(e);
            }
        }
        if (newlyFailed.isEmpty()) {
            return 0;
        }
        for (Evaluation e : newlyFailed) {
            CameraAiRuntimeStatus runtime = e.runtime();
            auditService.record(AuditTargetType.AI_PROFILE, AuditAction.APPLY_FAILED, String.valueOf(active.getVersionNo()),
                    null, null, null,
                    new AiProfileApplyFailedAuditSnapshot(active.getVersionNo(), e.camera().getCameraCode(),
                            runtime.getEdgeId(), runtime.getRunningProfileVersion(), e.reason()),
                    e.reason(), AuditActor.system("AI_PROFILE_APPLY_CHECK"));
            runtime.setFailureNotifiedForVersion(active.getVersionNo());
            runtimeStatusRepository.save(runtime);
        }
        notifyAdmins(active, newlyFailed);
        log.warn("AI Profile: {} camera không áp dụng được version {}", newlyFailed.size(), active.getVersionNo());
        return newlyFailed.size();
    }

    private void notifyAdmins(AiProfileVersion active, List<Evaluation> failed) {
        try {
            List<User> admins = userRepository.findActiveUsersByRole(Role.ADMIN);
            if (admins.isEmpty()) {
                return;
            }
            String detail = failed.stream()
                    .map(e -> e.camera().getCameraCode() + " (" + e.reason() + ")")
                    .collect(Collectors.joining("; "));
            String message = failed.size() + " camera không áp dụng được AI Profile version " + active.getVersionNo()
                    + ": " + detail;
            inAppNotificationService.createForUsers(admins, NotificationType.AI_PROFILE_APPLY_FAILED,
                    "AI Profile áp dụng thất bại", truncate(message, 1000), active.getId(), REF_TYPE_AI_PROFILE);
        } catch (Exception e) {
            log.warn("Không tạo được thông báo AI_PROFILE_APPLY_FAILED cho version {}: {}", active.getVersionNo(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ tiện ích

    private static Integer intOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            try {
                return Integer.parseInt(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String s = node.isTextual() ? node.asText() : node.toString();
        return s.isBlank() ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
