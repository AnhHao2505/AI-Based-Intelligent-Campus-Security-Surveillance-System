package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.AiModelAuditSnapshot;
import com.fa26se040.icss.dto.aiprofile.AiModelActionResponse;
import com.fa26se040.icss.dto.aiprofile.AiModelDetailResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.edge.AiModelConvertedReport;
import com.fa26se040.icss.dto.edge.AiModelDownloadUrlResponse;
import com.fa26se040.icss.dto.edge.EdgeRpcReplyDto;
import com.fa26se040.icss.entity.AiModel;
import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AiModelStatus;
import com.fa26se040.icss.enums.AiProfileVersionStatus;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.exception.AiProfileException;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.AiModelRepository;
import com.fa26se040.icss.repository.AiProfileVersionRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * G4 P2+P3: ADMIN tải model YOLO (.onnx / .pt) lên; edge chuyển đổi / kiểm tra bất đồng bộ qua MQTT RPC.
 * <ul>
 *   <li>Tải lên: chỉ .onnx / .pt, dung lượng theo AI_MODEL_MAX_UPLOAD_MB (đọc mỗi request), sha256 trùng model còn dùng ->
 *   409 (BR-AIM-02). File lưu {@code ai-models/<sha256>.<ext>}. Lưu MinIO ngoài transaction DB, ghi DB sau.</li>
 *   <li>Gửi lệnh: chọn 1 edge ONLINE (heartbeat gần nhất); .pt -> CONVERTING + CONVERT_MODEL, .onnx -> VALIDATING +
 *   VALIDATE_MODEL. Payload có target_edge_id (edge khác bỏ qua). Không có edge / chưa kết nối MQTT -> giữ UPLOADED,
 *   ADMIN bấm kiểm tra lại. Lệnh publish sau commit.</li>
 *   <li>Kết quả: reply MQTT (listener của EdgeMqttControlService) hoặc API nội bộ /converted. Chỉ reply đúng
 *   rpc_correlation_id được nhận; giành quyền ghi kết quả bằng UPDATE có điều kiện (claimRpcResult), nên reply trùng /
 *   reply sau khi job quá hạn đã xử lý bị bỏ qua.</li>
 *   <li>BR-AIM-07: task khác detect hoặc class_names không có person -> REJECTED.</li>
 *   <li>Quá AI_MODEL_CONVERT_TIMEOUT_SECONDS không có kết quả -> REJECTED "Edge không phản hồi".</li>
 *   <li>.pt chuyển xong: tạo model .onnx mới (source_model_id = file .pt), gửi VALIDATE_MODEL cho bản .onnx; file .pt sang
 *   CONVERTED (file gốc, không chạy trực tiếp; convertedModelId trỏ tới bản .onnx).</li>
 *   <li>Mọi lần chuyển đổi / kiểm tra ghi last_check_* (PASSED / FAILED, câu kết quả, edge, lúc nào). Kiểm lại model mà
 *   version ACTIVE đang dùng: gửi VALIDATE_MODEL nhưng KHÔNG đổi status (chỉ ghi last_check_*), để version đang chạy không
 *   trỏ tới model REJECTED. Lúc NHẬN kết quả kiểm tra (reply, API nội bộ, quá hạn) cũng xét lại trong transaction giành
 *   kết quả: model lúc đó là model của version ACTIVE (vd. rollback trong lúc chờ) thì chỉ ghi last_check_*, VALIDATING
 *   trả về VALIDATED.</li>
 *   <li>Xoá vs tạo version: cả hai UPDATE có điều kiện dòng ai_models ({@code retireIfDeletable} / {@code lockUsableForVersion})
 *   nên chạy tuần tự; xoá đếm version sau khi giữ khoá dòng.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiModelService {

    public static final String ACTION_CONVERT = "CONVERT_MODEL";
    public static final String ACTION_VALIDATE = "VALIDATE_MODEL";
    public static final String FORMAT_ONNX = "onnx";
    public static final String FORMAT_PT = "pt";
    /** BR-AIM-07 */
    public static final String REQUIRED_TASK = "detect";
    public static final String REQUIRED_CLASS = "person";
    /** Link ký tạm tải file model cho edge. */
    public static final int DOWNLOAD_URL_TTL_SECONDS = 300;
    /** Edge cũ không biết lệnh mới trả mã này (edge_agent.py). */
    static final String ERR_RPC_UNKNOWN_ACTION = "ERR_RPC_UNKNOWN_ACTION";
    static final String CONVERTED_PREFIX = "converted/";
    private static final String AUDIT_SOURCE_EDGE = "EDGE_AI_MODEL_CHECK";
    private static final String AUDIT_SOURCE_TIMEOUT = "AI_MODEL_RPC_TIMEOUT";
    private static final int NAME_MAX = 100;
    private static final int NOTE_MAX = 500;
    private static final int REASON_MAX = 2000;
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    /** Trạng thái chờ edge khi lệnh đổi status; lệnh kiểm lại model version ACTIVE đang dùng giữ nguyên status. */
    private static final List<String> PENDING_STATUSES = List.of(AiModelStatus.CONVERTING.name(), AiModelStatus.VALIDATING.name());
    public static final String CHECK_PASSED = "PASSED";
    public static final String CHECK_FAILED = "FAILED";

    private final AiModelRepository modelRepository;
    private final AiProfileVersionRepository versionRepository;
    private final AiModelStorageService storage;
    private final EdgeStatusService edgeStatusService;
    private final EdgeMqttControlService edgeMqttControlService;
    private final SystemConfigService systemConfigService;
    private final AuditService auditService;
    private final UserRepository userRepository;
    private final PlatformTransactionManager transactionManager;

    /** Kết quả chọn edge + gửi lệnh. */
    record Dispatch(boolean sent, String edgeId) {
        static Dispatch none() {
            return new Dispatch(false, null);
        }
    }

    // ------------------------------------------------------------------ đọc

    @Transactional(readOnly = true)
    public List<AiModelDetailResponse> list() {
        List<AiModel> all = modelRepository.findAllByOrderByCreatedAtDesc();
        Map<UUID, Long> counts = versionCounts();
        UUID activeModelId = activeModelId();
        Map<UUID, UUID> converted = new HashMap<>();
        List<UUID> uploaderIds = new ArrayList<>();
        for (AiModel m : all) {
            if (m.getSourceModelId() != null && !AiModelStatus.RETIRED.is(m.getStatus())) {
                converted.put(m.getSourceModelId(), m.getId());
            }
            if (m.getUploadedBy() != null) {
                uploaderIds.add(m.getUploadedBy());
            }
        }
        Map<UUID, User> uploaders = new HashMap<>();
        userRepository.findAllById(uploaderIds).forEach(u -> uploaders.put(u.getId(), u));
        return all.stream()
                .map(m -> toDetail(m, counts.getOrDefault(m.getId(), 0L), m.getId().equals(activeModelId),
                        converted.get(m.getId()), uploaders.get(m.getUploadedBy())))
                .toList();
    }

    @Transactional(readOnly = true)
    public AiModelDetailResponse get(UUID id) {
        return detailOf(find(id));
    }

    private AiModelDetailResponse detailOf(AiModel m) {
        UUID converted = FORMAT_PT.equals(m.getFormat())
                ? modelRepository.findFirstBySourceModelIdAndStatusNot(m.getId(), AiModelStatus.RETIRED.name())
                .map(AiModel::getId).orElse(null)
                : null;
        User uploader = m.getUploadedBy() != null ? userRepository.findById(m.getUploadedBy()).orElse(null) : null;
        return toDetail(m, versionRepository.countByModel_Id(m.getId()), m.getId().equals(activeModelId()), converted, uploader);
    }

    // ------------------------------------------------------------------ tải lên

    /**
     * Kiểm file, tính sha256, lưu MinIO (ngoài transaction: file tới 500MB không giữ kết nối DB), rồi ghi DB + audit +
     * gửi lệnh cho edge trong một transaction.
     */
    public AiModelActionResponse upload(MultipartFile file, String name, String note, String actorEmail) {
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Không tìm thấy thông tin người dùng: " + actorEmail));
        if (file == null || file.isEmpty()) {
            throw fieldError("file", "Vui lòng chọn file model (.onnx hoặc .pt)");
        }
        String ext = extensionOf(file.getOriginalFilename());
        if (!FORMAT_ONNX.equals(ext) && !FORMAT_PT.equals(ext)) {
            throw fieldError("file", "Chỉ nhận file model .onnx hoặc .pt");
        }
        int maxMb = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_MAX_UPLOAD_MB);
        if (file.getSize() > maxMb * 1024L * 1024L) {
            throw fieldError("file", "File model vượt quá dung lượng tối đa " + maxMb + " MB");
        }
        String modelName = name != null && !name.isBlank() ? name.trim() : baseNameOf(file.getOriginalFilename());
        if (modelName.length() > NAME_MAX) {
            throw fieldError("name", "Tên model tối đa " + NAME_MAX + " ký tự");
        }
        String modelNote = note != null && !note.isBlank() ? note.trim() : null;
        if (modelNote != null && modelNote.length() > NOTE_MAX) {
            throw fieldError("note", "Ghi chú tối đa " + NOTE_MAX + " ký tự");
        }

        String sha256 = sha256Of(file);
        modelRepository.findFirstBySha256AndStatusNot(sha256, AiModelStatus.RETIRED.name()).ifPresent(existing -> {
            throw duplicate(existing);
        });

        String objectKey = sha256 + "." + ext;
        try (InputStream in = file.getInputStream()) {
            storage.upload(objectKey, in, file.getSize(), "application/octet-stream");
        } catch (Exception e) {
            log.error("[AI MODEL] Không lưu được file model {} vào MinIO: {}", objectKey, e.getMessage());
            throw new AiProfileException(HttpStatus.SERVICE_UNAVAILABLE, AiProfileException.MODEL_STORAGE_ERROR,
                    "Không lưu được file model vào kho lưu trữ, vui lòng thử lại");
        }

        try {
            return new TransactionTemplate(transactionManager).execute(tx -> {
                AiModel model = modelRepository.saveAndFlush(AiModel.builder()
                        .name(modelName)
                        .format(ext)
                        .sha256(sha256)
                        .fileObjectKey(objectKey)
                        .sizeBytes(file.getSize())
                        .classNames(new ArrayList<>())
                        .status(AiModelStatus.UPLOADED.name())
                        .note(modelNote)
                        .uploadedBy(actor.getId())
                        .build());
                Dispatch dispatch = prepareDispatch(model, null, false);
                auditService.record(AuditTargetType.AI_MODEL, AuditAction.UPLOAD, model.getId().toString(), null, null,
                        null, snapshot(model, dispatch.edgeId()), modelNote, AuditActor.user(actor));
                log.info("[AI MODEL] {} tải lên model [{}] ({}, {} byte, sha256 {}), lệnh edge: {}", actor.getUserCode(),
                        modelName, ext, file.getSize(), sha256, dispatch.sent() ? "đã gửi " + dispatch.edgeId() : "chưa gửi");
                return new AiModelActionResponse(detailOf(model), dispatch.sent(), dispatch.edgeId());
            });
        } catch (DataIntegrityViolationException e) {
            // Hai lần tải cùng file cùng lúc: index uq_ai_models_sha256_live chặn dòng thứ hai. File MinIO dùng chung khoá
            // <sha256>.<ext> với dòng còn lại nên không xoá.
            Optional<AiModel> existing = modelRepository.findFirstBySha256AndStatusNot(sha256, AiModelStatus.RETIRED.name());
            if (existing.isPresent()) {
                throw duplicate(existing.get());
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------ xoá / kiểm tra lại

    /**
     * BUILT_IN không xoá; còn version trỏ tới -> 409 (BR-AIM-06); còn lại: RETIRED, audit, xoá file MinIO sau commit.
     * Chống race với tạo version (cùng kiểu MF3): UPDATE có điều kiện sang RETIRED trước (giữ khoá dòng ai_models), rồi mới
     * đếm version bằng câu lệnh mới. Version tạo đồng thời đã khoá dòng trước thì UPDATE này chờ nó commit và lần đếm thấy
     * version đó -> 409, rollback; xoá khoá trước thì luồng tạo version thấy RETIRED và từ chối.
     */
    @Transactional
    public AiModelDetailResponse delete(UUID id, String actorEmail) {
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Không tìm thấy thông tin người dùng: " + actorEmail));
        AiModel model = find(id);
        AiModelAuditSnapshot before = snapshot(model, model.getRpcEdgeId());
        String objectKey = model.getFileObjectKey();
        if (modelRepository.retireIfDeletable(id) != 1) {
            AiModel current = find(id);
            if (AiModelStatus.BUILT_IN.is(current.getStatus())) {
                throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_BUILT_IN,
                        "Không xoá được model dựng sẵn " + current.getName());
            }
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_RETIRED,
                    "Model " + current.getName() + " đã bị xoá trước đó");
        }
        long versions = versionRepository.countByModel_Id(id);
        if (versions > 0) {
            // Ném lỗi -> rollback UPDATE RETIRED ở trên.
            throw new AiProfileException(HttpStatus.CONFLICT, AiProfileException.MODEL_IN_USE,
                    "Model " + model.getName() + " đang được " + versions + " version AI Profile sử dụng nên không xoá được"
                            + " (lịch sử version phải khôi phục được về model này)");
        }
        model = find(id);
        auditService.record(AuditTargetType.AI_MODEL, AuditAction.DELETE, id.toString(), null, null,
                before, snapshot(model, null), null, AuditActor.user(actor));
        log.info("[AI MODEL] {} xoá model [{}] ({})", actor.getUserCode(), model.getName(), id);
        afterCommit(() -> storage.removeQuietly(objectKey));
        return detailOf(model);
    }

    /**
     * Gửi lại lệnh chuyển đổi (.pt) / kiểm tra (.onnx). Không có edge trực tuyến -> 503, trạng thái giữ nguyên.
     * Model version ACTIVE đang dùng: vẫn gửi VALIDATE_MODEL nhưng không đổi status, kết quả chỉ ghi last_check_*.
     */
    @Transactional
    public AiModelActionResponse revalidate(UUID id) {
        // Rollback cũng khoá dòng model đích. Đọc version ACTIVE sau khi lấy được khoá.
        AiModel model = modelRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy model AI " + id));
        if (AiModelStatus.BUILT_IN.is(model.getStatus())) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_BUILT_IN,
                    "Model dựng sẵn " + model.getName() + " không cần kiểm tra lại");
        }
        if (AiModelStatus.RETIRED.is(model.getStatus())) {
            throw new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.MODEL_RETIRED,
                    "Model " + model.getName() + " đã bị xoá");
        }
        if (model.getRpcCorrelationId() != null) {
            throw new AiProfileException(HttpStatus.CONFLICT, AiProfileException.MODEL_BUSY,
                    "Model " + model.getName() + " đang chờ edge " + model.getRpcEdgeId() + " xử lý (gửi lúc "
                            + model.getRpcSentAt() + "), vui lòng chờ kết quả");
        }
        if (FORMAT_PT.equals(model.getFormat())) {
            Optional<AiModel> child = modelRepository.findFirstBySourceModelIdAndStatusNot(id, AiModelStatus.RETIRED.name());
            if (child.isPresent()) {
                throw new AiProfileException(HttpStatus.CONFLICT, AiProfileException.MODEL_ALREADY_CONVERTED,
                        "File .pt này đã có bản .onnx " + child.get().getName() + "; kiểm tra lại bản .onnx đó",
                        Map.of("convertedModelId", child.get().getId().toString()));
            }
        }
        boolean keepStatus = model.getId().equals(activeModelId());
        Dispatch dispatch = prepareDispatch(model, null, keepStatus);
        if (!dispatch.sent()) {
            throw noEdgeOnline();
        }
        return new AiModelActionResponse(detailOf(model), true, dispatch.edgeId());
    }

    // ------------------------------------------------------------------ gửi lệnh

    /**
     * Chọn edge (ưu tiên preferredEdgeId nếu còn trực tuyến), ghi trạng thái chờ + rpc_* và đăng ký publish sau commit.
     * keepStatus (kiểm lại model version ACTIVE đang dùng): chỉ ghi rpc_*, status / reject_reason giữ nguyên.
     * Chưa kết nối MQTT / không có edge ONLINE -> không đổi gì, trả Dispatch.none().
     */
    Dispatch prepareDispatch(AiModel model, String preferredEdgeId, boolean keepStatus) {
        if (!edgeMqttControlService.isConnected()) {
            log.warn("[AI MODEL] Chưa kết nối MQTT, chưa gửi lệnh cho model {}", model.getId());
            return Dispatch.none();
        }
        List<String> online = edgeStatusService.findOnlineEdgeIds();
        if (online.isEmpty()) {
            log.warn("[AI MODEL] Không có edge trực tuyến, chưa gửi lệnh cho model {}", model.getId());
            return Dispatch.none();
        }
        String edgeId = preferredEdgeId != null && online.contains(preferredEdgeId) ? preferredEdgeId : online.get(0);
        boolean convert = FORMAT_PT.equals(model.getFormat());
        String action = convert ? ACTION_CONVERT : ACTION_VALIDATE;
        String correlationId = UUID.randomUUID().toString();
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);

        if (!keepStatus) {
            model.setStatus(convert ? AiModelStatus.CONVERTING.name() : AiModelStatus.VALIDATING.name());
            model.setRejectReason(null);
        }
        model.setRpcCorrelationId(correlationId);
        model.setRpcEdgeId(edgeId);
        model.setRpcSentAt(OffsetDateTime.now());
        modelRepository.saveAndFlush(model);

        Map<String, Object> payload = buildRpcPayload(model, action, edgeId, correlationId, timeout);
        afterCommit(() -> {
            if (!edgeMqttControlService.publishRpcRequest(action, payload, correlationId)) {
                log.warn("[AI MODEL] Không gửi được {} cho model {} tới edge {}; quá {} s sẽ bị đánh REJECTED",
                        action, model.getId(), edgeId, timeout);
            }
        });
        return new Dispatch(true, edgeId);
    }

    static Map<String, Object> buildRpcPayload(AiModel model, String action, String edgeId, String correlationId, int timeout) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("target_edge_id", edgeId);
        payload.put("model_id", model.getId().toString());
        payload.put("sha256", model.getSha256());
        payload.put("timeout_s", timeout);
        if (ACTION_CONVERT.equals(action)) {
            payload.put("source_object_key", model.getFileObjectKey());
            payload.put("source_format", FORMAT_PT);
            payload.put("output_object_key", convertedObjectKey(model.getId(), correlationId));
        } else {
            payload.put("object_key", model.getFileObjectKey());
            payload.put("format", model.getFormat());
            payload.put("required_task", REQUIRED_TASK);
            payload.put("required_class", REQUIRED_CLASS);
        }
        return payload;
    }

    static String convertedObjectKey(UUID sourceModelId, String correlationId) {
        return CONVERTED_PREFIX + sourceModelId + "/" + correlationId + ".onnx";
    }

    // ------------------------------------------------------------------ kết quả từ edge

    /**
     * Reply MQTT không có lệnh đồng bộ chờ (EdgeMqttControlService giao cho mọi listener). Trả true nếu là reply của một
     * lệnh model đang chờ và đã ghi kết quả.
     */
    @Transactional
    public boolean handleRpcReply(EdgeRpcReplyDto reply) {
        if (reply == null || reply.getCorrelationId() == null) {
            return false;
        }
        Optional<AiModel> found = modelRepository.findByRpcCorrelationId(reply.getCorrelationId());
        if (found.isEmpty()) {
            return false;
        }
        AiModel model = found.get();
        Map<String, Object> data = reply.getData() != null ? reply.getData() : Map.of();
        String replyEdge = text(data.get("edge_id"));
        if (replyEdge != null && model.getRpcEdgeId() != null && !replyEdge.equals(model.getRpcEdgeId())) {
            log.warn("[AI MODEL] Bỏ reply {} của edge {}: lệnh gửi cho edge {}", reply.getCorrelationId(), replyEdge,
                    model.getRpcEdgeId());
            return false;
        }
        if (!reply.isSuccess() && replyEdge == null && ERR_RPC_UNKNOWN_ACTION.equals(reply.getErrorCode())) {
            // Edge bản cũ (không lọc target_edge_id, không biết lệnh mới) trả lỗi cho mọi lệnh lạ: không biết có phải edge
            // đích không, nên không từ chối model; edge đích trả lời sau hoặc job quá hạn đánh REJECTED.
            log.warn("[AI MODEL] Bỏ reply {} ({}) không có edge_id: có thể từ edge bản cũ không phải edge đích",
                    reply.getCorrelationId(), reply.getErrorCode());
            return false;
        }
        return applyResult(model, reply.getCorrelationId(), reply.isSuccess(), reply.getErrorCode(),
                reply.getErrorMessage(), data, replyEdge != null ? replyEdge : model.getRpcEdgeId());
    }

    /** API nội bộ: edge báo kết quả chuyển .pt sang .onnx (thay cho reply MQTT). */
    @Transactional
    public boolean handleConvertedReport(UUID id, AiModelConvertedReport report) {
        AiModel model = find(id);
        if (!AiModelStatus.CONVERTING.is(model.getStatus()) || model.getRpcCorrelationId() == null
                || !model.getRpcCorrelationId().equals(report.correlationId())) {
            throw rpcMismatch(model);
        }
        Map<String, Object> data = report.data() != null ? report.data() : Map.of();
        String edge = text(data.get("edge_id"));
        return applyResult(model, report.correlationId(), Boolean.TRUE.equals(report.success()), report.errorCode(),
                report.errorMessage(), data, edge != null ? edge : model.getRpcEdgeId());
    }

    private boolean applyResult(AiModel model, String correlationId, boolean success, String errorCode, String errorMessage,
                                Map<String, Object> data, String edgeId) {
        String status = model.getStatus();
        // Lệnh còn chờ mà status không phải CONVERTING / VALIDATING = kiểm lại model version ACTIVE đang dùng (giữ status).
        boolean keepStatus = !PENDING_STATUSES.contains(status);
        if (modelRepository.claimRpcResult(model.getId(), correlationId, status) != 1) {
            log.info("[AI MODEL] Kết quả {} của model {} đã được xử lý trước, bỏ qua", correlationId, model.getId());
            return false;
        }
        AiModel fresh = modelRepository.findById(model.getId()).orElseThrow();
        AiModelAuditSnapshot before = snapshot(fresh, edgeId);
        fresh.setRpcEdgeId(null);
        fresh.setRpcSentAt(null);
        // Xét lại lúc nhận kết quả (dòng model đang bị khoá bởi claimRpcResult): model đã thành model của version ACTIVE
        // (vd. rollback trong lúc chờ edge) -> chỉ ghi last_check_*, không đổi status.
        if (!keepStatus && !AiModelStatus.CONVERTING.is(status) && usedByActiveVersion(fresh.getId())) {
            keepStatus = true;
        }
        if (AiModelStatus.CONVERTING.is(status)) {
            onConverted(fresh, correlationId, success, errorCode, errorMessage, data, edgeId, before);
        } else {
            onValidated(fresh, success, errorCode, errorMessage, data, edgeId, before, keepStatus);
        }
        return true;
    }

    /** Metadata edge báo khi kiểm tra + các lỗi (rỗng = đạt). */
    record ValidationResult(String task, List<String> classNames, Integer imgsz, Double inferMs, String ultralyticsVersion,
                            List<String> problems) {}

    /** Đọc reply VALIDATE_MODEL: BR-AIM-07, sha256 phải khớp file đã lưu, imgsz bắt buộc (số hoặc [w, h] với w = h). */
    static ValidationResult evaluateValidation(String edgeId, boolean success, String errorCode, String errorMessage,
                                               Map<String, Object> data, String expectedSha256) {
        List<String> problems = new ArrayList<>();
        if (!success) {
            problems.add("Edge " + edgeId + " báo lỗi khi kiểm tra model: " + errorText(errorCode, errorMessage));
            return new ValidationResult(null, null, null, null, null, problems);
        }
        String task = text(data.get("task"));
        List<String> classNames = classNamesOf(data.get("class_names"));
        Object rawImgsz = data.get("imgsz");
        Integer imgsz = imgszOf(rawImgsz);
        String sha = text(data.get("sha256"));
        if (sha != null && !sha.equalsIgnoreCase(expectedSha256)) {
            problems.add("sha256 của file edge đã kiểm tra khác file đã lưu");
        }
        problems.addAll(ruleViolations(task, classNames));
        if (imgsz == null) {
            problems.add(imgszProblem(rawImgsz));
        }
        return new ValidationResult(task, classNames, imgsz, nonNegativeDouble(data.get("infer_ms")),
                text(data.get("ultralytics_version")), problems);
    }

    private void onValidated(AiModel model, boolean success, String errorCode, String errorMessage, Map<String, Object> data,
                             String edgeId, AiModelAuditSnapshot before, boolean keepStatus) {
        ValidationResult result = evaluateValidation(edgeId, success, errorCode, errorMessage, data, model.getSha256());
        boolean passed = result.problems().isEmpty();
        String problemText = passed ? null : truncate(String.join("; ", result.problems()), REASON_MAX);
        recordCheck(model, passed, passed ? passedSummary(result) : problemText, edgeId);

        if (keepStatus) {
            // Model version ACTIVE đang dùng: metadata, reject_reason giữ nguyên; chỉ last_check_*. Đang VALIDATING (vừa
            // được rollback tới trong lúc chờ edge) -> trả về VALIDATED, không để version ACTIVE trỏ tới model kẹt / REJECTED.
            keepUsableStatus(model);
            modelRepository.save(model);
            auditService.record(AuditTargetType.AI_MODEL, passed ? AuditAction.VALIDATE : AuditAction.REJECT,
                    model.getId().toString(), null, null, before, snapshot(model, edgeId),
                    "Kiểm lại model version ACTIVE đang dùng (giữ trạng thái " + model.getStatus() + "): "
                            + model.getLastCheckMessage(), AuditActor.system(AUDIT_SOURCE_EDGE));
            log.info("[AI MODEL] Kiểm lại model đang dùng [{}] ({}) bởi edge {}: {} - {}", model.getName(), model.getId(),
                    edgeId, model.getLastCheckStatus(), model.getLastCheckMessage());
            return;
        }

        model.setValidatedByEdgeId(edgeId);
        if (result.task() != null) {
            model.setTask(truncate(result.task(), 30));
        }
        if (result.classNames() != null) {
            model.setClassNames(result.classNames());
        }
        if (result.imgsz() != null) {
            model.setImgsz(result.imgsz());
        }
        if (result.inferMs() != null) {
            model.setInferMs(result.inferMs());
        }
        if (result.ultralyticsVersion() != null) {
            model.setUltralyticsVersion(truncate(result.ultralyticsVersion(), 30));
        }
        if (passed) {
            model.setStatus(AiModelStatus.VALIDATED.name());
            model.setRejectReason(null);
        } else {
            model.setStatus(AiModelStatus.REJECTED.name());
            model.setRejectReason(problemText);
        }
        modelRepository.save(model);
        auditService.record(AuditTargetType.AI_MODEL, passed ? AuditAction.VALIDATE : AuditAction.REJECT,
                model.getId().toString(), null, null, before, snapshot(model, edgeId), model.getRejectReason(),
                AuditActor.system(AUDIT_SOURCE_EDGE));
        log.info("[AI MODEL] Model [{}] ({}) {} bởi edge {}{}", model.getName(), model.getId(), model.getStatus(), edgeId,
                model.getRejectReason() != null ? ": " + model.getRejectReason() : "");
    }

    private static String passedSummary(ValidationResult r) {
        return "Đạt: task " + r.task() + ", " + r.classNames().size() + " lớp, imgsz " + r.imgsz()
                + (r.inferMs() != null ? ", " + r.inferMs() + " ms/khung" : "");
    }

    /** Ghi kết quả lần kiểm gần nhất (mọi lần chuyển đổi / kiểm tra, kể cả lần đầu và quá hạn). */
    private static void recordCheck(AiModel model, boolean passed, String message, String edgeId) {
        model.setLastCheckStatus(passed ? CHECK_PASSED : CHECK_FAILED);
        model.setLastCheckMessage(truncate(message, REASON_MAX));
        model.setLastCheckEdgeId(edgeId);
        model.setLastCheckAt(OffsetDateTime.now());
    }

    /** BR-AIM-07: task phải là detect, class_names phải có person. Trả danh sách câu lỗi (rỗng = đạt). */
    public static List<String> ruleViolations(String task, List<String> classNames) {
        List<String> problems = new ArrayList<>();
        if (task == null || task.isBlank()) {
            problems.add("Edge không báo task của model");
        } else if (!REQUIRED_TASK.equalsIgnoreCase(task.trim())) {
            problems.add("Model có task \"" + task.trim() + "\", chỉ nhận model phát hiện đối tượng (" + REQUIRED_TASK + ")");
        }
        if (classNames == null || classNames.isEmpty()) {
            problems.add("Edge không báo danh sách lớp (class_names) của model");
        } else if (!classNames.contains(REQUIRED_CLASS)) {
            problems.add("Model không có lớp \"" + REQUIRED_CLASS + "\"");
        }
        return problems;
    }

    private void onConverted(AiModel source, String correlationId, boolean success, String errorCode, String errorMessage,
                             Map<String, Object> data, String edgeId, AiModelAuditSnapshot before) {
        if (!success) {
            rejectSource(source, "Edge " + edgeId + " không chuyển được .pt sang .onnx: " + errorText(errorCode, errorMessage),
                    edgeId, before);
            return;
        }
        String objectKey = convertedObjectKey(source.getId(), correlationId);
        if (!objectKey.equals(data.get("object_key"))) {
            rejectSource(source, "Edge báo vị trí file .onnx không hợp lệ: " + data.get("object_key"), edgeId, before);
            return;
        }
        String sha = text(data.get("sha256"));
        sha = sha != null ? sha.toLowerCase(Locale.ROOT) : null;
        Long reportedSize = longOf(data.get("size_bytes"));
        if (sha == null || !SHA256_HEX.matcher(sha).matches()) {
            rejectSource(source, "Edge báo sha256 của file .onnx không hợp lệ", edgeId, before);
            return;
        }
        Optional<Long> storedSize;
        try {
            storedSize = storage.sizeOf(objectKey);
        } catch (Exception e) {
            rejectSource(source, "Không kiểm tra được file .onnx trên kho lưu trữ: " + e.getMessage(), edgeId, before);
            return;
        }
        if (storedSize.isEmpty()) {
            rejectSource(source, "Không thấy file .onnx edge đã tải lên (" + objectKey + ")", edgeId, before);
            return;
        }
        long size = storedSize.get();
        int maxMb = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_MAX_UPLOAD_MB);
        if (size > maxMb * 1024L * 1024L) {
            rejectSource(source, "File .onnx sau chuyển đổi vượt quá dung lượng tối đa " + maxMb + " MB", edgeId, before);
            afterCommit(() -> storage.removeQuietly(objectKey));
            return;
        }
        if (reportedSize != null && reportedSize != size) {
            rejectSource(source, "Kích thước file .onnx trên kho lưu trữ (" + size + " byte) khác edge báo ("
                    + reportedSize + " byte)", edgeId, before);
            storage.removeQuietly(objectKey);
            return;
        }
        Optional<AiModel> duplicate = modelRepository.findFirstBySha256AndStatusNot(sha, AiModelStatus.RETIRED.name());
        if (duplicate.isPresent()) {
            rejectSource(source, "Bản .onnx sau chuyển đổi trùng model " + duplicate.get().getName() + " ("
                    + duplicate.get().getId() + ")", edgeId, before);
            afterCommit(() -> storage.removeQuietly(objectKey));
            return;
        }

        AiModel converted = modelRepository.saveAndFlush(AiModel.builder()
                .name(source.getName())
                .format(FORMAT_ONNX)
                .sha256(sha)
                .fileObjectKey(objectKey)
                .sizeBytes(size)
                .classNames(new ArrayList<>())
                .status(AiModelStatus.UPLOADED.name())
                .note(source.getNote())
                .uploadedBy(source.getUploadedBy())
                .sourceModelId(source.getId())
                .build());
        source.setStatus(AiModelStatus.CONVERTED.name());
        source.setRejectReason(null);
        recordCheck(source, true, "Đã chuyển sang .onnx (sha256 " + sha + ", model " + converted.getId() + ")", edgeId);
        modelRepository.save(source);
        Dispatch dispatch = prepareDispatch(converted, edgeId, false);
        auditService.record(AuditTargetType.AI_MODEL, AuditAction.UPLOAD, converted.getId().toString(), null, null,
                null, snapshot(converted, dispatch.edgeId()), "Chuyển từ model .pt " + source.getId() + " bởi edge " + edgeId,
                AuditActor.system(AUDIT_SOURCE_EDGE));
        log.info("[AI MODEL] Edge {} chuyển model [{}] ({}) sang .onnx {} -> model {}, kiểm tra: {}", edgeId, source.getName(),
                source.getId(), sha, converted.getId(), dispatch.sent() ? "đã gửi " + dispatch.edgeId() : "chưa gửi");
    }

    private void rejectSource(AiModel source, String reason, String edgeId, AiModelAuditSnapshot before) {
        source.setStatus(AiModelStatus.REJECTED.name());
        source.setRejectReason(truncate(reason, REASON_MAX));
        recordCheck(source, false, reason, edgeId);
        modelRepository.save(source);
        auditService.record(AuditTargetType.AI_MODEL, AuditAction.REJECT, source.getId().toString(), null, null,
                before, snapshot(source, edgeId), source.getRejectReason(), AuditActor.system(AUDIT_SOURCE_EDGE));
        log.warn("[AI MODEL] Model [{}] ({}) REJECTED: {}", source.getName(), source.getId(), source.getRejectReason());
    }

    // ------------------------------------------------------------------ quá hạn

    @Scheduled(cron = "${icss.scheduler.ai-model-rpc-timeout-cron:*/30 * * * * *}")
    public void scheduledTimeoutCheck() {
        try {
            expireTimedOut(OffsetDateTime.now());
        } catch (Exception e) {
            log.warn("[AI MODEL] Lỗi job quá hạn chuyển đổi / kiểm tra: {}", e.getMessage());
        }
    }

    /**
     * Lệnh CONVERT / VALIDATE gửi quá AI_MODEL_CONVERT_TIMEOUT_SECONDS (đọc mỗi lượt) chưa có kết quả -> REJECTED
     * "Edge không phản hồi" (kiểm lại model version ACTIVE đang dùng: giữ status, chỉ last_check FAILED). Mỗi model một
     * transaction; reply tới cùng lúc thì bên giành được claimRpcResult ghi kết quả.
     */
    public int expireTimedOut(OffsetDateTime now) {
        int timeout = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);
        List<AiModel> overdue = modelRepository.findByRpcCorrelationIdIsNotNullAndRpcSentAtBefore(now.minusSeconds(timeout));
        int rejected = 0;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        for (AiModel stale : overdue) {
            Boolean done = tx.execute(status -> {
                if (modelRepository.claimRpcResult(stale.getId(), stale.getRpcCorrelationId(), stale.getStatus()) != 1) {
                    return false;
                }
                AiModel model = modelRepository.findById(stale.getId()).orElseThrow();
                AiModelAuditSnapshot before = snapshot(model, stale.getRpcEdgeId());
                boolean keepStatus = !PENDING_STATUSES.contains(stale.getStatus())
                        || (AiModelStatus.VALIDATING.is(stale.getStatus()) && usedByActiveVersion(model.getId()));
                String reason = "Edge " + stale.getRpcEdgeId() + " không phản hồi sau " + timeout + " s ("
                        + (AiModelStatus.CONVERTING.is(stale.getStatus()) ? "chuyển .pt sang .onnx" : "kiểm tra model")
                        + "); bấm kiểm tra lại khi thiết bị biên trực tuyến";
                recordCheck(model, false, reason, stale.getRpcEdgeId());
                if (keepStatus) {
                    keepUsableStatus(model);
                } else {
                    model.setStatus(AiModelStatus.REJECTED.name());
                    model.setRejectReason(reason);
                }
                clearRpc(model);
                modelRepository.save(model);
                auditService.record(AuditTargetType.AI_MODEL, AuditAction.REJECT, model.getId().toString(), null, null,
                        before, snapshot(model, stale.getRpcEdgeId()),
                        keepStatus ? "Kiểm lại model version ACTIVE đang dùng (giữ trạng thái " + model.getStatus() + "): "
                                + reason : reason,
                        AuditActor.system(AUDIT_SOURCE_TIMEOUT));
                log.warn("[AI MODEL] Model [{}] ({}) {}: {}", model.getName(), model.getId(),
                        keepStatus ? "kiểm lại FAILED, giữ " + model.getStatus() : "REJECTED", reason);
                return true;
            });
            if (Boolean.TRUE.equals(done)) {
                rejected++;
            }
        }
        return rejected;
    }

    // ------------------------------------------------------------------ API nội bộ (edge)

    /** Link ký tạm 5 phút tải file model (edge chạy model của version ACTIVE, hoặc kiểm tra / chuyển đổi). */
    @Transactional(readOnly = true)
    public AiModelDownloadUrlResponse downloadUrl(UUID id) {
        AiModel model = find(id);
        if (AiModelStatus.RETIRED.is(model.getStatus()) || model.getFileObjectKey() == null) {
            throw new AiProfileException(HttpStatus.NOT_FOUND, AiProfileException.MODEL_NO_FILE,
                    AiModelStatus.BUILT_IN.is(model.getStatus())
                            ? "Model dựng sẵn " + model.getName() + " không có file trên kho lưu trữ, edge dùng file có sẵn"
                            : "Model " + model.getName() + " không còn file trên kho lưu trữ");
        }
        try {
            return new AiModelDownloadUrlResponse(model.getId(), model.getFileObjectKey(), model.getSha256(), model.getFormat(),
                    storage.presignedGetUrl(model.getFileObjectKey(), DOWNLOAD_URL_TTL_SECONDS), DOWNLOAD_URL_TTL_SECONDS);
        } catch (Exception e) {
            log.error("[AI MODEL] Không ký được link tải model {}: {}", id, e.getMessage());
            throw storageError();
        }
    }

    /**
     * Link ký tạm PUT để edge tải bản .onnx đã chuyển đổi lên (khoá converted/&lt;id&gt;/&lt;correlation&gt;.onnx). Chỉ khi model
     * đang CONVERTING với đúng correlation_id; hạn = AI_MODEL_CONVERT_TIMEOUT_SECONDS.
     */
    @Transactional(readOnly = true)
    public AiModelDownloadUrlResponse convertedUploadUrl(UUID id, String correlationId) {
        AiModel model = find(id);
        if (!AiModelStatus.CONVERTING.is(model.getStatus()) || model.getRpcCorrelationId() == null
                || !model.getRpcCorrelationId().equals(correlationId)) {
            throw rpcMismatch(model);
        }
        int ttl = systemConfigService.getIntWithinBounds(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS);
        String key = convertedObjectKey(id, correlationId);
        try {
            return new AiModelDownloadUrlResponse(id, key, null, FORMAT_ONNX, storage.presignedPutUrl(key, ttl), ttl);
        } catch (Exception e) {
            log.error("[AI MODEL] Không ký được link tải lên bản .onnx của model {}: {}", id, e.getMessage());
            throw storageError();
        }
    }

    // ------------------------------------------------------------------ tiện ích

    private AiModel find(UUID id) {
        return modelRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy model AI " + id));
    }

    private Map<UUID, Long> versionCounts() {
        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : versionRepository.countVersionsByModel()) {
            counts.put((UUID) row[0], ((Number) row[1]).longValue());
        }
        return counts;
    }

    private boolean usedByActiveVersion(UUID modelId) {
        return modelId.equals(activeModelId());
    }

    /** Model version ACTIVE đang dùng mà đang VALIDATING (rollback tới trong lúc chờ edge) -> VALIDATED; khác giữ nguyên. */
    private static void keepUsableStatus(AiModel model) {
        if (AiModelStatus.VALIDATING.is(model.getStatus())) {
            model.setStatus(AiModelStatus.VALIDATED.name());
        }
    }

    private UUID activeModelId() {
        return versionRepository.findFirstByStatus(AiProfileVersionStatus.ACTIVE)
                .map(AiProfileVersion::getModel).map(AiModel::getId).orElse(null);
    }

    static AiModelDetailResponse toDetail(AiModel m, long versionCount, boolean active, UUID convertedModelId, User uploader) {
        return new AiModelDetailResponse(m.getId(), m.getName(), m.getFormat(), m.getSha256(), m.getSizeBytes(), m.getStatus(),
                m.getTask(), m.getClassNames(), m.getImgsz(), m.getInferMs(), m.getUltralyticsVersion(), m.getRejectReason(),
                m.getNote(), m.getSourceModelId(), convertedModelId, m.getValidatedByEdgeId(),
                m.getRpcCorrelationId() != null, m.getRpcEdgeId(), m.getRpcSentAt(), m.getLastCheckStatus(),
                m.getLastCheckMessage(), m.getLastCheckEdgeId(), m.getLastCheckAt(), versionCount, active,
                uploader != null ? uploader.getUserCode() : null, uploader != null ? uploader.getFullName() : null,
                m.getCreatedAt(), m.getUpdatedAt());
    }

    private static AiModelAuditSnapshot snapshot(AiModel m, String edgeId) {
        return new AiModelAuditSnapshot(m.getId(), m.getName(), m.getFormat(), m.getSha256(), m.getSizeBytes(), m.getStatus(),
                m.getTask(), m.getClassNames() != null ? List.copyOf(m.getClassNames()) : null, m.getImgsz(), m.getInferMs(),
                m.getUltralyticsVersion(), m.getRejectReason(), m.getSourceModelId(), edgeId, m.getLastCheckStatus(),
                m.getLastCheckMessage());
    }

    private static void clearRpc(AiModel m) {
        m.setRpcCorrelationId(null);
        m.setRpcEdgeId(null);
        m.setRpcSentAt(null);
    }

    private static AiProfileException fieldError(String field, String message) {
        return new AiProfileException(HttpStatus.BAD_REQUEST, AiProfileException.VALIDATION_ERROR, message, Map.of(field, message));
    }

    private static AiProfileException duplicate(AiModel existing) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("existingModelId", existing.getId().toString());
        data.put("existingModelName", existing.getName());
        return new AiProfileException(HttpStatus.CONFLICT, AiProfileException.MODEL_DUPLICATE,
                "File model này đã được tải lên: " + existing.getName() + " (" + existing.getStatus() + ")", data);
    }

    private static AiProfileException noEdgeOnline() {
        return new AiProfileException(HttpStatus.SERVICE_UNAVAILABLE, AiProfileException.MODEL_NO_EDGE_ONLINE,
                "Chưa có thiết bị biên trực tuyến để chuyển đổi / kiểm tra model. Vui lòng thử lại khi có thiết bị biên trực tuyến.");
    }

    private static AiProfileException storageError() {
        return new AiProfileException(HttpStatus.SERVICE_UNAVAILABLE, AiProfileException.MODEL_STORAGE_ERROR,
                "Kho lưu trữ model tạm thời không truy cập được, vui lòng thử lại");
    }

    private static AiProfileException rpcMismatch(AiModel model) {
        return new AiProfileException(HttpStatus.CONFLICT, AiProfileException.MODEL_RPC_MISMATCH,
                "Model " + model.getId() + " không chờ kết quả chuyển đổi với correlation_id này (trạng thái "
                        + model.getStatus() + ")");
    }

    static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        String f = filename.trim();
        int dot = f.lastIndexOf('.');
        return dot >= 0 ? f.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String baseNameOf(String filename) {
        if (filename == null || filename.isBlank()) {
            return "model";
        }
        String f = filename.trim();
        int slash = Math.max(f.lastIndexOf('/'), f.lastIndexOf('\\'));
        if (slash >= 0) {
            f = f.substring(slash + 1);
        }
        int dot = f.lastIndexOf('.');
        String base = dot > 0 ? f.substring(0, dot) : f;
        return truncate(base.isBlank() ? "model" : base, NAME_MAX);
    }

    static String sha256Of(MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            throw fieldError("file", "Không đọc được file model đã tải lên");
        }
    }

    /** class_names: danh sách chuỗi, hoặc map {chỉ số: tên} như model.names của Ultralytics (sắp theo chỉ số). */
    static List<String> classNamesOf(Object raw) {
        if (raw instanceof Collection<?> c) {
            List<String> out = new ArrayList<>();
            for (Object o : c) {
                if (o != null && !o.toString().isBlank()) {
                    out.add(o.toString().trim());
                }
            }
            return out;
        }
        if (raw instanceof Map<?, ?> m) {
            Map<Integer, String> sorted = new TreeMap<>();
            int fallback = Integer.MAX_VALUE / 2;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() == null || e.getValue().toString().isBlank()) {
                    continue;
                }
                Integer index;
                try {
                    index = Integer.parseInt(String.valueOf(e.getKey()).trim());
                } catch (NumberFormatException ex) {
                    index = fallback++;
                }
                sorted.put(index, e.getValue().toString().trim());
            }
            return new ArrayList<>(sorted.values());
        }
        return null;
    }

    /** imgsz: số nguyên dương, hoặc mảng [w, h] hai số nguyên dương bằng nhau (ảnh vuông). Khác -> null. */
    static Integer imgszOf(Object raw) {
        if (raw instanceof Collection<?> c) {
            if (c.size() != 2) {
                return null;
            }
            List<Integer> sides = new ArrayList<>();
            for (Object o : c) {
                sides.add(positiveInt(o));
            }
            Integer w = sides.get(0);
            Integer h = sides.get(1);
            return w != null && w.equals(h) ? w : null;
        }
        return positiveInt(raw);
    }

    /** Câu lỗi khi imgszOf trả null. */
    static String imgszProblem(Object raw) {
        if (raw == null) {
            return "Edge không báo kích thước ảnh đầu vào (imgsz)";
        }
        if (raw instanceof Collection<?> c && c.size() == 2) {
            List<Integer> sides = new ArrayList<>();
            for (Object o : c) {
                sides.add(positiveInt(o));
            }
            if (sides.get(0) != null && sides.get(1) != null) {
                return "imgsz " + sides + " không vuông; chỉ nhận ảnh đầu vào vuông (w = h)";
            }
        }
        return "imgsz edge báo không hợp lệ: " + raw + " (cần số nguyên dương hoặc [w, h] với w = h)";
    }

    private static Integer positiveInt(Object raw) {
        Double d = doubleOf(raw);
        if (d == null || d <= 0 || d != Math.floor(d) || d > Integer.MAX_VALUE) {
            return null;
        }
        return d.intValue();
    }

    private static Double nonNegativeDouble(Object raw) {
        Double d = doubleOf(raw);
        return d != null && d >= 0 && !d.isInfinite() ? d : null;
    }

    private static Double doubleOf(Object raw) {
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static Long longOf(Object raw) {
        Double d = doubleOf(raw);
        return d != null && d >= 0 && d == Math.floor(d) ? d.longValue() : null;
    }

    private static String text(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String errorText(String code, String message) {
        String m = message != null && !message.isBlank() ? message.trim() : "không rõ lỗi";
        return code != null && !code.isBlank() ? m + " (" + code + ")" : m;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.warn("[AI MODEL] Lỗi tác vụ sau commit: {}", e.getMessage());
                    }
                }
            });
        } else {
            task.run();
        }
    }
}
