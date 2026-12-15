package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.SecurityIncidentAuditSnapshot;
import com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentClaimResponse;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.IncidentDispatchOffer;
import com.fa26se040.icss.entity.IncidentDispatchPolicy;
import com.fa26se040.icss.entity.IncidentEscalation;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.AccessSource;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.IncidentDispatchStage;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentSeverity;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.IncidentClaimNotAllowedException;
import com.fa26se040.icss.exception.IncidentNotOfferedException;
import com.fa26se040.icss.exception.IncidentOfferNotPendingException;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.IncidentDispatchQueryRepository;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SecurityIncidentService {

    private final SecurityIncidentRepository incidentRepository;
    private final CameraRepository cameraRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final CameraAccessLogService cameraAccessLogService;
    private final GuardShiftRepository guardShiftRepository;
    private final IncidentRecipientResolver incidentRecipientResolver;
    private final IncidentEscalationRepository incidentEscalationRepository;
    private final IncidentSeverityResolver incidentSeverityResolver;

    // V93 (K6): phân phối theo đợt. Inject qua field để KHÔNG đổi constructor: test dựng service thủ công / @InjectMocks
    // để hai field này null, khi đó ingest và claim chạy đúng luồng cũ.
    @Autowired(required = false)
    private IncidentDispatchService incidentDispatchService;

    @Autowired(required = false)
    private IncidentDispatchQueryRepository incidentDispatchQueryRepository;

    // G2 (DEF-16): /topic/guards/{id}/alerts chỉ app mobile subscribe -> chỉ bảo vệ có phiên mobile mới thực sự nhận được
    // cảnh báo. Inject qua field như hai field trên; null (test dựng thủ công) -> đếm như cũ.
    @Autowired(required = false)
    private com.fa26se040.icss.config.WebSocketSessionRegistry webSocketSessionRegistry;

    // G2 (E3): gắn cảnh báo người lạ vào sự cố vật thể đang xử lý. ObjectProvider để tránh vòng phụ thuộc; null (test
    // dựng thủ công) -> luồng cũ.
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<IncidentOnSiteService> incidentOnSiteServiceProvider;

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    @Autowired(required = false)
    private AuditService auditService;

    /** Tra họ tên khách theo guests.id (mã AI gửi cho khách). Inject qua field để không đổi constructor. */
    @Autowired(required = false)
    private com.fa26se040.icss.repository.GuestRepository guestRepository;

    /** Hậu tố tên khách trong dữ liệu khuôn mặt backend cấp cho AI (AiSyncService: full_name || ' (Khách)'). */
    private static final String GUEST_NAME_SUFFIX = " (Khách)";
    private static final String UUID_REGEX =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final java.util.regex.Pattern UUID_ONLY = java.util.regex.Pattern.compile(UUID_REGEX);
    private static final java.util.regex.Pattern PARENTHESIZED_UUID =
            java.util.regex.Pattern.compile("\\s*\\((" + UUID_REGEX + ")\\)");
    /** Nhãn AI ghi cho khách: "Tên: Họ Tên (Khách)" (bản AI trước 30/11 có thêm "(<guests.id>)" phía sau). */
    private static final java.util.regex.Pattern GUEST_LABEL =
            java.util.regex.Pattern.compile("Tên:\\s*([^\\n()]+?)\\s*\\(Khách\\)");

    /** V129: loại sự kiện AI gửi khi nhận ra mặt sau khi đã chốt cảnh báo người lạ (không phải sự cố mới). */
    public static final String IDENTITY_UPDATE_EVENT = "IDENTITY_UPDATE";
    public static final String IDENTITY_AUTHORIZED = "AUTHORIZED";
    public static final String IDENTITY_UNAUTHORIZED = "UNAUTHORIZED";

    /**
     * Bảng tổ hợp (kết quả, biện pháp) bị cấm khi đóng sự cố:
     * - VERIFIED không đi với FALSE_ALARM hoặc AUTHORIZED_EXCEPTION (báo động giả / có quyền thì không phải vi phạm).
     * - DISMISSED không đi với REMINDED_DISPERSED, REPORT_FILED hoặc DETAINED_ESCALATED (đã phải can thiệp/xử lý vi phạm).
     *   Cố ý cho phép DISMISSED + ESCORTED_OUT (người vào nhầm khu, áp tải ra ngoài không tính vi phạm)
     *   và DISMISSED + OTHER (xử lý khác khi bác bỏ).
     */
    private static final Map<IncidentOutcome, Set<IncidentResolutionCategory>> FORBIDDEN_RESOLUTION_CATEGORIES = Map.of(
            IncidentOutcome.VERIFIED, EnumSet.of(
                    IncidentResolutionCategory.FALSE_ALARM,
                    IncidentResolutionCategory.AUTHORIZED_EXCEPTION
            ),
            IncidentOutcome.DISMISSED, EnumSet.of(
                    IncidentResolutionCategory.REMINDED_DISPERSED,
                    IncidentResolutionCategory.REPORT_FILED,
                    IncidentResolutionCategory.DETAINED_ESCALATED
            )
    );

    private static final Map<IncidentOutcome, String> OUTCOME_LABELS = Map.of(
            IncidentOutcome.VERIFIED, "Có sự cố (Xác thực)",
            IncidentOutcome.DISMISSED, "Báo động giả / Nhầm"
    );

    // Khớp nhãn hiển thị trên mobile (IncidentResolutionRules.categoryLabels); AUTHORIZED_EXCEPTION dùng nhãn báo cáo.
    private static final Map<IncidentResolutionCategory, String> RESOLUTION_CATEGORY_LABELS = Map.of(
            IncidentResolutionCategory.REMINDED_DISPERSED, "Nhắc nhở & giải tán",
            IncidentResolutionCategory.ESCORTED_OUT, "Áp tải ra khỏi khu vực",
            IncidentResolutionCategory.REPORT_FILED, "Lập biên bản vi phạm",
            IncidentResolutionCategory.DETAINED_ESCALATED, "Tạm giữ / Báo cấp trên",
            IncidentResolutionCategory.FALSE_ALARM, "Báo động giả / Nhầm lẫn",
            IncidentResolutionCategory.AUTHORIZED_EXCEPTION, "Trường hợp ngoại lệ hợp lệ",
            IncidentResolutionCategory.OTHER, "Khác"
    );

    static boolean isAllowed(IncidentOutcome outcome, IncidentResolutionCategory category) {
        if (outcome == null || category == null) {
            return false;
        }
        return !FORBIDDEN_RESOLUTION_CATEGORIES.getOrDefault(outcome, Set.of()).contains(category);
    }

    private static String incompatibleResolutionMessage(IncidentOutcome outcome, IncidentResolutionCategory category) {
        String outcomeLabel = OUTCOME_LABELS.getOrDefault(outcome, outcome.name());
        String categoryLabel = RESOLUTION_CATEGORY_LABELS.getOrDefault(category, category.name());
        String guidance = outcome == IncidentOutcome.VERIFIED
                ? "Nếu là báo động giả hoặc ngoại lệ hợp lệ, hãy chọn kết quả \"Báo động giả / Nhầm\"; nếu sự cố có thật, hãy chọn biện pháp xử lý khác."
                : "Nếu sự cố có thật cần xử lý vi phạm, hãy chọn kết quả \"Có sự cố (Xác thực)\"; nếu là báo động giả / nhầm, hãy chọn biện pháp phù hợp.";
        return String.format(
                "Không thể đóng sự cố với kết quả \"%s\" và biện pháp \"%s\" (%s + %s). %s",
                outcomeLabel,
                categoryLabel,
                outcome.name(),
                category.name(),
                guidance
        );
    }

    @org.springframework.beans.factory.annotation.Value("${ai.service.url:http://localhost:8000}")
    private String aiServiceUrl;

    private final com.fa26se040.icss.config.AiServiceRestTemplate restTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EdgeMqttControlService edgeMqttControlService;

    @Autowired(required = false)
    private com.fa26se040.icss.repository.FloorRepository floorRepository;

    @Autowired(required = false)
    private com.fa26se040.icss.repository.AreaRepository areaRepository;

    @Transactional
    public IncidentDetailResponse ingestIncident(IncidentEventDto eventDto) {
        log.info("Processing incoming incident for camera [{}] type [{}]",
                eventDto.getCameraCode(), eventDto.getEventType());

        // 0. Chống tạo trùng theo event_id (AI gửi lại cùng sự kiện qua MQTT): đã có thì trả sự cố cũ,
        //    không lưu, không gửi WebSocket, không tạo bản ghi leo thang, không bật ghi hình. event_id rỗng -> chạy như cũ.
        //    Hai tin đến cùng lúc cùng lọt qua bước này thì unique index uq_security_incidents_event_id (V92) chặn bản thứ hai.
        if (eventDto.getEventId() != null && !eventDto.getEventId().isBlank()) {
            Optional<SecurityIncident> existing = incidentRepository.findByEventId(eventDto.getEventId());
            if (existing.isPresent()) {
                log.info("Bỏ qua sự cố trùng event_id [{}]: đã có sự cố [{}]", eventDto.getEventId(), existing.get().getId());
                return mapToDetailResponse(existing.get(), null);
            }
            Optional<SecurityIncident> upgraded = incidentRepository.findByUpgradeEventId(eventDto.getEventId());
            if (upgraded.isPresent()) {
                log.info("Bỏ qua sự cố trùng upgrade_event_id [{}]: đã nâng cấp sự cố [{}]",
                        eventDto.getEventId(), upgraded.get().getId());
                return mapToDetailResponse(upgraded.get(), null);
            }
            IncidentOnSiteService onSite = incidentOnSiteServiceProvider == null
                    ? null : incidentOnSiteServiceProvider.getIfAvailable();
            if (onSite != null && onSite.hasRelatedEvent(eventDto.getEventId())) {
                log.info("[G2] Bỏ qua sự kiện đã gắn có event_id [{}]", eventDto.getEventId());
                return null;
            }
        }

        // V129: AI nhận ra mặt sau khi đã chốt cảnh báo người lạ -> cập nhật / tự đóng sự cố cũ, KHÔNG tạo sự cố mới
        if (IDENTITY_UPDATE_EVENT.equalsIgnoreCase(eventDto.getEventType())) {
            return applyIdentityUpdate(eventDto);
        }

        // 1. Resolve camera and its assigned area
        Camera camera = cameraRepository.findByCameraCodeAndDeletedAtIsNull(eventDto.getCameraCode())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Không tìm thấy camera với mã: " + eventDto.getCameraCode()));

        // Kiểm tra trạng thái camera: Nếu camera đã ngừng hoạt động (DECOMMISSIONED) hoặc đã bị xoá mềm -> bỏ qua
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED || camera.getDeletedAt() != null) {
            log.warn("Bỏ qua sự cố vì camera [{}] đã ngừng hoạt động (status={}, deletedAt={})",
                    camera.getCameraCode(), camera.getStatus(), camera.getDeletedAt());
            return null;
        }

        Area area = camera.getArea();
        CameraType effectiveType = camera.getCameraType() != null
                ? camera.getCameraType()
                : CameraType.RESTRICTED_AREA;
        if (area == null && effectiveType != CameraType.CORRIDOR) {
            log.warn("Không tìm thấy khu vực hoạt động nào liên kết với camera [{}] để ghi nhận sự cố", eventDto.getCameraCode());
            throw new IllegalArgumentException("Camera " + eventDto.getCameraCode() + " chưa được gán vào khu vực hoạt động nào!");
        }

        String building = resolveBuildingName(area, camera);
        if (building == null) {
            log.warn("Camera [{}] (type={}) chưa có thông tin tòa nhà để ghi nhận sự cố", camera.getCameraCode(), effectiveType);
            throw new IllegalStateException("Camera " + camera.getCameraCode() + " chưa có thông tin tòa nhà để ghi nhận sự cố!");
        }
        String locationName = area != null ? area.getName()
                : (effectiveType == CameraType.CORRIDOR ? "Hành lang" : camera.getCameraCode());

        // Normalize MinIO image URL for web clients
        String imageUrl = normalizeImageUrl(eventDto.getImageUrl());

        // M5: Sử dụng detected_at chuẩn từ payload AI (chính xác đến mili giây), fallback về now() nếu thiếu/lệch
        OffsetDateTime detectedAt = parseDetectedAt(eventDto.getDetectedAt());

        String rawEventType = eventDto.getEventType() != null ? eventDto.getEventType() : "SECURITY_ALERT";
        String normalizedEventType = normalizeEventType(rawEventType);

        // Quyết định 03/11: AUTHORIZED_PERSON chỉ dùng cho lịch sử ra vào, không tạo sự cố
        if ("AUTHORIZED_PERSON".equals(normalizedEventType)) {
            log.info("Bỏ qua sự kiện [{}] (người hợp lệ) tại [{}]: không tạo sự cố.", rawEventType, locationName);
            return null;
        }

        // Quy chuẩn an ninh khuôn viên: Khu vực Cấp 1 (PUBLIC) hoặc Hành lang (CORRIDOR, dùng chuẩn PUBLIC) cho phép tự do
        // ra vào trong giờ hoạt động -> Không tạo cảnh báo UNKNOWN_PERSON và UNAUTHORIZED_PERSON trong giờ.
        // V194: TAILGATING phụ thuộc công tắc tailgating_alert_enabled từng camera nên KHÔNG bị chặn bởi isPublicArea;
        // tin nâng cấp mang supersedes_session_id của một sự cố đang mở (vd TAILGATING -> UNAUTHORIZED_PERSON) cũng được phép nâng cấp.
        String camCode = eventDto.getCameraCode() != null ? eventDto.getCameraCode() : "CAM-UNKNOWN";
        Optional<SecurityIncident> openPriorForUpgrade = findOpenPriorForSupersede(eventDto.getSupersedesSessionId(), camCode);
        AreaLevel effectiveAreaLevel = area != null ? area.getAreaLevel() : AreaLevel.PUBLIC;
        Integer effectiveAccessLevel = area != null ? area.getAreaAccessLevel() : 1;
        boolean isPublicArea = effectiveAreaLevel == AreaLevel.PUBLIC
                || (effectiveAccessLevel != null && effectiveAccessLevel <= 1);

        if (isPublicArea && openPriorForUpgrade.isEmpty()
                && ("UNKNOWN_PERSON".equals(normalizedEventType) || "UNAUTHORIZED_PERSON".equals(normalizedEventType))) {
            log.info("Vị trí [{}] thuộc chuẩn PUBLIC - Bỏ qua cảnh báo [{}] trong giờ hoạt động bình thường.",
                    locationName, normalizedEventType);
            return null;
        }

        String cleanDetails = eventDto.getDetails() != null ? eventDto.getDetails().replaceAll("\\[[A-Z0-9_]+\\]\\s*", "").trim() : "";

        // Ngoại lệ cho cảnh báo ban đêm (PERSON_INTRUSION): Trừ bảo vệ trong ca trực
        if ("PERSON_INTRUSION".equals(normalizedEventType)) {
            ExtractedPersonInfo personInfo = extractPersonInfo(cleanDetails);
            if (personInfo.user != null && personInfo.user.getRole() == Role.GUARD) {
                if (isGuardOnShift(personInfo.user.getId(), detectedAt, area)) {
                    log.info("Bỏ qua cảnh báo PERSON_INTRUSION ngoài giờ vì [{}] ({}) là bảo vệ đang trong ca trực.",
                            personInfo.user.getFullName(), personInfo.user.getUserCode());
                    return null;
                }
            }
        }

        String incidentResolutionNotes = cleanDetails;
        if (incidentResolutionNotes.isBlank()) {
            incidentResolutionNotes = switch (normalizedEventType) {
                case "PERSON_INTRUSION" -> "Phát hiện đối tượng xuất hiện ngoài giờ hoạt động tại " + locationName + ".";
                case "UNAUTHORIZED_PERSON" -> "Phát hiện đối tượng không có quyền truy cập tại " + locationName + ".";
                case "UNKNOWN_PERSON" -> "Phát hiện người chưa đăng ký tại " + locationName + ".";
                case "SUSPICIOUS_MOVING_OBJECT" -> "Phát hiện vật thể chuyển động bất thường tại " + locationName + ".";
                case "ANIMAL_INTRUSION" -> "Phát hiện động vật xâm nhập vào " + locationName + ".";
                case "DISGUISED_PERSON" -> "Phát hiện người nghi vấn hoá trang / che mặt tại " + locationName + ".";
                case "FACE_SPOOF" -> "Phát hiện giả mạo khuôn mặt tại " + locationName + ".";
                case "TAILGATING" -> "Phát hiện hành vi bám đuôi / đi kèm sau người có quyền tại " + locationName + ".";
                default -> "Phát hiện sự cố an ninh tại " + locationName + ".";
            };
        }

        boolean isFaceSpoof = "FACE_SPOOF".equals(normalizedEventType);
        boolean isTailgating = "TAILGATING".equals(normalizedEventType);
        ExtractedPersonInfo extractedSubjectInfo = (isFaceSpoof || isTailgating) ? null : extractPersonInfo(cleanDetails);
        String extractedSubjectCode = (isFaceSpoof || isTailgating) ? null : subjectUserCodeOf(extractedSubjectInfo);
        // Khách không có trong bảng users nên parser không ra mã: lấy họ tên khách (không lưu mã nội bộ của khách)
        String extractedSubjectFullName = isFaceSpoof
                ? "Giả mạo ảnh in"
                : (isTailgating
                        ? "Bám đuôi trái phép"
                        : (extractedSubjectCode != null
                                ? subjectFullNameOf(extractedSubjectInfo, extractedSubjectCode)
                                : guestSubjectFullNameOf(cleanDetails)));

        if (openPriorForUpgrade.isPresent()) {
            IncidentDetailResponse upgradedResponse = upgradeSupersededIncident(
                    openPriorForUpgrade.get(), eventDto, normalizedEventType, cleanDetails,
                    incidentResolutionNotes, extractedSubjectCode, extractedSubjectFullName,
                    imageUrl, detectedAt, camera, locationName, effectiveAreaLevel);
            if (upgradedResponse != null) {
                return upgradedResponse;
            }
        }
        if (extractedSubjectCode != null && !extractedSubjectCode.isBlank()
                && ("UNAUTHORIZED_PERSON".equals(normalizedEventType) || "PERSON_INTRUSION".equals(normalizedEventType))) {
            int dedupMinutes = systemConfigService != null
                    ? systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.INCIDENT_DEDUP_WINDOW_MINUTES)
                    : 5;
            java.time.OffsetDateTime dedupWindowStart = detectedAt.minusMinutes(dedupMinutes);
            java.util.Optional<SecurityIncident> existingOpen = incidentRepository
                    .findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                            camCode,
                            normalizedEventType,
                            extractedSubjectCode,
                            List.of(IncidentStatus.NEW, IncidentStatus.CLAIMED),
                            dedupWindowStart);
            if (existingOpen.isPresent()) {
                SecurityIncident current = existingOpen.get();
                mergeIntoOpenIncident(current, detectedAt, imageUrl, eventDto.getEventId());
                log.info("Gộp cảnh báo [{}] cho [{}] tại camera [{}] vào sự cố đang mở #{} (cửa sổ {} phút).",
                        normalizedEventType, extractedSubjectCode, camCode, current.getId(), dedupMinutes);
                return null;
            }
        }

        // G2 (E3): người lạ mới ở khu đang có sự cố vật thể CLAIMED, còn trong thời hạn INCIDENT_RESPONSE -> gắn vào
        // sự cố đó kèm ghi chú, không tạo sự cố mới, không điều phối thêm
        if (attachStrangerToInspectingG2(normalizedEventType, area, camera, camCode, locationName, detectedAt, imageUrl, eventDto)) {
            return null;
        }

        SecurityIncident incident = SecurityIncident.builder()
                .eventId(eventDto.getEventId())
                .cameraCode(camCode)
                .area(area)
                .building(building)
                .eventType(normalizedEventType)
                .imageUrl(imageUrl)
                .detectedAt(detectedAt)
                .status(IncidentStatus.NEW)
                .resolutionNotes(incidentResolutionNotes)
                .version(0)
                .broadcastAt(detectedAt)
                .aiSessionId(truncate(eventDto.getRoiSessionId(), 64))
                .verificationStatus(truncate(eventDto.getVerificationStatus(), 32))
                .aiProfileVersion(eventDto.getAiProfileVersion())
                .build();
        incident.setSeverity(resolveSeverity(normalizedEventType, effectiveAreaLevel, locationName, detectedAt));
        // G2: ở khu HIGHLY_CONFIDENTIAL, bảo vệ phải đến tận nơi trước khi kết luận.
        incident.setRequiresOnSite(IncidentOnSiteService.requiresOnSite(normalizedEventType, effectiveAreaLevel));
        // V93 (BR-DSP-02) + V156: luôn lưu mã và họ tên người bị nhận diện để phục vụ điều phối, gộp sự cố và tìm kiếm.
        incident.setSubjectUserCode(extractedSubjectCode);
        incident.setSubjectFullName(extractedSubjectFullName);

        SecurityIncident saved = incidentRepository.save(incident);
        // Ghi xuống DB ngay: tin trùng đến cùng lúc vấp unique index event_id tại đây, trước mọi tác dụng phụ bên dưới
        incidentRepository.flush();
        IncidentDetailResponse response = mapToDetailResponse(saved, camera);
        response.setFrameCapturedAt(parseOptionalTimestamp(eventDto.getFrameCapturedAt()));
        response.setMqttPublishedAt(parseOptionalTimestamp(eventDto.getMqttPublishedAt()));
        response.setMqttReceivedAt(parseOptionalTimestamp(eventDto.getMqttReceivedAt()));

        // 1b. Tự động đồng bộ sự cố người lạ / vi phạm / sai giờ / ngoài giờ / bám đuôi sang Nhật ký ra vào của Camera (Tab 4 Camera Detail)
        if (cameraAccessLogService != null && eventDto.getCameraCode() != null) {
            try {
                ExtractedPersonInfo personInfo = (isFaceSpoof || isTailgating) ? null : extractPersonInfo(cleanDetails);
                String logReason = cleanDetails;
                if (cleanDetails.contains("Lý do:")) {
                    logReason = cleanDetails.substring(cleanDetails.indexOf("Lý do:") + 6).trim();
                } else if (isFaceSpoof) {
                    logReason = "Giả mạo khuôn mặt bằng ảnh in";
                } else if (isTailgating) {
                    logReason = "Bám đuôi / đi kèm sau người có quyền";
                } else if (!personInfo.isExistingUser || logReason.isBlank()) {
                    logReason = "Phát hiện người chưa đăng ký tại khu vực giám sát.";
                }
                if (isFaceSpoof && !logReason.toLowerCase().contains("giả mạo") && !logReason.toLowerCase().contains("ảnh in")) {
                    logReason = "[FACE_SPOOF] " + logReason;
                }
                if (isTailgating && !logReason.toLowerCase().contains("bám đuôi") && !logReason.toLowerCase().contains("tailgating")) {
                    logReason = "[TAILGATING] " + logReason;
                }

                CheckCameraEntryResponse logEntry = CheckCameraEntryResponse.builder()
                        .cameraCode(eventDto.getCameraCode())
                        .areaId(area != null ? area.getId() : null)
                        .areaName(locationName)
                        .userCode(isFaceSpoof || isTailgating ? "UNKNOWN" : personInfo.userCode)
                        .fullName(isFaceSpoof ? "Giả mạo ảnh in" : (isTailgating ? "Bám đuôi trái phép" : personInfo.fullName))
                        .allowed(false)
                        .source(AccessSource.NONE)
                        .sourceReferenceId(saved.getId())
                        .reason(logReason)
                        .build();
                cameraAccessLogService.recordAccessLog(logEntry, detectedAt);
            } catch (Exception ex) {
                rethrowIfTransactionRollbackOnly(ex);
                log.warn("Không thể đồng bộ sự cố sang nhật ký camera: {}", ex.getMessage());
            }
        }

        // 1c. Tự động kích hoạt ghi hình sự cố an ninh (Incident Recording) sang AI Service
        // Bắt đầu ghi hình từ khi phát hiện tới khi Bảo vệ click "Xác nhận đã xem". Chỉ bật sau commit: sự cố bị rollback
        // thì không ghi hình cho id không tồn tại.
        IncidentDispatchService.runAfterCommit(() -> startIncidentRecording(saved));

        // 2'. V93 (K6, BR-DSP-01): phân phối theo đợt chỉ chạy khi DISPATCH_ENABLED = true. Tắt (hoặc service chưa inject)
        //     -> đi đúng luồng cũ ở mục 2 bên dưới. Bước 1 có người được mời -> KHÔNG gửi 3 kênh broadcast (X3).
        boolean dispatchEnabled = incidentDispatchService != null && incidentDispatchService.isEnabled();
        if (dispatchEnabled) {
            IncidentDetailResponse step1Response = startStep1IfPossible(saved, camera, response);
            if (step1Response != null) {
                return step1Response;
            }
        }

        // 2. Real-time WebSocket dispatching
        // A. BR-IE-01 / BR-IE-02: gửi cho bảo vệ đang trực (ca CHECKED_IN, trong khung giờ).
        //    BR-IE-03: tạo 1 bản ghi leo thang cùng transaction, đếm số bảo vệ đang trực sẽ nhận được (có phiên mobile).
        //    Resolver lỗi tầng Java -> vẫn tạo bản ghi với 0 người nhận để job báo FM ở lần chạy kế (BR-IE-05).
        //    Lỗi SQL trong transaction này làm cả transaction rollback (kể cả sự cố): lỗi đó được ném lại nguyên gốc
        //    (rethrowIfTransactionRollbackOnly) thay vì nuốt rồi thành UnexpectedRollbackException lúc commit.
        //    Người nhận đọc trong transaction (bản ghi leo thang cần số đếm); mọi lần gửi WebSocket chạy sau commit.
        //    V93: phần gửi tách thành sendToOnDutyGuards / sendToBuildingAndGlobalTopics để job dùng lại khi sự cố
        //    chuyển STEP1 -> BROADCAST.
        GuardRecipients guardRecipients = resolveGuardRecipients(saved, detectedAt);
        int guardRecipientCount = countReachableOnDutyGuards(guardRecipients);

        try {
            incidentEscalationRepository.save(IncidentEscalation.builder()
                    .incident(saved)
                    .guardsNotifiedAt(OffsetDateTime.now())
                    .guardRecipientCount(guardRecipientCount)
                    .build());
        } catch (Exception e) {
            rethrowIfTransactionRollbackOnly(e);
            log.error("Không tạo được bản ghi leo thang cho sự cố [{}]: {}", saved.getId(), e.getMessage(), e);
        }

        runAfterCommitLogged(saved.getId(),
                () -> sendIngestAlerts(saved, response, guardRecipients, locationName, building));

        // V93 (BR-DSP-09): mức có notify_fm_immediately -> báo FM ngay qua kênh riêng (sau commit). Chỉ khi DISPATCH_ENABLED.
        if (dispatchEnabled) {
            incidentDispatchService.sendCriticalNoticeIfConfigured(saved);
        }
        return response;
    }

    /** Mục 1c của ingest, chạy sau commit: sự cố bị rollback thì không ghi hình cho id không tồn tại. */
    private void startIncidentRecording(SecurityIncident saved) {
        try {
            triggerIncidentRecordingStart(saved);
        } catch (Exception ex) {
            log.warn("Không thể kích hoạt ghi hình sự cố sang AI service: {}", ex.getMessage());
        }
    }

    /** Mục 2 của ingest, phần gửi, chạy sau commit: kênh riêng bảo vệ, kênh toà nhà và toàn cục, rồi ghi NFR trace. */
    private void sendIngestAlerts(SecurityIncident saved, IncidentDetailResponse response, GuardRecipients guardRecipients,
                                  String locationName, String building) {
        response.setWsPushedAt(OffsetDateTime.now(ZoneOffset.UTC));
        sendToOnDutyGuards(saved, response, guardRecipients, locationName, building);
        sendToBuildingAndGlobalTopics(saved, response, building);
        logNfrTrace(response);
    }

    /** Người nhận kênh riêng /topic/guards/{id}/alerts: đọc DB trong transaction, gửi sau commit. */
    private record GuardRecipients(int onDutyCount, Map<UUID, User> recipients, Set<UUID> onDutyIds) {
    }

    /**
     * Mục 2.A của ingest, phần đọc (chạy trong transaction): bảo vệ đang trực (CHECKED_IN) và bảo vệ được phân công ca
     * tại thời điểm sự cố (SCHEDULED/CHECKED_IN). Resolver lỗi tầng Java -> danh sách rỗng như cũ (BR-IE-05).
     */
    private GuardRecipients resolveGuardRecipients(SecurityIncident saved, OffsetDateTime detectedAt) {
        List<User> onDutyGuards = List.of();
        try {
            onDutyGuards = incidentRecipientResolver.findOnDutyGuards(detectedAt);
        } catch (Exception e) {
            rethrowIfTransactionRollbackOnly(e);
            log.error("Lỗi khi tìm bảo vệ đang trực cho sự cố [{}]: {}", saved.getId(), e.getMessage(), e);
        }
        List<User> assignedGuards = List.of();
        try {
            assignedGuards = incidentRecipientResolver.findAssignedGuardsAt(detectedAt);
        } catch (Exception e) {
            rethrowIfTransactionRollbackOnly(e);
            log.error("Lỗi khi tìm bảo vệ được phân công ca cho sự cố [{}]: {}", saved.getId(), e.getMessage(), e);
        }

        Set<UUID> onDutyIds = onDutyGuards.stream()
                .map(User::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Map<UUID, User> recipients = new LinkedHashMap<>();
        for (User guard : onDutyGuards) {
            if (guard != null && guard.getId() != null) {
                recipients.putIfAbsent(guard.getId(), guard);
            }
        }
        if (assignedGuards != null) {
            for (User guard : assignedGuards) {
                if (guard != null && guard.getId() != null) {
                    recipients.putIfAbsent(guard.getId(), guard);
                }
            }
        }
        return new GuardRecipients(onDutyGuards.size(), recipients, onDutyIds);
    }

    /**
     * guardRecipientCount (BR-IE-02 / BR-IE-05): bảo vệ CHECKED_IN có phiên mobile trong số người sẽ nhận. Tính trước
     * commit vì bản ghi leo thang lưu cùng transaction; việc gửi chạy sau commit.
     */
    private int countReachableOnDutyGuards(GuardRecipients guards) {
        int count = 0;
        for (User guard : guards.recipients().values()) {
            if (guards.onDutyIds().contains(guard.getId()) && canReceiveGuardAlerts(guard)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Mục 2.A của ingest, phần gửi: chỉ gọi sau commit, để sự cố bị rollback thì không bảo vệ nào nhận cảnh báo trỏ tới
     * id không tồn tại. Payload giữ nguyên.
     */
    private void sendToOnDutyGuards(SecurityIncident saved, IncidentDetailResponse response, GuardRecipients guards,
                                    String areaName, String building) {
        log.info("Incident [{}] in area [{}] (Building: [{}]): Found [{}] on-duty guards, [{}] total shift-assigned recipients to notify",
                saved.getId(), areaName, building, guards.onDutyCount(), guards.recipients().size());

        for (User guard : guards.recipients().values()) {
            String guardTopic = "/topic/guards/" + guard.getId() + "/alerts";
            try {
                messagingTemplate.convertAndSend(guardTopic, response);
                log.info("Dispatched incident [{}] to guard [{}] ({}) at topic [{}]",
                        saved.getId(), guard.getFullName(), guard.getEmail(), guardTopic);
            } catch (Exception e) {
                log.error("Lỗi khi gửi cảnh báo sự cố [{}] tới [{}]: {}", saved.getId(), guardTopic, e.getMessage(), e);
            }
        }
    }

    /**
     * Lỗi đã làm transaction hiện tại rollback-only (lỗi DB qua repository, hoặc RuntimeException đi qua method
     * {@code @Transactional} tham gia transaction này) thì không được nuốt: nuốt đi thì lúc commit chỉ còn
     * UnexpectedRollbackException không kèm nguyên nhân, sự cố bị rollback mà MQTT consumer không phân loại được lỗi.
     * Ném lại lỗi gốc để consumer xếp loại (lỗi DB tạm -> không ack, broker gửi lại). Lỗi không làm hỏng transaction
     * (lỗi tầng Java) vẫn để try/catch gọi hàm này xử lý như cũ.
     */
    private static void rethrowIfTransactionRollbackOnly(Exception e) {
        if (e instanceof RuntimeException runtime && isCurrentTransactionRollbackOnly()) {
            throw runtime;
        }
    }

    /**
     * Gửi sau commit; lỗi trong lúc gửi chỉ ghi log. Không bắt thì lỗi lan ra nơi gọi commit (sự cố đã lưu nhưng nơi gọi
     * nhận lỗi) và chặn các lần gửi sau commit đăng ký sau đó.
     */
    private static void runAfterCommitLogged(UUID incidentId, Runnable action) {
        IncidentDispatchService.runAfterCommit(() -> {
            try {
                action.run();
            } catch (Exception e) {
                log.error("Lỗi khi gửi ra ngoài sau commit cho sự cố [{}]: {}", incidentId, e.getMessage(), e);
            }
        });
    }

    private static boolean isCurrentTransactionRollbackOnly() {
        try {
            return TransactionAspectSupport.currentTransactionStatus().isRollbackOnly();
        } catch (NoTransactionException e) {
            // Không chạy trong method @Transactional (vd. unit test gọi thẳng service)
            return false;
        }
    }

    /**
     * G2 (BR-IE-05): bảo vệ được tính là "đã nhận" cảnh báo khi có phiên STOMP từ mobile (kênh riêng chỉ app mobile nghe).
     * Mọi bảo vệ đang trực đều đã đăng xuất app -> guard_recipient_count = 0 -> job leo thang báo FM ngay.
     */
    private boolean canReceiveGuardAlerts(User guard) {
        return webSocketSessionRegistry == null || webSocketSessionRegistry.hasMobileSession(guard.getId());
    }

    /** Mục 2.B và 2.C của ingest (tách nguyên văn ở V93): kênh theo toà và kênh toàn cục. */
    private void sendToBuildingAndGlobalTopics(SecurityIncident saved, IncidentDetailResponse response, String building) {
        // B. Building-scoped topic (for web dashboard & monitoring)
        String buildingTopic = "/topic/buildings/" + building.toUpperCase() + "/alerts";
        messagingTemplate.convertAndSend(buildingTopic, response);

        // C. Global topic (for system admins & overview)
        messagingTemplate.convertAndSend("/topic/security-alerts", response);

        log.info("Broadcasted new incident [{}] to [{}] and [/topic/security-alerts]", saved.getId(), buildingTopic);
    }

    /**
     * V93 (K6 bước 3, BR-DSP-02..04): mời tối đa step1_size bảo vệ. Trả về response (dispatchStage = STEP1) nếu đã mời;
     * null nếu không vào bước 1 (step1_size = 0, không có ứng viên E1, hoặc lỗi chọn ứng viên) -> ingest phát như cũ.
     */
    private IncidentDetailResponse startStep1IfPossible(SecurityIncident saved, Camera camera, IncidentDetailResponse ingestResponse) {
        OffsetDateTime now = OffsetDateTime.now();
        IncidentDispatchPolicy policy;
        List<User> invited;
        try {
            policy = incidentDispatchService.policyFor(saved.getSeverity()).orElse(null);
            if (policy == null || policy.getStep1Size() == null || policy.getStep1Size() <= 0) {
                return null;
            }
            invited = incidentDispatchService.selectStep1Guards(saved, policy, now);
        } catch (Exception e) {
            rethrowIfTransactionRollbackOnly(e);
            log.error("[DISPATCH] incident={}: lỗi khi chọn bảo vệ bước 1, phát cảnh báo như cũ: {}",
                    saved.getId(), e.getMessage(), e);
            return null;
        }
        if (invited.isEmpty()) {
            log.info("[DISPATCH] incident={}: không có bảo vệ đủ điều kiện ở bước 1 (E1), phát cảnh báo toàn bộ", saved.getId());
            return null;
        }

        saved.setDispatchStage(IncidentDispatchStage.STEP1);
        saved.setBroadcastAt(null);
        List<IncidentDispatchOffer> offers = incidentDispatchService.createOffers(saved, invited, policy, now);
        IncidentDetailResponse response = mapToDetailResponse(saved, camera);
        if (ingestResponse != null) {
            response.setFrameCapturedAt(ingestResponse.getFrameCapturedAt());
            response.setMqttPublishedAt(ingestResponse.getMqttPublishedAt());
            response.setMqttReceivedAt(ingestResponse.getMqttReceivedAt());
        }
        response.setWsPushedAt(OffsetDateTime.now(ZoneOffset.UTC));

        // BR-IE-03: vẫn tạo bản ghi leo thang. Số bảo vệ được nhắm tới = số người được mời (khác 0), để job leo thang
        // không báo FM ngay; hạn leo thang vẫn tính từ lúc tạo sự cố (BR-DSP-09)
        try {
            incidentEscalationRepository.save(IncidentEscalation.builder()
                    .incident(saved)
                    .guardsNotifiedAt(now)
                    .guardRecipientCount(offers.size())
                    .build());
        } catch (Exception e) {
            rethrowIfTransactionRollbackOnly(e);
            log.error("Không tạo được bản ghi leo thang cho sự cố [{}]: {}", saved.getId(), e.getMessage(), e);
        }

        incidentDispatchService.sendOffersAfterCommit(offers, response);
        incidentDispatchService.sendCriticalNoticeIfConfigured(saved);
        log.info("[DISPATCH] incident={} severity={}: mời {} bảo vệ ở bước 1, hạn {} giây",
                saved.getId(), saved.getSeverity(), offers.size(), policy.getStep1TimeoutSeconds());
        return response;
    }

    /**
     * V93 (K4 bước 4, BR-DSP-05): sự cố ở bước 1, còn NEW và không còn lời mời chờ -> chuyển BROADCAST (conditional
     * UPDATE) và phát cảnh báo toàn bộ sau commit bằng chính hai method gửi của ingest. Job hết hạn gọi qua proxy, mỗi sự
     * cố một transaction.
     *
     * @return true nếu lần gọi này đã chuyển sự cố sang BROADCAST
     */
    @Transactional
    public boolean evaluateDispatch(UUID incidentId, OffsetDateTime now) {
        return promoteToBroadcastIfNoPendingOffer(incidentId, now);
    }

    /**
     * V93 (K5): bảo vệ từ chối lời mời của mình. Không còn lời mời chờ, chưa hết hạn -> IncidentOfferNotPendingException.
     * E6: người cuối cùng ở bước 1 từ chối -> phát cảnh báo toàn bộ ngay, không chờ job.
     */
    @Transactional
    public void declineOffer(UUID incidentId, String guardEmail) {
        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản bảo vệ"));
        OffsetDateTime now = OffsetDateTime.now();
        if (incidentDispatchService == null || !incidentDispatchService.decline(incidentId, guard.getId(), now)) {
            throw new IncidentOfferNotPendingException("Không còn lời mời xử lý sự cố này để từ chối");
        }
        SecurityIncident incident = incidentRepository.findById(incidentId).orElse(null);
        SecurityIncidentAuditSnapshot oldSnap = SecurityIncidentAuditSnapshot.from(incident);
        log.info("[DISPATCH] incident={}: bảo vệ [{}] từ chối lời mời", incidentId, guard.getFullName());
        boolean promoted = promoteToBroadcastIfNoPendingOffer(incidentId, now);
        if (incident != null) {
            SecurityIncidentAuditSnapshot newSnap = promoted && oldSnap != null
                    ? oldSnap.withDispatchStage(IncidentDispatchStage.BROADCAST)
                    : oldSnap;
            String reason = promoted
                    ? "Từ chối lời mời xử lý sự cố (chuyển phát toàn bộ)"
                    : "Từ chối lời mời xử lý sự cố";
            recordIncidentAudit(AuditAction.DECLINE, incident, oldSnap, newSnap, reason, guard);
        }
    }

    private boolean promoteToBroadcastIfNoPendingOffer(UUID incidentId, OffsetDateTime now) {
        if (incidentDispatchService == null || incidentDispatchQueryRepository == null) {
            return false;
        }
        if (incidentDispatchService.hasPendingOffers(incidentId)) {
            return false;
        }
        SecurityIncident incident = incidentRepository.findById(incidentId).orElse(null);
        if (incident == null || incident.getStatus() != IncidentStatus.NEW
                || incident.getDispatchStage() != IncidentDispatchStage.STEP1) {
            return false;
        }
        if (incidentDispatchQueryRepository.promoteToBroadcast(incidentId, now) != 1) {
            return false;
        }

        // promoteToBroadcast không làm mới entity trong persistence context. Không sửa entity (tránh UPDATE thừa và tăng
        // version, làm claim song song bị 409 oan), chỉ sửa DTO gửi đi.
        Camera cam = findCameraByCode(incident.getCameraCode());
        IncidentDetailResponse response = mapToDetailResponse(incident, cam);
        response.setDispatchStage(IncidentDispatchStage.BROADCAST);
        String areaName = incident.getArea() != null ? incident.getArea().getName()
                : (cam != null && cam.getName() != null ? cam.getName() : null);
        String candidateBuilding = resolveBuildingName(incident.getArea(), cam);
        final String building = (candidateBuilding != null && !candidateBuilding.isBlank())
                ? candidateBuilding
                : incident.getBuilding();
        if (building == null || building.isBlank()) {
            log.warn("[DISPATCH] incident={}: thiếu thông tin tòa nhà khi chuyển BROADCAST", incidentId);
            return false;
        }

        // Số bảo vệ được nhắm tới đổi thành số người nhận broadcast (0 -> job leo thang báo FM ở lần chạy kế).
        // Người nhận đọc một lần trong transaction (dùng cho cả số đếm lẫn lần gửi); sau commit chỉ gửi, như ingest.
        GuardRecipients guardRecipients = resolveGuardRecipients(incident, now);
        int targeted = countReachableOnDutyGuards(guardRecipients);
        incidentEscalationRepository.updateGuardRecipientCountForIncident(incidentId, targeted);

        runAfterCommitLogged(incidentId, () -> {
            sendToOnDutyGuards(incident, response, guardRecipients, areaName, building);
            sendToBuildingAndGlobalTopics(incident, response, building);
        });
        log.info("[DISPATCH] incident={}: hết lời mời ở bước 1, chuyển BROADCAST ({} bảo vệ đang trực)", incidentId, targeted);
        return true;
    }

    /**
     * V129: AI đã chốt cảnh báo người lạ (UNKNOWN_PERSON / PERSON_INTRUSION) rồi mới nhận ra mặt. Tìm sự cố theo
     * (roi_session_id, camera) và:
     * - UNAUTHORIZED: ghi tên, lý do vào sự cố; UNKNOWN_PERSON -> UNAUTHORIZED_PERSON (PERSON_INTRUSION giữ nguyên);
     *   mức độ chỉ nâng, không hạ. Không mời / phát lại cho bảo vệ.
     * - AUTHORIZED, sự cố còn NEW: tự đóng (RESOLVED_DISMISSED, FALSE_ALARM, không người xử lý), huỷ lời mời còn chờ,
     *   dừng ghi hình sự cố.
     * - AUTHORIZED, sự cố đã CLAIMED: giữ nguyên, chỉ báo cho bảo vệ (bảo vệ tự đóng).
     * Mọi trường hợp gửi /topic/incidents/updates sau commit, kèm identityNotice để web / mobile hiện thông báo không còi.
     * Không tìm thấy sự cố (vd. khu PUBLIC bị bỏ qua lúc ingest) hoặc sự cố đã đóng -> bỏ qua.
     */
    IncidentDetailResponse applyIdentityUpdate(IncidentEventDto dto) {
        String sessionId = dto.getRoiSessionId();
        if (sessionId == null || sessionId.isBlank() || dto.getCameraCode() == null) {
            log.warn("[IDENTITY_UPDATE] Thiếu roi_session_id hoặc camera_code, bỏ qua (event_id={})", dto.getEventId());
            return null;
        }
        Optional<SecurityIncident> found = incidentRepository
                .findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(sessionId, dto.getCameraCode());
        if (found.isEmpty()) {
            log.info("[IDENTITY_UPDATE] Không có sự cố của phiên [{}] camera [{}], bỏ qua", sessionId, dto.getCameraCode());
            return null;
        }
        SecurityIncident incident = found.get();
        if (incident.getStatus() == IncidentStatus.RESOLVED_VERIFIED || incident.getStatus() == IncidentStatus.RESOLVED_DISMISSED) {
            log.info("[IDENTITY_UPDATE] Sự cố [{}] đã đóng ({}), bỏ qua", incident.getId(), incident.getStatus());
            return mapToDetailResponse(incident, null);
        }

        String outcome = dto.getIdentityOutcome() != null ? dto.getIdentityOutcome().trim().toUpperCase() : "";
        String code = dto.getUserCode() != null && !dto.getUserCode().isBlank() ? dto.getUserCode().trim() : null;
        String name = dto.getUserName() != null && !dto.getUserName().isBlank() ? dto.getUserName().trim() : code;
        // Khách mang mã nội bộ (guests.id): chỉ ghi họ tên vào ghi chú / thông báo, không ghi mã
        String who;
        if (code == null) {
            who = "người trong khu vực";
        } else if (isInternalId(code)) {
            String guestName = !code.equals(name) ? name : guestFullNameById(code);
            who = guestName != null ? guestName : "khách";
        } else {
            who = name + " (" + code + ")";
        }
        Camera cam = incident.getArea() == null ? findCameraByCode(incident.getCameraCode()) : null;
        String areaName = incident.getArea() != null ? incident.getArea().getName()
                : (cam != null && cam.getName() != null && !cam.getName().isBlank() ? cam.getName() : incident.getCameraCode());

        if (IDENTITY_AUTHORIZED.equals(outcome)) {
            return applyAuthorizedIdentity(incident, dto, who, areaName, cam);
        }
        if (IDENTITY_UNAUTHORIZED.equals(outcome)) {
            return applyUnauthorizedIdentity(incident, dto, code, who, areaName, cam);
        }
        log.warn("[IDENTITY_UPDATE] identity_outcome không hợp lệ [{}] cho sự cố [{}], bỏ qua", dto.getIdentityOutcome(), incident.getId());
        return null;
    }

    private IncidentDetailResponse applyAuthorizedIdentity(SecurityIncident incident, IncidentEventDto dto, String who,
                                                           String areaName, Camera cam) {
        String newImageUrl = normalizeImageUrl(dto.getImageUrl());
        if (newImageUrl != null && !newImageUrl.isBlank()) {
            incident.setImageUrl(newImageUrl);
        }

        if (incident.getStatus() != IncidentStatus.NEW) {
            // Đã có bảo vệ nhận: không tự đóng, chỉ báo để bảo vệ tự quyết định
            if (newImageUrl != null && !newImageUrl.isBlank()) {
                incidentRepository.saveAndFlush(incident);
            }
            Map<String, Object> payload = baseIdentityPayload(incident);
            if (incident.getImageUrl() != null) {
                payload.put("imageUrl", incident.getImageUrl());
            }
            payload.put("identityNotice", "Sự cố tại " + areaName + ": AI xác minh " + who
                    + " có quyền ra vào. Bạn có thể đóng sự cố.");
            sendIncidentUpdateAfterCommit(payload);
            log.info("[IDENTITY_UPDATE] Sự cố [{}] đã được nhận ({}): {} có quyền, chỉ gửi thông báo", incident.getId(),
                    incident.getStatus(), who);
            return mapToDetailResponse(incident, cam);
        }

        OffsetDateTime now = OffsetDateTime.now();
        UUID incidentId = incident.getId();
        String eventId = incident.getEventId();
        String cameraCode = incident.getCameraCode();
        OffsetDateTime detectedAt = incident.getDetectedAt();
        String rawUserCode = dto.getUserCode() != null && !dto.getUserCode().isBlank() ? dto.getUserCode().trim() : null;
        String resolvedName = dto.getUserName() != null && !dto.getUserName().isBlank()
                ? dto.getUserName().trim()
                : who;

        String autoNote = "Tự đóng: AI xác minh danh tính muộn, " + who + " có quyền ra vào.";
        String oldNotes = incident.getResolutionNotes();
        incident.setStatus(IncidentStatus.RESOLVED_DISMISSED);
        incident.setOutcome(IncidentOutcome.DISMISSED);
        incident.setResolutionCategory(IncidentResolutionCategory.FALSE_ALARM);
        incident.setResolutionNotes(oldNotes == null || oldNotes.isBlank() ? autoNote : oldNotes + "\n" + autoNote);
        incident.setResolvedBy(null);
        incident.setResolvedAt(now);
        IncidentDetailResponse deletedResponse = mapToDetailResponse(incident, cam);

        if (incidentDispatchService != null) {
            incidentDispatchService.cancelPendingOffersForClosedIncident(incidentId, now);
        }
        if (cameraAccessLogService != null) {
            try {
                cameraAccessLogService.reconcileLateAuthorizedAccessLog(
                        incidentId, cameraCode, rawUserCode, resolvedName, who, detectedAt, now);
            } catch (Exception ex) {
                rethrowIfTransactionRollbackOnly(ex);
                log.warn("[IDENTITY_UPDATE] Đối soát access log cho sự cố [{}] lỗi: {}", incidentId, ex.getMessage());
            }
        }

        // Bắt lỗi riêng: lệnh dừng ghi hình (MQTT tới Edge) lỗi không được chặn cập nhật /topic/incidents/updates đăng ký sau.
        runAfterCommitLogged(incidentId, () -> triggerIncidentRecordingStop(incidentId, eventId));
        incident.setAiSuperseded(true);
        SecurityIncident savedDismissed = incidentRepository.saveAndFlush(incident);
        IncidentDetailResponse closedResponse = mapToDetailResponse(savedDismissed, cam);

        Map<String, Object> payload = baseIdentityPayload(savedDismissed);
        payload.put("status", IncidentStatus.RESOLVED_DISMISSED.name());
        payload.put("aiSuperseded", true);
        payload.put("outcome", IncidentOutcome.DISMISSED.name());
        payload.put("resolutionCategory", IncidentResolutionCategory.FALSE_ALARM.name());
        payload.put("resolutionNotes", hideInternalIds(closedResponse.getResolutionNotes()));
        payload.put("resolvedById", null);
        payload.put("resolvedByName", null);
        payload.put("resolvedByCode", null);
        payload.put("resolvedAt", now);
        payload.put("autoResolved", true);
        if (savedDismissed.getImageUrl() != null) {
            payload.put("imageUrl", savedDismissed.getImageUrl());
        }
        payload.put("identityNotice", "Sự cố tại " + areaName + " đã tự đóng: AI xác minh " + who
                + " có quyền ra vào.");
        sendIncidentUpdateAfterCommit(payload);
        log.info("[IDENTITY_UPDATE] Tự đóng mềm sự cố tạm [{}]: {} có quyền ra vào", incidentId, who);
        return closedResponse;
    }

    private IncidentDetailResponse applyUnauthorizedIdentity(SecurityIncident incident, IncidentEventDto dto, String code,
                                                             String who, String areaName, Camera cam) {
        String targetEventType = "UNKNOWN_PERSON".equals(incident.getEventType())
                ? "UNAUTHORIZED_PERSON"
                : incident.getEventType();
        String cleanCode = code != null && !code.isBlank() ? truncate(code, 50) : null;
        String newImageUrl = normalizeImageUrl(dto.getImageUrl());

        // Chỉ gộp thẻ tạm (#2) vào thẻ đang mở (#1) khi #2 vẫn ở trạng thái NEW (tránh mất thao tác CLAIMED của bảo vệ).
        if (incident.getStatus() == IncidentStatus.NEW && cleanCode != null
                && ("UNAUTHORIZED_PERSON".equals(targetEventType) || "PERSON_INTRUSION".equals(targetEventType))) {
            int dedupMinutes = systemConfigService != null
                    ? systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.INCIDENT_DEDUP_WINDOW_MINUTES)
                    : 5;
            OffsetDateTime refTime = incident.getDetectedAt() != null ? incident.getDetectedAt() : OffsetDateTime.now();
            OffsetDateTime dedupWindowStart = refTime.minusMinutes(dedupMinutes);
            Optional<SecurityIncident> existingOpen = incidentRepository
                    .findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                            incident.getCameraCode(),
                            targetEventType,
                            cleanCode,
                            List.of(IncidentStatus.NEW, IncidentStatus.CLAIMED),
                            dedupWindowStart)
                    .filter(open -> !open.getId().equals(incident.getId()));
            if (existingOpen.isPresent()) {
                SecurityIncident primary = existingOpen.get();
                mergeIntoOpenIncident(primary, refTime, newImageUrl, dto.getEventId());
                IncidentDetailResponse primaryResponse = mapToDetailResponse(primary, cam);

                OffsetDateTime closedAt = OffsetDateTime.now();
                UUID tempId = incident.getId();
                String tempEventId = incident.getEventId();
                if (incidentDispatchService != null) {
                    incidentDispatchService.cancelPendingOffersForClosedIncident(tempId, closedAt);
                }
                if (cameraAccessLogService != null) {
                    try {
                        cameraAccessLogService.deleteAccessLogByIncidentId(tempId);
                    } catch (Exception ex) {
                        rethrowIfTransactionRollbackOnly(ex);
                        log.warn("[IDENTITY_UPDATE] Xoá access log tạm cho sự cố gộp [{}] lỗi: {}", tempId, ex.getMessage());
                    }
                }
                runAfterCommitLogged(tempId, () -> triggerIncidentRecordingStop(tempId, tempEventId));
                incident.setStatus(IncidentStatus.RESOLVED_DISMISSED);
                incident.setOutcome(IncidentOutcome.DISMISSED);
                incident.setResolutionCategory(IncidentResolutionCategory.FALSE_ALARM);
                incident.setResolvedBy(null);
                incident.setResolvedAt(closedAt);
                incident.setAiSuperseded(true);
                incident.setMergedIntoIncidentId(primary.getId());
                incident.setResolutionNotes("Đã gộp vào sự cố #" + primary.getId() + " (" + who + ").");
                incidentRepository.saveAndFlush(incident);

                Map<String, Object> closePayload = baseIdentityPayload(incident);
                closePayload.put("status", IncidentStatus.RESOLVED_DISMISSED.name());
                closePayload.put("aiSuperseded", true);
                closePayload.put("autoResolved", true);
                closePayload.put("mergedIntoIncidentId", primary.getId());
                closePayload.put("resolvedAt", closedAt);
                sendIncidentUpdateAfterCommit(closePayload);
                log.info("[IDENTITY_UPDATE] Gộp & đóng mềm sự cố tạm [{}] ({}) vào sự cố đang mở [{}] ({})",
                        tempId, targetEventType, primary.getId(), cleanCode);
                return primaryResponse;
            }
        }

        String cleanDetails = dto.getDetails() != null ? dto.getDetails().replaceAll("\\[[A-Z0-9_]+\\]\\s*", "").trim() : "";
        incident.setEventType(targetEventType);
        if (!cleanDetails.isBlank()) {
            incident.setResolutionNotes(cleanDetails);
        }
        if (cleanCode != null) {
            incident.setSubjectUserCode(cleanCode);
            String resolvedFullName = dto.getUserName() != null && !dto.getUserName().isBlank() && !dto.getUserName().trim().equalsIgnoreCase(cleanCode)
                    ? truncate(dto.getUserName(), 150)
                    : userRepository.findByUserCodeAndDeletedAtIsNull(cleanCode)
                            .map(u -> truncate(u.getFullName(), 150))
                            .orElse(null);
            if (resolvedFullName == null) {
                // Khách không có trong bảng users: tra họ tên theo guests.id
                resolvedFullName = guestFullNameById(cleanCode);
            }
            if (resolvedFullName != null) {
                incident.setSubjectFullName(resolvedFullName);
            }
        }
        if (newImageUrl != null && !newImageUrl.isBlank()) {
            incident.setImageUrl(newImageUrl);
        }
        AreaLevel effectiveLevel = incident.getArea() != null ? incident.getArea().getAreaLevel() : AreaLevel.PUBLIC;
        IncidentSeverity raised = resolveSeverity(incident.getEventType(), effectiveLevel, areaName, incident.getDetectedAt());
        if (raised != null && (incident.getSeverity() == null || raised.ordinal() > incident.getSeverity().ordinal())) {
            incident.setSeverity(raised);
        }
        SecurityIncident saved = incidentRepository.saveAndFlush(incident);
        if (cameraAccessLogService != null) {
            try {
                cameraAccessLogService.reconcileLateUnauthorizedAccessLog(
                        saved.getId(),
                        saved.getCameraCode(),
                        cleanCode,
                        saved.getSubjectFullName(),
                        who,
                        targetEventType,
                        cleanDetails,
                        saved.getDetectedAt(),
                        OffsetDateTime.now()
                );
            } catch (Exception ex) {
                rethrowIfTransactionRollbackOnly(ex);
                log.warn("[IDENTITY_UPDATE] Đối soát access log (UNAUTHORIZED) cho sự cố [{}] lỗi: {}",
                        saved.getId(), ex.getMessage());
            }
        }

        Map<String, Object> payload = baseIdentityPayload(saved);
        payload.put("eventType", saved.getEventType());
        payload.put("resolutionNotes", hideInternalIds(saved.getResolutionNotes()));
        payload.put("subjectUserCode", displaySubjectCode(saved.getSubjectUserCode()));
        payload.put("subjectFullName", saved.getSubjectFullName());
        if (saved.getImageUrl() != null) {
            payload.put("imageUrl", saved.getImageUrl());
        }
        payload.put("identityNotice", "Sự cố tại " + areaName + ": AI nhận diện được " + who + ", không có quyền ra vào.");
        sendIncidentUpdateAfterCommit(payload);
        log.info("[IDENTITY_UPDATE] Cập nhật sự cố [{}] theo danh tính: {} không có quyền", saved.getId(), who);
        return mapToDetailResponse(saved, cam);
    }

    /**
     * G2 (E3): cảnh báo người lạ (UNKNOWN_PERSON) ở khu có sự cố G2 đang CLAIMED, lúc phát hiện còn
     * trong thời hạn quyền INCIDENT_RESPONSE của người giữ -> ghi incident_related_events (idempotent theo event_id),
     * ghi nhật ký ra vào như luồng thường, đẩy cập nhật realtime sau commit ("Có thể là bảo vệ đang kiểm tra"). Không tạo
     * sự cố mới, không gửi cảnh báo / lời mời / bản ghi leo thang. MQTT gửi lại cùng event_id: không ghi gì thêm.
     * Trả true khi tin đã được gắn (kể cả lần gửi lại).
     */
    private boolean attachStrangerToInspectingG2(String normalizedEventType, Area area, Camera camera, String camCode,
                                                 String locationName, OffsetDateTime detectedAt, String imageUrl,
                                                 IncidentEventDto eventDto) {
        if (!"UNKNOWN_PERSON".equals(normalizedEventType) || area == null || incidentOnSiteServiceProvider == null) {
            return false;
        }
        IncidentOnSiteService onSite = incidentOnSiteServiceProvider.getIfAvailable();
        if (onSite == null) {
            return false;
        }
        Optional<SecurityIncident> inspecting = onSite.findInspectingG2(area.getId(), detectedAt);
        if (inspecting.isEmpty()) {
            return false;
        }
        SecurityIncident target = inspecting.get();
        String snapshotKey = onSite.evidenceSnapshotKey(imageUrl);
        if (!onSite.recordRelatedEvent(target.getId(), eventDto.getEventId(), camera != null ? camera.getId() : null,
                detectedAt, snapshotKey, normalizedEventType)) {
            log.info("[G2] Bỏ qua cảnh báo người lạ trùng event_id [{}]: đã gắn vào sự cố [{}]", eventDto.getEventId(),
                    target.getId());
            return true;
        }

        if (cameraAccessLogService != null) {
            try {
                cameraAccessLogService.recordAccessLog(CheckCameraEntryResponse.builder()
                        .cameraCode(camCode)
                        .areaId(area.getId())
                        .areaName(locationName)
                        .userCode("UNKNOWN")
                        .fullName("Người lạ / Chưa rõ mặt")
                        .allowed(false)
                        .source(AccessSource.NONE)
                        .reason("Người lạ tại khu đang xử lý sự cố G2. " + IncidentOnSiteService.POSSIBLE_GUARD_NOTE)
                        .build(), detectedAt);
            } catch (Exception ex) {
                rethrowIfTransactionRollbackOnly(ex);
                log.warn("Không thể ghi nhật ký camera cho người lạ gắn vào sự cố [{}]: {}", target.getId(), ex.getMessage());
            }
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("incidentId", target.getId());
        payload.put("severity", severityName(target));
        payload.put("dispatchStage", dispatchStageName(target));
        payload.put("strangerAttached", true);
        payload.put("strangerNote", IncidentOnSiteService.POSSIBLE_GUARD_NOTE);
        payload.put("strangerDetectedAt", detectedAt.toString());
        payload.put("strangerCameraCode", camCode);
        payload.put("strangerEventId", eventDto.getEventId());
        if (snapshotKey != null) {
            payload.put("strangerSnapshotKey", snapshotKey);
        }
        sendIncidentUpdateAfterCommit(payload);
        log.info("[G2] Gắn cảnh báo người lạ [{}] tại camera [{}] vào sự cố G2 [{}] đang xử lý",
                eventDto.getEventId(), camCode, target.getId());
        return true;
    }

    /** G2 (E3): sự kiện gắn vào sự cố G2; sự cố khác hoặc service chưa inject -> rỗng. */
    private List<com.fa26se040.icss.dto.incident.IncidentRelatedEventResponse> relatedEventsOf(SecurityIncident incident) {
        if (incident.getId() == null || !IncidentOnSiteService.isG2(incident.getEventType())
                || incidentOnSiteServiceProvider == null) {
            return List.of();
        }
        IncidentOnSiteService onSite = incidentOnSiteServiceProvider.getIfAvailable();
        return onSite != null ? onSite.relatedEvents(incident.getId()) : List.of();
    }

    private Optional<SecurityIncident> findOpenPriorForSupersede(String supersedesSessionId, String cameraCode) {
        if (supersedesSessionId == null || supersedesSessionId.isBlank() || cameraCode == null || cameraCode.isBlank()) {
            return Optional.empty();
        }
        return incidentRepository
                .findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(supersedesSessionId.trim(), cameraCode.trim())
                .filter(p -> p.getStatus() == IncidentStatus.NEW || p.getStatus() == IncidentStatus.CLAIMED);
    }

    private IncidentDetailResponse upgradeSupersededIncident(
            SecurityIncident prior,
            IncidentEventDto eventDto,
            String normalizedEventType,
            String cleanDetails,
            String incidentResolutionNotes,
            String extractedSubjectCode,
            String extractedSubjectFullName,
            String imageUrl,
            OffsetDateTime detectedAt,
            Camera camera,
            String locationName,
            AreaLevel effectiveAreaLevel
    ) {
        String eventId = eventDto.getEventId();
        boolean isFaceSpoof = "FACE_SPOOF".equals(normalizedEventType);
        boolean isTailgating = "TAILGATING".equals(normalizedEventType);
        String cleanCode = extractedSubjectCode != null && !extractedSubjectCode.isBlank()
                ? truncate(extractedSubjectCode, 50)
                : null;

        if (prior.getStatus() == IncidentStatus.NEW
                && cleanCode != null
                && ("UNAUTHORIZED_PERSON".equals(normalizedEventType) || "PERSON_INTRUSION".equals(normalizedEventType))) {
            int dedupMinutes = systemConfigService != null
                    ? systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.INCIDENT_DEDUP_WINDOW_MINUTES)
                    : 5;
            OffsetDateTime dedupWindowStart = detectedAt.minusMinutes(dedupMinutes);
            Optional<SecurityIncident> existingOpen = incidentRepository
                    .findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                            prior.getCameraCode(),
                            normalizedEventType,
                            cleanCode,
                            List.of(IncidentStatus.NEW, IncidentStatus.CLAIMED),
                            dedupWindowStart)
                    .filter(open -> !open.getId().equals(prior.getId()));
            if (existingOpen.isPresent()) {
                SecurityIncident primary = existingOpen.get();
                mergeIntoOpenIncident(primary, detectedAt, imageUrl, eventId);
                IncidentDetailResponse primaryResponse = mapToDetailResponse(primary, camera);

                OffsetDateTime closedAt = OffsetDateTime.now();
                UUID priorId = prior.getId();
                String priorEventId = prior.getEventId();
                if (incidentDispatchService != null) {
                    incidentDispatchService.cancelPendingOffersForClosedIncident(priorId, closedAt);
                }
                if (cameraAccessLogService != null) {
                    try {
                        cameraAccessLogService.deleteAccessLogByIncidentId(priorId);
                    } catch (Exception ex) {
                        rethrowIfTransactionRollbackOnly(ex);
                        log.warn("[SUPERSEDE] Xoá access log tạm cho sự cố [{}] lỗi: {}", priorId, ex.getMessage());
                    }
                }
                runAfterCommitLogged(priorId, () -> triggerIncidentRecordingStop(priorId, priorEventId));
                prior.setStatus(IncidentStatus.RESOLVED_DISMISSED);
                prior.setOutcome(IncidentOutcome.DISMISSED);
                prior.setResolutionCategory(IncidentResolutionCategory.FALSE_ALARM);
                prior.setResolvedBy(null);
                prior.setResolvedAt(closedAt);
                prior.setAiSuperseded(true);
                prior.setMergedIntoIncidentId(primary.getId());
                if (eventId != null && !eventId.isBlank()) {
                    prior.setUpgradeEventId(truncate(eventId, 64));
                }
                prior.setResolutionNotes("Đã gộp vào sự cố #" + primary.getId() + ".");
                incidentRepository.saveAndFlush(prior);

                Map<String, Object> closePayload = baseIdentityPayload(prior);
                closePayload.put("status", IncidentStatus.RESOLVED_DISMISSED.name());
                closePayload.put("aiSuperseded", true);
                closePayload.put("autoResolved", true);
                closePayload.put("mergedIntoIncidentId", primary.getId());
                closePayload.put("resolvedAt", closedAt);
                sendIncidentUpdateAfterCommit(closePayload);
                log.info("[SUPERSEDE] Gộp & đóng mềm sự cố [{}] vào [{}]", priorId, primary.getId());
                return primaryResponse;
            }
        }

        if (eventId != null && !eventId.isBlank()) {
            prior.setUpgradeEventId(truncate(eventId, 64));
        }
        if (eventDto.getRoiSessionId() != null && !eventDto.getRoiSessionId().isBlank()) {
            prior.setAiSessionId(truncate(eventDto.getRoiSessionId(), 64));
        }
        prior.setEventType(normalizedEventType);
        if (incidentResolutionNotes != null && !incidentResolutionNotes.isBlank()) {
            prior.setResolutionNotes(incidentResolutionNotes);
        }
        if (isFaceSpoof) {
            prior.setSubjectUserCode(null);
            prior.setSubjectFullName("Giả mạo ảnh in");
        } else if (!isTailgating && cleanCode != null) {
            prior.setSubjectUserCode(cleanCode);
            if (extractedSubjectFullName != null && !extractedSubjectFullName.isBlank()) {
                prior.setSubjectFullName(truncate(extractedSubjectFullName, 150));
            }
        }
        if (imageUrl != null && !imageUrl.isBlank()) {
            prior.setImageUrl(imageUrl);
        }
        IncidentSeverity raised = resolveSeverity(normalizedEventType, effectiveAreaLevel, locationName, detectedAt);
        if (raised != null && (prior.getSeverity() == null || raised.ordinal() > prior.getSeverity().ordinal())) {
            prior.setSeverity(raised);
        }
        if (IncidentOnSiteService.requiresOnSite(normalizedEventType, effectiveAreaLevel)) {
            prior.setRequiresOnSite(true);
        }
        SecurityIncident saved = incidentRepository.saveAndFlush(prior);

        if (cameraAccessLogService != null) {
            try {
                if ("UNAUTHORIZED_PERSON".equals(normalizedEventType) || "PERSON_INTRUSION".equals(normalizedEventType)) {
                    String who = (saved.getSubjectFullName() != null && cleanCode != null)
                            ? saved.getSubjectFullName() + " (" + cleanCode + ")"
                            : (cleanCode != null ? cleanCode : "đối tượng vi phạm");
                    cameraAccessLogService.reconcileLateUnauthorizedAccessLog(
                            saved.getId(), saved.getCameraCode(), cleanCode, saved.getSubjectFullName(), who,
                            normalizedEventType, cleanDetails, saved.getDetectedAt(), OffsetDateTime.now());
                } else if ("FACE_SPOOF".equals(normalizedEventType) || "DISGUISED_PERSON".equals(normalizedEventType)) {
                    AccessResult result = "FACE_SPOOF".equals(normalizedEventType)
                            ? AccessResult.FACE_SPOOF
                            : AccessResult.DISGUISED_PERSON;
                    cameraAccessLogService.reconcileSupersededAccessLog(
                            saved.getId(), saved.getCameraCode(), result, cleanDetails, saved.getDetectedAt());
                }
            } catch (Exception ex) {
                rethrowIfTransactionRollbackOnly(ex);
                log.warn("[SUPERSEDE] Đối soát access log cho sự cố [{}] lỗi: {}", saved.getId(), ex.getMessage());
            }
        }

        Map<String, Object> payload = baseIdentityPayload(saved);
        payload.put("eventType", saved.getEventType());
        payload.put("resolutionNotes", hideInternalIds(saved.getResolutionNotes()));
        payload.put("subjectUserCode", displaySubjectCode(saved.getSubjectUserCode()));
        payload.put("subjectFullName", saved.getSubjectFullName());
        if (saved.getImageUrl() != null) {
            payload.put("imageUrl", saved.getImageUrl());
        }
        String label = switch (normalizedEventType) {
            case "FACE_SPOOF" -> "Giả mạo khuôn mặt";
            case "DISGUISED_PERSON" -> "Người hoá trang / che mặt";
            case "UNAUTHORIZED_PERSON" -> "Không có quyền";
            case "PERSON_INTRUSION" -> "Đột nhập ngoài giờ";
            default -> normalizedEventType;
        };
        payload.put("identityNotice", "Sự cố tại " + locationName + ": AI nâng cấp mức độ lên [" + label + "].");
        sendIncidentUpdateAfterCommit(payload);
        log.info("[SUPERSEDE] Nâng cấp tại chỗ sự cố [{}] -> [{}]", saved.getId(), normalizedEventType);
        return mapToDetailResponse(saved, camera);
    }

    private void mergeIntoOpenIncident(SecurityIncident primary, OffsetDateTime detectedAt, String imageUrl, String repeatEventId) {
        int nextCount = (primary.getRepeatCount() != null && primary.getRepeatCount() >= 1 ? primary.getRepeatCount() : 1) + 1;
        primary.setRepeatCount(nextCount);
        primary.setDetectedAt(detectedAt);
        if (imageUrl != null && !imageUrl.isBlank()) {
            primary.setImageUrl(imageUrl);
        }
        SecurityIncident saved = incidentRepository.saveAndFlush(primary);
        Map<String, Object> repeatPayload = baseIdentityPayload(saved);
        repeatPayload.put("repeatAlert", true);
        repeatPayload.put("repeatCount", nextCount);
        repeatPayload.put("repeatEventId", repeatEventId);
        repeatPayload.put("detectedAt", detectedAt.toString());
        if (saved.getImageUrl() != null) {
            repeatPayload.put("imageUrl", saved.getImageUrl());
        }
        sendIncidentUpdateAfterCommit(repeatPayload);
    }

    private Map<String, Object> baseIdentityPayload(SecurityIncident incident) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("incidentId", incident.getId());
        payload.put("severity", severityName(incident));
        payload.put("dispatchStage", dispatchStageName(incident));
        payload.put("identityUpdate", true);
        return payload;
    }

    private void sendIncidentUpdateAfterCommit(Map<String, Object> payload) {
        IncidentDispatchService.runAfterCommit(() -> {
            try {
                messagingTemplate.convertAndSend("/topic/incidents/updates", payload);
            } catch (Exception e) {
                log.error("[IDENTITY_UPDATE] Gửi cập nhật sự cố [{}] lỗi: {}", payload.get("incidentId"), e.getMessage(), e);
            }
        });
    }

    private static String normalizeImageUrl(String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return null;
        }
        String trimmed = imageUrl.trim();
        if (trimmed.contains("minio:9000")) {
            return trimmed.replace("minio:9000", "localhost:9000");
        }
        return trimmed;
    }

    private static String truncate(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    /** V93 (BR-DSP-02): mã người bị nhận diện trong details (parser có sẵn); người lạ / không xác định -> null. */
    private String subjectUserCodeOf(ExtractedPersonInfo info) {
        if (info == null || info.userCode == null || info.userCode.isBlank() || "UNKNOWN".equalsIgnoreCase(info.userCode)) {
            return null;
        }
        return info.userCode.length() > 50 ? info.userCode.substring(0, 50) : info.userCode;
    }

    private String subjectFullNameOf(ExtractedPersonInfo info, String extractedCode) {
        if (extractedCode == null || info == null || info.fullName == null || info.fullName.isBlank()
                || "Người lạ / Chưa rõ mặt".equalsIgnoreCase(info.fullName.trim())) {
            return null;
        }
        return truncate(info.fullName, 150);
    }

    /**
     * Họ tên khách trong details của sự cố (khách không có trong bảng users nên extractPersonInfo không nhận ra).
     * Có "(guests.id)" khớp khách trong DB (AI trước 30/11) -> lấy họ tên từ DB; không thì lấy nhãn "Tên: Họ Tên (Khách)"
     * AI ghi theo dữ liệu khuôn mặt backend cấp. Chỉ trả "Họ Tên (Khách)", không trả mã nội bộ. Không phải khách -> null.
     */
    String guestSubjectFullNameOf(String details) {
        if (details == null || details.isBlank()) {
            return null;
        }
        java.util.regex.Matcher idMatcher = PARENTHESIZED_UUID.matcher(details);
        while (idMatcher.find()) {
            String fromDb = guestFullNameById(idMatcher.group(1));
            if (fromDb != null) {
                return fromDb;
            }
        }
        java.util.regex.Matcher label = GUEST_LABEL.matcher(details);
        if (label.find() && !label.group(1).isBlank()) {
            return truncate(label.group(1).trim() + GUEST_NAME_SUFFIX, 150);
        }
        return null;
    }

    /** "Họ Tên (Khách)" của khách theo guests.id; không phải UUID / không có khách / không tra được -> null. */
    private String guestFullNameById(String code) {
        if (guestRepository == null || !isInternalId(code)) {
            return null;
        }
        try {
            return guestRepository.findById(UUID.fromString(code.trim()))
                    .map(com.fa26se040.icss.entity.Guest::getFullName)
                    .filter(n -> !n.isBlank())
                    .map(n -> truncate(n.trim() + GUEST_NAME_SUFFIX, 150))
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Mã nội bộ dạng UUID (khách: guests.id). Mã người dùng (SV-001, SE194249...) không có dạng này. */
    private static boolean isInternalId(String code) {
        return code != null && UUID_ONLY.matcher(code.trim()).matches();
    }

    /** Mã người hiển thị cho client: mã nội bộ dạng UUID (khách) -> null, client hiện họ tên. DB giữ nguyên. */
    static String displaySubjectCode(String subjectUserCode) {
        return isInternalId(subjectUserCode) ? null : subjectUserCode;
    }

    /** Bỏ "(UUID)" khỏi ghi chú khi trả cho client (sự cố cũ lưu kèm mã khách). Chỉ đổi phần hiển thị, DB giữ nguyên. */
    static String hideInternalIds(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return PARENTHESIZED_UUID.matcher(text).replaceAll("");
    }

    /** V93 (E2): tên người đã nhận sự cố, đọc thẳng từ DB; không đọc được -> null. */
    private String currentClaimerName(UUID incidentId) {
        if (incidentDispatchQueryRepository == null) {
            return null;
        }
        try {
            return incidentDispatchQueryRepository.findClaimerFullName(incidentId).orElse(null);
        } catch (Exception e) {
            log.warn("Không đọc được người đã nhận sự cố [{}]: {}", incidentId, e.getMessage());
            return null;
        }
    }

    @Transactional(readOnly = true)
    public List<IncidentDetailResponse> getActiveIncidents(String building) {
        List<SecurityIncident> list = incidentRepository.findActiveIncidents(building);
        return mapToDetailResponses(list);
    }

    @Transactional(readOnly = true)
    public List<IncidentDetailResponse> getActiveIncidents(String building, boolean assignedShiftOnly, String userEmail) {
        List<SecurityIncident> list = incidentRepository.findActiveIncidents(building);
        return mapToDetailResponses(filterForGuardIfRequested(list, assignedShiftOnly, userEmail));
    }

    @Transactional(readOnly = true)
    public List<IncidentDetailResponse> getIncidents(String building, IncidentStatus status) {
        List<SecurityIncident> list = incidentRepository.findIncidents(building, status);
        return mapToDetailResponses(list);
    }

    @Transactional(readOnly = true)
    public List<IncidentDetailResponse> getIncidents(String building, IncidentStatus status, boolean assignedShiftOnly, String userEmail) {
        List<SecurityIncident> list = incidentRepository.findIncidents(building, status);
        return mapToDetailResponses(filterForGuardIfRequested(list, assignedShiftOnly, userEmail));
    }

    /**
     * V156: Tìm kiếm sự cố có phân trang theo khu vực, từ khóa người / camera, loại sự cố, trạng thái và khoảng thời gian
     * (mặc định 7 ngày gần nhất như AccessHistoryService).
     */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<IncidentDetailResponse> searchIncidents(
            UUID areaId,
            String search,
            String eventType,
            IncidentStatus status,
            OffsetDateTime from,
            OffsetDateTime to,
            int page,
            int size
    ) {
        return searchIncidents(areaId, search, eventType, status, from, to, false, page, size);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<IncidentDetailResponse> searchIncidents(
            UUID areaId,
            String search,
            String eventType,
            IncidentStatus status,
            OffsetDateTime from,
            OffsetDateTime to,
            Boolean includeSuperseded,
            int page,
            int size
    ) {
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime end = to != null ? to : now;
        OffsetDateTime start = from != null ? from : end.minusDays(7);
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("Thời gian bắt đầu không được lớn hơn thời gian kết thúc");
        }

        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, 100);
        org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                safePage,
                safeSize,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "detectedAt")
        );

        String cleanSearch = (search != null && !search.isBlank()) ? "%" + search.trim().toLowerCase() + "%" : null;
        String cleanEventType = (eventType != null && !eventType.isBlank()) ? normalizeEventType(eventType.trim()) : null;

        org.springframework.data.jpa.domain.Specification<SecurityIncident> spec = (root, query, cb) -> {
            java.util.List<jakarta.persistence.criteria.Predicate> predicates = new java.util.ArrayList<>();
            if (areaId != null) {
                predicates.add(cb.equal(root.get("area").get("id"), areaId));
            }
            if (cleanEventType != null) {
                predicates.add(cb.equal(root.get("eventType"), cleanEventType));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (cleanSearch != null) {
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("subjectUserCode")), cleanSearch),
                        cb.like(cb.lower(root.get("subjectFullName")), cleanSearch),
                        cb.like(cb.lower(root.get("cameraCode")), cleanSearch),
                        cb.like(cb.lower(root.get("resolutionNotes")), cleanSearch)
                ));
            }
            predicates.add(cb.greaterThanOrEqualTo(root.get("detectedAt"), start));
            predicates.add(cb.lessThanOrEqualTo(root.get("detectedAt"), end));
            if (!Boolean.TRUE.equals(includeSuperseded)) {
                predicates.add(cb.isFalse(root.get("aiSuperseded")));
            }
            return cb.and(predicates.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };

        org.springframework.data.domain.Page<SecurityIncident> pageResult = incidentRepository.findAll(spec, pageable);
        Map<String, Camera> camerasByCode = batchLoadCameras(pageResult.getContent());
        return pageResult.map(i -> {
            Camera cam = i.getCameraCode() != null ? camerasByCode.get(i.getCameraCode().toUpperCase()) : null;
            if (cam == null) {
                cam = findCameraByCode(i.getCameraCode());
            }
            return mapToDetailResponse(i, cam);
        });
    }

    @Transactional(readOnly = true)
    public List<com.fa26se040.icss.dto.incident.IncidentAreaOptionDto> getIncidentAreaOptions() {
        if (areaRepository == null) {
            return List.of();
        }
        return areaRepository.findByDeletedAtIsNullOrderByNameAsc().stream()
                .map(a -> com.fa26se040.icss.dto.incident.IncidentAreaOptionDto.builder()
                        .id(a.getId())
                        .name(a.getName())
                        .building(a.getBuilding())
                        .build())
                .collect(Collectors.toList());
    }

    private List<SecurityIncident> filterForGuardIfRequested(List<SecurityIncident> list, boolean assignedShiftOnly, String userEmail) {
        if (!assignedShiftOnly || userEmail == null || userEmail.isBlank() || list == null || list.isEmpty()) {
            return list;
        }
        User user = userRepository.findByEmail(userEmail).orElse(null);
        if (user == null || user.getRole() != Role.GUARD) {
            return list;
        }
        return incidentRecipientResolver.filterIncidentsForAssignedShifts(list, user.getId());
    }

    @Transactional
    public IncidentClaimResponse claimIncident(UUID incidentId, String guardEmail) {
        SecurityIncident incident = incidentRepository.findById(incidentId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy sự cố an ninh"));

        if (incident.getStatus() != IncidentStatus.NEW) {
            String claimantName = incident.getClaimedBy() != null ? incident.getClaimedBy().getFullName() : "đồng đội khác";
            throw new IllegalStateException("Sự việc đã được tiếp nhận bởi " + claimantName);
        }

        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản bảo vệ"));

        // V93 (BR-DSP-06): sự cố đang ở bước 1 -> chỉ người có lời mời còn chờ, chưa hết hạn mới nhận được.
        // Đặt SAU kiểm status (giữ 409 khi đã có người nhận). Bước BROADCAST giữ nguyên luật cũ.
        if (incident.getDispatchStage() == IncidentDispatchStage.STEP1 && incidentDispatchService != null
                && !incidentDispatchService.hasActiveOffer(incidentId, guard.getId(), OffsetDateTime.now())) {
            throw new IncidentNotOfferedException("Sự cố đang được mời bảo vệ khác xử lý");
        }

        // G3–G5 (V154): áp cho mọi dispatchStage, sau hai kiểm trên -> 403 kèm mã lỗi riêng
        ensureGuardMayClaim(incident, guard, OffsetDateTime.now());

        try {
            SecurityIncidentAuditSnapshot oldSnap = SecurityIncidentAuditSnapshot.from(incident);
            incident.setStatus(IncidentStatus.CLAIMED);
            incident.setClaimedBy(guard);
            incident.setClaimedAt(OffsetDateTime.now());

            SecurityIncident saved = incidentRepository.saveAndFlush(incident);

            // V93 (K5, BR-DSP-07): lời mời của người nhận -> ACCEPTED, lời mời khác -> CANCELLED + báo sau commit
            if (incidentDispatchService != null) {
                incidentDispatchService.onClaimed(saved.getId(), guard.getId(), saved.getClaimedAt());
            }

            recordIncidentAudit(
                    AuditAction.CLAIM,
                    saved,
                    oldSnap,
                    SecurityIncidentAuditSnapshot.from(saved),
                    "Tiếp nhận xử lý sự cố " + (saved.getCameraCode() != null ? saved.getCameraCode() : ""),
                    guard
            );

            // Sync with all Web & Mobile clients
            Map<String, Object> updatePayload = new HashMap<>();
            updatePayload.put("incidentId", saved.getId());
            updatePayload.put("status", saved.getStatus().name());
            updatePayload.put("claimedById", guard.getId());
            updatePayload.put("claimedByName", guard.getFullName());
            updatePayload.put("claimedByCode", guard.getUserCode());
            updatePayload.put("claimedAt", saved.getClaimedAt());
            updatePayload.put("severity", severityName(saved));
            updatePayload.put("dispatchStage", dispatchStageName(saved));

            // Gửi sau commit: claim bị rollback (vd. lỗi lúc commit) thì web / mobile không thấy trạng thái CLAIMED ảo
            runAfterCommitLogged(saved.getId(), () -> messagingTemplate.convertAndSend("/topic/incidents/updates", updatePayload));
            log.info("Incident [{}] claimed successfully by [{}]", incidentId, guard.getFullName());

            return IncidentClaimResponse.builder()
                    .incidentId(saved.getId())
                    .status(saved.getStatus().name())
                    .message("Tiếp nhận sự vụ thành công")
                    .claimedById(guard.getId())
                    .claimantName(guard.getFullName())
                    .claimedAt(saved.getClaimedAt())
                    .build();

        } catch (OptimisticLockingFailureException e) {
            log.warn("Optimistic locking conflict on claiming incident [{}]: {}", incidentId, e.getMessage());
            // V93 (E2): entity trong persistence context đã bị gán người claim của chính request này -> đọc tên người
            // đã nhận thật từ DB trước; không đọc được thì dùng cách cũ.
            String claimantName = currentClaimerName(incidentId);
            if (claimantName == null) {
                SecurityIncident fresh = incidentRepository.findById(incidentId).orElse(incident);
                claimantName = fresh.getClaimedBy() != null ? fresh.getClaimedBy().getFullName() : "đồng đội khác";
            }
            throw new IllegalStateException("Sự việc vừa được tiếp nhận bởi " + claimantName);
        }
    }

    /**
     * Điều kiện nhận sự cố, theo thứ tự (G3–G5):
     * <ol>
     *   <li>G3: đang trong ca theo C1 (tài khoản bị khoá cũng rơi vào đây) -> {@code INCIDENT_CLAIM_NOT_ON_SHIFT};</li>
     *   <li>G4: không phải người bị camera nhận diện ({@code subjectUserCode}, trim, không phân biệt hoa thường)
     *   -> {@code INCIDENT_CLAIM_SUBJECT_CONFLICT};</li>
     *   <li>G5: số sự cố CLAIMED đang giữ &lt; INCIDENT_CLAIM_MAX_CONCURRENT -> {@code INCIDENT_CLAIM_LIMIT_REACHED}.
     *   Repository chưa inject (test dựng thủ công) thì bỏ qua bước này như các luồng dispatch khác.</li>
     * </ol>
     */
    private void ensureGuardMayClaim(SecurityIncident incident, User guard, OffsetDateTime now) {
        if (!incidentRecipientResolver.isGuardOnShift(guard, now)) {
            throw new IncidentClaimNotAllowedException(IncidentClaimNotAllowedException.NOT_ON_SHIFT,
                    "Bạn không trong ca trực nên không thể nhận sự cố này");
        }
        String subject = incident.getSubjectUserCode();
        if (subject != null && !subject.isBlank() && guard.getUserCode() != null
                && subject.trim().equalsIgnoreCase(guard.getUserCode().trim())) {
            throw new IncidentClaimNotAllowedException(IncidentClaimNotAllowedException.SUBJECT_CONFLICT,
                    "Bạn là người bị camera nhận diện trong sự cố này nên không thể tự nhận xử lý");
        }
        if (incidentDispatchQueryRepository != null) {
            int max = claimMaxConcurrent();
            long holding = incidentDispatchQueryRepository.countClaimedByGuard(guard.getId());
            if (holding >= max) {
                throw new IncidentClaimNotAllowedException(IncidentClaimNotAllowedException.LIMIT_REACHED,
                        String.format("Bạn đang xử lý %d sự cố (tối đa %d cùng lúc). Hãy hoàn tất sự cố đang giữ trước khi nhận thêm",
                                holding, max));
            }
        }
    }

    /** G5: INCIDENT_CLAIM_MAX_CONCURRENT; service chưa inject cấu hình (test dựng thủ công) -> mặc định. */
    private int claimMaxConcurrent() {
        if (systemConfigService == null) {
            return Integer.parseInt(com.fa26se040.icss.enums.ConfigKey.INCIDENT_CLAIM_MAX_CONCURRENT.getDefaultValue());
        }
        return systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.INCIDENT_CLAIM_MAX_CONCURRENT);
    }

    @Transactional
    public IncidentDetailResponse resolveIncident(UUID incidentId, IncidentResolveRequest request, String guardEmail) {
        SecurityIncident incident = incidentRepository.findById(incidentId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy sự cố an ninh"));

        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản bảo vệ"));

        // Validation 1: Incident must not be in NEW status
        if (incident.getStatus() == IncidentStatus.NEW) {
            throw new IllegalStateException("Cần tiếp nhận sự cố trước khi xử lý");
        }

        // Validation 2: Incident must not already be resolved
        if (incident.getStatus().name().startsWith("RESOLVED")) {
            throw new IllegalStateException("Sự cố này đã được xử lý");
        }

        // Validation 3: Only the claiming guard can resolve the incident
        if (incident.getClaimedBy() == null || !incident.getClaimedBy().getEmail().equalsIgnoreCase(guardEmail)) {
            throw new AccessDeniedException("Bạn không phải người tiếp nhận sự cố này");
        }

        // Validation 4: Kiểm tra kết quả (outcome) và biện pháp (resolutionCategory) không mâu thuẫn -> 400 INVALID_STATE
        if (request.getOutcome() == null || request.getResolutionCategory() == null) {
            throw new IllegalStateException("Kết quả và biện pháp xử lý không được để trống");
        }
        if (!isAllowed(request.getOutcome(), request.getResolutionCategory())) {
            throw new IllegalStateException(
                    incompatibleResolutionMessage(request.getOutcome(), request.getResolutionCategory())
            );
        }
        // G2: chưa đến nơi ở khu Bảo mật cao -> 409; bác bỏ FALSE_ALARM sự cố vật thể thiếu lý do -> VALIDATION_ERROR
        IncidentOnSiteService.ensureResolvable(incident, request);

        SecurityIncidentAuditSnapshot oldSnap = SecurityIncidentAuditSnapshot.from(incident);

        IncidentStatus newStatus = request.getOutcome() == IncidentOutcome.VERIFIED
                ? IncidentStatus.RESOLVED_VERIFIED
                : IncidentStatus.RESOLVED_DISMISSED;

        incident.setStatus(newStatus);
        incident.setOutcome(request.getOutcome());
        incident.setResolutionCategory(request.getResolutionCategory());
        incident.setResolutionNotes(request.getResolutionNotes());
        incident.setEvidenceImageUrl(request.getEvidenceImageUrl());
        IncidentOnSiteService.applyFalseAlarmReason(incident, request);
        incident.setResolvedBy(guard);
        incident.setResolvedAt(OffsetDateTime.now());

        SecurityIncident saved = incidentRepository.saveAndFlush(incident);

        String resolveReason = request.getResolutionNotes() != null && !request.getResolutionNotes().isBlank()
                ? request.getResolutionNotes().trim()
                : (request.getResolutionCategory() != null ? request.getResolutionCategory().name() : "Đóng sự cố");
        recordIncidentAudit(
                AuditAction.RESOLVE,
                saved,
                oldSnap,
                SecurityIncidentAuditSnapshot.from(saved),
                resolveReason,
                guard
        );

        // Sync with all Web & Mobile clients
        Map<String, Object> updatePayload = new HashMap<>();
        updatePayload.put("incidentId", saved.getId());
        updatePayload.put("status", saved.getStatus().name());
        updatePayload.put("outcome", saved.getOutcome().name());
        updatePayload.put("resolutionCategory", saved.getResolutionCategory().name());
        updatePayload.put("resolutionNotes", hideInternalIds(saved.getResolutionNotes()));
        updatePayload.put("resolvedById", guard.getId());
        updatePayload.put("resolvedByName", guard.getFullName());
        updatePayload.put("resolvedByCode", guard.getUserCode());
        updatePayload.put("resolvedAt", saved.getResolvedAt());
        updatePayload.put("severity", severityName(saved));
        updatePayload.put("dispatchStage", dispatchStageName(saved));

        // Gửi sau commit: đóng sự cố bị rollback thì web / mobile không thấy trạng thái đã đóng ảo
        runAfterCommitLogged(saved.getId(), () -> messagingTemplate.convertAndSend("/topic/incidents/updates", updatePayload));
        log.info("Incident [{}] resolved with status [{}] by [{}]", incidentId, newStatus, guard.getFullName());

        return mapToDetailResponse(saved);
    }

    /** Dispatch a new round for the same incident, without replaying ingest or its recording side effects. */
    IncidentDetailResponse redispatchReleasedIncident(SecurityIncident incident, SecurityIncidentAuditSnapshot before,
                                                       User guard, OffsetDateTime now) {
        UUID id = incident.getId();
        if (incidentDispatchService != null) {
            incidentDispatchService.cancelPendingOffersForClosedIncident(id, now);
        }
        boolean dispatchEnabled = incidentDispatchService != null && incidentDispatchService.isEnabled();
        List<IncidentDispatchOffer> offers = dispatchEnabled ? newOffersAfterRelease(incident, now) : List.of();
        boolean broadcast = offers.isEmpty();
        incident.setDispatchStage(broadcast ? IncidentDispatchStage.BROADCAST : IncidentDispatchStage.STEP1);
        incident.setBroadcastAt(broadcast ? now : null);
        SecurityIncident saved = incidentRepository.saveAndFlush(incident);

        Camera camera = findCameraByCode(saved.getCameraCode());
        IncidentDetailResponse response = mapToDetailResponse(saved, camera);
        GuardRecipients recipients = broadcast ? resolveGuardRecipients(saved, now) : null;
        int guardCount = broadcast ? countReachableOnDutyGuards(recipients) : offers.size();
        incidentEscalationRepository.ensureForIncident(id, now, guardCount);
        incidentEscalationRepository.reopenAfterRelease(id, now, guardCount);

        recordIncidentAudit(AuditAction.REVOKE, saved, before, SecurityIncidentAuditSnapshot.from(saved),
                "Trả lại sự cố đang tiếp nhận", guard);

        Map<String, Object> update = new HashMap<>();
        update.put("incidentId", id);
        update.put("status", IncidentStatus.NEW.name());
        update.put("claimedById", null);
        update.put("claimedByName", null);
        update.put("claimedByCode", null);
        update.put("claimedAt", null);
        update.put("onSiteAt", null);
        update.put("onSiteById", null);
        update.put("onSiteByName", null);
        update.put("requiresOnSite", saved.isRequiresOnSite());
        update.put("onSiteMethod", null);
        update.put("onSiteManualReason", null);
        update.put("onSiteCrosscheck", null);
        update.put("severity", severityName(saved));
        update.put("dispatchStage", dispatchStageName(saved));
        runAfterCommitLogged(id, () -> messagingTemplate.convertAndSend("/topic/incidents/updates", update));
        if (broadcast) {
            String location = saved.getArea() != null ? saved.getArea().getName() : (camera != null ? camera.getName() : null);
            runAfterCommitLogged(id, () -> sendIngestAlerts(saved, response, recipients, location, saved.getBuilding()));
        } else {
            response.setWsPushedAt(OffsetDateTime.now(ZoneOffset.UTC));
            incidentDispatchService.sendOffersAfterCommit(offers, response);
        }
        if (dispatchEnabled) {
            incidentDispatchService.sendCriticalNoticeIfConfigured(saved);
        }
        return response;
    }

    private List<IncidentDispatchOffer> newOffersAfterRelease(SecurityIncident incident, OffsetDateTime now) {
        IncidentDispatchPolicy policy;
        List<User> invited;
        try {
            policy = incidentDispatchService.policyFor(incident.getSeverity()).orElse(null);
            if (policy == null || policy.getStep1Size() == null || policy.getStep1Size() <= 0) {
                return List.of();
            }
            invited = incidentDispatchService.selectStep1Guards(incident, policy, now);
        } catch (Exception ex) {
            rethrowIfTransactionRollbackOnly(ex);
            log.error("[DISPATCH] incident={}: lỗi chọn bảo vệ sau khi trả lại, phát cảnh báo toàn bộ", incident.getId(), ex);
            return List.of();
        }
        return invited.isEmpty() ? List.of() : incidentDispatchService.createOffers(incident, invited, policy, now);
    }

    private void recordIncidentAudit(AuditAction action, SecurityIncident incident,
                                     SecurityIncidentAuditSnapshot oldSnap, SecurityIncidentAuditSnapshot newSnap,
                                     String reason, User actor) {
        if (auditService == null || incident == null || incident.getId() == null) {
            return;
        }
        User subjectUser = null;
        if (incident.getSubjectUserCode() != null && !incident.getSubjectUserCode().isBlank()) {
            subjectUser = userRepository.findByUserCode(incident.getSubjectUserCode()).orElse(null);
        }
        auditService.record(
                AuditTargetType.SECURITY_INCIDENT,
                action,
                incident.getId().toString(),
                incident.getArea(),
                subjectUser,
                oldSnap,
                newSnap,
                truncate(reason, 500),
                actor != null ? AuditActor.user(actor) : null
        );
    }

    private Map<String, Camera> batchLoadCameras(List<SecurityIncident> list) {
        Map<String, Camera> camerasByCode = new HashMap<>();
        if (list == null || list.isEmpty() || cameraRepository == null) {
            return camerasByCode;
        }
        java.util.Set<String> codes = list.stream()
                .map(SecurityIncident::getCameraCode)
                .filter(c -> c != null && !c.isBlank())
                .collect(Collectors.toSet());
        if (!codes.isEmpty()) {
            List<Camera> found = cameraRepository.findByCameraCodeIn(codes);
            if (found != null) {
                for (Camera c : found) {
                    if (c.getCameraCode() != null) {
                        camerasByCode.put(c.getCameraCode().toUpperCase(), c);
                    }
                }
            }
        }
        return camerasByCode;
    }

    private List<IncidentDetailResponse> mapToDetailResponses(List<SecurityIncident> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        Map<String, Camera> camerasByCode = batchLoadCameras(list);
        return list.stream()
                .map(i -> {
                    Camera cam = i.getCameraCode() != null ? camerasByCode.get(i.getCameraCode().toUpperCase()) : null;
                    if (cam == null) {
                        cam = findCameraByCode(i.getCameraCode());
                    }
                    return mapToDetailResponse(i, cam);
                })
                .collect(Collectors.toList());
    }

    private Camera findCameraByCode(String cameraCode) {
        if (cameraRepository == null || cameraCode == null || cameraCode.isBlank()) {
            return null;
        }
        return cameraRepository.findByCameraCode(cameraCode).orElse(null);
    }

    private IncidentDetailResponse mapToDetailResponse(SecurityIncident i) {
        return mapToDetailResponse(i, findCameraByCode(i.getCameraCode()));
    }

    private IncidentDetailResponse mapToDetailResponse(SecurityIncident i, Camera cam) {
        Integer effectiveFloorOrder = resolveEffectiveFloorOrder(i.getArea(), cam);
        return IncidentDetailResponse.builder()
                .id(i.getId())
                .eventId(i.getEventId())
                .cameraCode(i.getCameraCode())
                .cameraName(cam != null ? cam.getName() : null)
                .cameraType(cam != null ? cam.getCameraType() : null)
                .areaId(i.getArea() != null ? i.getArea().getId() : null)
                .areaName(i.getArea() != null ? i.getArea().getName() : null)
                .building(i.getBuilding())
                .floor(resolveFloorDisplay(i.getArea(), cam, i.getBuilding(), effectiveFloorOrder))
                .mapLatitude(cam != null ? cam.getMapLatitude() : null)
                .mapLongitude(cam != null ? cam.getMapLongitude() : null)
                .mapFloorOrder(effectiveFloorOrder)
                .eventType(i.getEventType())
                .imageUrl(i.getImageUrl())
                .detectedAt(i.getDetectedAt())
                .status(i.getStatus())
                .claimedById(i.getClaimedBy() != null ? i.getClaimedBy().getId() : null)
                .claimedByName(i.getClaimedBy() != null ? i.getClaimedBy().getFullName() : null)
                .claimedByCode(i.getClaimedBy() != null ? i.getClaimedBy().getUserCode() : null)
                .claimedAt(i.getClaimedAt())
                .resolvedById(i.getResolvedBy() != null ? i.getResolvedBy().getId() : null)
                .resolvedByName(i.getResolvedBy() != null ? i.getResolvedBy().getFullName() : null)
                .resolvedByCode(i.getResolvedBy() != null ? i.getResolvedBy().getUserCode() : null)
                .resolvedAt(i.getResolvedAt())
                .outcome(i.getOutcome())
                .resolutionCategory(i.getResolutionCategory())
                .resolutionNotes(hideInternalIds(i.getResolutionNotes()))
                .evidenceImageUrl(i.getEvidenceImageUrl())
                .radioChannel("Kênh " + (i.getBuilding() != null ? i.getBuilding() : "Chính"))
                .severity(i.getSeverity())
                .dispatchStage(i.getDispatchStage())
                .repeatCount(i.getRepeatCount() != null ? i.getRepeatCount() : 1)
                .verificationStatus(i.getVerificationStatus())
                .aiProfileVersion(i.getAiProfileVersion())
                .subjectUserCode(displaySubjectCode(i.getSubjectUserCode()))
                .subjectFullName(i.getSubjectFullName())
                .requiresOnSite(i.isRequiresOnSite())
                .onSiteAt(i.getOnSiteAt())
                .onSiteByName(i.getOnSiteBy() != null ? i.getOnSiteBy().getFullName() : null)
                .onSiteMethod(i.getOnSiteMethod())
                .onSiteManualReason(i.getOnSiteManualReason())
                .onSiteManualImageKey(i.getOnSiteManualImageKey())
                .onSiteCrosscheck(i.getOnSiteCrosscheck())
                .falseAlarmReason(i.getFalseAlarmReason())
                .aiSuperseded(i.isAiSuperseded())
                .mergedIntoIncidentId(i.getMergedIntoIncidentId())
                .relatedEvents(relatedEventsOf(i))
                .build();
    }

    private static OffsetDateTime parseOptionalTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(raw.trim()).atZone(ZoneOffset.UTC).toOffsetDateTime();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private void logNfrTrace(IncidentDetailResponse response) {
        if (response == null) {
            return;
        }
        OffsetDateTime frameCaptured = response.getFrameCapturedAt();
        OffsetDateTime mqttPublished = response.getMqttPublishedAt();
        OffsetDateTime mqttReceived = response.getMqttReceivedAt();
        OffsetDateTime wsPushed = response.getWsPushedAt();
        Long captureToMqttMs = diffMs(frameCaptured, mqttPublished);
        Long mqttTransportMs = diffMs(mqttPublished, mqttReceived);
        Long backendToWsMs = diffMs(mqttReceived, wsPushed);
        Long e2eMs = diffMs(frameCaptured, wsPushed);
        log.info("[NFR-TRACE] incidentId={} eventId={} cameraCode={} eventType={} frameCapturedAt={} mqttPublishedAt={} mqttReceivedAt={} wsPushedAt={} captureToMqttMs={} mqttTransportMs={} backendToWsMs={} e2eMs={}",
                response.getId(), response.getEventId(), response.getCameraCode(), response.getEventType(),
                frameCaptured, mqttPublished, mqttReceived, wsPushed,
                captureToMqttMs, mqttTransportMs, backendToWsMs, e2eMs);
    }

    private static Long diffMs(OffsetDateTime from, OffsetDateTime to) {
        if (from == null || to == null) {
            return null;
        }
        return java.time.Duration.between(from, to).toMillis();
    }

    private static String resolveBuildingName(Area area, Camera camera) {
        if (area != null && area.getBuilding() != null && !area.getBuilding().isBlank()) {
            return area.getBuilding().trim();
        }
        if (area != null && area.getFloorEntity() != null && area.getFloorEntity().getBuilding() != null
                && area.getFloorEntity().getBuilding().getName() != null
                && !area.getFloorEntity().getBuilding().getName().isBlank()) {
            return area.getFloorEntity().getBuilding().getName().trim();
        }
        if (camera != null && camera.getMapBuilding() != null && !camera.getMapBuilding().isBlank()) {
            return camera.getMapBuilding().trim();
        }
        return null;
    }

    private static Integer resolveEffectiveFloorOrder(Area area, Camera cam) {
        if (cam != null && cam.getMapFloorOrder() != null) {
            return cam.getMapFloorOrder();
        }
        if (area != null && area.getFloorEntity() != null) {
            return area.getFloorEntity().getFloorOrder();
        }
        return null;
    }

    private String resolveFloorDisplay(Area area, Camera cam, String building, Integer floorOrder) {
        if (area != null) {
            if (area.getFloor() != null && !area.getFloor().isBlank()) {
                return area.getFloor().trim();
            }
            if (area.getFloorEntity() != null && area.getFloorEntity().getName() != null
                    && !area.getFloorEntity().getName().isBlank()) {
                return area.getFloorEntity().getName().trim();
            }
        }
        if (floorOrder == null) {
            return null;
        }
        String lookupBuilding = (cam != null && cam.getMapBuilding() != null && !cam.getMapBuilding().isBlank())
                ? cam.getMapBuilding()
                : building;
        if (floorRepository != null && lookupBuilding != null && !lookupBuilding.isBlank()) {
            try {
                for (Floor f : floorRepository.findAllActiveFloors()) {
                    if (f.getBuilding() != null
                            && com.fa26se040.icss.util.StringNormalizer.matchesBuildingName(lookupBuilding, f.getBuilding().getName())
                            && java.util.Objects.equals(f.getFloorOrder(), floorOrder)) {
                        return f.getName();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return floorOrder == 0 ? "Tầng Trệt" : "Tầng " + floorOrder;
    }

    /**
     * V90 (BR-SEV-01): mức độ của sự cố mới. Resolver chưa được inject (test dựng service thủ công) hoặc lỗi tầng Java
     * -> NULL, ingest chạy tiếp như trước V90.
     */
    private IncidentSeverity resolveSeverity(String eventType, AreaLevel areaLevel, String locationName, OffsetDateTime at) {
        if (incidentSeverityResolver == null) {
            return null;
        }
        try {
            return incidentSeverityResolver.resolve(eventType, areaLevel, at);
        } catch (Exception e) {
            log.error("Không tính được severity cho sự cố loại [{}] tại [{}]: {}", eventType, locationName, e.getMessage(), e);
            return null;
        }
    }

    /** V93: tên dispatch stage trong map gửi /topic/incidents/updates. */
    private static String dispatchStageName(SecurityIncident incident) {
        return incident.getDispatchStage() != null ? incident.getDispatchStage().name() : null;
    }

    /** V90: tên severity trong map gửi /topic/incidents/updates; sự cố cũ -> null. */
    private static String severityName(SecurityIncident incident) {
        return incident.getSeverity() != null ? incident.getSeverity().name() : null;
    }

    /**
     * Miễn cảnh báo xâm nhập ban đêm (PERSON_INTRUSION) cho bảo vệ:
     * <ul>
     *   <li>C1: bảo vệ phải đang trong ca ({@link IncidentRecipientResolver#isGuardOnShift}); tài khoản bị khoá / xoá mềm
     *   hoặc ca SCHEDULED đã quá khung nhận ca thì không miễn;</li>
     *   <li>G1: miễn trên toàn khuôn viên, không so khu vực hay toà của ca;</li>
     *   <li>G2: {@code area} là khu vực của sự cố; khu có cấp truy cập cao hơn cấp của bảo vệ thì không miễn.</li>
     * </ul>
     */
    private boolean isGuardOnShift(UUID guardId, OffsetDateTime at, Area area) {
        if (guardId == null || at == null) {
            return false;
        }
        User guard = userRepository.findById(guardId).orElse(null);
        if (guard == null || !incidentRecipientResolver.isGuardOnShift(guard, at)) {
            return false;
        }
        if (area != null && area.getAreaAccessLevel() != null) {
            int guardLevel = guard.getAccessLevel() != null ? guard.getAccessLevel() : 0;
            if (guardLevel < area.getAreaAccessLevel()) {
                return false;
            }
        }
        return true;
    }

@lombok.AllArgsConstructor
    private static class ExtractedPersonInfo {
        final String userCode;
        final String fullName;
        final boolean isExistingUser;
        final User user;
    }

    /**
     * Trích xuất thông tin người dùng linh hoạt từ chuỗi chi tiết sự cố do AI gửi về.
     * Hỗ trợ định dạng chuẩn: ": Họ Tên (MÃ_SỐ) tại..." hoặc mọi mã trong ngoặc đơn (NV001, SE194249, GUEST-xxx,...)
     */
    private ExtractedPersonInfo extractPersonInfo(String cleanDetails) {
        if (cleanDetails == null || cleanDetails.isBlank()) {
            return new ExtractedPersonInfo("UNKNOWN", "Người lạ / Chưa rõ mặt", false, null);
        }

        // 1. Bắt cấu trúc chuẩn do AI Engine sinh ra: ": [Tên Người] ([MÃ_NGƯỜI_DÙNG])"
        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile(":\\s*([^():\\n]+?)\\s*\\(([A-Za-z0-9_.-]+)\\)").matcher(cleanDetails);
        if (m1.find()) {
            String candidateName = m1.group(1).trim();
            String candidateCode = m1.group(2).trim();
            Optional<User> uOpt = userRepository.findByUserCodeAndDeletedAtIsNull(candidateCode);
            if (uOpt.isPresent()) {
                return new ExtractedPersonInfo(uOpt.get().getUserCode(), uOpt.get().getFullName(), true, uOpt.get());
            }
            // Không tìm thấy trong User DB (ví dụ: đã xóa mềm hoặc mã khách / mã ngoài)
            return new ExtractedPersonInfo(candidateCode, candidateName.isBlank() ? "Người lạ / Chưa rõ mặt" : candidateName, false, null);
        }

        // 2. Fallback: Tìm mã trong ngoặc đơn bất kỳ nếu khớp với mã User trong hệ thống
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("\\(([A-Za-z0-9_.-]+)\\)").matcher(cleanDetails);
        while (m2.find()) {
            String candidate = m2.group(1).trim();
            Optional<User> uOpt = userRepository.findByUserCodeAndDeletedAtIsNull(candidate);
            if (uOpt.isPresent()) {
                return new ExtractedPersonInfo(uOpt.get().getUserCode(), uOpt.get().getFullName(), true, uOpt.get());
            }
        }

        return new ExtractedPersonInfo("UNKNOWN", "Người lạ / Chưa rõ mặt", false, null);
    }

    /**
     * M5: Parse thời điểm phát hiện sự cố (detected_at) từ payload AI.
     * Chấp nhận định dạng ISO-8601 có hoặc không có mili giây, 'Z' hoặc offset (+07:00).
     * Nếu thiếu, sai định dạng, hoặc lệch quá xa server time (tương lai > 5 phút hoặc quá khứ > 24 giờ),
     * hệ thống sẽ fallback về now và log WARN.
     */
    public OffsetDateTime parseDetectedAt(String rawDetectedAt) {
        return parseDetectedAt(rawDetectedAt, OffsetDateTime.now());
    }

    public OffsetDateTime parseDetectedAt(String rawDetectedAt, OffsetDateTime now) {
        if (rawDetectedAt == null || rawDetectedAt.isBlank()) {
            log.warn("detected_at trong cảnh báo bị rỗng/null, dùng thời gian hiện tại của server: {}", now);
            return now;
        }

        OffsetDateTime parsed;
        try {
            parsed = OffsetDateTime.parse(rawDetectedAt.trim());
        } catch (DateTimeParseException e) {
            try {
                parsed = LocalDateTime.parse(rawDetectedAt.trim()).atZone(ZoneOffset.UTC).toOffsetDateTime();
            } catch (Exception ex) {
                log.warn("detected_at [{}] sai định dạng ISO-8601, dùng thời gian hiện tại của server {}: {}",
                        rawDetectedAt, now, e.getMessage());
                return now;
            }
        }

        if (parsed.isAfter(now.plusMinutes(5))) {
            log.warn("detected_at [{}] lệch về tương lai > 5 phút so với server time [{}], dùng thời gian hiện tại của server",
                    parsed, now);
            return now;
        }

        if (parsed.isBefore(now.minusHours(24))) {
            log.warn("detected_at [{}] quá cũ (> 24 giờ) so với server time [{}], dùng thời gian hiện tại của server",
                    parsed, now);
            return now;
        }

        return parsed;
    }

    /**
     * Chuẩn hoá loại sự kiện về 5 nhãn (quyết định 03/11). Vẫn nhận tên cũ để AI bản cũ không làm hỏng luồng sự cố;
     * sai khung giờ (ACCESS_OUT_OF_TIME / OUT_OF_TIME) tính như vào trái phép. Loại khác (vd CAMERA_TAMPERING) giữ nguyên.
     */
    public static String normalizeEventType(String rawEventType) {
        if (rawEventType == null) {
            return null;
        }
        return switch (rawEventType) {
            case "AFTER_HOURS", "AFTER_HOURS_PRESENCE", "AFTER_HOURS_ACCESS", "INTRUSION", "PERSON_INTRUSION" -> "PERSON_INTRUSION";
            case "UNAUTHORIZED", "UNAUTHORIZED_ACCESS", "ACCESS_OUT_OF_TIME", "OUT_OF_TIME", "UNAUTHORIZED_PERSON" -> "UNAUTHORIZED_PERSON";
            case "UNKNOWN", "UNKNOWN_IDENTITY", "UNKNOWN_PERSON" -> "UNKNOWN_PERSON";
            case "SUSPICIOUS_MOTION", "CAMOUFLAGE", "MOVING_OBJECT", "SUSPICIOUS_MOVING_OBJECT" -> "SUSPICIOUS_MOVING_OBJECT";
            case "ANIMAL_INTRUSION", "ANIMAL_DETECTED", "ANIMAL" -> "ANIMAL_INTRUSION";
            case "DISGUISED_PERSON", "MASKED_PERSON", "FACE_OCCLUDED" -> "DISGUISED_PERSON";
            case "FACE_SPOOF", "FACE_SPOOFING", "SPOOF" -> "FACE_SPOOF";
            case "TAILGATING", "TAILGATING_SUSPECTED" -> "TAILGATING";
            case "AUTHORIZED_ACCESS", "AUTHORIZED_PERSON" -> "AUTHORIZED_PERSON";
            default -> rawEventType;
        };
    }

    public void triggerIncidentRecordingStart(SecurityIncident incident) {
        if (incident == null) return;
        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            // Trên kiến trúc Cloud-Edge, Edge AI đã chủ động bật ghi hình sự cố ngay tại 0ms khi phát hiện (theo event_id)
            return;
        }
        if (incident == null || aiServiceUrl == null || aiServiceUrl.isBlank()) return;
        String incidentIdStr = incident.getId() != null ? incident.getId().toString() : "";
        String cameraCode = incident.getCameraCode();
        if (cameraCode == null || cameraCode.isBlank()) {
            log.warn("⚠️ Bỏ qua kích hoạt ghi hình sự cố [{}] vì thiếu cameraCode", incidentIdStr);
            return;
        }
        String eventType = incident.getEventType() != null ? incident.getEventType() : "SECURITY_INCIDENT";
        String details = incident.getResolutionNotes() != null ? incident.getResolutionNotes() : "";
        String url = aiServiceUrl + "/api/v1/incident-recording/start";

        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> req = Map.of(
                        "incident_id", incidentIdStr,
                        "camera_code", cameraCode,
                        "event_type", eventType,
                        "details", details
                );
                restTemplate.postForObject(url, req, Map.class);
                log.info("🚨 [IncidentService] Đã kích hoạt ghi hình sự cố [{}] camera [{}] sang AI Service",
                        incidentIdStr, cameraCode);
            } catch (Exception ex) {
                log.warn("⚠️ Không thể gửi tín hiệu ghi hình sự cố sang AI service: {}", ex.getMessage());
            }
        });
    }

    public void triggerIncidentRecordingStop(UUID incidentId) {
        triggerIncidentRecordingStop(incidentId != null ? incidentId.toString() : null);
    }

    /** Dừng ghi hình khi đã biết sẵn eventId (dùng khi sự cố tạm bị xoá khỏi DB trước lúc afterCommit chạy). */
    public void triggerIncidentRecordingStop(UUID incidentId, String eventId) {
        String idStr = incidentId != null ? incidentId.toString() : null;
        if (eventId == null || eventId.isBlank()) {
            triggerIncidentRecordingStop(idStr);
            return;
        }
        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishIncidentStopCommand(eventId, false);
            if (idStr != null && !eventId.equals(idStr)) {
                edgeMqttControlService.publishIncidentStopCommand(idStr, false);
            }
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        triggerIncidentRecordingStopRest(idStr);
    }

    public void triggerIncidentRecordingStop(String incidentId) {
        String effectiveIncidentKey = incidentId;
        if (incidentId != null && !incidentId.isBlank()) {
            try {
                UUID parsedId = UUID.fromString(incidentId.trim());
                Optional<SecurityIncident> found = incidentRepository.findById(parsedId);
                if (found.isPresent() && found.get().getEventId() != null && !found.get().getEventId().isBlank()) {
                    effectiveIncidentKey = found.get().getEventId();
                }
            } catch (IllegalArgumentException ignored) {
                // incidentId không phải UUID DB mà là event_id trực tiếp -> giữ nguyên
            }
        }

        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishIncidentStopCommand(effectiveIncidentKey, false);
            if (effectiveIncidentKey != null && !effectiveIncidentKey.equals(incidentId) && incidentId != null && !incidentId.isBlank()) {
                edgeMqttControlService.publishIncidentStopCommand(incidentId, false);
            }
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        triggerIncidentRecordingStopRest(incidentId);
    }

    private void triggerIncidentRecordingStopRest(String incidentId) {
        if (aiServiceUrl == null || aiServiceUrl.isBlank()) return;
        String url = aiServiceUrl + "/api/v1/incident-recording/stop";
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> req = (incidentId != null && !incidentId.isBlank())
                        ? Map.of("incident_id", incidentId)
                        : Map.of("stop_all", true);
                restTemplate.postForObject(url, req, Map.class);
                log.info("🛑 [IncidentService] Đã gửi tín hiệu dừng ghi hình sự cố [{}] sang AI Service", incidentId);
            } catch (Exception ex) {
                log.warn("⚠️ Không thể gửi tín hiệu dừng ghi hình sự cố sang AI service: {}", ex.getMessage());
            }
        });
    }

    public void triggerAllIncidentRecordingsStop() {
        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishIncidentStopCommand(null, true);
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        if (aiServiceUrl == null || aiServiceUrl.isBlank()) return;
        String url = aiServiceUrl + "/api/v1/incident-recording/stop";
        CompletableFuture.runAsync(() -> {
            try {
                restTemplate.postForObject(url, Map.of("stop_all", true), Map.class);
                log.info("🛑 [IncidentService] Đã gửi tín hiệu dừng tất cả phiên ghi hình sự cố sang AI Service");
            } catch (Exception ex) {
                log.warn("⚠️ Không thể gửi tín hiệu dừng toàn bộ ghi hình sự cố sang AI service: {}", ex.getMessage());
            }
        });
    }
}
