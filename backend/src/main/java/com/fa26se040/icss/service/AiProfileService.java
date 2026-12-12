package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.AiProfileAuditSnapshot;
import com.fa26se040.icss.dto.aiprofile.AiModelResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.dto.aiprofile.AiProfileParamChange;
import com.fa26se040.icss.dto.aiprofile.AiProfileParamResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileRepublishResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileRollbackRequest;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionDetailResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionSummaryResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileParamSpec;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiModelStatus;
import com.fa26se040.icss.enums.AiProfileVersionStatus;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.AiProfileException;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.AiProfileParamSpecRepository;
import com.fa26se040.icss.repository.AiProfileVersionRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * G4 P1: AI Profile có version. Tham số AI (3 ngưỡng cũ của System Configuration + thời gian chốt danh tính) nằm trong
 * {@code ai_profile_versions.params}; mỗi lần ADMIN đổi hoặc rollback là một version mới ACTIVE, version cũ SUPERSEDED.
 * <p>
 * Chống hai ADMIN sửa cùng lúc: người sửa gửi kèm {@code baseVersionNo} (version ACTIVE đang xem). Kiểm sớm cho câu báo
 * rõ, rồi chuyển ACTIVE -> SUPERSEDED bằng UPDATE có điều kiện ({@code WHERE version_no = :base AND status = 'ACTIVE'});
 * 0 dòng = người khác đã kích hoạt trước -> 409. Không dùng @Version / SELECT FOR UPDATE (cùng cách MF3).
 * <p>
 * Sau commit: gửi lại cấu hình retained {@code campus/edge/config/system} (qua SystemConfigService, một chỗ dựng payload)
 * và thông báo in-app cho Quản lý CSVC. Thông báo gửi sau commit để không có thông báo cho version bị rollback.
 * <p>
 * G4 P2+P3: version có thể đổi model (modelId, phải VALIDATED / BUILT_IN) và class_policies (person = EVALUATE_ACCESS, lớp
 * khác IGNORE / LOG_ONLY / ALERT, chỉ lớp có trong model). Payload có khối {@code model} (id, sha256, format, imgsz,
 * class_policies). Đổi model mà imgsz khác -> params ghi imgsz theo model mới.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AiProfileService {

    public static final String PARAM_FACE_MATCH_THRESHOLD = "face_match_threshold";
    public static final String PARAM_DETECTION_CONFIDENCE = "detection_confidence";
    public static final String PARAM_ANIMAL_DETECTION_CONFIDENCE = "animal_detection_confidence";
    public static final String PARAM_FACE_CONFIDENCE = "face_confidence";
    public static final String PARAM_IDENTITY_GRACE_SECONDS = "identity_grace_seconds";
    public static final String PARAM_IDENTITY_HOLD_SECONDS = "identity_hold_seconds";
    public static final String PARAM_UNKNOWN_MARKER_SECONDS = "unknown_marker_seconds";
    /** G1 (V175): 3 tham số thời gian gửi xuống edge. */
    public static final String PARAM_ACCESS_CHECK_TIMEOUT_SECONDS = "access_check_timeout_seconds";
    public static final String PARAM_SUSPICIOUS_MOTION_MIN_DURATION = "suspicious_motion_min_duration";
    public static final String PARAM_SUSPICIOUS_MOTION_CONFIRM_SECONDS = "suspicious_motion_confirm_seconds";
    /** G1 (V175): mục tiêu tổng thời gian ra cảnh báo, CHỈ để kiểm khi tạo version, không có trong payload gửi edge. */
    public static final String PARAM_ALERT_TARGET_SECONDS = "alert_target_seconds";
    /** Chỉ đọc: lấy theo model (ai_models.imgsz), không lưu trong params. */
    public static final String PARAM_IMGSZ = "imgsz";
    /** Khoá version trong payload campus/edge/config/system. */
    public static final String PAYLOAD_PROFILE_VERSION = "ai_profile_version";
    /** G4 P2+P3: khối model trong payload campus/edge/config/system. */
    public static final String PAYLOAD_MODEL = "model";

    /** G4 P2+P3: class_policies. person bắt buộc EVALUATE_ACCESS; lớp khác chỉ được các hành động trong OTHER_CLASS_ACTIONS. */
    public static final String POLICY_CLASS_NAME = "class_name";
    public static final String POLICY_ACTION = "action";
    public static final String ACTION_EVALUATE_ACCESS = "EVALUATE_ACCESS";
    public static final Set<String> OTHER_CLASS_ACTIONS = Set.of("IGNORE", "LOG_ONLY", "ALERT");

    public static final String REF_TYPE_AI_PROFILE = "AI_PROFILE";

    /**
     * Giá trị dự phòng khi DB không có version ACTIVE (thiếu seed V171): trùng v1 / mặc định cũ của ConfigKey, chỉ để hệ
     * thống không sập; có log WARN. Giá trị thật luôn đọc từ ai_profile_versions.
     */
    private static final Map<String, Object> FALLBACK_PARAMS;

    static {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(PARAM_FACE_MATCH_THRESHOLD, 0.50);
        m.put(PARAM_DETECTION_CONFIDENCE, 0.35);
        m.put(PARAM_ANIMAL_DETECTION_CONFIDENCE, 0.25);
        m.put(PARAM_FACE_CONFIDENCE, 0.45);
        m.put(PARAM_IDENTITY_GRACE_SECONDS, 1.5);
        m.put(PARAM_IDENTITY_HOLD_SECONDS, 1.0);
        m.put(PARAM_UNKNOWN_MARKER_SECONDS, 3);
        // G1 (V175): mặc định trùng ai-service (config.py) và seed V175
        m.put(PARAM_ACCESS_CHECK_TIMEOUT_SECONDS, 1.5);
        m.put(PARAM_SUSPICIOUS_MOTION_MIN_DURATION, 0.5);
        m.put(PARAM_SUSPICIOUS_MOTION_CONFIRM_SECONDS, 1.0);
        FALLBACK_PARAMS = Collections.unmodifiableMap(m);
    }

    /** Ba thời gian chờ cộng lại phải &lt;= alert_target_seconds (luật tổng G1). */
    private static final List<String> TIMING_BUDGET_KEYS = List.of(
            PARAM_IDENTITY_GRACE_SECONDS, PARAM_IDENTITY_HOLD_SECONDS, PARAM_ACCESS_CHECK_TIMEOUT_SECONDS);
    /** Giá trị dùng khi version đang chạy thiếu khoá (version cũ trước V175): chỉ để kiểm luật tổng; trùng seed V175. */
    private static final BigDecimal DEFAULT_ALERT_TARGET_SECONDS = new BigDecimal("4.0");

    private final AiProfileVersionRepository versionRepository;
    private final AiProfileParamSpecRepository specRepository;
    private final UserRepository userRepository;
    private final AuthService authService;
    private final AuditService auditService;
    private final InAppNotificationService inAppNotificationService;
    private final SystemConfigService systemConfigService;

    /** G4 P2+P3: tra model khi version đổi model. Field (không qua constructor) để test dựng tay giữ chữ ký cũ. */
    @Autowired(required = false)
    private AiModelRepository aiModelRepository;

    /** Lần gửi lại cấu hình gần nhất (POST /republish): mốc tính thời gian chờ áp dụng nếu muộn hơn activated_at. */
    private volatile OffsetDateTime lastRepublishedAt;

    // ------------------------------------------------------------------ đọc

    /** Version ACTIVE kèm model (đã fetch). */
    @Transactional(readOnly = true)
    public Optional<AiProfileVersion> findActive() {
        return versionRepository.findFirstByStatus(AiProfileVersionStatus.ACTIVE);
    }

    /** Version ACTIVE; không có -> 500 có mã AI_PROFILE_NO_ACTIVE (DB thiếu seed). */
    @Transactional(readOnly = true)
    public AiProfileVersion getActive() {
        return findActive().orElseThrow(() -> new AiProfileException(HttpStatus.INTERNAL_SERVER_ERROR,
                AiProfileException.NO_ACTIVE, "Chưa có AI Profile đang hoạt động"));
    }

    /**
     * Một tham số số của version ACTIVE (dùng cho chỗ khác đọc ngưỡng, ví dụ kiểm trùng khuôn mặt). Thiếu version / khoá /
     * sai kiểu -> WARN + giá trị dự phòng, không làm hỏng nghiệp vụ gọi tới.
     */
    @Transactional(readOnly = true)
    public double getActiveDouble(String paramKey) {
        Object raw = findActive().map(v -> v.getParams() != null ? v.getParams().get(paramKey) : null).orElse(null);
        BigDecimal value = toDecimal(raw);
        if (value != null) {
            return value.doubleValue();
        }
        Object fallback = FALLBACK_PARAMS.get(paramKey);
        log.warn("AI Profile thiếu tham số [{}] (giá trị [{}]), dùng giá trị dự phòng {}", paramKey, raw, fallback);
        return fallback instanceof Number n ? n.doubleValue() : 0.0;
    }

    /**
     * Phần AI Profile của payload campus/edge/config/system: tham số runtime và ai_profile_version.
     * SystemConfigService ghép phần này vào map chung.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getRuntimeConfigPart() {
        Optional<AiProfileVersion> active = findActive();
        if (active.isEmpty()) {
            log.warn("Không có AI Profile ACTIVE, gửi tham số AI dự phòng");
        }
        return runtimePartOf(active.orElse(null));
    }

    /** Phần payload từ một version (null = dự phòng, ai_profile_version null). Không cần DB: dùng được trong unit test. */
    public static Map<String, Object> runtimePartOf(AiProfileVersion version) {
        Map<String, Object> params = version != null && version.getParams() != null ? version.getParams() : FALLBACK_PARAMS;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : FALLBACK_PARAMS.entrySet()) {
            Object raw = params.get(e.getKey());
            BigDecimal value = toDecimal(raw);
            Object fallback = e.getValue();
            if (value == null) {
                out.put(e.getKey(), fallback);
            } else if (fallback instanceof Integer) {
                out.put(e.getKey(), value.intValue());
            } else {
                out.put(e.getKey(), value.doubleValue());
            }
        }
        out.put(PAYLOAD_PROFILE_VERSION, version != null ? version.getVersionNo() : null);
        if (version != null && version.getModel() != null) {
            out.put(PAYLOAD_MODEL, modelPayloadOf(version));
        }
        return out;
    }

    /**
     * G4 P2+P3: {@code model} trong payload: id, name, sha256, format (BUILT_IN gửi pt + sha256 đang có, có thể null), built_in,
     * imgsz (theo version), class_policies. Edge so sha256 để biết cần tải model mới (GET /api/internal/ai-models/{id}/download-url).
     */
    static Map<String, Object> modelPayloadOf(AiProfileVersion version) {
        AiModel m = version.getModel();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", m.getId() != null ? m.getId().toString() : null);
        model.put("name", m.getName());
        model.put("sha256", m.getSha256());
        model.put("format", m.getFormat());
        model.put("built_in", AiModelStatus.BUILT_IN.is(m.getStatus()));
        model.put("imgsz", effectiveImgsz(version));
        model.put("class_policies", copyPolicies(version.getClassPolicies()));
        return model;
    }

    /** imgsz của version: params.imgsz (ghi khi đổi model) nếu có, không thì theo model. */
    static Integer effectiveImgsz(AiProfileVersion version) {
        BigDecimal stored = version.getParams() != null ? toDecimal(version.getParams().get(PARAM_IMGSZ)) : null;
        if (stored != null) {
            return stored.intValue();
        }
        return version.getModel() != null ? version.getModel().getImgsz() : null;
    }

    public static Map<String, Object> fallbackRuntimePart() {
        return runtimePartOf(null);
    }

    public OffsetDateTime getLastRepublishedAt() {
        return lastRepublishedAt;
    }

    @Transactional(readOnly = true)
    public AiProfileVersionResponse getActiveResponse() {
        AiProfileVersion active = getActive();
        return toResponse(active, specsByKey());
    }

    @Transactional(readOnly = true)
    public Page<AiProfileVersionSummaryResponse> listVersions(Pageable pageable) {
        return versionRepository.findAllByOrderByVersionNoDesc(pageable).map(this::toSummary);
    }

    @Transactional(readOnly = true)
    public AiProfileVersionDetailResponse getVersion(int versionNo) {
        AiProfileVersion version = versionRepository.findByVersionNo(versionNo)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy AI Profile version " + versionNo));
        Map<String, AiProfileParamSpec> specs = specsByKey();
        Optional<AiProfileVersion> previous = versionNo > 1 ? versionRepository.findByVersionNo(versionNo - 1) : Optional.empty();
        List<AiProfileParamChange> diff = previous
                .map(p -> diff(p.getParams(), version.getParams(), specs))
                .orElse(List.of());
        return new AiProfileVersionDetailResponse(toResponse(version, specs),
                previous.map(AiProfileVersion::getVersionNo).orElse(null), diff);
    }

    // ------------------------------------------------------------------ ghi

    /** ADMIN tạo version mới từ version ACTIVE + các tham số muốn đổi (G4 P2+P3: + model, class_policies). */
    @Transactional
    public AiProfileVersionResponse createVersion(AiProfileCreateVersionRequest request, String actorEmail) {
        Map<String, Object> requested = request.params() != null ? request.params() : Map.of();
        boolean modelRequested = request.modelId() != null;
        boolean policiesRequested = request.classPolicies() != null;
        if (requested.isEmpty() && !modelRequested && !policiesRequested) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.VALIDATION_ERROR,
                    "Chưa có tham số nào", Map.of("params", "Chưa có tham số nào"));
        }
        User actor = verifyPassword(actorEmail, request.password());
        AiProfileVersion active = requireActiveMatches(request.baseVersionNo());
        Map<String, AiProfileParamSpec> specs = specsByKey();

        Map<String, Object> newParams = new LinkedHashMap<>(active.getParams() != null ? active.getParams() : Map.of());
        newParams.putAll(validateParams(requested, specs));
        validateTimingBudget(requested.keySet(), newParams);

        AiModel model = modelRequested ? resolveVersionModel(request.modelId()) : active.getModel();
        boolean modelChanged = !Objects.equals(model.getId(), active.getModel().getId());
        List<Map<String, Object>> policies = policiesRequested
                ? request.classPolicies() : copyPolicies(active.getClassPolicies());
        if (modelChanged || policiesRequested) {
            policies = validateClassPolicies(policies, model);
        }
        if (modelChanged && model.getImgsz() != null) {
            Integer previous = effectiveImgsz(active);
            if (!model.getImgsz().equals(previous) || newParams.containsKey(PARAM_IMGSZ)) {
                newParams.put(PARAM_IMGSZ, model.getImgsz());
            }
        }

        return activate(active, model, newParams, policies,
                request.reason().trim(), null, actor, AuditAction.ACTIVATE, specs);
    }

    /**
     * Model chọn cho version: phải VALIDATED hoặc BUILT_IN và đạt BR-AIM-07 (detect, có person). Sai -> 400.
     * Chống race với xoá model (cùng kiểu MF3): UPDATE có điều kiện khoá dòng ai_models tới hết transaction; kết quả UPDATE
     * là nguồn chân lý. Model đã bị xoá (kể cả vừa xoá đồng thời) -> 400 AI_MODEL_RETIRED, data {modelId}.
     */
    private AiModel resolveVersionModel(UUID modelId) {
        int locked = aiModelRepository != null ? aiModelRepository.lockUsableForVersion(modelId) : 0;
        AiModel model = aiModelRepository != null ? aiModelRepository.findById(modelId).orElse(null) : null;
        if (model == null) {
            throw modelNotUsable("Không tìm thấy model " + modelId);
        }
        if (locked != 1 && AiModelStatus.RETIRED.is(model.getStatus())) {
            String message = "Model " + model.getName() + " đã bị xoá, vui lòng chọn model khác";
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_RETIRED, message,
                    Map.of("modelId", message));
        }
        if (locked != 1) {
            throw modelNotUsable("Model " + model.getName() + " đang ở trạng thái " + model.getStatus()
                    + "; chỉ chọn được model đã kiểm tra đạt (VALIDATED) hoặc model dựng sẵn");
        }
        List<String> violations = AiModelService.ruleViolations(model.getTask(), model.getClassNames());
        if (!violations.isEmpty()) {
            throw modelNotUsable("Model " + model.getName() + " không đạt yêu cầu: " + String.join("; ", violations));
        }
        return model;
    }

    private static AiProfileException modelNotUsable(String message) {
        return new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_NOT_USABLE, message,
                Map.of("modelId", message));
    }

    /**
     * class_policies theo model: mỗi phần tử {class_name (hoặc className), action}; lớp phải có trong class_names của model,
     * không trùng; person bắt buộc có với EVALUATE_ACCESS; lớp khác IGNORE / LOG_ONLY / ALERT. Sai -> 400 VALIDATION_ERROR,
     * data { "classPolicies.&lt;lớp&gt;" | "classPolicies[i]": câu lỗi }. Trả bản chuẩn hoá [{class_name, action}].
     */
    static List<Map<String, Object>> validateClassPolicies(List<Map<String, Object>> input, AiModel model) {
        List<String> modelClasses = model.getClassNames() != null ? model.getClassNames() : List.of();
        Map<String, String> errors = new LinkedHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        boolean personOk = false;
        for (int i = 0; i < input.size(); i++) {
            Map<String, Object> p = input.get(i);
            Object rawName = p == null ? null : p.containsKey(POLICY_CLASS_NAME) ? p.get(POLICY_CLASS_NAME) : p.get("className");
            String name = rawName != null ? rawName.toString().trim() : "";
            Object rawAction = p != null ? p.get(POLICY_ACTION) : null;
            String action = rawAction != null ? rawAction.toString().trim().toUpperCase(Locale.ROOT) : "";
            if (name.isEmpty()) {
                errors.put("classPolicies[" + i + "]", "Thiếu tên lớp (class_name)");
                continue;
            }
            String key = "classPolicies." + name;
            if (!seen.add(name)) {
                errors.put(key, "Lớp \"" + name + "\" bị khai báo trùng");
                continue;
            }
            if (!modelClasses.contains(name)) {
                errors.put(key, "Model " + model.getName() + " không có lớp \"" + name + "\"");
                continue;
            }
            if (AiModelService.REQUIRED_CLASS.equals(name)) {
                if (!ACTION_EVALUATE_ACCESS.equals(action)) {
                    errors.put(key, "Lớp \"" + name + "\" phải có hành động " + ACTION_EVALUATE_ACCESS);
                    continue;
                }
                personOk = true;
            } else if (!OTHER_CLASS_ACTIONS.contains(action)) {
                errors.put(key, "Hành động của lớp \"" + name + "\" phải là IGNORE, LOG_ONLY hoặc ALERT");
                continue;
            }
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put(POLICY_CLASS_NAME, name);
            normalized.put(POLICY_ACTION, action);
            out.add(normalized);
        }
        String personKey = "classPolicies." + AiModelService.REQUIRED_CLASS;
        if (!personOk && !errors.containsKey(personKey)) {
            errors.put(personKey, "Phải có chính sách cho lớp \"" + AiModelService.REQUIRED_CLASS + "\" với hành động "
                    + ACTION_EVALUATE_ACCESS);
        }
        if (!errors.isEmpty()) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.VALIDATION_ERROR,
                    "Chính sách theo lớp (class policies) không hợp lệ: " + String.join("; ", errors.values()), errors);
        }
        return out;
    }

    /**
     * ADMIN khôi phục tham số của một version cũ: tạo version mới chép params / class_policies / model của version đó.
     * Model của version đích đã REJECTED / RETIRED -> 400 AI_MODEL_NOT_USABLE, data {modelId}; khoá dòng model bằng UPDATE
     * có điều kiện nên kết quả kiểm tra đồng thời của edge không chen vào giữa.
     */
    @Transactional
    public AiProfileVersionResponse rollback(int targetVersionNo, AiProfileRollbackRequest request, String actorEmail) {
        User actor = verifyPassword(actorEmail, request.password());
        AiProfileVersion target = versionRepository.findByVersionNo(targetVersionNo)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy AI Profile version " + targetVersionNo));
        AiProfileVersion active = requireActiveMatches(request.baseVersionNo());
        Map<String, AiProfileParamSpec> specs = specsByKey();
        AiModel targetModel = target.getModel();
        if (aiModelRepository != null && targetModel != null && aiModelRepository.lockForRollback(targetModel.getId()) != 1) {
            String status = aiModelRepository.findStatusById(targetModel.getId()).orElse("không còn");
            throw modelNotUsable("Version " + targetVersionNo + " dùng model " + targetModel.getName() + " đang ở trạng thái "
                    + status + " (bị từ chối hoặc đã xoá) nên không khôi phục được; tạo version mới với model khác");
        }

        Map<String, Object> restoredParams = new LinkedHashMap<>(target.getParams());
        // Version trước V184 chưa lưu ngưỡng này. Đưa mặc định vào version rollback mới để form và edge cùng thấy giá trị.
        restoredParams.putIfAbsent(PARAM_ANIMAL_DETECTION_CONFIDENCE, FALLBACK_PARAMS.get(PARAM_ANIMAL_DETECTION_CONFIDENCE));
        return activate(active, target.getModel(), restoredParams,
                copyPolicies(target.getClassPolicies()), request.reason().trim(), targetVersionNo, actor,
                AuditAction.ROLLBACK, specs);
    }

    /** Gửi lại cấu hình retained (edge mới / broker mất retained), không tạo version. */
    public AiProfileRepublishResponse republish() {
        Integer versionNo = findActive().map(AiProfileVersion::getVersionNo).orElse(null);
        lastRepublishedAt = OffsetDateTime.now();
        boolean published = systemConfigService.publishAiRuntimeConfig();
        log.info("AI Profile: gửi lại cấu hình campus/edge/config/system (version {}, MQTT {})",
                versionNo, published ? "đã gửi" : "chưa kết nối");
        return new AiProfileRepublishResponse(versionNo, published);
    }

    private AiProfileVersionResponse activate(AiProfileVersion active, AiModel model, Map<String, Object> newParams,
                                              List<Map<String, Object>> classPolicies, String reason,
                                              Integer rollbackOf, User actor, AuditAction action,
                                              Map<String, AiProfileParamSpec> specs) {
        List<AiProfileParamChange> diff = diff(active.getParams(), newParams, specs);
        boolean modelChanged = !active.getModel().getId().equals(model.getId());
        boolean policiesChanged = !Objects.equals(copyPolicies(active.getClassPolicies()), classPolicies);
        if (diff.isEmpty() && !modelChanged && !policiesChanged) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.NO_CHANGE,
                    "Không có thay đổi so với version " + active.getVersionNo() + " đang hoạt động");
        }

        int oldVersionNo = active.getVersionNo();
        if (versionRepository.supersedeActive(oldVersionNo) != 1) {
            throw conflict(oldVersionNo);
        }

        OffsetDateTime now = OffsetDateTime.now();
        AiProfileVersion created = versionRepository.saveAndFlush(AiProfileVersion.builder()
                .versionNo(versionRepository.findMaxVersionNo() + 1)
                .status(AiProfileVersionStatus.ACTIVE)
                .model(model)
                .params(newParams)
                .classPolicies(classPolicies)
                .changeReason(reason)
                .basedOnVersionNo(oldVersionNo)
                .rollbackOfVersionNo(rollbackOf)
                .createdBy(actor)
                .createdAt(now)
                .activatedAt(now)
                .build());

        auditService.record(AuditTargetType.AI_PROFILE, action, String.valueOf(created.getVersionNo()), null, null,
                new AiProfileAuditSnapshot(oldVersionNo, active.getModel().getName(), active.getParams(),
                        active.getClassPolicies(), active.getRollbackOfVersionNo(), null),
                new AiProfileAuditSnapshot(created.getVersionNo(), model.getName(), newParams, classPolicies,
                        rollbackOf, diff),
                reason, AuditActor.user(actor));

        log.info("AI Profile: {} kích hoạt version {} (thay version {}{}), đổi {} tham số",
                actor.getUserCode(), created.getVersionNo(), oldVersionNo,
                rollbackOf != null ? ", khôi phục từ version " + rollbackOf : "", diff.size());

        afterCommit(() -> {
            systemConfigService.publishAiRuntimeConfig();
            notifyFacilityManagers(created, oldVersionNo, rollbackOf, actor);
        });
        return toResponse(created, specs);
    }

    private void notifyFacilityManagers(AiProfileVersion created, int oldVersionNo, Integer rollbackOf, User actor) {
        try {
            List<User> managers = userRepository.findActiveUsersByRole(Role.FACILITY_MANAGER);
            if (managers.isEmpty()) {
                return;
            }
            String title = rollbackOf != null ? "AI Profile được khôi phục" : "AI Profile có version mới";
            String message = rollbackOf != null
                    ? actor.getFullName() + " đã khôi phục tham số AI của version " + rollbackOf
                    + " thành version " + created.getVersionNo() + " (thay version " + oldVersionNo + "). Lý do: "
                    + created.getChangeReason()
                    : actor.getFullName() + " đã kích hoạt AI Profile version " + created.getVersionNo()
                    + " (thay version " + oldVersionNo + "). Lý do: " + created.getChangeReason();
            inAppNotificationService.createForUsers(managers, NotificationType.AI_PROFILE_ACTIVATED, title, message,
                    created.getId(), REF_TYPE_AI_PROFILE);
        } catch (Exception e) {
            log.warn("Không tạo được thông báo AI_PROFILE_ACTIVATED cho version {}: {}", created.getVersionNo(), e.getMessage());
        }
    }

    private User verifyPassword(String actorEmail, String rawPassword) {
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Không tìm thấy thông tin người dùng: " + actorEmail));
        String hash = actor.getPassword();
        if (hash == null || hash.isBlank()) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.PASSWORD_INVALID,
                    "Tài khoản chưa có mật khẩu đăng nhập nên không xác nhận được thao tác này");
        }
        if (!authService.confirmPassword(actor, rawPassword)) {
            log.warn("AI Profile: xác nhận mật khẩu sai, userId={}", actor.getId());
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.PASSWORD_INVALID,
                    "Mật khẩu xác nhận không đúng");
        }
        return actor;
    }

    private AiProfileVersion requireActiveMatches(Integer baseVersionNo) {
        AiProfileVersion active = getActive();
        if (baseVersionNo == null || !baseVersionNo.equals(active.getVersionNo())) {
            throw conflict(baseVersionNo != null ? baseVersionNo : 0, active);
        }
        return active;
    }

    private AiProfileException conflict(int baseVersionNo) {
        return conflict(baseVersionNo, findActive().orElse(null));
    }

    private static AiProfileException conflict(int baseVersionNo, AiProfileVersion current) {
        String who = current != null && current.getCreatedBy() != null
                ? " bởi " + current.getCreatedBy().getFullName() + " (" + current.getCreatedBy().getUserCode() + ")" : "";
        String message = current != null
                ? "AI Profile đã được đổi sang version " + current.getVersionNo() + who + " lúc "
                + current.getActivatedAt() + ". Bạn đang sửa từ version " + baseVersionNo
                + ", vui lòng tải lại trước khi thay đổi."
                : "AI Profile đã thay đổi, vui lòng tải lại trước khi thay đổi.";
        return new AiProfileException(HttpStatus.CONFLICT, AiProfileException.VERSION_CONFLICT, message);
    }

    /**
     * Kiểm từng tham số theo ai_profile_param_specs. Khoá lạ, khoá chỉ đọc, không phải số, INTEGER có phần lẻ, ngoài
     * [min, max] -> 400 VALIDATION_ERROR, data liệt kê lỗi theo khoá. Trả giá trị đã chuẩn hoá (Integer / BigDecimal).
     */
    Map<String, Object> validateParams(Map<String, Object> input, Map<String, AiProfileParamSpec> specs) {
        Map<String, String> errors = new LinkedHashMap<>();
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : input.entrySet()) {
            String key = e.getKey();
            AiProfileParamSpec spec = specs.get(key);
            if (spec == null) {
                errors.put(key, "Tham số không tồn tại");
                continue;
            }
            if (!Boolean.TRUE.equals(spec.getEditable())) {
                errors.put(key, "Tham số chỉ đọc, không sửa trong AI Profile");
                continue;
            }
            BigDecimal value = toDecimal(e.getValue());
            if (value == null) {
                errors.put(key, "Giá trị phải là số");
                continue;
            }
            boolean integer = "INTEGER".equalsIgnoreCase(spec.getDataType());
            if (integer && value.stripTrailingZeros().scale() > 0) {
                errors.put(key, "Giá trị phải là số nguyên");
                continue;
            }
            if ((spec.getMinValue() != null && value.compareTo(spec.getMinValue()) < 0)
                    || (spec.getMaxValue() != null && value.compareTo(spec.getMaxValue()) > 0)) {
                errors.put(key, "Giá trị phải từ " + plain(spec.getMinValue()) + " đến " + plain(spec.getMaxValue())
                        + (spec.getUnit() != null ? " " + spec.getUnit() : ""));
                continue;
            }
            normalized.put(key, integer ? (Object) value.intValueExact() : value.stripTrailingZeros());
        }
        if (!errors.isEmpty()) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.VALIDATION_ERROR,
                    "Tham số AI Profile không hợp lệ", errors);
        }
        return normalized;
    }

    /**
     * G1: identity_grace_seconds + identity_hold_seconds + access_check_timeout_seconds &lt;= alert_target_seconds, tính trên
     * tham số SAU KHI gộp (khoá không gửi lấy theo version ACTIVE, thiếu thì lấy mặc định). Chỉ kiểm khi yêu cầu có đổi ít
     * nhất một trong bốn khoá này: sửa ngưỡng khớp mặt không bị chặn vì tổng thời gian của version đang chạy. Rollback không
     * kiểm (chép lại tham số của version đã từng chạy). Vượt -> 400 VALIDATION_ERROR, data gắn vào ba khoá cộng dồn (và
     * alert_target_seconds nếu yêu cầu có đổi khoá này).
     */
    void validateTimingBudget(Set<String> requestedKeys, Map<String, Object> mergedParams) {
        boolean touched = requestedKeys.contains(PARAM_ALERT_TARGET_SECONDS)
                || TIMING_BUDGET_KEYS.stream().anyMatch(requestedKeys::contains);
        if (!touched) {
            return;
        }
        BigDecimal sum = BigDecimal.ZERO;
        List<String> parts = new ArrayList<>();
        for (String key : TIMING_BUDGET_KEYS) {
            BigDecimal v = effectiveDecimal(mergedParams, key);
            sum = sum.add(v);
            parts.add(key + " " + plain(v));
        }
        BigDecimal target = mergedParams.get(PARAM_ALERT_TARGET_SECONDS) != null
                ? effectiveDecimal(mergedParams, PARAM_ALERT_TARGET_SECONDS) : DEFAULT_ALERT_TARGET_SECONDS;
        if (sum.compareTo(target) <= 0) {
            return;
        }
        String message = "Tổng thời gian chờ hiện tại là " + plain(sum) + " s (" + String.join(" + ", parts)
                + ") vượt giới hạn " + PARAM_ALERT_TARGET_SECONDS + " = " + plain(target)
                + " s. Giảm các thời gian chờ hoặc tăng " + PARAM_ALERT_TARGET_SECONDS + ".";
        Map<String, String> errors = new LinkedHashMap<>();
        for (String key : TIMING_BUDGET_KEYS) {
            errors.put(key, message);
        }
        if (requestedKeys.contains(PARAM_ALERT_TARGET_SECONDS)) {
            errors.put(PARAM_ALERT_TARGET_SECONDS, message);
        }
        throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.VALIDATION_ERROR, message, errors);
    }

    /** Giá trị số của khoá trong params; thiếu / sai kiểu -> mặc định (FALLBACK_PARAMS). */
    private static BigDecimal effectiveDecimal(Map<String, Object> params, String key) {
        BigDecimal value = toDecimal(params.get(key));
        if (value != null) {
            return value;
        }
        BigDecimal fallback = toDecimal(FALLBACK_PARAMS.get(key));
        return fallback != null ? fallback : BigDecimal.ZERO;
    }

    // ------------------------------------------------------------------ mapping / tiện ích

    static List<AiProfileParamChange> diff(Map<String, Object> oldParams, Map<String, Object> newParams,
                                           Map<String, AiProfileParamSpec> specs) {
        Map<String, Object> before = oldParams != null ? oldParams : Map.of();
        Map<String, Object> after = newParams != null ? newParams : Map.of();
        Set<String> keys = new TreeSet<>((a, b) -> {
            AiProfileParamSpec sa = specs.get(a);
            AiProfileParamSpec sb = specs.get(b);
            String ka = (sa != null ? sa.getGroupCode() + String.format("%03d", sa.getDisplayOrder()) : "Z") + a;
            String kb = (sb != null ? sb.getGroupCode() + String.format("%03d", sb.getDisplayOrder()) : "Z") + b;
            return ka.compareTo(kb);
        });
        keys.addAll(before.keySet());
        keys.addAll(after.keySet());
        List<AiProfileParamChange> changes = new ArrayList<>();
        for (String key : keys) {
            Object o = before.get(key);
            Object n = after.get(key);
            if (!sameValue(o, n)) {
                AiProfileParamSpec spec = specs.get(key);
                changes.add(new AiProfileParamChange(key, spec != null ? spec.getLabelVi() : key, o, n));
            }
        }
        return changes;
    }

    private static boolean sameValue(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        BigDecimal da = toDecimal(a);
        BigDecimal db = toDecimal(b);
        if (da != null && db != null) {
            return da.compareTo(db) == 0;
        }
        return a.equals(b);
    }

    static BigDecimal toDecimal(Object raw) {
        if (raw == null || raw instanceof Boolean) {
            return null;
        }
        try {
            if (raw instanceof BigDecimal bd) {
                return bd;
            }
            if (raw instanceof Number || raw instanceof String) {
                String s = raw.toString().trim();
                if (s.isEmpty()) {
                    return null;
                }
                BigDecimal value = new BigDecimal(s);
                return value;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return null;
    }

    private static String plain(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }

    private static List<Map<String, Object>> copyPolicies(List<Map<String, Object>> policies) {
        List<Map<String, Object>> copy = new ArrayList<>();
        if (policies != null) {
            for (Map<String, Object> p : policies) {
                copy.add(new LinkedHashMap<>(p));
            }
        }
        return copy;
    }

    private Map<String, AiProfileParamSpec> specsByKey() {
        Map<String, AiProfileParamSpec> specs = new LinkedHashMap<>();
        for (AiProfileParamSpec spec : specRepository.findAllByOrderByGroupCodeAscDisplayOrderAsc()) {
            specs.put(spec.getParamKey(), spec);
        }
        return specs;
    }

    private AiProfileVersionResponse toResponse(AiProfileVersion v, Map<String, AiProfileParamSpec> specs) {
        AiModel model = v.getModel();
        Map<String, Object> params = v.getParams() != null ? v.getParams() : Map.of();
        List<AiProfileParamResponse> paramResponses = new ArrayList<>();
        Set<String> listed = new LinkedHashSet<>();
        for (AiProfileParamSpec spec : specs.values()) {
            Object value = PARAM_IMGSZ.equals(spec.getParamKey()) && model != null ? effectiveImgsz(v) : params.get(spec.getParamKey());
            paramResponses.add(new AiProfileParamResponse(spec.getParamKey(), value, spec.getDataType(), spec.getMinValue(),
                    spec.getMaxValue(), spec.getUnit(), spec.getGroupCode(), spec.getDisplayOrder(), spec.getLabelVi(),
                    spec.getTooltipVi(), Boolean.TRUE.equals(spec.getEditable())));
            listed.add(spec.getParamKey());
        }
        // Tham số có trong params mà không còn spec (dữ liệu cũ): vẫn hiển thị, không sửa được
        for (Map.Entry<String, Object> e : params.entrySet()) {
            if (!listed.contains(e.getKey())) {
                paramResponses.add(new AiProfileParamResponse(e.getKey(), e.getValue(), null, null, null, null, null,
                        null, e.getKey(), null, false));
            }
        }
        User by = v.getCreatedBy();
        return new AiProfileVersionResponse(v.getVersionNo(), v.getStatus(), toModelResponse(model), paramResponses,
                v.getClassPolicies(), v.getChangeReason(), v.getBasedOnVersionNo(), v.getRollbackOfVersionNo(),
                by != null ? by.getUserCode() : null, by != null ? by.getFullName() : null,
                v.getCreatedAt(), v.getActivatedAt());
    }

    private AiProfileVersionSummaryResponse toSummary(AiProfileVersion v) {
        User by = v.getCreatedBy();
        return new AiProfileVersionSummaryResponse(v.getVersionNo(), v.getStatus(),
                v.getModel() != null ? v.getModel().getName() : null, v.getParams(), v.getChangeReason(),
                v.getBasedOnVersionNo(), v.getRollbackOfVersionNo(),
                by != null ? by.getUserCode() : null, by != null ? by.getFullName() : null,
                v.getCreatedAt(), v.getActivatedAt());
    }

    static AiModelResponse toModelResponse(AiModel m) {
        if (m == null) {
            return null;
        }
        return new AiModelResponse(m.getId(), m.getName(), m.getFormat(), m.getSha256(), m.getImgsz(), m.getTask(),
                m.getClassNames(), m.getUltralyticsVersion(), m.getStatus());
    }

    private static void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.warn("AI Profile: lỗi tác vụ sau commit: {}", e.getMessage());
                    }
                }
            });
        } else {
            task.run();
        }
    }
}
