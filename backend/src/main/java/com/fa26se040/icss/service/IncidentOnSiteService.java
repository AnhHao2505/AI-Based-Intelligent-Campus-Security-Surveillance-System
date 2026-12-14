package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.accesscontrol.snapshot.IncidentOnSiteAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentOnSiteResponse;
import com.fa26se040.icss.dto.incident.IncidentRelatedEventResponse;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.IncidentRelatedEvent;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.exception.IncidentOnSiteException;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.repository.CameraAccessLogRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.IncidentRelatedEventRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * G2: xác minh tại chỗ cho sự cố vật thể chuyển động bất thường và động vật xâm nhập.
 * Sự cố người giữ nguyên luồng cũ. Không chặn theo cấp khu ở bước sinh cảnh báo (cài đặt
 * phát hiện theo camera quyết định); khu PUBLIC / CONFIDENTIAL xử lý từ xa, khu HIGHLY_CONFIDENTIAL bắt buộc bảo vệ đến
 * tận nơi trước khi kết luận.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IncidentOnSiteService {

    static final List<String> G2_EVENT_TYPES = List.of("SUSPICIOUS_MOVING_OBJECT", "ANIMAL_INTRUSION");
    static final String UPDATES_TOPIC = "/topic/incidents/updates";

    private final SecurityIncidentRepository incidentRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final CameraRepository cameraRepository;
    private final CameraAccessLogRepository cameraAccessLogRepository;
    private final SystemConfigService systemConfigService;
    private final MinioStorageService minioStorageService;
    private final AuditService auditService;
    private final PlatformTransactionManager transactionManager;
    private final IncidentRelatedEventRepository relatedEventRepository;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.onsite-image-max-mb:10}")
    private int onsiteImageMaxMb = TechnicalDefaults.ONSITE_IMAGE_MAX_MB;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.onsite-crosscheck-seconds:60}")
    private int onsiteCrosscheckSeconds = TechnicalDefaults.ONSITE_CROSSCHECK_SECONDS;

    /** Sự cố đi theo luồng G2. */
    public static boolean isG2(String eventType) {
        return eventType != null && G2_EVENT_TYPES.contains(eventType);
    }

    /** Lúc tạo sự cố: chỉ sự cố G2 ở khu HIGHLY_CONFIDENTIAL phải ghi nhận đến nơi trước khi đóng. */
    public static boolean requiresOnSite(String eventType, AreaLevel areaLevel) {
        return isG2(eventType) && areaLevel == AreaLevel.HIGHLY_CONFIDENTIAL;
    }

    /**
     * Kiểm tra G2 lúc đóng sự cố, sau các kiểm cũ (người giữ, outcome / category):
     * requires_on_site mà chưa có on_site_at -> 409 INCIDENT_ONSITE_REQUIRED; bác bỏ dạng FALSE_ALARM sự cố G2 thiếu
     * falseAlarmReason -> 400 VALIDATION_ERROR { falseAlarmReason }.
     */
    public static void ensureResolvable(SecurityIncident incident, IncidentResolveRequest request) {
        if (incident.isRequiresOnSite() && incident.getOnSiteAt() == null) {
            throw new IncidentOnSiteException(HttpStatus.CONFLICT, IncidentOnSiteException.ONSITE_REQUIRED,
                    "Sự cố ở khu Bảo mật cao: bảo vệ phải đến tận nơi (camera nhận ra hoặc xác nhận kèm ảnh) trước khi kết luận");
        }
        if (isG2(incident.getEventType()) && request.getResolutionCategory() == IncidentResolutionCategory.FALSE_ALARM
                && request.getFalseAlarmReason() == null) {
            throw IncidentOnSiteException.validation("falseAlarmReason",
                    "Chọn lý do báo động giả (động vật, vật treo, ánh sáng hoặc khác)");
        }
    }

    /** falseAlarmReason chỉ lưu khi bác bỏ dạng FALSE_ALARM sự cố G2; trường hợp khác bỏ qua. */
    public static void applyFalseAlarmReason(SecurityIncident incident, IncidentResolveRequest request) {
        boolean applies = isG2(incident.getEventType())
                && request.getResolutionCategory() == IncidentResolutionCategory.FALSE_ALARM;
        incident.setFalseAlarmReason(applies ? request.getFalseAlarmReason() : null);
    }

    // ------------------------------------------------------------------ đến nơi qua camera

    /**
     * Hook sau khi AccessDecisionService cho bảo vệ vào khu với nguồn INCIDENT_RESPONSE: sự cố G2 bảo vệ này đang giữ ở
     * khu, chưa có on_site_at -> ghi on_site_at, on_site_method = CAMERA, đẩy realtime sau commit.
     * Transaction riêng: lỗi ở đây không ảnh hưởng quyết định vào khu. Trả số sự cố vừa ghi nhận.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int recordCameraArrival(UUID guardId, UUID areaId, String cameraCode, OffsetDateTime at) {
        if (guardId == null || areaId == null) {
            return 0;
        }
        List<SecurityIncident> pending = incidentRepository.findOnSitePendingByGuardInArea(guardId, areaId, G2_EVENT_TYPES);
        if (pending.isEmpty()) {
            return 0;
        }
        User guard = userRepository.findById(guardId).orElse(null);
        if (guard == null) {
            return 0;
        }
        OffsetDateTime arrivedAt = at != null ? at : OffsetDateTime.now();
        int recorded = 0;
        for (SecurityIncident incident : pending) {
            IncidentOnSiteAuditSnapshot before = IncidentOnSiteAuditSnapshot.from(incident);
            if (incidentRepository.markOnSite(incident.getId(), guardId, arrivedAt, OnSiteMethod.CAMERA.name(),
                    null, null) == 1) {
                recorded++;
                SecurityIncident marked = incidentRepository.findById(incident.getId()).orElse(incident);
                auditService.record(AuditTargetType.SECURITY_INCIDENT, AuditAction.ON_SITE_ARRIVED_CAMERA,
                        incident.getId().toString(), marked.getArea(), guard, before,
                        IncidentOnSiteAuditSnapshot.from(marked),
                        "Camera " + cameraCode + " ghi nhận bảo vệ " + guard.getUserCode() + " đến nơi",
                        AuditActor.system(CAMERA_ARRIVAL_SOURCE));
                pushOnSiteUpdate(incident, guard, arrivedAt, OnSiteMethod.CAMERA, null);
                log.info("[G2] Sự cố [{}]: camera [{}] ghi nhận bảo vệ [{}] đã đến nơi", incident.getId(), cameraCode,
                        guard.getUserCode());
            }
        }
        return recorded;
    }

    // ------------------------------------------------------------------ xác nhận thủ công kèm ảnh

    /**
     * POST /api/incidents/{id}/on-site: bảo vệ đang giữ sự cố G2 xác nhận đã đến nơi khi camera không nhận ra.
     * Ảnh lưu trong bucket bằng chứng, chỉ lưu object key, không trả link.
     * Đối chiếu ngay phần cửa sổ đã qua; chưa thấy người và cửa sổ chưa hết thì để on_site_crosscheck NULL, job
     * {@link #completeDueCrosschecks} (đọc DB) tính lại khi hết cửa sổ, nên khởi động lại backend không làm mất kết quả.
     */
    @Transactional
    public IncidentOnSiteResponse confirmManually(UUID incidentId, MultipartFile image, String rawReason,
                                                  String guardEmail) {
        SecurityIncident incident = incidentRepository.findById(incidentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sự cố an ninh"));
        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new AccessDeniedException("Không tìm thấy tài khoản bảo vệ"));
        if (incident.getStatus() != IncidentStatus.CLAIMED || incident.getClaimedBy() == null
                || !guard.getId().equals(incident.getClaimedBy().getId())) {
            throw new AccessDeniedException("Chỉ bảo vệ đang giữ sự cố mới xác nhận đến nơi được");
        }
        if (!isG2(incident.getEventType())) {
            throw new IncidentOnSiteException(HttpStatus.BAD_REQUEST, IncidentOnSiteException.ONSITE_NOT_APPLICABLE,
                    "Chỉ sự cố vật thể chuyển động bất thường hoặc động vật xâm nhập mới xác nhận đến nơi");
        }
        if (incident.getOnSiteAt() != null) {
            throw alreadyRecorded();
        }
        byte[] bytes = readJpeg(image, onsiteImageMaxMb);
        OnSiteManualReason reason = parseReason(rawReason);
        IncidentOnSiteAuditSnapshot before = IncidentOnSiteAuditSnapshot.from(incident);

        String imageKey = storeImage(bytes, incidentId);
        OffsetDateTime now = OffsetDateTime.now();
        if (incidentRepository.markOnSite(incidentId, guard.getId(), now, OnSiteMethod.MANUAL.name(),
                reason.name(), imageKey) != 1) {
            throw alreadyRecorded();
        }

        SecurityIncident marked = incidentRepository.findById(incidentId).orElseThrow();
        OnSiteCrosscheck crosscheck = evaluateCrosscheck(marked, now, now);
        if (crosscheck != null) {
            incidentRepository.setOnSiteCrosscheck(incidentId, crosscheck.name());
        }
        SecurityIncident saved = incidentRepository.findById(incidentId).orElseThrow();

        auditService.record(AuditTargetType.SECURITY_INCIDENT, AuditAction.CONFIRM_ON_SITE, incidentId.toString(),
                saved.getArea(), null, before, IncidentOnSiteAuditSnapshot.from(saved),
                "Xác nhận đến nơi thủ công (" + reason.name() + ")", AuditActor.user(guard));
        pushOnSiteUpdate(saved, guard, now, OnSiteMethod.MANUAL, crosscheck != null ? crosscheck.name() : null);
        log.info("[G2] Sự cố [{}]: bảo vệ [{}] xác nhận đến nơi thủ công, đối chiếu {}", incidentId, guard.getUserCode(),
                crosscheck != null ? crosscheck : "chờ hết cửa sổ");
        return new IncidentOnSiteResponse(incidentId, saved.getOnSiteAt(), saved.getOnSiteMethod(),
                saved.getOnSiteManualReason(), saved.getOnSiteManualImageKey(), saved.getOnSiteCrosscheck(), true);
    }

    /**
     * Đối chiếu: trong ±ONSITE_CROSSCHECK_SECONDS quanh {@code at}, camera của khu có ghi nhận người không. Nguồn: nhật ký
     * ra vào camera_access_logs (mỗi lượt camera thấy người vào vùng ROI, đã nhận ra hoặc người lạ). Không camera nào
     * của khu đang ONLINE -> CAMERA_OFFLINE. Có lượt ghi nhận -> PERSON_SEEN. Chưa có mà cửa sổ chưa hết -> null.
     */
    OnSiteCrosscheck evaluateCrosscheck(SecurityIncident incident, OffsetDateTime at, OffsetDateTime now) {
        List<Camera> areaCameras = incident.getArea() != null
                ? cameraRepository.findByAreaIdAndDeletedAtIsNull(incident.getArea().getId())
                : cameraRepository.findByCameraCodeAndDeletedAtIsNull(incident.getCameraCode()).map(List::of).orElse(List.of());
        List<Camera> inService = areaCameras.stream().filter(c -> c.getStatus() != CameraStatus.DECOMMISSIONED).toList();
        if (inService.stream().noneMatch(c -> c.getOperationalStatus() == OperationalStatus.ONLINE)) {
            return OnSiteCrosscheck.CAMERA_OFFLINE;
        }
        int seconds = onsiteCrosscheckSeconds;
        OffsetDateTime end = at.plusSeconds(seconds);
        long seen = cameraAccessLogRepository.countByCameraCodeInAndLoggedAtBetween(
                inService.stream().map(Camera::getCameraCode).toList(), at.minusSeconds(seconds), end);
        if (seen > 0) {
            return OnSiteCrosscheck.PERSON_SEEN;
        }
        return now.isBefore(end) ? null : OnSiteCrosscheck.NO_PERSON;
    }

    /** Đối chiếu lại khi hết cửa sổ (job completeDueCrosschecks). Đã có kết quả thì trả kết quả cũ. */
    @Transactional
    public OnSiteCrosscheck completeCrosscheck(UUID incidentId, OffsetDateTime now) {
        SecurityIncident incident = incidentRepository.findById(incidentId).orElse(null);
        if (incident == null || incident.getOnSiteAt() == null) {
            return null;
        }
        if (incident.getOnSiteCrosscheck() != null) {
            return incident.getOnSiteCrosscheck();
        }
        OnSiteCrosscheck crosscheck = evaluateCrosscheck(incident, incident.getOnSiteAt(), now);
        if (crosscheck == null || incidentRepository.setOnSiteCrosscheck(incidentId, crosscheck.name()) != 1) {
            return crosscheck;
        }
        SecurityIncident saved = incidentRepository.findById(incidentId).orElseThrow();
        if (saved.getOnSiteBy() != null && saved.getOnSiteMethod() != null) {
            pushOnSiteUpdate(saved, saved.getOnSiteBy(), saved.getOnSiteAt(), saved.getOnSiteMethod(), crosscheck.name());
        }
        return crosscheck;
    }

    /** Số xác nhận tối đa mỗi lượt job đối chiếu (tham số vận hành, phần còn lại để lượt sau). */
    static final int CROSSCHECK_BATCH_SIZE = 200;

    /**
     * Job đối chiếu (đọc DB, thay hẹn giờ trong bộ nhớ): xác nhận thủ công có on_site_crosscheck NULL mà cửa sổ
     * ±ONSITE_CROSSCHECK_SECONDS đã qua (on_site_at + S <= now) -> tính lại và ghi một lần. Mỗi sự cố một transaction
     * riêng: một sự cố lỗi không chặn các sự cố khác. Trả số sự cố vừa có kết quả.
     */
    public int completeDueCrosschecks(OffsetDateTime now) {
        OffsetDateTime effectiveNow = now != null ? now : OffsetDateTime.now();
        int seconds = onsiteCrosscheckSeconds;
        List<UUID> due = incidentRepository.findManualOnSiteCrosscheckDue(effectiveNow.minusSeconds(seconds),
                CROSSCHECK_BATCH_SIZE);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        int completed = 0;
        for (UUID incidentId : due) {
            try {
                OnSiteCrosscheck result = tx.execute(status -> completeCrosscheck(incidentId, effectiveNow));
                if (result != null) {
                    completed++;
                }
            } catch (Exception e) {
                log.warn("[G2] Đối chiếu đến nơi của sự cố [{}] lỗi: {}", incidentId, e.getMessage());
            }
        }
        return completed;
    }

    /** reason bắt buộc, một trong BACKLIGHT / FACE_COVERED / TOO_FAR / OTHER; thiếu hoặc sai -> VALIDATION_ERROR { reason }. */
    static OnSiteManualReason parseReason(String rawReason) {
        if (rawReason == null || rawReason.isBlank()) {
            throw IncidentOnSiteException.validation("reason", "Cần chọn lý do camera không nhận ra");
        }
        try {
            return OnSiteManualReason.valueOf(rawReason.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw IncidentOnSiteException.validation("reason",
                    "Lý do không hợp lệ (BACKLIGHT, FACE_COVERED, TOO_FAR, OTHER)");
        }
    }

    static byte[] readJpeg(MultipartFile image, int maxMb) {
        if (image == null || image.isEmpty()) {
            throw IncidentOnSiteException.validation("image", "Cần chụp ảnh tại nơi xảy ra sự cố");
        }
        if (image.getSize() > maxMb * 1024L * 1024L) {
            throw IncidentOnSiteException.validation("image", "Ảnh không được vượt quá " + maxMb + " MB");
        }
        byte[] bytes;
        try {
            bytes = image.getBytes();
        } catch (IOException e) {
            throw IncidentOnSiteException.validation("image", "Không đọc được ảnh tải lên");
        }
        boolean jpeg = bytes.length >= 5
                && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF
                && bytes[bytes.length - 2] == (byte) 0xFF && bytes[bytes.length - 1] == (byte) 0xD9;
        if (!jpeg) {
            throw IncidentOnSiteException.validation("image", "Ảnh phải là JPEG");
        }
        return bytes;
    }

    private String storeImage(byte[] bytes, UUID incidentId) {
        String bucket = minioStorageService.getEvidenceBucket();
        String key = "onsite/" + incidentId + "/" + UUID.randomUUID() + ".jpg";
        // Dọn object của lượt này cả khi lỗi phát sinh sau khi đã ghi thông tin đến nơi.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    minioStorageService.removeObjectSafely(bucket, key);
                }
            }
        });
        try {
            minioStorageService.uploadStagingObject(bucket, key, bytes, "image/jpeg");
        } catch (RuntimeException e) {
            throw new IncidentOnSiteException(HttpStatus.SERVICE_UNAVAILABLE, IncidentOnSiteException.ONSITE_STORAGE_ERROR,
                    "Không lưu được ảnh xác nhận, vui lòng thử lại");
        }
        return key;
    }

    private static IncidentOnSiteException alreadyRecorded() {
        return new IncidentOnSiteException(HttpStatus.CONFLICT, IncidentOnSiteException.ONSITE_ALREADY_RECORDED,
                "Sự cố đã được ghi nhận bảo vệ đến nơi");
    }

    // ------------------------------------------------------------------ E3: người lạ khi bảo vệ đang kiểm tra

    /** actor_source của bản ghi audit ON_SITE_ARRIVED_CAMERA. */
    static final String CAMERA_ARRIVAL_SOURCE = "G2_CAMERA_ARRIVAL";

    public static final String POSSIBLE_GUARD_NOTE = "Có thể là bảo vệ đang kiểm tra";

    /**
     * E3: sự cố G2 đang CLAIMED ở khu mà {@code detectedAt} còn trong thời hạn quyền INCIDENT_RESPONSE của người giữ
     * (claimedAt <= detectedAt < claimedAt + GUARD_INCIDENT_ACCESS_MINUTES, cùng cách tính với AccessDecisionService).
     */
    @Transactional(readOnly = true)
    public Optional<SecurityIncident> findInspectingG2(UUID areaId, OffsetDateTime detectedAt) {
        if (areaId == null || detectedAt == null) {
            return Optional.empty();
        }
        int minutes = systemConfigService.getInt(ConfigKey.GUARD_INCIDENT_ACCESS_MINUTES);
        return incidentRepository.findClaimedInAreaByEventTypes(areaId, G2_EVENT_TYPES).stream()
                .filter(i -> !detectedAt.isBefore(i.getClaimedAt()) && detectedAt.isBefore(i.getClaimedAt().plusMinutes(minutes)))
                .findFirst();
    }

    boolean hasRelatedEvent(String eventId) {
        return relatedEventRepository.existsByEventId(eventId.trim());
    }

    String evidenceSnapshotKey(String imageUrl) {
        return MinioStorageService.extractBucketObjectKey(imageUrl, minioStorageService.getEvidenceBucket());
    }

    /**
     * E3: ghi sự kiện gắn vào sự cố, idempotent theo event_id (ON CONFLICT DO NOTHING). Ảnh lưu object key trong bucket
     * bằng chứng. Trả true khi vừa ghi; false khi event_id đã có (MQTT gửi lại).
     */
    @Transactional
    public boolean recordRelatedEvent(UUID incidentId, String eventId, UUID cameraId, OffsetDateTime occurredAt,
                                      String snapshotKey, String eventType) {
        String cleanEventId = eventId != null && !eventId.isBlank() ? eventId.trim() : null;
        return relatedEventRepository.insertIgnoringDuplicateEventId(incidentId, cleanEventId, cameraId, occurredAt,
                snapshotKey, eventType) == 1;
    }

    /** Danh sách sự kiện gắn vào sự cố cho DTO chi tiết, cũ trước. */
    @Transactional(readOnly = true)
    public List<IncidentRelatedEventResponse> relatedEvents(UUID incidentId) {
        List<IncidentRelatedEvent> events = relatedEventRepository.findByIncidentIdOrderByOccurredAtAsc(incidentId);
        Set<UUID> cameraIds = events.stream()
                .map(IncidentRelatedEvent::getCameraId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> cameraCodes = new HashMap<>();
        if (!cameraIds.isEmpty()) {
            cameraRepository.findAllById(cameraIds).forEach(camera -> cameraCodes.put(camera.getId(), camera.getCameraCode()));
        }
        return events.stream()
                .map(e -> new IncidentRelatedEventResponse(e.getId(), e.getEventId(), e.getEventType(), e.getCameraId(),
                        e.getOccurredAt(), e.getSnapshotKey(), cameraCodes.get(e.getCameraId())))
                .toList();
    }

    /** Đẩy realtime như các cập nhật sự cố khác (/topic/incidents/updates), chỉ sau commit. */
    void pushOnSiteUpdate(SecurityIncident incident, User guard, OffsetDateTime at, OnSiteMethod method, String crosscheck) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("incidentId", incident.getId());
        payload.put("status", incident.getStatus() != null ? incident.getStatus().name() : null);
        payload.put("severity", incident.getSeverity() != null ? incident.getSeverity().name() : null);
        payload.put("dispatchStage", incident.getDispatchStage() != null ? incident.getDispatchStage().name() : null);
        payload.put("requiresOnSite", incident.isRequiresOnSite());
        payload.put("onSiteAt", at);
        payload.put("onSiteMethod", method.name());
        payload.put("onSiteById", guard.getId());
        payload.put("onSiteByName", guard.getFullName());
        if (crosscheck != null) {
            payload.put("onSiteCrosscheck", crosscheck);
        }
        IncidentDispatchService.runAfterCommit(() -> {
            try {
                messagingTemplate.convertAndSend(UPDATES_TOPIC, payload);
            } catch (Exception e) {
                log.error("[G2] Gửi cập nhật đến nơi của sự cố [{}] lỗi: {}", incident.getId(), e.getMessage(), e);
            }
        });
    }
}
