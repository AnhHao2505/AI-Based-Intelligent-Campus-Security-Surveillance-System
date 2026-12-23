package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse;
import com.fa26se040.icss.dto.accesslog.CameraAccessLogResponse;
import com.fa26se040.icss.dto.accesslog.CameraAccessLogStatsResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.CameraAccessLog;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.CameraAccessLogRepository;
import com.fa26se040.icss.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class CameraAccessLogService {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Pattern ROI_PREFIX_PATTERN = Pattern.compile("\\[VÀO ROI:[^\\]]*]\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern SYSTEM_TAG_PATTERN = Pattern.compile("\\[[A-Z0-9_]+]\\s*");

    private final CameraAccessLogRepository cameraAccessLogRepository;
    private final AreaRepository areaRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final SystemConfigService systemConfigService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.entry-log-debounce-seconds:30}")
    private int entryLogDebounceSeconds = TechnicalDefaults.ENTRY_LOG_DEBOUNCE_SECONDS;

    // Bộ nhớ đệm in-memory Debounce (Key: cameraCode:userCode[:outcome][:ENTRY] -> Expire Epoch Seconds)
    private final Map<String, Long> debounceCache = new ConcurrentHashMap<>();
    // Khoá theo (cameraCode:userCode) để tránh race condition khi 2 luồng AI gọi ghi log cùng mili-giây
    private final Map<String, Object> debounceLocks = new ConcurrentHashMap<>();

    /**
     * Ghi nhận lượt quét ra vào từ camera (có cơ chế debounce chống spam, số giây đọc từ ENTRY_LOG_DEBOUNCE_SECONDS).
     * Kiểm tra debounce TRƯỚC khi mở giao dịch REQUIRES_NEW để lượt bị bỏ qua không chiếm kết nối DB.
     */
    public CameraAccessLogResponse recordAccessLog(CheckCameraEntryResponse entryResponse, OffsetDateTime at) {
        return recordAccessLog(entryResponse, at, null);
    }

    /**
     * Ghi nhật ký cho sự cố không phải người (động vật / vật thể bất thường): objectResult là kết quả ghi thẳng,
     * không qua classifyResult, không gắn user. Khoá debounce tách theo loại nên động vật, vật thể và người lạ
     * (cùng mã UNKNOWN) không chặn nhau.
     *
     * @param objectResult null (lượt của người, như bản 2 tham số), ANIMAL_INTRUSION hoặc SUSPICIOUS_MOVING_OBJECT
     */
    public CameraAccessLogResponse recordAccessLog(CheckCameraEntryResponse entryResponse, OffsetDateTime at,
                                                   AccessResult objectResult) {
        if (objectResult != null && objectResult != AccessResult.ANIMAL_INTRUSION
                && objectResult != AccessResult.SUSPICIOUS_MOVING_OBJECT) {
            throw new IllegalArgumentException("objectResult chỉ nhận ANIMAL_INTRUSION hoặc SUSPICIOUS_MOVING_OBJECT: " + objectResult);
        }
        if (entryResponse == null || entryResponse.getCameraCode() == null) {
            return null;
        }

        final OffsetDateTime effectiveAt = at != null ? at : OffsetDateTime.now();

        String cameraCode = entryResponse.getCameraCode();
        String userCode = (objectResult == null && entryResponse.getUserCode() != null && !entryResponse.getUserCode().isBlank())
                ? entryResponse.getUserCode()
                : "UNKNOWN";
        // Chủ thể của khoá debounce: người theo mã, động vật / vật thể theo loại (tiền tố không trùng mã người)
        String debounceSubject = objectResult != null ? "#OBJECT:" + objectResult.name() : userCode;

        // Bỏ qua ghi log khi ra khỏi ROI (chức năng log out ROI đã được xoá)
        if (entryResponse.getReason() != null && (
                entryResponse.getReason().startsWith("[RA KHỎI ROI") ||
                entryResponse.getReason().toLowerCase().contains("rời khu vực") ||
                entryResponse.getReason().toLowerCase().contains("rời khỏi")
        )) {
            log.info("Bỏ qua ghi nhật ký ra khỏi ROI: camera=[{}], user=[{}], reason=[{}]", cameraCode, userCode, entryResponse.getReason());
            return null;
        }

        // 1. Kiểm tra Debounce chống spam, khoá theo kết quả ALLOWED/DENIED để log chuyển trạng thái không bị nuốt.
        // Lượt nhận diện thường bị chặn bởi mọi log cùng kết quả (thường hoặc vào ROI) trong cửa sổ debounce;
        // log vào ROI chỉ bị chặn bởi log vào ROI trước đó, nên nhãn [VÀO ROI] không bị lượt nhận diện thường nuốt.
        boolean isRoiEntry = entryResponse.getReason() != null && entryResponse.getReason().startsWith("[VÀO ROI");
        String outcome = entryResponse.isAllowed() ? "ALLOWED" : "DENIED";
        String oppositeOutcome = entryResponse.isAllowed() ? "DENIED" : "ALLOWED";
        String baseKey = cameraCode + ":" + debounceSubject + ":" + outcome;
        String cacheKey = isRoiEntry ? baseKey + ":ENTRY" : baseKey;
        long nowEpoch = effectiveAt.toEpochSecond();
        int debounceSeconds = entryLogDebounceSeconds;
        Object lock = debounceLocks.computeIfAbsent(cameraCode + ":" + debounceSubject, k -> new Object());
        synchronized (lock) {
            Long lastSeen = debounceCache.get(cacheKey);
            if (lastSeen != null && (nowEpoch - lastSeen) < debounceSeconds) {
                log.info("Debounce: Bỏ qua ghi log trùng lặp cho [{}] tại [{}] ({}) trong vòng {}s", userCode, cameraCode, outcome, debounceSeconds);
                return null;
            }
            debounceCache.put(baseKey, nowEpoch);
            if (isRoiEntry) {
                debounceCache.put(baseKey + ":ENTRY", nowEpoch);
            }
            String oppositeKey = cameraCode + ":" + debounceSubject + ":" + oppositeOutcome;
            debounceCache.remove(oppositeKey);
            debounceCache.remove(oppositeKey + ":ENTRY");
        }
        log.info("Recording access log for camera [{}], user [{}]", cameraCode, userCode);

        if (transactionManager != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return requiresNew.execute(status -> persistAndBroadcastAccessLog(entryResponse, effectiveAt, cameraCode, userCode, objectResult));
        }
        return persistAndBroadcastAccessLog(entryResponse, effectiveAt, cameraCode, userCode, objectResult);
    }

    private CameraAccessLogResponse persistAndBroadcastAccessLog(
            CheckCameraEntryResponse entryResponse,
            OffsetDateTime at,
            String cameraCode,
            String userCode,
            AccessResult objectResult
    ) {
        // 2. Tìm Area và User (dùng getReference + metadata đã tải ở AccessDecisionService để tránh 2 query thừa)
        Area area = null;
        if (entryResponse.getAreaId() != null) {
            if (entityManager != null) {
                area = entityManager.getReference(Area.class, entryResponse.getAreaId());
            } else {
                area = areaRepository.findById(entryResponse.getAreaId()).orElse(null);
            }
        }

        User user = null;
        boolean userExists;
        boolean isGuard;
        Integer userAccessLevel;
        String fullName = entryResponse.getFullName();

        if (objectResult != null) {
            // Động vật / vật thể: không có người, không tra bảng users
            userExists = false;
            isGuard = false;
            userAccessLevel = null;
            fullName = objectResult == AccessResult.ANIMAL_INTRUSION ? "Động vật" : "Vật thể bất thường";
        } else if (entryResponse.getUserId() != null && entryResponse.getUserRole() != null && entityManager != null) {
            user = entityManager.getReference(User.class, entryResponse.getUserId());
            userExists = true;
            isGuard = entryResponse.getUserRole() == Role.GUARD;
            userAccessLevel = entryResponse.getUserAccessLevel();
        } else if (Boolean.TRUE.equals(entryResponse.getUserKnownAbsent())) {
            user = null;
            userExists = false;
            isGuard = false;
            userAccessLevel = null;
        } else {
            if (entryResponse.getUserCode() != null) {
                user = userRepository.findByUserCodeAndDeletedAtIsNull(entryResponse.getUserCode()).orElse(null);
            }
            userExists = user != null;
            isGuard = user != null && user.getRole() == Role.GUARD;
            userAccessLevel = user != null ? user.getAccessLevel() : null;
            if (fullName == null && user != null) {
                fullName = user.getFullName();
            }
        }

        // 3. Phân loại kết quả theo 5 nhóm chuẩn Ma trận
        // Động vật / vật thể: kết quả do sự cố quyết định, không suy từ chuỗi lý do
        AccessResult result = objectResult != null
                ? objectResult
                : classifyResult(entryResponse, at, userExists, isGuard);

        String reasonDetails = stripRoiEntryPrefix(entryResponse.getReason());

        // 3b. Chuẩn hóa danh tính khi là Người lạ (UNKNOWN_PERSON) hoặc Đột nhập ngoài giờ của người lạ
        // Giữ nguyên mã AI quét được (userCode) để phục vụ truy vết điều tra; chỉ ẩn thông tin user entity và đặt tên chuẩn hoá
        boolean isGuest = userCode.startsWith("GUEST-");
        if (objectResult != null) {
            // Đã đặt danh tính ở bước 2, không chuẩn hoá theo luật của người
        } else if (result == AccessResult.FACE_SPOOF) {
            user = null;
            fullName = "Giả mạo khuôn mặt";
            userAccessLevel = null;
        } else if (result == AccessResult.UNKNOWN_PERSON || ((result == AccessResult.PERSON_INTRUSION || result == AccessResult.INTRUSION) && !userExists && !isGuest)) {
            user = null;
            fullName = "Người lạ / Chưa rõ mặt";
            userAccessLevel = null;
            if (result == AccessResult.UNKNOWN_PERSON) {
                if (reasonDetails == null || reasonDetails.isBlank()
                        || reasonDetails.contains("người dùng không tồn tại")
                        || reasonDetails.contains("không tồn tại")
                        || reasonDetails.contains("đã bị xoá")) {
                    reasonDetails = "Phát hiện người chưa đăng ký tại khu vực giám sát.";
                }
            }
        } else if (result == AccessResult.UNAUTHORIZED_PERSON || result == AccessResult.UNAUTHORIZED_ACCESS) {
            if (reasonDetails != null && reasonDetails.contains("Lý do:")) {
                reasonDetails = reasonDetails.substring(reasonDetails.indexOf("Lý do:") + 6).trim();
            }
        }

        // 4. Lưu Entity vào CSDL
        CameraAccessLog logEntity = CameraAccessLog.builder()
                .cameraCode(cameraCode)
                .area(area)
                .user(user)
                .userCode(userCode)
                .fullName(fullName)
                .userAccessLevel(userAccessLevel)
                .accessResult(result)
                .accessSource(entryResponse.getSource())
                .sourceReferenceId(entryResponse.getSourceReferenceId())
                .reasonDetails(reasonDetails)
                .loggedAt(at)
                .build();

        CameraAccessLog saved = cameraAccessLogRepository.save(logEntity);
        CameraAccessLogResponse responseDto = CameraAccessLogResponse.from(
                saved,
                entryResponse.getAreaId(),
                entryResponse.getAreaName()
        );

        // 5. Phát WebSocket sự kiện thời gian thực cho Tab Timeline
        try {
            String topic = "/topic/cameras/" + cameraCode + "/access-logs";
            messagingTemplate.convertAndSend(topic, responseDto);
            log.info("Broadcasted access log [{}] to [{}] with result [{}]", userCode, topic, result);
        } catch (Exception e) {
            log.warn("Không thể gửi thông điệp WebSocket cho access log: {}", e.getMessage());
        }

        return responseDto;
    }

    /**
     * Phân loại kết quả chuẩn theo Ma trận kiểm soát an ninh.
     */
    public AccessResult classifyResult(CheckCameraEntryResponse entryResponse, OffsetDateTime at, boolean userExists) {
        return classifyResult(entryResponse, at, userExists, false);
    }

    /**
     * @param isGuard người dùng có role GUARD: ngoài giờ được miễn theo nguồn, khớp luật ban đêm bên AI
     *                (FrameAnalysisEngine._check_is_night_authorized).
     */
    public AccessResult classifyResult(CheckCameraEntryResponse entryResponse, OffsetDateTime at, boolean userExists, boolean isGuard) {
        String reason = entryResponse.getReason() != null ? entryResponse.getReason().toLowerCase() : "";
        String userCode = entryResponse.getUserCode() != null ? entryResponse.getUserCode() : "";

        // 0. Kiểm tra Giả mạo khuôn mặt (FACE_SPOOF) & Bám đuôi (TAILGATING) trước UNKNOWN_PERSON
        if (reason.contains("giả mạo") || reason.contains("face_spoof") || reason.contains("ảnh in")) {
            return AccessResult.FACE_SPOOF;
        }
        if (reason.contains("trà trộn") || reason.contains("bám đuôi") || reason.contains("tailgating")) {
            return AccessResult.TAILGATING;
        }

        // 1. Kiểm tra Người lạ (UNKNOWN_PERSON) TRƯỚC TIÊN:
        // Chưa rõ mặt, không có tài khoản, đã bị xoá, người lạ rời đi, hoặc gắn cờ UNKNOWN
        boolean isGuest = userCode.startsWith("GUEST-");
        boolean isExplicitUnknownCode = userCode.isBlank() || userCode.startsWith("UNKNOWN") || userCode.equals("VIOLATION");
        if ((!userExists && !isGuest && isExplicitUnknownCode)
                || reason.contains("người dùng không tồn tại")
                || reason.contains("đã bị xoá")
                || userCode.startsWith("UNKNOWN")
                || reason.contains("chưa rõ mặt")
                || reason.contains("chưa rõ danh tính")
                || reason.contains("chưa đăng ký")
                || reason.contains("người lạ")) {
            return AccessResult.UNKNOWN_PERSON;
        }

        // 2. Nếu được phép -> kiểm tra khung giờ ngoài giờ (Luật ban đêm): ngoài giờ chỉ nguồn quyền thuộc
        // AI_NIGHT_ALLOWED_ACCESS_SOURCES (V150, cùng danh sách ai-service dùng) còn hiệu lực. Đọc cấu hình mỗi lần gọi
        // nên Admin sửa có hiệu lực ngay. Thiếu nguồn hoặc NONE không được miễn, như ai-service.
        if (entryResponse.isAllowed()) {
            if (!isGuard && isAfterHours(at)) {
                com.fa26se040.icss.enums.AccessSource src = entryResponse.getSource();
                boolean isNightExempt = src != null && src != com.fa26se040.icss.enums.AccessSource.NONE
                        && systemConfigService.getNightAllowedAccessSources().contains(src.name());
                if (!isNightExempt) {
                    return AccessResult.PERSON_INTRUSION;
                }
            }
            return AccessResult.AUTHORIZED_PERSON;
        }

        // 3. Kiểm tra Ngoài giờ (PERSON_INTRUSION)
        if (isAfterHours(at) || reason.contains("ngoài giờ") || reason.contains("after_hours") || reason.contains("đột nhập") || reason.contains("intrusion")) {
            return AccessResult.PERSON_INTRUSION;
        }

        // 4. Kiểm tra Chuyển động nghi vấn (SUSPICIOUS_MOVING_OBJECT)
        if (reason.contains("chuyển động nghi vấn") || reason.contains("suspicious_moving_object") || reason.contains("nguy trang")) {
            return AccessResult.SUSPICIOUS_MOVING_OBJECT;
        }

        // 5. Mặc định: Sai quyền / Sai giờ (UNAUTHORIZED_PERSON)
        return AccessResult.UNAUTHORIZED_PERSON;
    }

    /**
     * at (quy về giờ Asia/Ho_Chi_Minh) có nằm trong khung ngoài giờ AI_AFTER_HOUR_START–AI_AFTER_HOUR_END không.
     * Đọc cấu hình qua SystemConfigService mỗi lần gọi nên sửa có hiệu lực ngay.
     */
    private boolean isAfterHours(OffsetDateTime at) {
        LocalTime time = at.atZoneSameInstant(VN_ZONE).toLocalTime();
        return isWithin(time, readTime(ConfigKey.AI_AFTER_HOUR_START), readTime(ConfigKey.AI_AFTER_HOUR_END));
    }

    /**
     * t thuộc khung [start, end): start inclusive, end exclusive.
     * start &lt; end: khung trong ngày; start &gt; end: khung qua nửa đêm; start == end: khung rỗng (chỉ còn để chịu
     * dữ liệu cũ: BE đã từ chối lưu START = END, #262).
     */
    static boolean isWithin(LocalTime t, LocalTime start, LocalTime end) {
        if (start.isBefore(end)) {
            return !t.isBefore(start) && t.isBefore(end);
        }
        if (start.isAfter(end)) {
            return !t.isBefore(start) || t.isBefore(end);
        }
        return false;
    }

    private LocalTime readTime(ConfigKey key) {
        String raw = systemConfigService.getString(key);
        try {
            return LocalTime.parse(raw != null ? raw.trim() : key.getDefaultValue());
        } catch (DateTimeParseException e) {
            log.warn("Giá trị [{}] của cấu hình [{}] không đúng định dạng HH:mm. Dùng mặc định: {}",
                    raw, key.getKey(), key.getDefaultValue());
            return LocalTime.parse(key.getDefaultValue());
        }
    }

    @Transactional(readOnly = true)
    public Page<CameraAccessLogResponse> getLogs(
            String cameraCode,
            AccessResult accessResult,
            String search,
            OffsetDateTime from,
            OffsetDateTime to,
            Pageable pageable
    ) {
        String cleanSearch = (search != null && !search.trim().isEmpty()) ? "%" + search.trim().toLowerCase() + "%" : null;
        return cameraAccessLogRepository.findFiltered(cameraCode, accessResult, cleanSearch, from, to, pageable)
                .map(CameraAccessLogResponse::from);
    }

    @Transactional(readOnly = true)
    public CameraAccessLogStatsResponse getStatsToday(String cameraCode) {
        ZoneOffset offset = ZoneOffset.ofHours(7);
        LocalDate today = LocalDate.now(offset);
        OffsetDateTime startOfDay = today.atStartOfDay().atOffset(offset);
        OffsetDateTime endOfDay = today.atTime(LocalTime.MAX).atOffset(offset);

        long total = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetween(cameraCode, startOfDay, endOfDay);
        long authorized = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.AUTHORIZED_PERSON)
                + cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.AUTHORIZED_ACCESS);
        long unauthorized = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.UNAUTHORIZED_PERSON)
                + cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.UNAUTHORIZED_ACCESS)
                + cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.ACCESS_OUT_OF_TIME);
        long outOfTime = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.ACCESS_OUT_OF_TIME);
        long unknown = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.UNKNOWN_PERSON);
        long intrusion = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.PERSON_INTRUSION)
                + cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.INTRUSION);
        long suspicious = cameraAccessLogRepository.countByCameraCodeAndLoggedAtBetweenAndAccessResult(cameraCode, startOfDay, endOfDay, AccessResult.SUSPICIOUS_MOVING_OBJECT);

        return CameraAccessLogStatsResponse.builder()
                .cameraCode(cameraCode)
                .totalToday(total)
                .authorizedToday(authorized)
                .unauthorizedToday(unauthorized)
                .outOfTimeToday(outOfTime)
                .unknownToday(unknown)
                .intrusionToday(intrusion)
                .suspiciousToday(suspicious)
                .build();
    }

    public void clearDebounceCache() {
        debounceCache.clear();
    }

    /**
     * Đối soát nhật ký ra vào khi AI xác minh danh tính muộn (AUTHORIZED) cho sự cố tạm:
     * - Nếu đã có lượt AUTHORIZED_PERSON trong cửa sổ thời gian đó (do AccessDecisionService vừa ghi) -> xoá lượt UNKNOWN thừa.
     * - Nếu chưa có lượt AUTHORIZED_PERSON -> chuyển đổi lượt UNKNOWN tạm thành AUTHORIZED_PERSON.
     */
    @Transactional
    public void reconcileLateAuthorizedAccessLog(
            UUID incidentId,
            String cameraCode,
            String userCode,
            String resolvedFullName,
            String who,
            OffsetDateTime detectedAt,
            OffsetDateTime now
    ) {
        if (incidentId == null) {
            return;
        }
        java.util.List<CameraAccessLog> tempLogs = cameraAccessLogRepository.findBySourceReferenceId(incidentId);
        if ((tempLogs == null || tempLogs.isEmpty()) && cameraCode != null && detectedAt != null) {
            tempLogs = cameraAccessLogRepository.findUnknownLogsAt(cameraCode, detectedAt);
        }
        if (tempLogs == null || tempLogs.isEmpty()) {
            return;
        }

        OffsetDateTime effectiveNow = now != null ? now : OffsetDateTime.now();
        OffsetDateTime windowStart = (detectedAt != null ? detectedAt : effectiveNow).minusSeconds(2);
        OffsetDateTime windowEnd = effectiveNow.plusSeconds(2);
        String cleanGuestName = resolvedFullName != null
                ? resolvedFullName.replace(" (Khách)", "").trim()
                : null;
        boolean alreadyHasAuthorized = cameraCode != null && cameraAccessLogRepository.existsAuthorizedLogInWindow(
                cameraCode,
                userCode,
                cleanGuestName != null && !cleanGuestName.isBlank() ? cleanGuestName : resolvedFullName,
                windowStart,
                windowEnd
        );

        if (alreadyHasAuthorized) {
            cameraAccessLogRepository.deleteAll(tempLogs);
            log.info("Đã xoá {} bản ghi access log UNKNOWN thừa của sự cố [{}] do đã có lượt AUTHORIZED_PERSON",
                    tempLogs.size(), incidentId);
            return;
        }

        User user = null;
        if (userCode != null && !userCode.isBlank()) {
            user = userRepository.findByUserCodeAndDeletedAtIsNull(userCode).orElse(null);
        }
        for (CameraAccessLog entry : tempLogs) {
            entry.setAccessResult(AccessResult.AUTHORIZED_PERSON);
            entry.setUser(user);
            entry.setUserCode(user != null ? user.getUserCode() : (userCode != null ? userCode : entry.getUserCode()));
            entry.setFullName(user != null ? user.getFullName() : (resolvedFullName != null ? resolvedFullName : who));
            entry.setUserAccessLevel(user != null ? user.getAccessLevel() : null);
            entry.setSourceReferenceId(null);
            entry.setReasonDetails("Xác minh danh tính muộn: " + (who != null ? who : "người dùng") + " có quyền ra vào.");
            CameraAccessLog saved = cameraAccessLogRepository.save(entry);
            try {
                messagingTemplate.convertAndSend(
                        "/topic/cameras/" + saved.getCameraCode() + "/access-logs",
                        CameraAccessLogResponse.from(saved)
                );
            } catch (Exception e) {
                log.warn("Không thể gửi cập nhật WebSocket access log sau xác minh muộn: {}", e.getMessage());
            }
        }
    }

    /**
     * Đối soát nhật ký ra vào khi AI xác minh danh tính muộn (UNAUTHORIZED / PERSON_INTRUSION) cho sự cố hiện có:
     * - Nếu đã có lượt từ chối danh tính rõ ràng trong cửa sổ (do AccessDecisionService vừa ghi) -> xoá lượt UNKNOWN tạm thừa.
     * - Nếu chưa có -> cập nhật lượt UNKNOWN tạm sang UNAUTHORIZED_PERSON / PERSON_INTRUSION kèm đúng danh tính.
     */
    @Transactional
    public void reconcileLateUnauthorizedAccessLog(
            UUID incidentId,
            String cameraCode,
            String userCode,
            String resolvedFullName,
            String who,
            String targetEventType,
            String reasonDetails,
            OffsetDateTime detectedAt,
            OffsetDateTime now
    ) {
        if (incidentId == null) {
            return;
        }
        java.util.List<CameraAccessLog> tempLogs = cameraAccessLogRepository.findBySourceReferenceId(incidentId);
        if ((tempLogs == null || tempLogs.isEmpty()) && cameraCode != null && detectedAt != null) {
            tempLogs = cameraAccessLogRepository.findUnknownLogsAt(cameraCode, detectedAt);
        }
        if (tempLogs == null || tempLogs.isEmpty()) {
            return;
        }

        OffsetDateTime effectiveNow = now != null ? now : OffsetDateTime.now();
        OffsetDateTime windowStart = (detectedAt != null ? detectedAt : effectiveNow).minusSeconds(2);
        OffsetDateTime windowEnd = effectiveNow.plusSeconds(2);
        String cleanGuestName = resolvedFullName != null
                ? resolvedFullName.replace(" (Khách)", "").trim()
                : null;
        boolean alreadyHasUnauthorized = cameraCode != null && cameraAccessLogRepository.existsUnauthorizedLogInWindow(
                cameraCode,
                userCode,
                cleanGuestName != null && !cleanGuestName.isBlank() ? cleanGuestName : resolvedFullName,
                windowStart,
                windowEnd
        );

        if (alreadyHasUnauthorized) {
            cameraAccessLogRepository.deleteAll(tempLogs);
            log.info("Đã xoá {} bản ghi access log UNKNOWN thừa của sự cố [{}] do đã có lượt UNAUTHORIZED/INTRUSION",
                    tempLogs.size(), incidentId);
            return;
        }

        User user = null;
        if (userCode != null && !userCode.isBlank()) {
            user = userRepository.findByUserCodeAndDeletedAtIsNull(userCode).orElse(null);
        }
        AccessResult targetResult = "PERSON_INTRUSION".equalsIgnoreCase(targetEventType)
                ? AccessResult.PERSON_INTRUSION
                : AccessResult.UNAUTHORIZED_PERSON;
        String cleanReason = stripRoiEntryPrefix(reasonDetails);
        if (cleanReason != null && cleanReason.contains("Lý do:")) {
            cleanReason = cleanReason.substring(cleanReason.indexOf("Lý do:") + 6).trim();
        }
        if (cleanReason == null || cleanReason.isBlank()) {
            cleanReason = "Xác minh danh tính muộn: " + (who != null ? who : "đối tượng") + " không có quyền ra vào.";
        }

        for (CameraAccessLog entry : tempLogs) {
            entry.setAccessResult(targetResult);
            entry.setUser(user);
            entry.setUserCode(user != null ? user.getUserCode() : (userCode != null ? userCode : entry.getUserCode()));
            entry.setFullName(user != null ? user.getFullName() : (resolvedFullName != null ? resolvedFullName : who));
            entry.setUserAccessLevel(user != null ? user.getAccessLevel() : null);
            entry.setSourceReferenceId(null);
            entry.setReasonDetails(cleanReason);
            CameraAccessLog saved = cameraAccessLogRepository.save(entry);
            try {
                messagingTemplate.convertAndSend(
                        "/topic/cameras/" + saved.getCameraCode() + "/access-logs",
                        CameraAccessLogResponse.from(saved)
                );
            } catch (Exception e) {
                log.warn("Không thể gửi cập nhật WebSocket access log (UNAUTHORIZED) sau xác minh muộn: {}", e.getMessage());
            }
        }
    }

    /**
     * V194: nâng cấp trực tiếp bản ghi nhật ký ra vào gắn với sự cố tạm (UNKNOWN_PERSON / TAILGATING)
     * sang kết quả mới nghiêm trọng hơn (FACE_SPOOF) mà không bị debounce 30s nuốt mất.
     */
    @Transactional
    public void reconcileSupersededAccessLog(
            UUID incidentId,
            String cameraCode,
            AccessResult targetResult,
            String reasonDetails,
            OffsetDateTime detectedAt
    ) {
        if (incidentId == null || targetResult == null) {
            return;
        }
        java.util.List<CameraAccessLog> tempLogs = cameraAccessLogRepository.findBySourceReferenceId(incidentId);
        if ((tempLogs == null || tempLogs.isEmpty()) && cameraCode != null && detectedAt != null) {
            tempLogs = cameraAccessLogRepository.findUnknownLogsAt(cameraCode, detectedAt);
        }
        if (tempLogs == null || tempLogs.isEmpty()) {
            return;
        }
        String cleanReason = stripRoiEntryPrefix(reasonDetails);
        if (cleanReason != null && cleanReason.contains("Lý do:")) {
            cleanReason = cleanReason.substring(cleanReason.indexOf("Lý do:") + 6).trim();
        }
        if (cleanReason == null || cleanReason.isBlank()) {
            cleanReason = targetResult.getDescription();
        }
        for (CameraAccessLog entry : tempLogs) {
            entry.setAccessResult(targetResult);
            if (targetResult == AccessResult.FACE_SPOOF) {
                entry.setFullName("Giả mạo ảnh in");
            }
            entry.setReasonDetails(cleanReason);
            CameraAccessLog saved = cameraAccessLogRepository.save(entry);
            try {
                messagingTemplate.convertAndSend(
                        "/topic/cameras/" + saved.getCameraCode() + "/access-logs",
                        CameraAccessLogResponse.from(saved)
                );
            } catch (Exception e) {
                log.warn("Không thể gửi cập nhật WebSocket access log sau nâng cấp sự cố: {}", e.getMessage());
            }
        }
    }

    /**
     * Xoá nhật ký ra vào tạm gắn với sự cố vừa bị gộp/huỷ để tránh sót bản ghi UNKNOWN dư thừa.
     */
    @Transactional
    public void deleteAccessLogByIncidentId(UUID incidentId) {
        if (incidentId == null) {
            return;
        }
        java.util.List<CameraAccessLog> tempLogs = cameraAccessLogRepository.findBySourceReferenceId(incidentId);
        if (tempLogs != null && !tempLogs.isEmpty()) {
            cameraAccessLogRepository.deleteAll(tempLogs);
            log.info("Đã xoá {} bản ghi access log tạm gắn với sự cố [{}]", tempLogs.size(), incidentId);
        }
    }

    /**
     * Loại bỏ các tiền tố kỹ thuật dư thừa ([VÀO ROI: ...], [UNAUTHORIZED_PERSON], ...) khỏi lý do hiển thị.
     */
    public static String stripRoiEntryPrefix(String rawReason) {
        if (rawReason == null) {
            return null;
        }
        String cleaned = ROI_PREFIX_PATTERN.matcher(rawReason).replaceAll("");
        cleaned = SYSTEM_TAG_PATTERN.matcher(cleaned).replaceAll("");
        return cleaned.trim();
    }
}
