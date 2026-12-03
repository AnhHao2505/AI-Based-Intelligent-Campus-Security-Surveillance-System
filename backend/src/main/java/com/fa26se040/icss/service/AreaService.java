package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.systemconfig.ReasonLimits;
import com.fa26se040.icss.dto.accessrequest.AreaSimpleResponse;
import com.fa26se040.icss.dto.area.AreaCreateRequest;
import com.fa26se040.icss.dto.area.AreaDependencyResponse;
import com.fa26se040.icss.dto.area.AreaListItemResponse;
import com.fa26se040.icss.dto.area.AreaMapPinResponse;
import com.fa26se040.icss.dto.area.AreaResponse;
import com.fa26se040.icss.dto.area.AreaUpdateRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.exception.AreaErrorCode;
import com.fa26se040.icss.exception.AreaException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.dto.area.AreaAccessRulesUpdateRequest;
import com.fa26se040.icss.dto.area.AreaEventModeUpdateRequest;
import com.fa26se040.icss.dto.accesscontrol.snapshot.AreaSnapshot;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.dto.area.AreaCameraResponse;
import com.fa26se040.icss.dto.camera.CameraSimpleResponse;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AreaService {

    private final AreaRepository areaRepository;
    private final CameraRepository cameraRepository;
    private final UserRepository userRepository;
    private final com.fa26se040.icss.repository.FloorRepository floorRepository;
    private final AreaValidator areaValidator;
    private final AreaDependencyChecker dependencyChecker;
    private final AuditService auditService;
    private final com.fa26se040.icss.repository.ReasonCatalogRepository reasonCatalogRepository;
    private final com.fa26se040.icss.repository.AreaEventSessionRepository eventSessionRepository;
    private final com.fa26se040.icss.repository.AreaEventScheduleRepository eventScheduleRepository;
    private final SystemConfigService systemConfigService;
    private final ReasonValidator reasonValidator;
    private final org.springframework.beans.factory.ObjectProvider<InAppNotificationService> inAppNotificationServiceProvider;
    private final org.springframework.transaction.PlatformTransactionManager transactionManager;
    // Step 5b: đổi loại khu vực cần đánh giá đơn truy cập và AP của khu vực
    private final com.fa26se040.icss.repository.AccessRequestRepository accessRequestRepository;
    private final com.fa26se040.icss.repository.AreaAssignedPersonnelRepository assignedPersonnelRepository;
    // Step 6 (BR-AD-09): vô hiệu hoá khu vực huỷ / thu hồi lượt khách qua luồng sẵn có của GuestVisitService
    private final org.springframework.beans.factory.ObjectProvider<GuestVisitService> guestVisitServiceProvider;
    // EV-N7 / EV-N8 (V115): khung ban đêm AI_AFTER_HOUR_START–AI_AFTER_HOUR_END, logic dùng chung
    private final com.fa26se040.icss.util.AfterHoursWindow afterHoursWindow;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    private void notifyAiCacheRefreshAfterCommit() {
        if (aiFaceCacheRefreshNotifier != null) {
            aiFaceCacheRefreshNotifier.notifyAfterCommit();
        }
    }

    /** EV-N8: nguồn audit SYSTEM khi ADMIN đổi giờ ban đêm làm cắt / huỷ lịch, cắt / tắt sự kiện đang mở. */
    public static final String AFTER_HOURS_CHANGE_SOURCE = "AFTER_HOURS_CONFIG_CHANGE";
    /** EV-N8: lý do ghi vào lịch / audit / thông báo. */
    public static final String AFTER_HOURS_CHANGE_REASON = "Admin đổi giờ ban đêm";

    /** Nguồn audit khi hệ thống huỷ đơn do ADMIN đổi loại khu vực (BR-TC-08). */
    public static final String AREA_TYPE_CHANGE_SOURCE = "AREA_TYPE_CHANGE";
    /** Nguồn audit khi hệ thống huỷ đơn do ADMIN vô hiệu hoá khu vực (BR-AD-05). */
    public static final String AREA_DEACTIVATION_SOURCE = "AREA_DEACTIVATION";
    /** referenceType của thông báo ACCESS_PERMISSION_REVOKED (H1): reference_id = id bản ghi area_assigned_personnel. */
    public static final String REF_TYPE_AREA_ASSIGNMENT = "AREA_ASSIGNMENT";
    /** Tiền tố lý do thu hồi AP / huỷ đơn / lượt khách khi vô hiệu hoá khu vực (BR-AD-04). */
    public static final String DEACTIVATION_REASON_PREFIX = "Khu vực bị vô hiệu hoá: ";
    /** Lý do huỷ đơn cố định khi khu vực chuyển sang công khai (BR-TC-14). */
    public static final String PUBLIC_CANCEL_REASON = "Khu vực đã chuyển sang công khai, không cần đơn";

    // ===================================================================== Step 5b — version khu vực (BR-TC-13, TC-17)

    /**
     * Ảnh chụp các cột nghiệp vụ của areas (không gồm updated_at, version) lúc bắt đầu thao tác,
     * để biết thao tác có đổi dữ liệu thật hay không.
     */
    private record AreaRowState(long version, List<Object> values) {
        static AreaRowState of(Area a) {
            return new AreaRowState(
                    a.getVersion() != null ? a.getVersion() : 0L,
                    java.util.Arrays.asList(
                            a.getName(),
                            a.getAreaLevel(),
                            a.getAreaAccessLevel(),
                            a.getExplicitAuthorizationRequired(),
                            a.getOpenToMembers(),
                            a.getOpenUntil() != null ? a.getOpenUntil().toInstant() : null,
                            a.getFloorEntity() != null ? a.getFloorEntity().getId() : null,
                            a.getBuilding(),
                            a.getFloor(),
                            a.getCenterLatitude(),
                            a.getCenterLongitude(),
                            a.getIsActive(),
                            a.getDeletedAt() != null ? a.getDeletedAt().toInstant() : null
                    ));
        }
    }

    /** Thiếu version -> 400 ERR_AREA_044 (kiểm cùng nhóm dữ liệu, trước khi khoá). */
    private static void requireVersion(Long version) {
        if (version == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_044);
        }
    }

    /** So version client gửi với dòng areas đã khoá -> lệch thì 409 ERR_AREA_045. */
    private static void checkVersion(Area area, Long clientVersion) {
        if (!java.util.Objects.equals(area.getVersion(), clientVersion)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_045);
        }
    }

    /**
     * TC-17: dòng areas đổi thật so với lúc bắt đầu thao tác -> version = version lúc đầu + 1 (gọi nhiều lần vẫn chỉ +1);
     * lưu không đổi dữ liệu thì giữ nguyên version.
     */
    private static void bumpVersionIfChanged(Area area, AreaRowState before) {
        if (!AreaRowState.of(area).values().equals(before.values())) {
            area.setVersion(before.version() + 1);
        }
    }

    /** BR-TC-02, TC-12: lý do REASON_MIN_LENGTH..REASON_MAX_LENGTH ký tự sau trim; rỗng coi như không gửi. Sai -> 400 ERR_AREA_050. */
    private String normalizeReason(String raw, boolean required) {
        String trimmed = raw != null ? raw.trim() : "";
        if (trimmed.isEmpty()) {
            if (required) {
                throw reasonError();
            }
            return null;
        }
        if (!reasonValidator.isValid(trimmed)) {
            throw reasonError();
        }
        return trimmed;
    }

    /** ERR_AREA_050 ghi giới hạn độ dài lý do đang cấu hình (checklist 6.1). */
    private AreaException reasonError() {
        ReasonLimits limits = reasonValidator.limits();
        return new AreaException(AreaErrorCode.ERR_AREA_050, limits.minLength(), limits.maxLength());
    }

    /** ERR_AREA_024 (ghi chú chế độ / lịch sự kiện) ghi giới hạn độ dài đang cấu hình (checklist 6.1). */
    private AreaException eventNoteError() {
        ReasonLimits limits = reasonValidator.limits();
        return new AreaException(AreaErrorCode.ERR_AREA_024, limits.minLength(), limits.maxLength());
    }

    /** Ghi chú chế độ / lịch sự kiện: bắt buộc, REASON_MIN_LENGTH..REASON_MAX_LENGTH ký tự sau trim. Sai -> 400 ERR_AREA_024. */
    private String requireEventNote(String rawNote) {
        if (rawNote == null || !reasonValidator.isValid(rawNote)) {
            throw eventNoteError();
        }
        return rawNote.trim();
    }

    /**
     * BR-ES-20 (sửa 21/10): ghi chú khi tạo lịch không bắt buộc; rỗng / chỉ khoảng trắng -> null.
     * Có nhập thì vẫn REASON_MIN_LENGTH..REASON_MAX_LENGTH ký tự sau trim, sai -> 400 ERR_AREA_024.
     */
    private String optionalEventNote(String rawNote) {
        if (rawNote == null || rawNote.trim().isEmpty()) {
            return null;
        }
        return requireEventNote(rawNote);
    }

    /** V87: độ dài tối đa của tên sự kiện = độ dài cột area_event_schedules.title (VARCHAR(150)). */
    static final int EVENT_TITLE_MAX_LENGTH = 150;

    /** V87: tên sự kiện bắt buộc, 1..EVENT_TITLE_MAX_LENGTH ký tự sau trim. Sai -> 400 ERR_AREA_057. */
    private static String requireEventTitle(String rawTitle) {
        String trimmed = rawTitle != null ? rawTitle.trim() : "";
        if (trimmed.isEmpty() || trimmed.length() > EVENT_TITLE_MAX_LENGTH) {
            throw new AreaException(AreaErrorCode.ERR_AREA_057, EVENT_TITLE_MAX_LENGTH);
        }
        return trimmed;
    }

    // ===================================================================== Step 5b — đổi loại khu vực (BR-TC-03..16)

    /** Tên loại khu vực hiển thị trong thông báo (BR-TC-10). */
    private static String areaLevelLabel(AreaLevel level) {
        if (level == null) {
            return "—";
        }
        return level.label();
    }

    /** BR-EV-22, BR-ES-20 (V83): chế độ sự kiện và lịch sự kiện chỉ áp cho khu Bảo mật. */
    private static boolean eventModeAllowed(AreaLevel level) {
        return level == AreaLevel.CONFIDENTIAL;
    }

    /** Một đơn sẽ bị hệ thống huỷ kèm lý do ghi vào cancel_reason. */
    private record CancelCandidate(com.fa26se040.icss.entity.AccessRequest request, String reason) {
    }

    /**
     * Kết quả đánh giá đổi loại — DÙNG CHUNG cho xem trước (BR-TC-03) và thực thi PUT (đánh giá lại sau khi khoá).
     * blockers giữ đúng thứ tự ưu tiên: sự kiện đang mở (048) -> lịch chờ (042) -> AP hiệu lực (049).
     */
    private record TypeChangeEvaluation(
            AreaLevel currentLevel,
            AreaLevel newLevel,
            int newAccessLevel,
            boolean newExplicitAuthorizationRequired,
            int activeApCount,
            List<CancelCandidate> approvedToCancel,
            List<CancelCandidate> pendingToCancel,
            int pendingNotApprovableCount,
            boolean eventActive,
            int pendingScheduleCount,
            List<AreaException> blockers,
            List<com.fa26se040.icss.entity.GuestVisit> guestVisitsToClose
    ) {
        List<CancelCandidate> allToCancel() {
            List<CancelCandidate> all = new ArrayList<>(approvedToCancel);
            all.addAll(pendingToCancel);
            return all;
        }
    }

    private TypeChangeEvaluation evaluateTypeChange(Area area, AreaLevel newLevel, OffsetDateTime now) {
        AreaLevel currentLevel = area.getAreaLevel();

        // V83 (BR-TC-04): cấp = cấp của loại mới; cờ chỉ định đích danh đã bỏ (luôn false)
        int newAccessLevel = newLevel.level();
        boolean newExplicit = false;

        boolean eventActive = area.isEventActive(now);
        List<com.fa26se040.icss.entity.AreaEventSchedule> pendingSchedules = eventScheduleRepository != null
                ? eventScheduleRepository.findByAreaIdAndStatusOrderByStartAtAsc(area.getId(), com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED)
                : List.of();
        int activeApCount = assignedPersonnelRepository != null
                ? (int) assignedPersonnelRepository.countNotRevokedNotExpired(area.getId(), now)
                : 0;

        List<AreaException> blockers = new ArrayList<>();
        if (eventActive && !eventModeAllowed(newLevel)) {
            blockers.add(new AreaException(AreaErrorCode.ERR_AREA_048, (Object) areaLevelLabel(newLevel)));
        }
        if (!pendingSchedules.isEmpty() && !eventModeAllowed(newLevel)) {
            blockers.add(new AreaException(AreaErrorCode.ERR_AREA_042, buildPendingSchedulesErrorMessage(pendingSchedules)));
        }
        if (newLevel == AreaLevel.PUBLIC && activeApCount > 0) {
            blockers.add(new AreaException(AreaErrorCode.ERR_AREA_049, activeApCount));
        }

        List<CancelCandidate> approvedToCancel = new ArrayList<>();
        List<CancelCandidate> pendingToCancel = new ArrayList<>();
        int pendingNotApprovable = 0;
        List<com.fa26se040.icss.entity.AccessRequest> requests = accessRequestRepository != null
                ? accessRequestRepository.findNotEndedByAreaWithParticipants(
                        area.getId(), List.of(com.fa26se040.icss.enums.RequestStatus.PENDING, com.fa26se040.icss.enums.RequestStatus.APPROVED), now)
                : List.of();
        // Chỉ đọc cấu hình khi thật sự có đơn cần đánh giá
        boolean groupAllowedInPrivate = !requests.isEmpty()
                && systemConfigService.getBoolean(com.fa26se040.icss.enums.ConfigKey.ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE);
        // Q1 (BR-RQ-03/04): cùng nguồn cấu hình bảo lãnh với luồng duyệt đơn
        boolean sponsorAllowedForNewLevel = !requests.isEmpty()
                && systemConfigService.getSponsorAllowedAreaLevels().contains(newLevel);
        int maxLevelGap = requests.isEmpty() ? 0
                : systemConfigService.getInt(com.fa26se040.icss.enums.ConfigKey.ACCESS_REQUEST_MAX_LEVEL_GAP);
        for (com.fa26se040.icss.entity.AccessRequest r : requests) {
            boolean approved = r.getStatus() == com.fa26se040.icss.enums.RequestStatus.APPROVED;
            if (newLevel == AreaLevel.PUBLIC) {
                // TC-14: sang PUBLIC -> huỷ mọi PENDING + APPROVED chưa kết thúc
                (approved ? approvedToCancel : pendingToCancel).add(new CancelCandidate(r, PUBLIC_CANCEL_REASON));
                continue;
            }
            // PENDING chỉ tính vi phạm mà bước FM duyệt cũng chặn (V83: duyệt không kiểm lại cấp người tạo)
            String violation = describeRuleViolation(r, newLevel, newAccessLevel, groupAllowedInPrivate, sponsorAllowedForNewLevel,
                    maxLevelGap, approved);
            if (violation == null) {
                continue;
            }
            if (approved) {
                // TC-08: APPROVED chưa kết thúc không thoả quy tắc mới -> hệ thống huỷ
                approvedToCancel.add(new CancelCandidate(r, "Khu vực đổi loại từ " + areaLevelLabel(currentLevel)
                        + " sang " + areaLevelLabel(newLevel) + ": " + violation));
            } else {
                // TC-09: PENDING không huỷ, chỉ đếm số đơn sẽ không duyệt được
                pendingNotApprovable++;
            }
        }

        // fix/type-change-guest-visits: lượt khách không còn hợp lệ với loại mới (BR-GV-04) -> xử lý như vô hiệu hoá khu vực
        List<com.fa26se040.icss.entity.GuestVisit> guestVisitsToClose = guestVisitsInvalidatedByTypeChange(area, newLevel, now);

        return new TypeChangeEvaluation(currentLevel, newLevel, newAccessLevel, newExplicit, activeApCount,
                approvedToCancel, pendingToCancel, pendingNotApprovable, eventActive, pendingSchedules.size(), blockers,
                guestVisitsToClose);
    }

    /**
     * BR-TC-08 (V83): đơn còn thoả loại mới không; trả null nếu còn thoả. Áp điều kiện lúc tạo đơn lên loại mới:
     * <ul>
     *   <li>Đơn cá nhân: cấp khu mới − cấp người tạo ≤ ACCESS_REQUEST_MAX_LEVEL_GAP (người tạo đã đủ cấp thì đơn thừa
     *       nhưng vô hại, giữ).</li>
     *   <li>Đơn nhóm: Bảo mật cao chỉ khi bật đơn nhóm; người tạo phải tự vào được khu mới bằng cấp.</li>
     *   <li>checkRequester = false (đơn PENDING, BR-TC-09): bỏ hai điều kiện về người tạo, giống reviewRequest.</li>
     *   <li>Q1 (BR-RQ-03/04): thành viên sponsored được miễn kiểm cấp khi loại mới cho phép bảo lãnh; loại mới không cho
     *       bảo lãnh → kiểm cấp như thành viên thường, giống reviewRequest; thành viên thường kiểm cấp như cũ.</li>
     * </ul>
     * Không dùng chung hàm với reviewRequest: luồng duyệt còn chặn thành viên bị vô hiệu hoá — gộp sẽ thêm
     * điều kiện đó vào đổi loại khu vực.
     */
    private static String describeRuleViolation(com.fa26se040.icss.entity.AccessRequest r, AreaLevel newLevel,
                                                int newAccessLevel, boolean groupAllowedInPrivate,
                                                boolean sponsorAllowedForNewLevel, int maxLevelGap,
                                                boolean checkRequester) {
        boolean group = r.getRequestType() == com.fa26se040.icss.enums.RequestType.GROUP;
        if (group && newLevel == AreaLevel.HIGHLY_CONFIDENTIAL && !groupAllowedInPrivate) {
            return "khu vực Bảo mật cao không nhận đơn nhóm";
        }
        List<String> unqualified = new ArrayList<>();
        List<String> sponsorshipNotAllowed = new ArrayList<>();
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        User requester = r.getRequester();
        if (requester != null) {
            seen.add(requester.getId());
            if (checkRequester && !group && newAccessLevel - accessLevelOf(requester) > maxLevelGap) {
                return "đơn cá nhân chỉ xin được khu vực cao hơn cấp người tạo tối đa " + maxLevelGap + " cấp: "
                        + displayName(requester) + " cấp " + accessLevelOf(requester);
            }
            if (checkRequester && group && accessLevelOf(requester) < newAccessLevel) {
                unqualified.add(displayName(requester));
            }
        }
        if (r.getMembers() != null) {
            for (com.fa26se040.icss.entity.AccessRequestMember m : r.getMembers()) {
                User u = m.getUser();
                if (u == null || !seen.add(u.getId())) {
                    continue;
                }
                if (Boolean.TRUE.equals(m.getSponsored())) {
                    if (!sponsorAllowedForNewLevel && accessLevelOf(u) < newAccessLevel) {
                        sponsorshipNotAllowed.add(displayName(u));
                    }
                    continue;
                }
                if (accessLevelOf(u) < newAccessLevel) {
                    unqualified.add(displayName(u));
                }
            }
        }
        List<String> parts = new ArrayList<>();
        if (!unqualified.isEmpty()) {
            parts.add("không đủ cấp truy cập " + newAccessLevel + ": " + String.join(", ", unqualified));
        }
        if (!sponsorshipNotAllowed.isEmpty()) {
            parts.add("loại mới không cho phép bảo lãnh thành viên: " + String.join(", ", sponsorshipNotAllowed));
        }
        return parts.isEmpty() ? null : String.join("; ", parts);
    }

    private static int accessLevelOf(User u) {
        return u.getAccessLevel() != null ? u.getAccessLevel() : 1;
    }

    private static String displayName(User u) {
        return u.getFullName() + " (" + u.getUserCode() + ")";
    }

    private static com.fa26se040.icss.dto.area.AreaTypeChangePreviewResponse.RequestItem toPreviewItem(CancelCandidate c) {
        com.fa26se040.icss.entity.AccessRequest r = c.request();
        return new com.fa26se040.icss.dto.area.AreaTypeChangePreviewResponse.RequestItem(
                r.getId(),
                r.getRequestType(),
                r.getRequester() != null ? r.getRequester().getUserCode() : null,
                r.getRequester() != null ? r.getRequester().getFullName() : null,
                r.getStartTime(),
                r.getEndTime()
        );
    }

    /**
     * fix/type-change-guest-visits: lượt khách chưa kết thúc (PENDING / APPROVED) chứa khu vực mà loại mới không nhận
     * khách. Không có GuestVisitService (unit test dựng AreaService thiếu bean) thì coi như không có lượt khách.
     */
    private List<com.fa26se040.icss.entity.GuestVisit> guestVisitsInvalidatedByTypeChange(
            Area area, AreaLevel newLevel, OffsetDateTime now) {
        GuestVisitService guestVisitService = guestVisitServiceProvider != null
                ? guestVisitServiceProvider.getIfAvailable() : null;
        if (guestVisitService == null) {
            return List.of();
        }
        return guestVisitService.findVisitsInvalidatedByTypeChange(area.getId(), newLevel, now);
    }

    /**
     * fix/type-change-guest-visits: đổi loại thành công -> lượt khách không còn hợp lệ được đóng đúng như vô hiệu hoá
     * khu vực (BR-AD-09): PENDING huỷ, APPROVED chưa kết thúc thu hồi, audit GUEST_VISIT / CANCEL hoặc REVOKE do ADMIN,
     * báo host sau commit (GUEST_VISIT_CANCELLED_BY_SYSTEM / GUEST_VISIT_REVOKED). Chạy trong transaction đổi loại.
     */
    private void closeGuestVisitsOnTypeChange(Area area, TypeChangeEvaluation evaluation, User actor, OffsetDateTime now) {
        if (evaluation.guestVisitsToClose().isEmpty()) {
            return;
        }
        String reason = "Khu vực " + area.getName() + " đổi loại từ " + areaLevelLabel(evaluation.currentLevel())
                + " sang " + areaLevelLabel(evaluation.newLevel()) + ", loại mới không nhận khách";
        List<UUID> visitIds = evaluation.guestVisitsToClose().stream()
                .map(com.fa26se040.icss.entity.GuestVisit::getId)
                .toList();
        guestVisitServiceProvider.getObject().closeForAreaDeactivation(visitIds, actor, reason, now);
    }

    private static CameraType expectedCameraTypeForAreaLevel(AreaLevel level) {
        return level == AreaLevel.PUBLIC ? CameraType.PUBLIC_AREA : CameraType.RESTRICTED_AREA;
    }

    private int countCamerasToSyncType(UUID areaId, AreaLevel newLevel) {
        if (cameraRepository == null) {
            return 0;
        }
        CameraType expected = expectedCameraTypeForAreaLevel(newLevel);
        return (int) cameraRepository.findByAreaIdAndDeletedAtIsNull(areaId).stream()
                .filter(c -> c.getCameraType() != CameraType.CORRIDOR && c.getCameraType() != expected)
                .count();
    }

    /**
     * Đồng bộ cameraType của các camera thuộc khu vực khi Admin đổi loại khu vực (PUBLIC <-> RESTRICTED/HIGH_SECURITY),
     * đảm bảo chế độ AI (giờ giới nghiêm vs 24/7) luôn khớp với cấp khu vực mới và có audit log cùng correlationId.
     */
    private void syncCameraTypesOnTypeChange(Area savedArea, AreaLevel newLevel) {
        if (cameraRepository == null) {
            return;
        }
        CameraType expected = expectedCameraTypeForAreaLevel(newLevel);
        List<Camera> areaCameras = cameraRepository.findByAreaIdAndDeletedAtIsNull(savedArea.getId());
        for (Camera cam : areaCameras) {
            if (cam.getCameraType() == CameraType.CORRIDOR || cam.getCameraType() == expected) {
                continue;
            }
            com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot beforeCam =
                    com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot.from(cam);
            cam.setCameraType(expected);
            Camera savedCam = cameraRepository.save(cam);
            Camera effective = savedCam != null ? savedCam : cam;
            auditService.record(
                    AuditTargetType.CAMERA,
                    AuditAction.UPDATE,
                    effective.getId().toString(),
                    savedArea,
                    null,
                    beforeCam,
                    com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot.from(effective),
                    "Tự động đồng bộ loại camera theo cấp khu vực mới (" + newLevel.name() + ")",
                    com.fa26se040.icss.dto.audit.AuditActor.system(AREA_TYPE_CHANGE_SOURCE)
            );
        }
    }

    /** BR-TC-03: xem trước đổi loại (chỉ đọc). Cùng hàm đánh giá với PUT. */
    @Transactional(readOnly = true)
    public com.fa26se040.icss.dto.area.AreaTypeChangePreviewResponse previewTypeChange(UUID id, AreaLevel newLevel) {
        if (newLevel == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_003);
        }
        Area area = areaRepository.findById(id)
                .filter(a -> a.getDeletedAt() == null)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        TypeChangeEvaluation ev = evaluateTypeChange(area, newLevel, OffsetDateTime.now());
        return com.fa26se040.icss.dto.area.AreaTypeChangePreviewResponse.builder()
                .areaId(area.getId())
                .currentAreaLevel(area.getAreaLevel())
                .newAreaLevel(newLevel)
                .currentAreaAccessLevel(area.getAreaAccessLevel())
                .newAreaAccessLevel(ev.newAccessLevel())
                .currentExplicitAuthorizationRequired(area.getExplicitAuthorizationRequired())
                .newExplicitAuthorizationRequired(ev.newExplicitAuthorizationRequired())
                .activeAssignedPersonnelCount(ev.activeApCount())
                .approvedRequestsToCancel(ev.approvedToCancel().stream().map(AreaService::toPreviewItem).toList())
                .pendingRequestsNotApprovableCount(ev.pendingNotApprovableCount())
                .pendingRequestsToCancel(ev.pendingToCancel().stream().map(AreaService::toPreviewItem).toList())
                .eventActive(ev.eventActive())
                .pendingScheduleCount(ev.pendingScheduleCount())
                .guestVisitsToCancelCount((int) ev.guestVisitsToClose().stream()
                        .filter(v -> v.getStatus() == com.fa26se040.icss.enums.GuestVisitStatus.PENDING).count())
                .guestVisitsToRevokeCount((int) ev.guestVisitsToClose().stream()
                        .filter(v -> v.getStatus() == com.fa26se040.icss.enums.GuestVisitStatus.APPROVED).count())
                .camerasToSyncTypeCount(countCamerasToSyncType(area.getId(), newLevel))
                .blockingReasons(ev.blockers().stream()
                        .map(b -> new com.fa26se040.icss.dto.area.AreaTypeChangePreviewResponse.BlockingReason(
                                b.getErrorCode().getCode(), b.getMessage()))
                        .toList())
                .build();
    }

    /**
     * BR-TC-08, BR-TC-14: hệ thống huỷ đơn trong cùng transaction đổi loại. Mỗi đơn 1 audit (ACCESS_REQUEST / CANCEL),
     * actor SYSTEM AREA_TYPE_CHANGE, cùng correlation với thao tác ADMIN. Đơn vừa bị thao tác khác đổi trạng thái thì bỏ qua.
     */
    private List<com.fa26se040.icss.entity.AccessRequest> cancelRequestsBySystem(Area area, List<CancelCandidate> candidates,
                                                                          OffsetDateTime now, String auditSource) {
        List<com.fa26se040.icss.entity.AccessRequest> cancelled = new ArrayList<>();
        for (CancelCandidate c : candidates) {
            com.fa26se040.icss.entity.AccessRequest r = c.request();
            com.fa26se040.icss.dto.accesscontrol.snapshot.AccessRequestSnapshot before =
                    com.fa26se040.icss.dto.accesscontrol.snapshot.AccessRequestSnapshot.from(r);
            int updated = accessRequestRepository.cancelBySystemIfStatus(
                    r.getId(), r.getStatus(), com.fa26se040.icss.enums.RequestStatus.CANCELLED,
                    com.fa26se040.icss.enums.CancelSource.SYSTEM, c.reason(), now);
            if (updated != 1) {
                log.info("Access request {} changed concurrently, skip system cancel ({})", r.getId(), auditSource);
                continue;
            }
            // Đồng bộ entity trong persistence context với dòng vừa UPDATE (dữ liệu y hệt, không đổi thêm gì)
            r.setStatus(com.fa26se040.icss.enums.RequestStatus.CANCELLED);
            r.setCancelSource(com.fa26se040.icss.enums.CancelSource.SYSTEM);
            r.setCancelledBy(null);
            r.setCancelReason(c.reason());
            r.setUpdatedAt(now);
            auditService.record(
                    AuditTargetType.ACCESS_REQUEST,
                    AuditAction.CANCEL,
                    r.getId().toString(),
                    area,
                    r.getRequester(),
                    before,
                    com.fa26se040.icss.dto.accesscontrol.snapshot.AccessRequestSnapshot.from(r),
                    c.reason(),
                    com.fa26se040.icss.dto.audit.AuditActor.system(auditSource)
            );
            cancelled.add(r);
        }
        return cancelled;
    }

    /** BR-TC-10, BR-TC-16: thông báo gửi SAU commit; lỗi thông báo không ảnh hưởng nghiệp vụ đã commit. */
    private void notifyAfterTypeChange(Area area, AreaLevel oldLevel, AreaLevel newLevel, String reason,
                                       List<com.fa26se040.icss.entity.AccessRequest> cancelled) {
        UUID areaId = area.getId();
        String fmMessage = "Khu vực " + area.getName() + ": " + areaLevelLabel(oldLevel) + " → " + areaLevelLabel(newLevel)
                + ". Lý do: " + reason + ". Số đơn bị huỷ: " + cancelled.size() + ".";

        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider != null
                    ? inAppNotificationServiceProvider.getIfAvailable() : null;
            if (notifService == null) {
                return;
            }
            try {
                notifService.createForUsers(
                        userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.FACILITY_MANAGER),
                        com.fa26se040.icss.enums.NotificationType.AREA_TYPE_CHANGED,
                        "Khu vực đổi loại",
                        fmMessage,
                        areaId,
                        "AREA"
                );
            } catch (Exception ex) {
                log.error("Failed to send AREA_TYPE_CHANGED notifications for area {}: {}", areaId, ex.getMessage(), ex);
            }
        });
        notifyRequestsCancelledBySystem(area.getName(), cancelled);
    }

    /**
     * BR-TC-10, BR-AD-05: mỗi đơn bị hệ thống huỷ -> 1 thông báo REQUEST_SYSTEM_CANCELLED cho người gửi + thành viên.
     * Người nhận chuẩn bị trong transaction, gửi SAU commit; lỗi thông báo không ảnh hưởng nghiệp vụ đã commit.
     */
    private void notifyRequestsCancelledBySystem(String areaName, List<com.fa26se040.icss.entity.AccessRequest> cancelled) {
        record RequestNotice(UUID requestId, List<User> recipients, String message) {
        }
        List<RequestNotice> notices = new ArrayList<>();
        for (com.fa26se040.icss.entity.AccessRequest r : cancelled) {
            java.util.LinkedHashMap<UUID, User> recipients = new java.util.LinkedHashMap<>();
            if (r.getRequester() != null) {
                recipients.put(r.getRequester().getId(), r.getRequester());
            }
            if (r.getMembers() != null) {
                for (com.fa26se040.icss.entity.AccessRequestMember m : r.getMembers()) {
                    if (m.getUser() != null) {
                        recipients.putIfAbsent(m.getUser().getId(), m.getUser());
                    }
                }
            }
            String message = "Đơn truy cập khu vực " + areaName + " ("
                    + InAppNotificationService.formatTimeRange(r.getStartTime(), r.getEndTime())
                    + ") đã bị hệ thống huỷ. Lý do: " + r.getCancelReason() + ".";
            notices.add(new RequestNotice(r.getId(), new ArrayList<>(recipients.values()), message));
        }
        if (notices.isEmpty()) {
            return;
        }

        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider != null
                    ? inAppNotificationServiceProvider.getIfAvailable() : null;
            if (notifService == null) {
                return;
            }
            for (RequestNotice n : notices) {
                try {
                    notifService.createForUsers(
                            n.recipients(),
                            com.fa26se040.icss.enums.NotificationType.REQUEST_SYSTEM_CANCELLED,
                            "Đơn truy cập bị hệ thống huỷ",
                            n.message(),
                            n.requestId(),
                            InAppNotificationService.REF_TYPE_ACCESS_REQUEST
                    );
                } catch (Exception ex) {
                    log.error("Failed to send REQUEST_SYSTEM_CANCELLED for request {}: {}", n.requestId(), ex.getMessage(), ex);
                }
            }
        });
    }

    @Transactional(readOnly = true)
    public List<AreaSimpleResponse> getAvailableAreasForRequest() {
        return getAvailableAreasForRequest(null, null);
    }

    @Transactional(readOnly = true)
    public List<AreaSimpleResponse> getAvailableAreasForRequest(String actorEmail) {
        return getAvailableAreasForRequest(actorEmail, null);
    }

    /**
     * Danh sách khu cho form đơn (BR-RQ-33, V83). type = INDIVIDUAL / GROUP: chỉ khu tạo được loại đơn đó;
     * type = null: khu tạo được ít nhất một loại (client cũ). Cùng điều kiện với API tạo đơn ({@link #requestIneligibility}).
     */
    @Transactional(readOnly = true)
    public List<AreaSimpleResponse> getAvailableAreasForRequest(String actorEmail, com.fa26se040.icss.enums.RequestType type) {
        User caller = actorEmail != null ? userRepository.findByEmail(actorEmail).orElse(null) : null;

        // Ứng viên: khu vực khác Công khai, chưa xoá, đang hoạt động
        List<Area> candidates = areaRepository.findAvailableForRequest();
        if (candidates.isEmpty()) {
            return List.of();
        }
        int maxLevelGap = systemConfigService.getInt(com.fa26se040.icss.enums.ConfigKey.ACCESS_REQUEST_MAX_LEVEL_GAP);
        // A-06: cấu hình đơn nhóm chỉ quyết định khu vực HIGHLY_CONFIDENTIAL nên chỉ đọc khi danh sách có khu vực đó
        boolean groupAllowedInHighlyConfidential = candidates.stream().anyMatch(a -> a.getAreaLevel() == AreaLevel.HIGHLY_CONFIDENTIAL)
                && systemConfigService.getBoolean(com.fa26se040.icss.enums.ConfigKey.ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE);
        List<AreaSimpleResponse> result = new ArrayList<>();
        for (Area a : candidates) {
            boolean individual = requestIneligibility(a, caller, com.fa26se040.icss.enums.RequestType.INDIVIDUAL,
                    maxLevelGap, groupAllowedInHighlyConfidential) == null;
            boolean group = requestIneligibility(a, caller, com.fa26se040.icss.enums.RequestType.GROUP,
                    maxLevelGap, groupAllowedInHighlyConfidential) == null;
            boolean listed = type == null ? (individual || group)
                    : type == com.fa26se040.icss.enums.RequestType.GROUP ? group : individual;
            if (listed) {
                result.add(new AreaSimpleResponse(a.getId(), a.getName(), a.getAreaLevel(), a.getBuilding(), a.getFloor(),
                        group, individual));
            }
        }
        return result;
    }

    /**
     * BR-RQ-28: khu vực HIGHLY_CONFIDENTIAL chỉ nhận đơn cá nhân, trừ khi ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE = true.
     */
    public static boolean isGroupRequestAllowed(AreaLevel areaLevel, boolean groupAllowedInHighlyConfidential) {
        return areaLevel != AreaLevel.HIGHLY_CONFIDENTIAL || groupAllowedInHighlyConfidential;
    }

    /** BR-RQ-33: khu vực không nằm trong danh sách khu vực được xin (available-areas). */
    public static final String AREA_NOT_REQUESTABLE_MESSAGE = "Khu vực này không nằm trong danh sách khu vực được phép xin truy cập";

    /**
     * BR-RQ-33, BR-RQ-01, BR-RQ-03 (V83): điều kiện "khu vực được xin" theo loại đơn — nguồn DUY NHẤT cho danh sách
     * available-areas và kiểm tra khi tạo đơn (AccessRequestService), để gọi API thẳng không vượt được danh sách.
     * Trả null nếu tạo được, ngược lại là câu báo lỗi (400).
     * <ul>
     *   <li>Khu chưa xoá, đang hoạt động, khác Công khai.</li>
     *   <li>Đơn cá nhân: cấp khu &gt; cấp người tạo và cấp khu − cấp người tạo ≤ ACCESS_REQUEST_MAX_LEVEL_GAP.</li>
     *   <li>Đơn nhóm: khu Bảo mật cao chỉ khi ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE; người tạo tự vào được khu bằng cấp
     *       (cấp người ≥ cấp khu) để bảo lãnh thành viên thiếu cấp.</li>
     *   <li>Chỉ NORMAL_USER tạo đơn; FM / ADMIN / caller null không lọc theo cấp (chỉ lọc khu và quy tắc đơn nhóm).</li>
     * </ul>
     */
    public static String requestIneligibility(Area area, User caller, com.fa26se040.icss.enums.RequestType type,
                                              int maxLevelGap, boolean groupAllowedInHighlyConfidential) {
        if (area == null || area.getDeletedAt() != null || !Boolean.TRUE.equals(area.getIsActive())
                || area.getAreaLevel() == null || area.getAreaLevel() == AreaLevel.PUBLIC) {
            return AREA_NOT_REQUESTABLE_MESSAGE;
        }
        boolean group = type == com.fa26se040.icss.enums.RequestType.GROUP;
        if (group && !isGroupRequestAllowed(area.getAreaLevel(), groupAllowedInHighlyConfidential)) {
            return "Khu vực Bảo mật cao (HIGHLY_CONFIDENTIAL) chỉ cho phép đăng ký truy cập cá nhân (INDIVIDUAL)";
        }
        if (caller == null || caller.getRole() != Role.NORMAL_USER) {
            return null;
        }
        int areaLevel = area.getAreaAccessLevel();
        int callerLevel = accessLevelOf(caller);
        String levels = " (khu vực cấp " + areaLevel + ", bạn cấp " + callerLevel + ")";
        if (group) {
            return callerLevel >= areaLevel ? null
                    : "Người tạo đơn nhóm phải tự vào được khu vực bằng cấp truy cập để bảo lãnh thành viên" + levels;
        }
        if (callerLevel >= areaLevel) {
            return "Bạn đã đủ cấp vào khu vực này, không cần tạo yêu cầu truy cập" + levels;
        }
        if (areaLevel - callerLevel > maxLevelGap) {
            return "Chỉ được xin vào khu vực cao hơn cấp của bạn tối đa " + maxLevelGap + " cấp" + levels;
        }
        return null;
    }

    @Transactional(readOnly = true)
    public Page<AreaListItemResponse> getAreas(String keyword, AreaLevel areaLevel, String building, Boolean isActive, Pageable pageable) {
        String cleanKeyword = (keyword != null && !keyword.trim().isEmpty()) ? keyword.trim() : null;
        String cleanBuilding = (building != null && !building.trim().isEmpty()) ? building.trim() : null;
        Page<Area> page = areaRepository.searchAreas(cleanKeyword, areaLevel, cleanBuilding, isActive, pageable);
        return page.map(this::mapToAreaListItemResponse);
    }

    @Transactional(readOnly = true)
    public AreaResponse getAreaById(UUID id) {
        Area area = areaRepository.findById(id)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        return mapToAreaResponse(area);
    }

    @Transactional(readOnly = true)
    public AreaDependencyResponse getDependencies(UUID id) {
        // BR-AD-08: xem trước chỉ đọc, cùng hàm đánh giá với deactivate
        Area area = areaRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        return dependencyChecker.toResponse(area, dependencyChecker.evaluate(area, OffsetDateTime.now()));
    }

    private static final String COORDINATE_PAIR_MESSAGE = "Phải nhập đủ cả vĩ độ và kinh độ";
    private static final double BLOCK_COLLISION_RADIUS_METERS = 3.0;
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;

    // Kiểm tra trước khi khoá: chặn nửa cặp (có vĩ độ thiếu kinh độ hoặc ngược lại) và giá trị không hữu hạn
    private static void validateUpdateCoordinatePairBeforeLock(Double centerLatitude, Double centerLongitude) {
        boolean hasLat = centerLatitude != null;
        boolean hasLng = centerLongitude != null;
        if (hasLat != hasLng) {
            throw new AreaException(AreaErrorCode.ERR_AREA_006, COORDINATE_PAIR_MESSAGE);
        }
        if (hasLat && (!Double.isFinite(centerLatitude) || !Double.isFinite(centerLongitude))) {
            throw new AreaException(AreaErrorCode.ERR_AREA_006, COORDINATE_PAIR_MESSAGE);
        }
    }

    // Phương án U1 sau khi khoá: chỉ cho phép giữ null/null khi bản thân khu vực đang chưa gắn block 3D
    private static void validateUpdateCoordinateClearAfterLock(Area lockedArea, Double centerLatitude, Double centerLongitude) {
        if (centerLatitude == null && centerLongitude == null
                && (lockedArea.getCenterLatitude() != null || lockedArea.getCenterLongitude() != null)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_006, COORDINATE_PAIR_MESSAGE);
        }
    }

    private boolean shouldDetachRestoredBlock(Area area, UUID floorId) {
        Double lat = area.getCenterLatitude();
        Double lng = area.getCenterLongitude();
        if (lat == null || lng == null || floorId == null) {
            return false;
        }
        List<Area> sameFloorAreas = areaRepository.findActivePositionedByFloorIdExcludingId(floorId, area.getId());
        for (Area activeArea : sameFloorAreas) {
            Double otherLat = activeArea.getCenterLatitude();
            Double otherLng = activeArea.getCenterLongitude();
            if (otherLat == null || otherLng == null) {
                continue;
            }
            if (distanceMeters(lat, lng, otherLat, otherLng) <= BLOCK_COLLISION_RADIUS_METERS) {
                return true;
            }
        }
        return false;
    }

    private static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double sinDLat = Math.sin(dLat / 2.0);
        double sinDLng = Math.sin(dLng / 2.0);
        double a = sinDLat * sinDLat + Math.cos(rLat1) * Math.cos(rLat2) * sinDLng * sinDLng;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_METERS * c;
    }

    private com.fa26se040.icss.entity.Floor resolveAndValidateTargetFloor(
            com.fa26se040.icss.entity.Floor currentFloor,
            UUID floorId,
            String building,
            String floor) {
        com.fa26se040.icss.entity.Floor targetFloor = currentFloor;
        if (floorId != null) {
            targetFloor = floorRepository.findById(floorId).orElse(null);
        } else if (building != null && !building.trim().isEmpty() && floor != null && !floor.trim().isEmpty()) {
            targetFloor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase(
                    building.trim(), floor.trim()).orElse(null);
        }

        if (targetFloor == null || !Boolean.TRUE.equals(targetFloor.getIsActive())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_021);
        }
        if (targetFloor.getBuilding() != null && !Boolean.TRUE.equals(targetFloor.getBuilding().getIsActive())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_021);
        }

        if (floorId != null) {
            if (building != null && !building.trim().isEmpty()) {
                String canonicalBuilding = targetFloor.getBuilding() != null ? targetFloor.getBuilding().getName() : null;
                if (canonicalBuilding == null || !canonicalBuilding.trim().equalsIgnoreCase(building.trim())) {
                    throw new AreaException(AreaErrorCode.ERR_AREA_021);
                }
            }
            if (floor != null && !floor.trim().isEmpty()) {
                String canonicalFloor = targetFloor.getName();
                if (canonicalFloor == null || !canonicalFloor.trim().equalsIgnoreCase(floor.trim())) {
                    throw new AreaException(AreaErrorCode.ERR_AREA_021);
                }
            }
        }
        return targetFloor;
    }

    @Transactional
    public AreaResponse create(AreaCreateRequest req, String actorEmail) {
        String name = areaValidator.validateAndNormalizeName(req.getName());

        if (req.getAreaLevel() == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_003);
        }

        resolveActorId(actorEmail);

        // V83 (BR-PR-23): cấp = cấp của loại (Công khai 1, Bảo mật 2, Bảo mật cao 3); cờ chỉ định đích danh luôn false
        int areaAccessLevel = req.getAreaLevel().level();

        com.fa26se040.icss.entity.Floor targetFloor = resolveAndValidateTargetFloor(
                null, req.getFloorId(), req.getBuilding(), req.getFloor());

        if (areaRepository.existsByFloorIdAndNameIgnoreCase(targetFloor.getId(), name)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_020);
        }

        String buildingVal = targetFloor.getBuilding() != null
                ? targetFloor.getBuilding().getName()
                : (req.getBuilding() != null ? req.getBuilding().trim() : null);

        String floorVal = targetFloor.getName();

        Area area = Area.builder()
                .name(name)
                .areaLevel(req.getAreaLevel())
                .areaAccessLevel(areaAccessLevel)
                .explicitAuthorizationRequired(false)
                .floorEntity(targetFloor)
                .building(buildingVal)
                .floor(floorVal)
                .centerLatitude(req.getCenterLatitude())
                .centerLongitude(req.getCenterLongitude())
                .isActive(true)
                .build();

        try {
            Area savedArea = areaRepository.saveAndFlush(area);
            User actor = actorEmail != null ? userRepository.findByEmail(actorEmail).orElse(null) : null;
            auditService.record(
                    AuditTargetType.AREA,
                    AuditAction.CREATE,
                    savedArea.getId().toString(),
                    savedArea,
                    null,
                    null,
                    AreaSnapshot.from(savedArea),
                    null,
                    actor
            );
            return mapToAreaResponse(savedArea);
        } catch (DataIntegrityViolationException ex) {
            log.warn("Data integrity violation on creating area [{}]: {}", name, ex.getMessage());
            String msg = (ex.getMessage() + " " + (ex.getRootCause() != null ? ex.getRootCause().getMessage() : "")).toLowerCase();
            if (msg.contains("ux_areas_floor_name_active")) {
                throw new AreaException(AreaErrorCode.ERR_AREA_020);
            }
            throw ex;
        }
    }

    @Transactional
    public AreaResponse update(UUID id, AreaUpdateRequest req, String actorEmail) {
        // 1. Hợp lệ dữ liệu (400) trước khi khoá: loại, version (BR-TC-13), lý do nếu có theo cấu hình độ dài lý do (TC-12)
        if (req.getAreaLevel() == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_003);
        }
        validateUpdateCoordinatePairBeforeLock(req.getCenterLatitude(), req.getCenterLongitude());
        requireVersion(req.getVersion());
        String reason = normalizeReason(req.getReason(), false);
        // Đổi loại bắt buộc lý do (TC-02): đọc loại hiện tại không khoá, không nạp entity; kiểm lại sau khi khoá
        AreaLevel peekLevel = areaRepository.findAreaLevelById(id).orElse(null);
        if (peekLevel != null && peekLevel != req.getAreaLevel() && reason == null) {
            throw reasonError();
        }

        // 2. Khoá area, so version sau khi khoá (409 ERR_AREA_045)
        Area area = areaRepository.findByIdWithLock(id)
                .filter(a -> a.getDeletedAt() == null)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        checkVersion(area, req.getVersion());
        validateUpdateCoordinateClearAfterLock(area, req.getCenterLatitude(), req.getCenterLongitude());
        AreaRowState before = AreaRowState.of(area);
        OffsetDateTime now = OffsetDateTime.now();
        boolean typeChange = area.getAreaLevel() != req.getAreaLevel();
        if (typeChange && reason == null) {
            throw reasonError();
        }

        AreaSnapshot beforeSnapshot = AreaSnapshot.from(area);

        String name = areaValidator.validateAndNormalizeName(req.getName());

        // 3. Đổi loại: đánh giá lại trên dữ liệu đã khoá (cùng hàm với xem trước — TC-03b); bị chặn -> không đổi gì (TC-11)
        TypeChangeEvaluation evaluation = null;
        if (typeChange) {
            evaluation = evaluateTypeChange(area, req.getAreaLevel(), now);
            if (!evaluation.blockers().isEmpty()) {
                throw evaluation.blockers().get(0);
            }
        }

        resolveActorId(actorEmail);

        com.fa26se040.icss.entity.Floor targetFloor = resolveAndValidateTargetFloor(
                area.getFloorEntity(), req.getFloorId(), req.getBuilding(), req.getFloor());

        if (areaRepository.existsByFloorIdAndNameIgnoreCaseExcludingId(id, targetFloor.getId(), name)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_020);
        }

        String buildingVal = targetFloor.getBuilding() != null
                ? targetFloor.getBuilding().getName()
                : (req.getBuilding() != null ? req.getBuilding().trim() : area.getBuilding());

        String floorVal = targetFloor.getName();

        area.setName(name);
        area.setAreaLevel(req.getAreaLevel());
        area.setFloorEntity(targetFloor);
        area.setBuilding(buildingVal);
        area.setFloor(floorVal);
        area.setCenterLatitude(req.getCenterLatitude());
        area.setCenterLongitude(req.getCenterLongitude());
        if (typeChange) {
            // TC-04 (V83): cấp theo loại mới, cờ luôn false
            area.setAreaAccessLevel(evaluation.newAccessLevel());
            area.setExplicitAuthorizationRequired(false);
        }
        boolean changed = !AreaRowState.of(area).values().equals(before.values());
        bumpVersionIfChanged(area, before);

        // Mọi audit của thao tác (CHANGE_TYPE + huỷ đơn của hệ thống) dùng chung một correlation
        boolean ownCorrelation = com.fa26se040.icss.context.AuditContext.getCorrelationId() == null;
        if (ownCorrelation) {
            com.fa26se040.icss.context.AuditContext.setCorrelationId(UUID.randomUUID());
        }
        try {
            Area savedArea = areaRepository.saveAndFlush(area);
            User actor = actorEmail != null ? userRepository.findByEmail(actorEmail).orElse(null) : null;
            if (changed) {
                if (typeChange) {
                    auditService.record(
                            AuditTargetType.AREA,
                            AuditAction.CHANGE_TYPE,
                            savedArea.getId().toString(),
                            savedArea,
                            null,
                            beforeSnapshot,
                            AreaSnapshot.from(savedArea),
                            reason,
                            actor
                    );
                    List<com.fa26se040.icss.entity.AccessRequest> cancelled =
                            cancelRequestsBySystem(savedArea, evaluation.allToCancel(), now, AREA_TYPE_CHANGE_SOURCE);
                    closeGuestVisitsOnTypeChange(savedArea, evaluation, actor, now);
                    syncCameraTypesOnTypeChange(savedArea, evaluation.newLevel());
                    notifyAfterTypeChange(savedArea, evaluation.currentLevel(), evaluation.newLevel(), reason, cancelled);
                } else {
                    auditService.record(
                            AuditTargetType.AREA,
                            AuditAction.UPDATE,
                            savedArea.getId().toString(),
                            savedArea,
                            null,
                            beforeSnapshot,
                            AreaSnapshot.from(savedArea),
                            reason,
                            actor
                    );
                }
                notifyAiCacheRefreshAfterCommit();
            }
            return mapToAreaResponse(savedArea);
        } catch (DataIntegrityViolationException ex) {
            log.warn("Data integrity violation on updating area [{}]: {}", name, ex.getMessage());
            String msg = (ex.getMessage() + " " + (ex.getRootCause() != null ? ex.getRootCause().getMessage() : "")).toLowerCase();
            if (msg.contains("ux_areas_floor_name_active")) {
                throw new AreaException(AreaErrorCode.ERR_AREA_020);
            }
            throw ex;
        } finally {
            if (ownCorrelation) {
                com.fa26se040.icss.context.AuditContext.clearCorrelationId();
            }
        }
    }

    /**
     * Step 6 (BR-AD-01..06, 09): ADMIN vô hiệu hoá khu vực trong MỘT transaction.
     * Thứ tự: kiểm lý do + version -> khoá areas -> so version -> đánh giá blocker (lỗi thì không đổi gì)
     * -> thu hồi AP, huỷ đơn, huỷ / thu hồi lượt khách -> is_active = false, deleted_at, version + 1 -> audit.
     * Thông báo gửi sau commit.
     */
    @Transactional
    public AreaResponse deactivate(UUID id, com.fa26se040.icss.dto.area.AreaDeactivateRequest req, String actorEmail) {
        String reason = normalizeReason(req != null ? req.reason() : null, true);
        Long version = req != null ? req.version() : null;
        requireVersion(version);
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        boolean ownCorrelation = com.fa26se040.icss.context.AuditContext.getCorrelationId() == null;
        if (ownCorrelation) {
            com.fa26se040.icss.context.AuditContext.setCorrelationId(UUID.randomUUID());
        }
        try {
            Area area = areaRepository.findByIdWithLock(id)
                    .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
            checkVersion(area, version);
            if (area.getDeletedAt() != null) {
                throw new AreaException(AreaErrorCode.ERR_AREA_053);
            }

            OffsetDateTime now = OffsetDateTime.now();
            AreaDependencyChecker.DeactivationEvaluation evaluation = dependencyChecker.evaluate(area, now);
            if (!evaluation.canDeactivate()) {
                throw evaluation.firstBlockerException();
            }

            String derivedReason = deactivationReason(reason);
            revokeAssignedPersonnelOnDeactivation(area, evaluation.apToRevoke(), actor, derivedReason, now);
            List<com.fa26se040.icss.entity.AccessRequest> cancelled = cancelRequestsBySystem(area,
                    evaluation.requestsToCancel().stream().map(r -> new CancelCandidate(r, derivedReason)).toList(),
                    now, AREA_DEACTIVATION_SOURCE);
            List<UUID> visitIds = new ArrayList<>();
            evaluation.guestVisitsToCancel().forEach(v -> visitIds.add(v.getId()));
            evaluation.guestVisitsToRevoke().forEach(v -> visitIds.add(v.getId()));
            if (!visitIds.isEmpty()) {
                guestVisitServiceProvider.getObject().closeForAreaDeactivation(visitIds, actor, derivedReason, now);
            }

            AreaSnapshot beforeSnapshot = AreaSnapshot.from(area);
            AreaRowState before = AreaRowState.of(area);
            area.setIsActive(false);
            area.setDeletedAt(now);
            // Mục 2A: giải phóng block 3D khi vô hiệu hóa; tọa độ gốc đã được giữ trong beforeSnapshot (audit_logs)
            area.setCenterLatitude(null);
            area.setCenterLongitude(null);
            bumpVersionIfChanged(area, before);
            Area savedArea = areaRepository.save(area);

            auditService.record(
                    AuditTargetType.AREA,
                    AuditAction.DEACTIVATE,
                    savedArea.getId().toString(),
                    savedArea,
                    null,
                    beforeSnapshot,
                    AreaSnapshot.from(savedArea),
                    reason,
                    actor
            );
            notifyRequestsCancelledBySystem(savedArea.getName(), cancelled);
            return mapToAreaResponse(savedArea);
        } finally {
            if (ownCorrelation) {
                com.fa26se040.icss.context.AuditContext.clearCorrelationId();
            }
        }
    }

    /**
     * Step 6 (BR-AD-07): ADMIN khôi phục khu vực đã vô hiệu hoá. Không tự khôi phục AP / đơn / lượt khách / camera.
     * Chặn 409 khi khu vực chưa vô hiệu hoá (054), tầng / toà không còn hoạt động (055),
     * trùng tên với khu vực đang hoạt động cùng tầng (020).
     */
    @Transactional
    public AreaResponse restore(UUID id, com.fa26se040.icss.dto.area.AreaRestoreRequest req, String actorEmail) {
        String reason = normalizeReason(req != null ? req.reason() : null, true);
        Long version = req != null ? req.version() : null;
        requireVersion(version);
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        Area area = areaRepository.findByIdWithLock(id)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        checkVersion(area, version);
        if (area.getDeletedAt() == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_054);
        }
        com.fa26se040.icss.entity.Floor floorEntity = area.getFloorEntity();
        if (floorEntity == null || !Boolean.TRUE.equals(floorEntity.getIsActive())
                || floorEntity.getBuilding() == null || !Boolean.TRUE.equals(floorEntity.getBuilding().getIsActive())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_055);
        }
        if (areaRepository.existsByFloorIdAndNameIgnoreCaseExcludingId(area.getId(), floorEntity.getId(), area.getName())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_020);
        }

        AreaSnapshot beforeSnapshot = AreaSnapshot.from(area);
        AreaRowState before = AreaRowState.of(area);
        // Mục 2A: tránh đè block 3D nếu dữ liệu cũ còn tọa độ trùng với khu vực đang hoạt động cùng tầng
        if (shouldDetachRestoredBlock(area, floorEntity.getId())) {
            area.setCenterLatitude(null);
            area.setCenterLongitude(null);
        }
        area.setIsActive(true);
        area.setDeletedAt(null);
        bumpVersionIfChanged(area, before);
        Area savedArea = areaRepository.save(area);

        auditService.record(
                AuditTargetType.AREA,
                AuditAction.RESTORE,
                savedArea.getId().toString(),
                savedArea,
                null,
                beforeSnapshot,
                AreaSnapshot.from(savedArea),
                reason,
                actor
        );
        return mapToAreaResponse(savedArea);
    }

    /** BR-AD-04: "Khu vực bị vô hiệu hoá: <lý do>", cắt còn 500 ký tự (giới hạn cột lý do + audit). */
    static String deactivationReason(String reason) {
        String full = DEACTIVATION_REASON_PREFIX + reason;
        return full.length() <= 500 ? full : full.substring(0, 499) + "…";
    }

    /**
     * BR-AD-04: thu hồi AP ACTIVE + UPCOMING của khu vực, revoked_by = ADMIN đang thao tác, audit từng AP
     * (AREA_ASSIGNMENT / REVOKE) cùng correlation. Người được gán nhận ACCESS_PERMISSION_REVOKED SAU commit (H1).
     */
    private void revokeAssignedPersonnelOnDeactivation(Area area, List<com.fa26se040.icss.entity.AreaAssignedPersonnel> aps,
                                                       User actor, String reason, OffsetDateTime now) {
        for (com.fa26se040.icss.entity.AreaAssignedPersonnel ap : aps) {
            com.fa26se040.icss.enums.AssignedPersonnelStatus oldStatus = AreaAssignedPersonnelService.computeStatus(ap, now);
            ap.setRevokedAt(now);
            ap.setRevokedBy(actor);
            ap.setRevokeReason(reason);
            ap.setUpdatedAt(now);
            assignedPersonnelRepository.save(ap);
            auditService.record(
                    AuditTargetType.AREA_ASSIGNMENT,
                    AuditAction.REVOKE,
                    ap.getId().toString(),
                    area,
                    ap.getUser(),
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaAssignmentAuditSnapshot(ap.getValidFrom(), ap.getValidTo(), oldStatus),
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaAssignmentAuditSnapshot(ap.getValidFrom(), ap.getValidTo(),
                            com.fa26se040.icss.enums.AssignedPersonnelStatus.REVOKED),
                    reason,
                    actor
            );
        }
        notifyAssignedPersonnelRevoked(area.getName(), aps, reason);
    }

    /** H1 (BR-AD-04): mỗi AP bị thu hồi -> 1 thông báo cho người được gán, gửi sau commit, lỗi không ảnh hưởng nghiệp vụ. */
    private void notifyAssignedPersonnelRevoked(String areaName, List<com.fa26se040.icss.entity.AreaAssignedPersonnel> aps,
                                                String reason) {
        record ApNotice(UUID apId, User recipient, String message) {
        }
        List<ApNotice> notices = aps.stream()
                .filter(ap -> ap.getUser() != null)
                .map(ap -> new ApNotice(ap.getId(), ap.getUser(),
                        "Quyền chỉ định ra vào khu vực " + areaName + " của bạn đã bị thu hồi. Lý do: " + reason + "."))
                .toList();
        if (notices.isEmpty()) {
            return;
        }
        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider != null
                    ? inAppNotificationServiceProvider.getIfAvailable() : null;
            if (notifService == null) {
                return;
            }
            for (ApNotice n : notices) {
                try {
                    notifService.createForUser(
                            n.recipient(),
                            com.fa26se040.icss.enums.NotificationType.ACCESS_PERMISSION_REVOKED,
                            "Quyền chỉ định ra vào bị thu hồi",
                            n.message(),
                            n.apId(),
                            REF_TYPE_AREA_ASSIGNMENT
                    );
                } catch (Exception ex) {
                    log.error("Failed to send ACCESS_PERMISSION_REVOKED for assignment {}: {}", n.apId(), ex.getMessage(), ex);
                }
            }
        });
    }

    static String buildPendingSchedulesErrorMessage(List<com.fa26se040.icss.entity.AreaEventSchedule> schedules) {
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
        java.time.format.DateTimeFormatter dtfDateHour = java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(zone);
        java.time.format.DateTimeFormatter dtfTime = java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(zone);

        List<String> items = new ArrayList<>();
        int limit = Math.min(schedules.size(), 5);
        for (int i = 0; i < limit; i++) {
            com.fa26se040.icss.entity.AreaEventSchedule s = schedules.get(i);
            String timeStr;
            if (s.getStartAt().atZoneSameInstant(zone).toLocalDate().equals(s.getEndAt().atZoneSameInstant(zone).toLocalDate())) {
                timeStr = dtfDateHour.format(s.getStartAt()) + "–" + dtfTime.format(s.getEndAt());
            } else {
                timeStr = dtfDateHour.format(s.getStartAt()) + "–" + dtfDateHour.format(s.getEndAt());
            }
            String creatorName = (s.getCreatedBy() != null && s.getCreatedBy().getFullName() != null)
                    ? s.getCreatedBy().getFullName() : "Facility Manager";
            items.add(timeStr + " (" + creatorName + ")");
        }
        String listStr = String.join(", ", items);
        if (schedules.size() > 5) {
            listStr += ", và " + (schedules.size() - 5) + " lịch khác";
        }
        return String.format("Khu vực còn %d lịch sự kiện chưa diễn ra: %s. Liên hệ quản lý cơ sở vật chất để huỷ lịch trước.",
                schedules.size(), listStr);
    }

    @Transactional(readOnly = true)
    public AreaCameraResponse getCamerasForArea(UUID areaId) {
        Area area = areaRepository.findByIdAndDeletedAtIsNull(areaId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));

        List<Camera> cameras = cameraRepository.findByAreaIdAndDeletedAtIsNull(areaId);
        List<CameraSimpleResponse> cameraResponses = cameras.stream()
                .map(c -> CameraSimpleResponse.builder()
                        .id(c.getId())
                        .cameraCode(c.getCameraCode())
                        .name(c.getName())
                        .status(c.getStatus())
                        .operationalStatus(c.getOperationalStatus())
                        .build())
                .collect(Collectors.toList());

        return AreaCameraResponse.builder()
                .areaId(area.getId())
                .areaName(area.getName())
                .cameras(cameraResponses)
                .build();
    }

    private UUID resolveActorId(String email) {
        return userRepository.findByEmail(email)
                .map(User::getId)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));
    }

    @Transactional
    public AreaResponse updateAccessRules(UUID id, AreaAccessRulesUpdateRequest req) {
        return updateAccessRules(id, req, null);
    }

    /**
     * V83 (D4, BR-PR-23): cấp khu = cấp của loại, không còn sửa riêng từng khu; muốn đổi cấp thì đổi loại
     * (PUT /api/areas/{id}, có xem trước, huỷ đơn và audit). Giữ endpoint để client cũ nhận 400 rõ ràng (ERR_AREA_056).
     */
    @Transactional
    public AreaResponse updateAccessRules(UUID id, AreaAccessRulesUpdateRequest req, String actorEmail) {
        throw new AreaException(AreaErrorCode.ERR_AREA_056);
    }

    @Transactional(readOnly = true)
    public List<AreaMapPinResponse> getMapPins(String building) {
        String cleanBuilding = (building != null && !building.trim().isEmpty()) ? building.trim() : null;
        List<Area> areas = (cleanBuilding != null)
                ? areaRepository.findAreaMapPinsByBuilding(cleanBuilding)
                : areaRepository.findAllAreaMapPins();
        return areas.stream()
                .map(a -> AreaMapPinResponse.builder()
                        .id(a.getId())
                        .name(a.getName())
                        .areaLevel(a.getAreaLevel())
                        .areaAccessLevel(a.getAreaAccessLevel())
                        .building(a.getBuilding())
                        .floor(a.getFloor())
                        .centerLatitude(a.getCenterLatitude())
                        .centerLongitude(a.getCenterLongitude())
                        .isActive(a.getIsActive())
                        .build())
                .toList();
    }

    // N2: khoảng hợp lệ lấy từ min_value / max_value ở DB (không viết cứng); ngoài khoảng -> WARN + mặc định của ConfigKey
    public int getEventModeMinMinutes() {
        return systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.EVENT_MODE_MIN_MINUTES);
    }

    public int getEventModeExpiryReminderMinutes() {
        return systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.EVENT_MODE_EXPIRY_REMINDER_MINUTES);
    }

    public int getEventModeScheduleMaxLeadDays() {
        return systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.EVENT_MODE_SCHEDULE_MAX_LEAD_DAYS);
    }

    public int getEventModeScheduleReminderMinutes() {
        return systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.EVENT_MODE_SCHEDULE_REMINDER_MINUTES);
    }

    @org.springframework.scheduling.annotation.Scheduled(cron = "${icss.scheduler.notification-event-mode-expiring-cron:0 */1 * * * *}")
    @Transactional
    public int scanAndSendEventModeExpiryReminders() {
        int reminderMinutes = getEventModeExpiryReminderMinutes();
        if (reminderMinutes <= 0) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime reminderThreshold = now.plusMinutes(reminderMinutes);

        List<com.fa26se040.icss.entity.AreaEventSession> activeSessions =
                eventSessionRepository.findSessionsNearingExpiry(now, reminderThreshold);

        if (activeSessions.isEmpty()) {
            return 0;
        }

        java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();

        int count = 0;
        for (com.fa26se040.icss.entity.AreaEventSession session : activeSessions) {
            Area area = areaRepository.findById(session.getArea().getId()).orElse(session.getArea());
            if (area == null || !area.isEventActive(now)) {
                continue;
            }

            session.setExpiryRemindedAt(now);
            eventSessionRepository.save(session);
            count++;

            if (notifService != null) {
                List<User> recipients = resolveFmRecipients(session.getStartedBy());

                if (!recipients.isEmpty()) {
                    String areaName = area.getName();
                    String plannedStr = dtf.format(session.getPlannedEnd());
                    notifService.createForUsers(
                            recipients,
                            com.fa26se040.icss.enums.NotificationType.EVENT_MODE_EXPIRING,
                            "Chế độ sự kiện sắp hết hạn",
                            String.format("Chế độ sự kiện tại khu vực %s sẽ kết thúc lúc %s. Vui lòng kiểm tra hoặc điều chỉnh giờ kết thúc nếu cần.", areaName, plannedStr),
                            area.getId(),
                            "AREA"
                    );
                }
            }
        }
        return count;
    }

    /**
     * Người nhận thông báo phía FM (BR-EV-29, dùng chung cho nhắc lịch / lịch FAILED): người phụ trách nếu còn là
     * FM đang hoạt động, không thì mọi FM đang hoạt động.
     */
    private List<User> resolveFmRecipients(User preferred) {
        if (preferred != null && Boolean.TRUE.equals(preferred.getIsActive()) && preferred.getRole() == com.fa26se040.icss.enums.Role.FACILITY_MANAGER) {
            return List.of(preferred);
        }
        return userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.FACILITY_MANAGER);
    }

    /**
     * BR-EV-A5: câu ERR_AREA_030 theo trạng thái thật của khu vực (4 dạng, giờ "HH:mm dd/MM/yyyy"):
     * đang mở đến {openUntil} · đã tắt lúc {actual_end} (phiên gần nhất có ended_by) ·
     * đã hết hạn lúc {planned_end} (đóng do hết giờ, hoặc quá planned_end chưa đóng) · đang tắt (chưa có phiên nào).
     */
    private String buildEventModeStatusChangedMessage(Area area, OffsetDateTime now) {
        java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        String prefix = "Trạng thái sự kiện đã thay đổi: ";
        String suffix = ". Vui lòng tải lại trang.";
        if (area.isEventActive(now)) {
            return prefix + "đang mở đến " + dtf.format(area.getOpenUntil()) + suffix;
        }
        com.fa26se040.icss.entity.AreaEventSession last = eventSessionRepository
                .findTopByAreaIdOrderByStartedAtDesc(area.getId()).orElse(null);
        if (last != null) {
            if (last.getActualEnd() != null && last.getEndedBy() != null) {
                return prefix + "đã tắt lúc " + dtf.format(last.getActualEnd()) + suffix;
            }
            if (last.getActualEnd() != null || !last.getPlannedEnd().isAfter(now)) {
                return prefix + "đã hết hạn lúc " + dtf.format(last.getPlannedEnd()) + suffix;
            }
        } else if (area.getOpenUntil() != null && !area.getOpenUntil().isAfter(now)) {
            // Dữ liệu cũ: cờ sự kiện không kèm phiên, đã quá giờ kết thúc
            return prefix + "đã hết hạn lúc " + dtf.format(area.getOpenUntil()) + suffix;
        }
        return prefix + "đang tắt" + suffix;
    }

    private void executeAfterCommitOrImmediately(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    }
            );
        } else {
            action.run();
        }
    }

    private void sendGuardEventModeChangedNotification(Area area, com.fa26se040.icss.enums.AuditAction action, User actor, OffsetDateTime openUntil) {
        sendGuardEventModeChangedNotification(area, action, actor, openUntil, false);
    }

    private void sendGuardEventModeChangedNotification(Area area, com.fa26se040.icss.enums.AuditAction action, User actor, OffsetDateTime openUntil, boolean afterCommit) {
        Runnable sendTask = () -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();
            if (notifService == null) {
                return;
            }
            List<User> activeGuards = userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.GUARD);
            if (activeGuards.isEmpty()) {
                return;
            }

            java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
            String actionText;
            if (action == com.fa26se040.icss.enums.AuditAction.ENABLE_EVENT_MODE) {
                actionText = "Bật";
            } else {
                actionText = "Tắt";
            }

            String actorName = (actor != null && actor.getFullName() != null) ? actor.getFullName() : "Facility Manager";
            String message;
            if (action == com.fa26se040.icss.enums.AuditAction.EXPIRE_EVENT_MODE) {
                // Hết giờ tự đóng: không có người thao tác, openUntil = planned_end của phiên vừa đóng
                message = String.format("Khu vực %s: chế độ sự kiện đã tự kết thúc lúc %s.", area.getName(), dtf.format(openUntil));
            } else if (openUntil != null) {
                message = String.format("Khu vực %s: %s chế độ sự kiện đến %s bởi %s.", area.getName(), actionText, dtf.format(openUntil), actorName);
            } else {
                message = String.format("Khu vực %s: %s chế độ sự kiện bởi %s.", area.getName(), actionText, actorName);
            }

            notifService.createForUsers(
                    activeGuards,
                    com.fa26se040.icss.enums.NotificationType.EVENT_MODE_CHANGED,
                    "Chế độ sự kiện khu vực thay đổi",
                    message,
                    area.getId(),
                    "AREA"
            );
        };

        if (afterCommit) {
            executeAfterCommitOrImmediately(sendTask);
        } else {
            sendTask.run();
        }
    }

    @Transactional
    public AreaResponse updateEventMode(UUID id, AreaEventModeUpdateRequest req, String actorEmail) {
        log.info("Updating event mode for area {}: action={}, openUntil={}, reasonCode={}, version={}",
                id, req != null ? req.action() : null, req != null ? req.openUntil() : null,
                req != null ? req.reasonCode() : null, req != null ? req.version() : null);

        // 1. Hợp lệ dữ liệu (400) TRƯỚC khi khoá (BR-EV-A4)
        if (req == null) {
            throw eventNoteError();
        }
        // EV-A1: có khoá "enabled" (kể cả null) -> 046, kiểm trước action
        if (req.enabled() != null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_046);
        }
        com.fa26se040.icss.enums.EventModeAction eventAction = req.action();
        if (eventAction == null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_047);
        }
        // X-01a: sự kiện chỉ mở qua lịch (job kích hoạt) và chỉ đóng khi hết giờ hoặc FM bấm Dừng -> chỉ nhận DISABLE
        if (eventAction != com.fa26se040.icss.enums.EventModeAction.DISABLE) {
            throw new AreaException(AreaErrorCode.ERR_AREA_058);
        }
        // Màn Quản lý sự kiện (21/10): dừng sự kiện (DISABLE) ghi chú không bắt buộc
        String trimmedNote = optionalEventNote(req.note());
        String rawReasonCode = req.reasonCode();
        if (rawReasonCode == null || rawReasonCode.trim().isEmpty()) {
            throw eventNoteError();
        }
        String normReasonCode = rawReasonCode.trim().toUpperCase();
        requireVersion(req.version());

        // EV-A2: lý do tra theo (nhóm EVENT_DISABLE, code); không có trong nhóm -> 026
        com.fa26se040.icss.enums.AuditAction action = com.fa26se040.icss.enums.AuditAction.DISABLE_EVENT_MODE;
        com.fa26se040.icss.entity.ReasonCatalog reasonItem = findReasonInGroup("EVENT_DISABLE", normReasonCode);
        String reasonLabel = reasonItem.getLabel();

        // 2. Khoá area (B2). Không tồn tại -> ERR_AREA_002
        Area area = areaRepository.findByIdWithLock(id)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));

        // now lấy SAU khi đã có khoá (R4)
        OffsetDateTime now = OffsetDateTime.now();

        // 3. Version so sau khi khoá (409 045), trước ý định / trạng thái
        checkVersion(area, req.version());
        AreaRowState before = AreaRowState.of(area);

        // Dọn phiên hết hạn trong cùng transaction, trên CHÍNH entity area đã khoá
        cleanupExpiredSessions(area, now);

        // 4. Ý định vs trạng thái sau khi khoá (EV-A3): DISABLE khi đang tắt hoặc hết hạn -> 030
        boolean activeNow = area.isEventActive(now);
        boolean oldEnabled = Boolean.TRUE.equals(area.getOpenToMembers());
        OffsetDateTime oldOpenUntil = area.getOpenUntil();
        if (!activeNow) {
            throw new AreaException(AreaErrorCode.ERR_AREA_030, buildEventModeStatusChangedMessage(area, now));
        }

        // 5. Loại khu vực (ERR_AREA_022)
        if (!eventModeAllowed(area.getAreaLevel())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_022);
        }

        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        UUID closedScheduleId = null;
        String closedScheduleStatus = null;
        com.fa26se040.icss.entity.AreaEventSession currentSession = eventSessionRepository.findByAreaIdAndActualEndIsNull(id).orElse(null);
        if (currentSession != null) {
            currentSession.setActualEnd(now);
            currentSession.setEndedBy(actor);
            eventSessionRepository.save(currentSession);
            // BR-ES-S1/S2: FM tắt phiên do lịch sinh ra -> lịch ENDED_EARLY, cùng transaction đóng phiên
            closedScheduleId = currentSession.getScheduleId();
            closedScheduleStatus = finishScheduleOfSession(currentSession, com.fa26se040.icss.enums.AreaEventScheduleStatus.ENDED_EARLY);
        }

        area.setOpenToMembers(false);
        area.setOpenUntil(null);

        area.setUpdatedAt(now);
        bumpVersionIfChanged(area, before);
        Area savedArea = areaRepository.save(area);

        // 6. Ghi dữ liệu + 1 dòng audit AREA_EVENT_MODE + thông báo GUARD (B10)
        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot oldSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(oldEnabled, oldOpenUntil, null, null, null);
        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot newSnapshot = closedScheduleStatus != null
                ? new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(savedArea.getOpenToMembers(), savedArea.getOpenUntil(),
                        normReasonCode, reasonLabel, trimmedNote, null, null, closedScheduleId, closedScheduleStatus)
                : new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(savedArea.getOpenToMembers(), savedArea.getOpenUntil(),
                        normReasonCode, reasonLabel, trimmedNote);

        auditService.record(
                com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_MODE,
                action,
                savedArea.getId().toString(),
                savedArea,
                null,
                oldSnapshot,
                newSnapshot,
                trimmedNote,
                actor
        );

        sendGuardEventModeChangedNotification(savedArea, action, actor, savedArea.getOpenUntil());

        return mapToAreaResponse(savedArea);
    }

    /**
     * EV-A2 / ES-L2: tra lý do theo (nhóm, mã). Mã có ở nhóm khác -> 400 ERR_AREA_026; không tồn tại hoặc ngừng dùng -> 025.
     */
    private com.fa26se040.icss.entity.ReasonCatalog findReasonInGroup(String actionType, String normReasonCode) {
        com.fa26se040.icss.entity.ReasonCatalog reasonItem = reasonCatalogRepository
                .findByActionTypeAndCode(actionType, normReasonCode)
                .orElse(null);
        if (reasonItem == null) {
            if (reasonCatalogRepository.existsByCode(normReasonCode)) {
                throw new AreaException(AreaErrorCode.ERR_AREA_026);
            }
            throw new AreaException(AreaErrorCode.ERR_AREA_025);
        }
        if (!Boolean.TRUE.equals(reasonItem.getIsActive())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_025);
        }
        return reasonItem;
    }

    /**
     * BR-ES-S1: phiên có lịch nguồn đóng -> lịch STARTED chuyển sang trạng thái đích (COMPLETED / ENDED_EARLY).
     * Trả trạng thái mới để ghi vào snapshot audit đóng phiên (BR-ES-S2); lịch không đổi -> null.
     */
    private String finishScheduleOfSession(com.fa26se040.icss.entity.AreaEventSession session,
                                           com.fa26se040.icss.enums.AreaEventScheduleStatus target) {
        if (session == null || session.getScheduleId() == null || eventScheduleRepository == null) {
            return null;
        }
        com.fa26se040.icss.entity.AreaEventSchedule schedule = eventScheduleRepository.findById(session.getScheduleId()).orElse(null);
        if (schedule == null || schedule.getStatus() != com.fa26se040.icss.enums.AreaEventScheduleStatus.STARTED) {
            return null;
        }
        schedule.setStatus(target);
        eventScheduleRepository.save(schedule);
        return target.name();
    }

    /** differsFromPreset luôn false từ V83 (loại ⇔ cấp); giữ field cho FE cũ. */
    private AreaResponse mapToAreaResponse(Area area) {
        OffsetDateTime now = OffsetDateTime.now();
        boolean openToMembers = Boolean.TRUE.equals(area.getOpenToMembers());
        OffsetDateTime openUntil = area.getOpenUntil();
        boolean eventActive = area.isEventActive(now);
        EventTimeline timeline = computeEventTimeline(area, now);
        int upcomingScheduleCount = (eventScheduleRepository != null && area.getId() != null)
                ? (int) eventScheduleRepository.countByAreaIdAndStatus(area.getId(), com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED)
                : 0;

        return AreaResponse.builder()
                .id(area.getId())
                .name(area.getName())
                .areaLevel(area.getAreaLevel())
                .areaAccessLevel(area.getAreaAccessLevel())
                .explicitAuthorizationRequired(area.getExplicitAuthorizationRequired())
                .building(area.getBuilding())
                .floor(area.getFloor())
                .centerLatitude(area.getCenterLatitude())
                .centerLongitude(area.getCenterLongitude())
                .isActive(area.getIsActive())
                .createdAt(area.getCreatedAt())
                .updatedAt(area.getUpdatedAt())
                .differsFromPreset(false)
                .openToMembers(openToMembers)
                .openUntil(openUntil)
                .eventActive(eventActive)
                .eventStartedAt(timeline.startedAt())
                .eventStartedByName(timeline.startedByName())
                .eventLastAdjustedAt(timeline.lastAdjustedAt())
                .eventLastAdjustedByName(timeline.lastAdjustedByName())
                .upcomingScheduleCount(upcomingScheduleCount)
                .version(area.getVersion())
                .build();
    }

    private AreaListItemResponse mapToAreaListItemResponse(Area area) {
        OffsetDateTime now = OffsetDateTime.now();
        boolean openToMembers = Boolean.TRUE.equals(area.getOpenToMembers());
        OffsetDateTime openUntil = area.getOpenUntil();
        boolean eventActive = area.isEventActive(now);
        EventTimeline timeline = computeEventTimeline(area, now);
        int upcomingScheduleCount = (eventScheduleRepository != null && area.getId() != null)
                ? (int) eventScheduleRepository.countByAreaIdAndStatus(area.getId(), com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED)
                : 0;

        return AreaListItemResponse.builder()
                .id(area.getId())
                .name(area.getName())
                .areaLevel(area.getAreaLevel())
                .areaAccessLevel(area.getAreaAccessLevel())
                .explicitAuthorizationRequired(area.getExplicitAuthorizationRequired())
                .building(area.getBuilding())
                .floor(area.getFloor())
                .isActive(area.getIsActive())
                .differsFromPreset(false)
                .centerLatitude(area.getCenterLatitude())
                .centerLongitude(area.getCenterLongitude())
                .openToMembers(openToMembers)
                .openUntil(openUntil)
                .eventActive(eventActive)
                .eventStartedAt(timeline.startedAt())
                .eventStartedByName(timeline.startedByName())
                .eventLastAdjustedAt(timeline.lastAdjustedAt())
                .eventLastAdjustedByName(timeline.lastAdjustedByName())
                .upcomingScheduleCount(upcomingScheduleCount)
                .version(area.getVersion())
                .build();
    }

    /**
     * Mốc thời gian của sự kiện đang mở, CHỈ để hiển thị.
     * Chuỗi phiên = phiên đang mở + các phiên liền trước nối tiếp (actual_end của phiên trước = started_at
     * của phiên sau, bằng nhau tuyệt đối — do thao tác ĐIỀU CHỈNH tạo ra trong cùng một request).
     * startedAt = started_at của phiên đầu chuỗi; lastAdjustedAt = started_at của phiên đang mở nếu chuỗi có >= 2 phiên.
     * Khu vực không đang mở sự kiện (BR-EV-04) hoặc không có phiên đang mở -> mọi field null.
     */
    private record EventTimeline(OffsetDateTime startedAt, String startedByName,
                                 OffsetDateTime lastAdjustedAt, String lastAdjustedByName) {
        private static final EventTimeline EMPTY = new EventTimeline(null, null, null, null);
    }

    private EventTimeline computeEventTimeline(Area area, OffsetDateTime now) {
        if (area == null || area.getId() == null || !area.isEventActive(now)) {
            return EventTimeline.EMPTY;
        }
        List<com.fa26se040.icss.entity.AreaEventSession> sessions =
                eventSessionRepository.findByAreaIdWithStarterOrderByStartedAtDesc(area.getId());
        if (sessions == null || sessions.isEmpty()) {
            return EventTimeline.EMPTY;
        }
        com.fa26se040.icss.entity.AreaEventSession current = sessions.get(0);
        if (current.getActualEnd() != null || current.getPlannedEnd() == null || !current.getPlannedEnd().isAfter(now)) {
            return EventTimeline.EMPTY;
        }
        com.fa26se040.icss.entity.AreaEventSession head = current;
        int chainLength = 1;
        for (int i = 1; i < sessions.size(); i++) {
            com.fa26se040.icss.entity.AreaEventSession prev = sessions.get(i);
            // ĐIỀU CHỈNH đóng phiên cũ và mở phiên mới bằng CÙNG một mốc now -> bằng nhau tuyệt đối (tới micro giây).
            // Tắt rồi bật lại là 2 request khác nhau -> hai mốc khác nhau -> không bị coi là cùng chuỗi.
            if (prev.getActualEnd() != null
                    && prev.getActualEnd().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                        .isEqual(head.getStartedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS))) {
                head = prev;
                chainLength++;
            } else {
                break;
            }
        }
        String headName = head.getStartedBy() != null ? head.getStartedBy().getFullName() : null;
        if (chainLength == 1) {
            return new EventTimeline(head.getStartedAt(), headName, null, null);
        }
        String currentName = current.getStartedBy() != null ? current.getStartedBy().getFullName() : null;
        return new EventTimeline(head.getStartedAt(), headName, current.getStartedAt(), currentName);
    }

    // ------------------------------------------------------------------ EV-N7 / EV-N8 (V115): khung ban đêm

    private static final java.time.ZoneId VN_ZONE = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
    private static final java.time.format.DateTimeFormatter EVENT_TIME_FORMAT =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(VN_ZONE);
    private static final java.time.format.DateTimeFormatter HH_MM = java.time.format.DateTimeFormatter.ofPattern("HH:mm");

    /** Khung ban đêm hiện hành dạng "22:00–06:00" (đọc cấu hình mỗi lần). */
    String afterHoursLabel() {
        return afterHoursWindow.startTime().format(HH_MM) + "–" + afterHoursWindow.endTime().format(HH_MM);
    }

    /**
     * EV-N7: khoảng [startAt, endAt) của lịch không được giao khung ban đêm của bất kỳ ngày nào (đọc cấu hình mỗi lần,
     * logic khung ở {@link com.fa26se040.icss.util.AfterHoursWindow}). Vi phạm -> 400 ERR_AREA_059 nêu khung và khoảng FM nhập.
     */
    private void requireOutsideAfterHours(OffsetDateTime startAt, OffsetDateTime endAt) {
        if (afterHoursWindow.firstAfterHoursInstant(startAt, endAt).isPresent()) {
            throw new AreaException(AreaErrorCode.ERR_AREA_059,
                    afterHoursWindow.startTime().format(HH_MM),
                    afterHoursWindow.endTime().format(HH_MM),
                    EVENT_TIME_FORMAT.format(startAt) + " – " + EVENT_TIME_FORMAT.format(endAt));
        }
    }

    /**
     * EV-N8: gọi trong CÙNG transaction lưu AI_AFTER_HOUR_START / AI_AFTER_HOUR_END (SystemConfigService), sau khi cache
     * đã mang giá trị mới. Lỗi ở đây ném ra -> rollback cả việc lưu cấu hình.
     * <ul>
     *   <li>Lịch SCHEDULED: giờ bắt đầu nằm trong ban đêm mới -> huỷ; chạm ban đêm -> cắt giờ kết thúc về lúc bắt đầu ban
     *   đêm đầu tiên trong khoảng; phần còn lại &lt; EVENT_MODE_MIN_MINUTES -> huỷ.</li>
     *   <li>Sự kiện đang mở: xét [now, open_until); chạm ban đêm -> cắt về lúc bắt đầu ban đêm đầu tiên; phần còn lại tính
     *   từ now &lt; EVENT_MODE_MIN_MINUTES (kể cả now đã trong ban đêm) -> tắt ngay, lịch nguồn ENDED_EARLY.</li>
     * </ul>
     * Mỗi khu khoá PESSIMISTIC_WRITE (findByIdWithLock, theo thứ tự id để không deadlock giữa các khu) như mọi thao tác
     * sự kiện khác. Mỗi lịch / sự kiện bị đổi: 1 dòng audit actor SYSTEM {@link #AFTER_HOURS_CHANGE_SOURCE}. Thông báo gửi
     * sau commit cho FM tạo lịch / mở sự kiện + mọi FM + mọi GUARD đang hoạt động; không có gì bị ảnh hưởng -> không gửi.
     *
     * @return danh sách lịch / sự kiện đã cắt / huỷ / tắt (rỗng nếu không có)
     */
    @Transactional
    public List<com.fa26se040.icss.dto.area.EventNightAdjustment> applyAfterHoursChange(OffsetDateTime now) {
        List<com.fa26se040.icss.dto.area.EventNightAdjustment> adjustments = new java.util.ArrayList<>();
        java.util.Map<com.fa26se040.icss.dto.area.EventNightAdjustment, User> owners = new java.util.LinkedHashMap<>();
        String nightLabel = afterHoursLabel();
        int minMinutes = getEventModeMinMinutes();

        com.fa26se040.icss.context.AuditContext.runAsSystem(AFTER_HOURS_CHANGE_SOURCE, () -> {
            java.util.Set<UUID> areaIds = new java.util.TreeSet<>();
            areaIds.addAll(eventScheduleRepository.findDistinctAreaIdsByStatus(com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED));
            areaIds.addAll(eventSessionRepository.findDistinctAreaIdsWithOpenSessions(now));
            for (UUID areaId : areaIds) {
                Area area = areaRepository.findByIdWithLock(areaId).orElse(null);
                if (area == null) {
                    continue;
                }
                AreaRowState before = AreaRowState.of(area);
                cleanupExpiredSessions(area, now);
                adjustOpenEventForAfterHours(area, now, minMinutes, nightLabel, adjustments, owners);
                for (com.fa26se040.icss.entity.AreaEventSchedule schedule : eventScheduleRepository
                        .findByAreaIdAndStatusOrderByStartAtAsc(areaId, com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED)) {
                    adjustScheduleForAfterHours(area, schedule, now, minMinutes, nightLabel, adjustments, owners);
                }
                bumpVersionIfChanged(area, before);
            }
        });

        if (!adjustments.isEmpty()) {
            sendAfterHoursAdjustmentNotifications(owners, nightLabel);
            log.info("EV-N8: đổi giờ ban đêm thành {} -> {} lịch / sự kiện bị cắt hoặc huỷ", nightLabel, adjustments.size());
        }
        return adjustments;
    }

    private void adjustOpenEventForAfterHours(Area area, OffsetDateTime now, int minMinutes, String nightLabel,
                                              List<com.fa26se040.icss.dto.area.EventNightAdjustment> adjustments,
                                              java.util.Map<com.fa26se040.icss.dto.area.EventNightAdjustment, User> owners) {
        if (!area.isEventActive(now) || area.getOpenUntil() == null) {
            return;
        }
        OffsetDateTime oldEnd = area.getOpenUntil();
        com.fa26se040.icss.entity.AreaEventSession session = eventSessionRepository.findByAreaIdAndActualEndIsNull(area.getId()).orElse(null);
        // Phần còn lại tính từ now; phiên (dữ liệu bất thường) có started_at sau now thì tính từ started_at để giữ
        // chk_event_sessions_actual_end (started_at <= actual_end <= planned_end)
        OffsetDateTime from = session != null && session.getStartedAt() != null && session.getStartedAt().isAfter(now)
                ? session.getStartedAt() : now;
        java.util.Optional<OffsetDateTime> night = afterHoursWindow.firstAfterHoursInstant(from, oldEnd);
        if (night.isEmpty()) {
            return;
        }
        com.fa26se040.icss.entity.AreaEventSchedule source = session != null && session.getScheduleId() != null
                ? eventScheduleRepository.findById(session.getScheduleId()).orElse(null) : null;
        String title = source != null ? source.getTitle() : null;
        User owner = activeOrNull(session != null ? session.getStartedBy() : null);
        OffsetDateTime cut = night.get();
        boolean stop = java.time.Duration.between(from, cut).toMinutes() < minMinutes;
        String reason = AFTER_HOURS_CHANGE_REASON + " (khung ban đêm mới " + nightLabel + ")";

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot oldSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(true, oldEnd, null, null, null,
                        session != null ? session.getId() : null, oldEnd, source != null ? source.getId() : null,
                        source != null ? source.getStatus().name() : null);
        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot newSnapshot;
        com.fa26se040.icss.enums.AuditAction action;
        com.fa26se040.icss.dto.area.EventNightAdjustment adjustment;
        if (stop) {
            String scheduleStatus = null;
            if (session != null) {
                session.setActualEnd(from);
                session.setEndedBy(null);
                eventSessionRepository.save(session);
                scheduleStatus = finishScheduleOfSession(session, com.fa26se040.icss.enums.AreaEventScheduleStatus.ENDED_EARLY);
            }
            area.setOpenToMembers(false);
            area.setOpenUntil(null);
            area.setUpdatedAt(now);
            areaRepository.save(area);
            action = com.fa26se040.icss.enums.AuditAction.DISABLE_EVENT_MODE;
            newSnapshot = new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(false, null, null,
                    AFTER_HOURS_CHANGE_REASON, null, session != null ? session.getId() : null, oldEnd,
                    source != null ? source.getId() : null, scheduleStatus);
            adjustment = new com.fa26se040.icss.dto.area.EventNightAdjustment(area.getId(), area.getName(),
                    com.fa26se040.icss.dto.area.EventNightAdjustment.TARGET_EVENT, session != null ? session.getId() : null,
                    title, session != null ? session.getStartedAt() : null, oldEnd, null,
                    com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_STOPPED);
        } else {
            if (session != null) {
                session.setPlannedEnd(cut);
                eventSessionRepository.save(session);
            }
            if (source != null && source.getStatus() == com.fa26se040.icss.enums.AreaEventScheduleStatus.STARTED) {
                source.setEndAt(cut);
                source.setUpdatedAt(now);
                eventScheduleRepository.save(source);
            }
            area.setOpenUntil(cut);
            area.setUpdatedAt(now);
            areaRepository.save(area);
            action = com.fa26se040.icss.enums.AuditAction.EXTEND_EVENT_MODE;
            newSnapshot = new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(true, cut, null,
                    AFTER_HOURS_CHANGE_REASON, null, session != null ? session.getId() : null, cut,
                    source != null ? source.getId() : null, source != null ? source.getStatus().name() : null);
            adjustment = new com.fa26se040.icss.dto.area.EventNightAdjustment(area.getId(), area.getName(),
                    com.fa26se040.icss.dto.area.EventNightAdjustment.TARGET_EVENT, session != null ? session.getId() : null,
                    title, session != null ? session.getStartedAt() : null, oldEnd, cut,
                    com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_TRIMMED);
        }
        auditService.record(com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_MODE, action, area.getId().toString(), area,
                null, oldSnapshot, newSnapshot, reason, com.fa26se040.icss.dto.audit.AuditActor.system(AFTER_HOURS_CHANGE_SOURCE));
        adjustments.add(adjustment);
        owners.put(adjustment, owner);
    }

    private void adjustScheduleForAfterHours(Area area, com.fa26se040.icss.entity.AreaEventSchedule schedule, OffsetDateTime now,
                                             int minMinutes, String nightLabel,
                                             List<com.fa26se040.icss.dto.area.EventNightAdjustment> adjustments,
                                             java.util.Map<com.fa26se040.icss.dto.area.EventNightAdjustment, User> owners) {
        OffsetDateTime startAt = schedule.getStartAt();
        OffsetDateTime oldEnd = schedule.getEndAt();
        java.util.Optional<OffsetDateTime> night = afterHoursWindow.firstAfterHoursInstant(startAt, oldEnd);
        if (night.isEmpty()) {
            return;
        }
        OffsetDateTime cut = night.get();
        boolean startsInNight = !cut.isAfter(startAt);
        boolean cancel = startsInNight || java.time.Duration.between(startAt, cut).toMinutes() < minMinutes;
        String reason = AFTER_HOURS_CHANGE_REASON + " (khung ban đêm mới " + nightLabel + ")";

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot oldSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(schedule.getId(), schedule.getTitle(),
                        startAt, oldEnd, schedule.getStatus().name(), schedule.getReasonCode(), schedule.getReasonLabel(), schedule.getNote());
        com.fa26se040.icss.enums.AuditAction action;
        com.fa26se040.icss.dto.area.EventNightAdjustment adjustment;
        if (cancel) {
            schedule.setStatus(com.fa26se040.icss.enums.AreaEventScheduleStatus.CANCELLED);
            schedule.setCancelledBy(null);
            schedule.setCancelledAt(now);
            schedule.setCancelReasonCode(null);
            schedule.setCancelReasonLabel(AFTER_HOURS_CHANGE_REASON);
            schedule.setCancelNote(startsInNight
                    ? "Giờ bắt đầu nằm trong khung ban đêm mới " + nightLabel
                    : "Phần còn lại trước khung ban đêm mới " + nightLabel + " ngắn hơn " + minMinutes + " phút");
            action = com.fa26se040.icss.enums.AuditAction.CANCEL;
            adjustment = new com.fa26se040.icss.dto.area.EventNightAdjustment(area.getId(), area.getName(),
                    com.fa26se040.icss.dto.area.EventNightAdjustment.TARGET_SCHEDULE, schedule.getId(), schedule.getTitle(),
                    startAt, oldEnd, null, com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_CANCELLED);
        } else {
            schedule.setEndAt(cut);
            schedule.setUpdatedAt(now);
            action = com.fa26se040.icss.enums.AuditAction.UPDATE;
            adjustment = new com.fa26se040.icss.dto.area.EventNightAdjustment(area.getId(), area.getName(),
                    com.fa26se040.icss.dto.area.EventNightAdjustment.TARGET_SCHEDULE, schedule.getId(), schedule.getTitle(),
                    startAt, oldEnd, cut, com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_TRIMMED);
        }
        com.fa26se040.icss.entity.AreaEventSchedule saved = eventScheduleRepository.save(schedule);
        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot newSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(saved.getId(), saved.getTitle(),
                        saved.getStartAt(), saved.getEndAt(), saved.getStatus().name(), null, AFTER_HOURS_CHANGE_REASON,
                        cancel ? saved.getCancelNote() : null);
        auditService.record(com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_SCHEDULE, action, saved.getId().toString(), area,
                null, oldSnapshot, newSnapshot, reason, com.fa26se040.icss.dto.audit.AuditActor.system(AFTER_HOURS_CHANGE_SOURCE));
        adjustments.add(adjustment);
        owners.put(adjustment, activeOrNull(schedule.getCreatedBy()));
    }

    /** Đọc trạng thái người dùng TRONG transaction (open-in-view tắt); người gửi sau commit chỉ dùng id. */
    private static User activeOrNull(User user) {
        return user != null && Boolean.TRUE.equals(user.getIsActive()) ? user : null;
    }

    /**
     * EV-N8: sau commit, mỗi lịch / sự kiện bị đổi gửi 1 thông báo cho người tạo lịch / mở sự kiện + mọi FM + mọi GUARD đang
     * hoạt động (createForUsers bỏ trùng người nhận). Loại thông báo theo mẫu sẵn có: lịch -> EVENT_MODE_SCHEDULED,
     * sự kiện đang mở -> EVENT_MODE_CHANGED.
     */
    private void sendAfterHoursAdjustmentNotifications(java.util.Map<com.fa26se040.icss.dto.area.EventNightAdjustment, User> owners,
                                                       String nightLabel) {
        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();
            if (notifService == null) {
                return;
            }
            List<User> staff = new java.util.ArrayList<>(userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.FACILITY_MANAGER));
            staff.addAll(userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.GUARD));
            String why = "Lý do: " + AFTER_HOURS_CHANGE_REASON + " (khung ban đêm mới " + nightLabel + ").";
            for (java.util.Map.Entry<com.fa26se040.icss.dto.area.EventNightAdjustment, User> entry : owners.entrySet()) {
                com.fa26se040.icss.dto.area.EventNightAdjustment a = entry.getKey();
                List<User> recipients = new java.util.ArrayList<>();
                if (entry.getValue() != null) {
                    recipients.add(entry.getValue());
                }
                recipients.addAll(staff);
                if (recipients.isEmpty()) {
                    continue;
                }
                String what = a.title() != null ? " \"" + a.title() + "\"" : "";
                String range = (a.startAt() != null ? EVENT_TIME_FORMAT.format(a.startAt()) : "?") + " – " + EVENT_TIME_FORMAT.format(a.oldEndAt());
                boolean isSchedule = com.fa26se040.icss.dto.area.EventNightAdjustment.TARGET_SCHEDULE.equals(a.target());
                String message;
                if (com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_TRIMMED.equals(a.outcome())) {
                    message = String.format("Khu vực %s: %s%s (%s) đổi giờ kết thúc thành %s. %s", a.areaName(),
                            isSchedule ? "lịch sự kiện" : "sự kiện đang mở", what, range, EVENT_TIME_FORMAT.format(a.newEndAt()), why);
                } else if (com.fa26se040.icss.dto.area.EventNightAdjustment.OUTCOME_CANCELLED.equals(a.outcome())) {
                    message = String.format("Khu vực %s: lịch sự kiện%s (%s) đã bị huỷ. %s", a.areaName(), what, range, why);
                } else {
                    message = String.format("Khu vực %s: sự kiện đang mở%s (%s) đã được tắt. %s", a.areaName(), what, range, why);
                }
                notifService.createForUsers(recipients,
                        isSchedule ? com.fa26se040.icss.enums.NotificationType.EVENT_MODE_SCHEDULED
                                : com.fa26se040.icss.enums.NotificationType.EVENT_MODE_CHANGED,
                        isSchedule ? "Lịch chế độ sự kiện khu vực" : "Chế độ sự kiện khu vực thay đổi",
                        message, a.areaId(), "AREA");
            }
        });
    }

    public void cleanupExpiredSessions(Area area, OffsetDateTime now) {
        if (area == null || area.getId() == null) {
            return;
        }
        com.fa26se040.icss.context.AuditContext.runAsSystem("EVENT_MODE_EXPIRY", () -> {
            List<com.fa26se040.icss.entity.AreaEventSession> expiredSessions =
                    eventSessionRepository.findByAreaIdAndActualEndIsNullAndPlannedEndLessThanEqual(area.getId(), now);
            for (com.fa26se040.icss.entity.AreaEventSession exp : expiredSessions) {
                exp.setActualEnd(exp.getPlannedEnd());
                exp.setEndedBy(null);
                eventSessionRepository.save(exp);
                // BR-ES-S1/S2: phiên do lịch sinh ra đóng vì hết giờ -> lịch COMPLETED, cùng transaction đóng phiên
                String scheduleStatus = finishScheduleOfSession(exp, com.fa26se040.icss.enums.AreaEventScheduleStatus.COMPLETED);

                auditService.record(
                        com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_MODE,
                        com.fa26se040.icss.enums.AuditAction.EXPIRE_EVENT_MODE,
                        area.getId().toString(),
                        area,
                        null,
                        new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(true, exp.getPlannedEnd()),
                        new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(false, null, null, null, null, exp.getId(), exp.getPlannedEnd(),
                                exp.getScheduleId(), scheduleStatus),
                        "Chế độ sự kiện tự động hết hạn",
                        com.fa26se040.icss.dto.audit.AuditActor.system("EVENT_MODE_EXPIRY")
                );
                // Chỉ gửi ở nhánh thực sự đóng phiên -> mỗi phiên một lần; sau commit để rollback thì không gửi
                sendGuardEventModeChangedNotification(area, com.fa26se040.icss.enums.AuditAction.EXPIRE_EVENT_MODE, null, exp.getPlannedEnd(), true);
            }
            if (Boolean.TRUE.equals(area.getOpenToMembers()) && !area.isEventActive(now)) {
                area.setOpenToMembers(false);
                area.setOpenUntil(null);
                areaRepository.save(area);
            }
        });
    }

    /** actor = FM thực hiện thao tác: đặt lịch -> người tạo, điều chỉnh -> người sửa, huỷ -> người huỷ. */
    private void sendGuardScheduleNotification(Area area, com.fa26se040.icss.enums.AuditAction action, com.fa26se040.icss.entity.AreaEventSchedule schedule, User actor) {
        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();
            if (notifService == null) {
                return;
            }
            List<User> activeGuards = userRepository.findActiveUsersByRole(com.fa26se040.icss.enums.Role.GUARD);
            if (activeGuards.isEmpty()) {
                return;
            }
            java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter
                    .ofPattern("HH:mm dd/MM/yyyy").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
            String actionText;
            if (action == com.fa26se040.icss.enums.AuditAction.CREATE) {
                actionText = "Đặt";
            } else if (action == com.fa26se040.icss.enums.AuditAction.UPDATE) {
                actionText = "Điều chỉnh";
            } else {
                actionText = "Huỷ";
            }
            String actorName = (actor != null && actor.getFullName() != null) ? actor.getFullName() : "Facility Manager";
            String msg = String.format("Khu vực %s: %s lịch sự kiện từ %s đến %s bởi %s.",
                    area.getName(), actionText, dtf.format(schedule.getStartAt()), dtf.format(schedule.getEndAt()), actorName);
            notifService.createForUsers(
                    activeGuards,
                    com.fa26se040.icss.enums.NotificationType.EVENT_MODE_SCHEDULED,
                    "Lịch chế độ sự kiện khu vực",
                    msg,
                    area.getId(),
                    "AREA"
            );
        });
    }

    private void sendFmScheduleFailedNotification(Area area, com.fa26se040.icss.entity.AreaEventSchedule schedule, String failReason) {
        // Chọn người nhận trong transaction (đọc trạng thái người tạo), gửi sau commit
        List<User> recipients = resolveFmRecipients(schedule.getCreatedBy());
        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();
            if (notifService == null || recipients.isEmpty()) {
                return;
            }
            notifService.createForUsers(
                    recipients,
                    com.fa26se040.icss.enums.NotificationType.EVENT_MODE_SCHEDULE_FAILED,
                    "Kích hoạt lịch sự kiện thất bại",
                    String.format("Lịch sự kiện tại khu vực %s không thể kích hoạt do: %s.", area.getName(), failReason),
                    area.getId(),
                    "AREA"
            );
        });
    }

    private void sendFmScheduleStartingNotification(com.fa26se040.icss.entity.AreaEventSchedule schedule) {
        List<User> recipients = resolveFmRecipients(schedule.getCreatedBy());
        executeAfterCommitOrImmediately(() -> {
            InAppNotificationService notifService = inAppNotificationServiceProvider.getIfAvailable();
            if (notifService == null || recipients.isEmpty()) {
                return;
            }
            java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter
                    .ofPattern("HH:mm dd/MM/yyyy").withZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
            notifService.createForUsers(
                    recipients,
                    com.fa26se040.icss.enums.NotificationType.EVENT_MODE_SCHEDULE_STARTING,
                    "Lịch chế độ sự kiện sắp diễn ra",
                    String.format("Lịch sự kiện tại khu vực %s sẽ bắt đầu lúc %s. Vui lòng kiểm tra chuẩn bị.",
                            schedule.getArea().getName(), dtf.format(schedule.getStartAt())),
                    schedule.getArea().getId(),
                    "AREA"
            );
        });
    }

    @Transactional
    public com.fa26se040.icss.dto.area.EventScheduleResponse createSchedule(
            UUID areaId,
            com.fa26se040.icss.dto.area.EventScheduleRequest req,
            String actorEmail
    ) {
        Area area = areaRepository.findByIdWithLock(areaId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        OffsetDateTime now = OffsetDateTime.now();
        AreaRowState before = AreaRowState.of(area);
        cleanupExpiredSessions(area, now);

        if (!Boolean.TRUE.equals(area.getIsActive()) || area.getDeletedAt() != null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_017);
        }
        if (!eventModeAllowed(area.getAreaLevel())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_022);
        }

        if (req == null || req.startAt() == null || !req.startAt().isAfter(now)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_032);
        }
        int maxLeadDays = getEventModeScheduleMaxLeadDays();
        if (req.startAt().isAfter(now.plusDays(maxLeadDays))) {
            throw new AreaException(AreaErrorCode.ERR_AREA_033, maxLeadDays);
        }
        if (req.endAt() == null || !req.endAt().isAfter(req.startAt())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_034);
        }
        long durationMinutes = java.time.Duration.between(req.startAt(), req.endAt()).toMinutes();
        int minMinutes = getEventModeMinMinutes();
        if (durationMinutes < minMinutes) {
            throw new AreaException(AreaErrorCode.ERR_AREA_035, minMinutes);
        }
        // EV-N1: không còn trần thời lượng mỗi phiên. EV-N7: không được chạm khung ban đêm
        requireOutsideAfterHours(req.startAt(), req.endAt());

        String title = requireEventTitle(req.title());
        // BR-ES-20 (sửa 21/10): ghi chú không bắt buộc
        String trimmedNote = optionalEventNote(req.note());

        String rawReasonCode = req.reasonCode();
        if (rawReasonCode == null || rawReasonCode.trim().isEmpty()) {
            throw eventNoteError();
        }
        String normReasonCode = rawReasonCode.trim().toUpperCase();
        // BR-ES-L2: lịch chỉ nhận lý do của nhóm lịch tương ứng
        com.fa26se040.icss.entity.ReasonCatalog reasonItem = findReasonInGroup("EVENT_SCHEDULE_CREATE", normReasonCode);
        String reasonLabel = reasonItem.getLabel();

        List<com.fa26se040.icss.entity.AreaEventSchedule> scheduledSchedules = eventScheduleRepository
                .findByAreaIdAndStatus(areaId, com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED);
        for (com.fa26se040.icss.entity.AreaEventSchedule s : scheduledSchedules) {
            if (req.startAt().isBefore(s.getEndAt()) && req.endAt().isAfter(s.getStartAt())) {
                throw new AreaException(AreaErrorCode.ERR_AREA_037);
            }
        }
        if (area.isEventActive(now) && area.getOpenUntil() != null) {
            if (req.startAt().isBefore(area.getOpenUntil()) && req.endAt().isAfter(now)) {
                throw new AreaException(AreaErrorCode.ERR_AREA_038);
            }
        }

        // EV-N1, EV-N2: không còn ngân sách giờ theo cửa sổ và giới hạn số lịch chờ mỗi khu

        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        com.fa26se040.icss.entity.AreaEventSchedule schedule = com.fa26se040.icss.entity.AreaEventSchedule.builder()
                .area(area)
                .title(title)
                .startAt(req.startAt())
                .endAt(req.endAt())
                .status(com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED)
                .reasonCode(normReasonCode)
                .reasonLabel(reasonLabel)
                .note(trimmedNote)
                .createdBy(actor)
                .createdAt(now)
                .build();
        com.fa26se040.icss.entity.AreaEventSchedule saved = eventScheduleRepository.save(schedule);

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot snapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                        saved.getId(),
                        saved.getTitle(),
                        saved.getStartAt(),
                        saved.getEndAt(),
                        saved.getStatus().name(),
                        saved.getReasonCode(),
                        saved.getReasonLabel(),
                        saved.getNote()
                );
        auditService.record(
                com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_SCHEDULE,
                com.fa26se040.icss.enums.AuditAction.CREATE,
                saved.getId().toString(),
                area,
                null,
                null,
                snapshot,
                trimmedNote,
                actor
        );

        bumpVersionIfChanged(area, before);
        sendGuardScheduleNotification(area, com.fa26se040.icss.enums.AuditAction.CREATE, saved, actor);

        return mapToEventScheduleResponse(saved);
    }

    @Transactional
    public com.fa26se040.icss.dto.area.EventScheduleResponse updateSchedule(
            UUID areaId,
            UUID scheduleId,
            com.fa26se040.icss.dto.area.EventScheduleRequest req,
            String actorEmail
    ) {
        Area area = areaRepository.findByIdWithLock(areaId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        OffsetDateTime now = OffsetDateTime.now();
        AreaRowState before = AreaRowState.of(area);
        cleanupExpiredSessions(area, now);

        com.fa26se040.icss.entity.AreaEventSchedule schedule = eventScheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_043));
        if (!schedule.getArea().getId().equals(areaId)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_043);
        }
        if (schedule.getStatus() != com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED) {
            throw new AreaException(AreaErrorCode.ERR_AREA_040);
        }

        if (!Boolean.TRUE.equals(area.getIsActive()) || area.getDeletedAt() != null) {
            throw new AreaException(AreaErrorCode.ERR_AREA_017);
        }
        if (!eventModeAllowed(area.getAreaLevel())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_022);
        }

        if (req == null || req.startAt() == null || !req.startAt().isAfter(now)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_032);
        }
        int maxLeadDays = getEventModeScheduleMaxLeadDays();
        if (req.startAt().isAfter(now.plusDays(maxLeadDays))) {
            throw new AreaException(AreaErrorCode.ERR_AREA_033, maxLeadDays);
        }
        if (req.endAt() == null || !req.endAt().isAfter(req.startAt())) {
            throw new AreaException(AreaErrorCode.ERR_AREA_034);
        }
        long durationMinutes = java.time.Duration.between(req.startAt(), req.endAt()).toMinutes();
        int minMinutes = getEventModeMinMinutes();
        if (durationMinutes < minMinutes) {
            throw new AreaException(AreaErrorCode.ERR_AREA_035, minMinutes);
        }
        // EV-N1: không còn trần thời lượng mỗi phiên. EV-N7: không được chạm khung ban đêm
        requireOutsideAfterHours(req.startAt(), req.endAt());

        String title = requireEventTitle(req.title());
        String trimmedNote = requireEventNote(req.note());

        String rawReasonCode = req.reasonCode();
        if (rawReasonCode == null || rawReasonCode.trim().isEmpty()) {
            throw eventNoteError();
        }
        String normReasonCode = rawReasonCode.trim().toUpperCase();
        // BR-ES-L2: lịch chỉ nhận lý do của nhóm lịch tương ứng
        com.fa26se040.icss.entity.ReasonCatalog reasonItem = findReasonInGroup("EVENT_SCHEDULE_UPDATE", normReasonCode);
        String reasonLabel = reasonItem.getLabel();

        List<com.fa26se040.icss.entity.AreaEventSchedule> scheduledSchedules = eventScheduleRepository
                .findByAreaIdAndStatus(areaId, com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED);
        for (com.fa26se040.icss.entity.AreaEventSchedule s : scheduledSchedules) {
            if (s.getId().equals(scheduleId)) {
                continue;
            }
            if (req.startAt().isBefore(s.getEndAt()) && req.endAt().isAfter(s.getStartAt())) {
                throw new AreaException(AreaErrorCode.ERR_AREA_037);
            }
        }
        if (area.isEventActive(now) && area.getOpenUntil() != null) {
            if (req.startAt().isBefore(area.getOpenUntil()) && req.endAt().isAfter(now)) {
                throw new AreaException(AreaErrorCode.ERR_AREA_038);
            }
        }

        // EV-N1: không còn ngân sách giờ theo cửa sổ

        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot oldSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                        schedule.getId(),
                        schedule.getTitle(),
                        schedule.getStartAt(),
                        schedule.getEndAt(),
                        schedule.getStatus().name(),
                        schedule.getReasonCode(),
                        schedule.getReasonLabel(),
                        schedule.getNote()
                );

        schedule.setTitle(title);
        schedule.setStartAt(req.startAt());
        schedule.setEndAt(req.endAt());
        // KHÔNG gán reasonCode/reasonLabel/note của request vào schedule để giữ lý do gốc lúc đặt (R2)
        schedule.setUpdatedBy(actor);
        schedule.setUpdatedAt(now);
        com.fa26se040.icss.entity.AreaEventSchedule saved = eventScheduleRepository.save(schedule);

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot newSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                        saved.getId(),
                        saved.getTitle(),
                        saved.getStartAt(),
                        saved.getEndAt(),
                        saved.getStatus().name(),
                        normReasonCode,
                        reasonLabel,
                        trimmedNote
                );

        auditService.record(
                com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_SCHEDULE,
                com.fa26se040.icss.enums.AuditAction.UPDATE,
                saved.getId().toString(),
                area,
                null,
                oldSnapshot,
                newSnapshot,
                trimmedNote,
                actor
        );

        bumpVersionIfChanged(area, before);
        sendGuardScheduleNotification(area, com.fa26se040.icss.enums.AuditAction.UPDATE, saved, actor);

        return mapToEventScheduleResponse(saved);
    }

    @Transactional
    public com.fa26se040.icss.dto.area.EventScheduleResponse cancelSchedule(
            UUID areaId,
            UUID scheduleId,
            com.fa26se040.icss.dto.area.EventScheduleCancelRequest req,
            String actorEmail
    ) {
        Area area = areaRepository.findByIdWithLock(areaId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        OffsetDateTime now = OffsetDateTime.now();
        AreaRowState before = AreaRowState.of(area);
        cleanupExpiredSessions(area, now);

        com.fa26se040.icss.entity.AreaEventSchedule schedule = eventScheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_043));
        if (!schedule.getArea().getId().equals(areaId)) {
            throw new AreaException(AreaErrorCode.ERR_AREA_043);
        }
        if (schedule.getStatus() != com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED) {
            throw new AreaException(AreaErrorCode.ERR_AREA_040);
        }

        if (req == null) {
            throw eventNoteError();
        }
        String trimmedNote = requireEventNote(req.note());

        String rawReasonCode = req.reasonCode();
        if (rawReasonCode == null || rawReasonCode.trim().isEmpty()) {
            throw eventNoteError();
        }
        String normReasonCode = rawReasonCode.trim().toUpperCase();
        // BR-ES-L2: lịch chỉ nhận lý do của nhóm lịch tương ứng
        com.fa26se040.icss.entity.ReasonCatalog reasonItem = findReasonInGroup("EVENT_SCHEDULE_CANCEL", normReasonCode);
        String reasonLabel = reasonItem.getLabel();

        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot oldSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                        schedule.getId(),
                        schedule.getTitle(),
                        schedule.getStartAt(),
                        schedule.getEndAt(),
                        schedule.getStatus().name(),
                        schedule.getReasonCode(),
                        schedule.getReasonLabel(),
                        schedule.getNote()
                );

        schedule.setStatus(com.fa26se040.icss.enums.AreaEventScheduleStatus.CANCELLED);
        schedule.setCancelledBy(actor);
        schedule.setCancelledAt(now);
        schedule.setCancelReasonCode(normReasonCode);
        schedule.setCancelReasonLabel(reasonLabel);
        schedule.setCancelNote(trimmedNote);
        com.fa26se040.icss.entity.AreaEventSchedule saved = eventScheduleRepository.save(schedule);

        com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot newSnapshot =
                new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                        saved.getId(),
                        saved.getTitle(),
                        saved.getStartAt(),
                        saved.getEndAt(),
                        saved.getStatus().name(),
                        normReasonCode,
                        reasonLabel,
                        trimmedNote
                );

        auditService.record(
                com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_SCHEDULE,
                com.fa26se040.icss.enums.AuditAction.CANCEL,
                saved.getId().toString(),
                area,
                null,
                oldSnapshot,
                newSnapshot,
                trimmedNote,
                actor
        );

        bumpVersionIfChanged(area, before);
        sendGuardScheduleNotification(area, com.fa26se040.icss.enums.AuditAction.CANCEL, saved, actor);

        return mapToEventScheduleResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<com.fa26se040.icss.dto.area.EventScheduleResponse> getSchedules(UUID areaId, String status) {
        areaRepository.findById(areaId)
                .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
        List<com.fa26se040.icss.entity.AreaEventSchedule> list;
        if (status != null && !status.trim().isEmpty()) {
            com.fa26se040.icss.enums.AreaEventScheduleStatus scheduleStatus;
            try {
                scheduleStatus = com.fa26se040.icss.enums.AreaEventScheduleStatus.valueOf(status.trim().toUpperCase());
            } catch (IllegalArgumentException ex) {
                return List.of();
            }
            list = eventScheduleRepository.findByAreaIdAndStatusOrderByStartAtAsc(areaId, scheduleStatus);
        } else {
            list = eventScheduleRepository.findByAreaIdOrderByStartAtAsc(areaId);
        }
        return list.stream().map(AreaService::mapToEventScheduleResponse).toList();
    }

    /** Dùng chung cho API theo khu và API liệt kê mọi lịch (EventScheduleQueryService). */
    static com.fa26se040.icss.dto.area.EventScheduleResponse mapToEventScheduleResponse(com.fa26se040.icss.entity.AreaEventSchedule s) {
        return new com.fa26se040.icss.dto.area.EventScheduleResponse(
                s.getId(),
                s.getArea().getId(),
                s.getArea().getName(),
                s.getTitle(),
                s.getStartAt(),
                s.getEndAt(),
                s.getStatus().name(),
                s.getReasonCode(),
                s.getReasonLabel(),
                s.getNote(),
                s.getCreatedBy() != null ? s.getCreatedBy().getId() : null,
                s.getCreatedBy() != null ? s.getCreatedBy().getFullName() : null,
                s.getCreatedAt(),
                s.getUpdatedBy() != null ? s.getUpdatedBy().getFullName() : null,
                s.getUpdatedAt(),
                s.getCancelledBy() != null ? s.getCancelledBy().getFullName() : null,
                s.getCancelledAt(),
                s.getCancelReasonCode(),
                s.getCancelReasonLabel(),
                s.getCancelNote(),
                s.getFailedAt(),
                s.getFailReason(),
                s.getSession() != null ? s.getSession().getId() : null
        );
    }

    public void processExpiredEventSessions(OffsetDateTime now) {
        List<UUID> areaIds = eventSessionRepository.findDistinctAreaIdsWithExpiredActiveSessions(now);
        for (UUID areaId : areaIds) {
            try {
                org.springframework.transaction.support.TransactionTemplate tx =
                        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> expireEventSessionForAreaInTx(areaId, now));
            } catch (Exception ex) {
                log.error("Failed to expire event session for area {}: {}", areaId, ex.getMessage(), ex);
            }
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void expireEventSessionForAreaInTx(UUID areaId, OffsetDateTime now) {
        Area area = areaRepository.findByIdWithLock(areaId).orElse(null);
        if (area == null) {
            return;
        }
        AreaRowState before = AreaRowState.of(area);
        cleanupExpiredSessions(area, now);
        bumpVersionIfChanged(area, before);
    }

    public void processScheduledEventActivations(OffsetDateTime now) {
        List<com.fa26se040.icss.entity.AreaEventSchedule> schedules = eventScheduleRepository
                .findSchedulesReadyToStart(com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED, now);
        for (com.fa26se040.icss.entity.AreaEventSchedule schedule : schedules) {
            try {
                org.springframework.transaction.support.TransactionTemplate tx =
                        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> activateScheduleInTx(schedule.getId(), now));
            } catch (Exception ex) {
                log.error("Failed to process schedule activation for schedule {}: {}", schedule.getId(), ex.getMessage(), ex);
            }
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void activateScheduleInTx(UUID scheduleId, OffsetDateTime now) {
        com.fa26se040.icss.context.AuditContext.runAsSystem("EVENT_SCHEDULE_ACTIVATION", () -> {
            // Khoá area TRƯỚC rồi mới đọc lịch: sửa / huỷ lịch cũng khoá area trước, nên đọc sau khoá thấy trạng thái đã commit.
            // Đọc lịch trước khoá thì entity cũ (SCHEDULED) ở lại persistence context và ghi đè CANCELLED.
            UUID areaId = eventScheduleRepository.findAreaIdById(scheduleId).orElse(null);
            if (areaId == null) {
                return;
            }
            Area area = areaRepository.findByIdWithLock(areaId).orElse(null);
            if (area == null) {
                return;
            }
            com.fa26se040.icss.entity.AreaEventSchedule schedule = eventScheduleRepository.findById(scheduleId).orElse(null);
            if (schedule == null || schedule.getStatus() != com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED) {
                return;
            }
            AreaRowState before = AreaRowState.of(area);

            // Đóng các phiên hết hạn của khu vực trước khi tạo phiên mới (DF-U4)
            cleanupExpiredSessions(area, now);

            boolean isMissed = !schedule.getEndAt().isAfter(now);
            boolean isAreaActive = Boolean.TRUE.equals(area.getIsActive()) && area.getDeletedAt() == null;
            boolean isLevelAllowed = eventModeAllowed(area.getAreaLevel());
            // EV-N7: lịch cũ trong DB chạm khung ban đêm hiện hành -> không mở, FAILED + audit SYSTEM + báo FM
            boolean touchesAfterHours = afterHoursWindow
                    .firstAfterHoursInstant(schedule.getStartAt(), schedule.getEndAt()).isPresent();

            if (isMissed || !isAreaActive || !isLevelAllowed || touchesAfterHours) {
                String failReason;
                if (isMissed) {
                    failReason = "Lịch sự kiện bị lỡ thời gian kết thúc";
                } else if (!isAreaActive) {
                    failReason = "Khu vực đã ngừng hoạt động hoặc đã bị xoá";
                } else if (!isLevelAllowed) {
                    failReason = "Cấp độ khu vực không còn phù hợp cho chế độ sự kiện";
                } else {
                    failReason = "Lịch sự kiện chạm khung ban đêm " + afterHoursLabel();
                }

                schedule.setStatus(com.fa26se040.icss.enums.AreaEventScheduleStatus.FAILED);
                schedule.setFailedAt(now);
                schedule.setFailReason(failReason);
                eventScheduleRepository.save(schedule);

                com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot snap =
                        new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventScheduleAuditSnapshot(
                                schedule.getId(),
                                schedule.getTitle(),
                                schedule.getStartAt(),
                                schedule.getEndAt(),
                                schedule.getStatus().name(),
                                schedule.getReasonCode(),
                                schedule.getReasonLabel(),
                                schedule.getNote(),
                                failReason
                        );

                auditService.record(
                        com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_SCHEDULE,
                        com.fa26se040.icss.enums.AuditAction.FAIL,
                        schedule.getId().toString(),
                        area,
                        null,
                        null,
                        snap,
                        failReason,
                        com.fa26se040.icss.dto.audit.AuditActor.system("EVENT_SCHEDULE_ACTIVATION")
                );

                sendFmScheduleFailedNotification(area, schedule, failReason);
                // Dọn phiên hết hạn ở trên có thể đã đổi dòng areas
                bumpVersionIfChanged(area, before);
            } else {
                com.fa26se040.icss.entity.AreaEventSession session = com.fa26se040.icss.entity.AreaEventSession.builder()
                        .area(area)
                        .startedAt(schedule.getStartAt())
                        .plannedEnd(schedule.getEndAt())
                        .actualEnd(null)
                        .startedBy(schedule.getCreatedBy())
                        .createdAt(now)
                        .scheduleId(schedule.getId())
                        .build();
                eventSessionRepository.save(session);

                area.setOpenToMembers(true);
                area.setOpenUntil(schedule.getEndAt());
                bumpVersionIfChanged(area, before);
                areaRepository.save(area);

                schedule.setStatus(com.fa26se040.icss.enums.AreaEventScheduleStatus.STARTED);
                schedule.setSession(session);
                eventScheduleRepository.save(schedule);

                com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot newSnapshot =
                        new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(
                                true,
                                schedule.getEndAt(),
                                schedule.getReasonCode(),
                                schedule.getReasonLabel(),
                                schedule.getNote(),
                                session.getId(),
                                schedule.getEndAt(),
                                schedule.getId()
                        );

                auditService.record(
                        com.fa26se040.icss.enums.AuditTargetType.AREA_EVENT_MODE,
                        com.fa26se040.icss.enums.AuditAction.ENABLE_EVENT_MODE,
                        area.getId().toString(),
                        area,
                        null,
                        new com.fa26se040.icss.dto.accesscontrol.snapshot.AreaEventModeAuditSnapshot(false, null),
                        newSnapshot,
                        schedule.getNote(),
                        com.fa26se040.icss.dto.audit.AuditActor.system("EVENT_SCHEDULE_ACTIVATION")
                );

                sendGuardEventModeChangedNotification(area, com.fa26se040.icss.enums.AuditAction.ENABLE_EVENT_MODE, schedule.getCreatedBy(), schedule.getEndAt(), true);
            }
        });
    }

    public void processScheduleReminders(OffsetDateTime now) {
        int reminderMinutes = getEventModeScheduleReminderMinutes();
        if (reminderMinutes <= 0) {
            return;
        }
        OffsetDateTime threshold = now.plusMinutes(reminderMinutes);
        List<com.fa26se040.icss.entity.AreaEventSchedule> schedules = eventScheduleRepository.findSchedulesToRemind(
                com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED, now, threshold);
        for (com.fa26se040.icss.entity.AreaEventSchedule s : schedules) {
            try {
                org.springframework.transaction.support.TransactionTemplate tx =
                        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> remindScheduleInTx(s.getId(), now));
            } catch (Exception ex) {
                log.error("Failed to remind schedule {}: {}", s.getId(), ex.getMessage(), ex);
            }
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void remindScheduleInTx(UUID scheduleId, OffsetDateTime now) {
        // Cùng thứ tự với activateScheduleInTx: khoá area rồi mới đọc lịch
        UUID areaId = eventScheduleRepository.findAreaIdById(scheduleId).orElse(null);
        if (areaId == null || areaRepository.findByIdWithLock(areaId).isEmpty()) {
            return;
        }
        com.fa26se040.icss.entity.AreaEventSchedule schedule = eventScheduleRepository.findById(scheduleId).orElse(null);
        if (schedule == null || schedule.getRemindedAt() != null || schedule.getStatus() != com.fa26se040.icss.enums.AreaEventScheduleStatus.SCHEDULED) {
            return;
        }
        schedule.setRemindedAt(now);
        eventScheduleRepository.save(schedule);

        sendFmScheduleStartingNotification(schedule);
    }
}
