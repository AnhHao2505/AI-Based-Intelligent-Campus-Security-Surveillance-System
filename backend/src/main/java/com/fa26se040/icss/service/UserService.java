package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.accesscontrol.snapshot.ImportBatchAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccountAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.config.WebSocketSessionRegistry;
import com.fa26se040.icss.dto.BulkImportResponse;
import com.fa26se040.icss.dto.FaceDataResponseDto;
import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.dto.user.NextStaffCodeResponse;
import com.fa26se040.icss.dto.user.StaffAccountCreateRequest;
import com.fa26se040.icss.dto.user.StaffAccountCreateResponse;
import com.fa26se040.icss.dto.user.UserListResponse;
import com.fa26se040.icss.dto.user.UserPageResponse;
import com.fa26se040.icss.dto.user.ImportBatchSummaryResponse;
import com.fa26se040.icss.dto.user.BatchUserResponse;
import com.fa26se040.icss.dto.user.BatchDeleteResponse;
import com.fa26se040.icss.dto.user.BatchRestoreResponse;
import com.fa26se040.icss.dto.user.BatchRestoreSkippedUser;
import com.fa26se040.icss.dto.user.UserSearchResponse;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.DuplicateResourceException;
import com.fa26se040.icss.exception.FaceDuplicateException;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.util.StringNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;


@Service
@RequiredArgsConstructor
@Slf4j
public class UserService {

    public static final List<Role> SYSTEM_ROLES = List.of(
            Role.ADMIN,
            Role.FACILITY_MANAGER,
            Role.GUARD
    );

    public static final List<Role> NORMAL_ROLES = List.of(
            Role.NORMAL_USER
    );

    private static final Set<Role> ALLOWED_CREATE_ROLES = EnumSet.of(
            Role.FACILITY_MANAGER,
            Role.GUARD,
            Role.NORMAL_USER
    );

    /** BR-AL-33: lý do của audit USER_ACCESS_LEVEL / CREATE khi Admin tạo tay tài khoản. */
    static final String INITIAL_ACCESS_LEVEL_AUDIT_REASON = "Đặt cấp truy cập ban đầu khi tạo tài khoản";

    private static final String CHAR_LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String CHAR_UPPER = CHAR_LOWER.toUpperCase();
    private static final String NUMBER = "0123456789";
    private static final String DATA_FOR_RANDOM_STRING = CHAR_LOWER + CHAR_UPPER + NUMBER;
    private static final SecureRandom random = new SecureRandom();

    private final UserRepository userRepository;
    private final com.fa26se040.icss.repository.UserTokenVersionRepository userTokenVersionRepository;
    private final PasswordEncoder passwordEncoder;
    private final FaceDataService faceDataService;
    private final MinioStorageService minioStorageService;
    private final NotificationService notificationService;
    private final UserAccessLevelHelper userAccessLevelHelper;
    private final AuditService auditService;
    private final UserBulkImportService userBulkImportService;
    // BR-RQ-SP-05: vô hiệu hoá / xoá tài khoản -> hệ thống huỷ đơn truy cập người đó đứng tên (cùng transaction)
    private final AccessRequestService accessRequestService;
    // BR-AP-24/25: vô hiệu hoá / xoá tài khoản -> thu hồi Assigned Personnel của người đó (cùng transaction)
    private final AreaAssignedPersonnelService assignedPersonnelService;
    // BR-AL-30: kiểm đơn PENDING trước khi đổi cấp
    private final com.fa26se040.icss.repository.AccessRequestRepository accessRequestRepository;
    // KI-1: vô hiệu hoá / xoá tài khoản -> đóng phiên WebSocket đang mở của người đó (sau commit)
    private final WebSocketSessionRegistry webSocketSessionRegistry;

    // Báo AI Service làm mới kho khuôn mặt sau commit (dùng chung với luồng khách)
    private final AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiAccessCacheInvalidationNotifier aiAccessCacheInvalidationNotifier;
    @org.springframework.beans.factory.annotation.Value("${icss.technical.user-bulk-import-max-rows:200}")
    private int userBulkImportMaxRows = com.fa26se040.icss.config.TechnicalDefaults.USER_BULK_IMPORT_MAX_ROWS;

    // BE-06: độ dài mật khẩu tạm = max(12, PASSWORD_MIN_LENGTH)
    private final SystemConfigService systemConfigService;
    // Lọc theo lô ở màn Cấp truy cập: tên file và luồng của lô đọc từ audit IMPORT / USER_IMPORT_BATCH
    private final com.fa26se040.icss.repository.AuditLogRepository auditLogRepository;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    // face-gate 3: kích hoạt lại / khôi phục tài khoản phải kiểm lại trùng khuôn mặt
    private final FaceDuplicateCheckService faceDuplicateCheckService;

    @Transactional
    public StaffAccountCreateResponse createStaffAccount(StaffAccountCreateRequest request) {
        log.info("Creating account for userCode: {}, email: {}, role: {}", request.getUserCode(), request.getEmail(), request.getRole());

        // Validate role: cấm ADMIN, chỉ cho phép FACILITY_MANAGER, GUARD, NORMAL_USER
        Role role = request.getRole();
        if (role == Role.ADMIN) {
            throw new IllegalArgumentException("Hệ thống chỉ cho phép duy nhất 1 Quản trị viên (ADMIN). Không thể tạo thêm tài khoản Quản trị viên.");
        }
        if (role == null || !ALLOWED_CREATE_ROLES.contains(role)) {
            throw new IllegalArgumentException("Vai trò không hợp lệ. Chỉ chấp nhận: FACILITY_MANAGER, GUARD, NORMAL_USER");
        }

        // BR-AL-33: cấp ban đầu. Người dùng thường: Admin chọn trong NORMAL_USER_INITIAL_LEVELS, không gửi -> mặc định.
        // Tài khoản hệ thống: bỏ qua giá trị client gửi, luôn lấy ACCESS_LEVEL_DEFAULT_<ROLE>. Kiểm trước khi đăng ký khuôn mặt.
        Integer requestedAccessLevel = role == Role.NORMAL_USER ? request.getAccessLevel() : null;
        if (requestedAccessLevel != null
                && !UserAccessLevelHelper.NORMAL_USER_INITIAL_LEVELS.contains(requestedAccessLevel)) {
            throw new com.fa26se040.icss.exception.AccessControlException(
                    com.fa26se040.icss.exception.AccessControlErrorCode.ERR_AC_014,
                    joinLevels(UserAccessLevelHelper.NORMAL_USER_INITIAL_LEVELS), requestedAccessLevel);
        }
        if (role != Role.NORMAL_USER && request.getAccessLevel() != null) {
            log.info("Ignoring client access level {} for system account role {}", request.getAccessLevel(), role);
        }

        // Apply shared normalization
        String normUserCode = StringNormalizer.normCode(request.getUserCode());
        String normEmail = StringNormalizer.normEmail(request.getEmail());
        String normFullName = StringNormalizer.normName(request.getFullName());

        // Duplicate checks with UPPER(userCode) and LOWER(email)
        Set<String> existingCodes = userRepository.findExistingUserCodes(Set.of(normUserCode));
        Set<String> existingEmails = userRepository.findExistingEmails(Set.of(normEmail));

        // B1: câu báo theo từng trường (data của 409) để form gán đúng ô; message vẫn là các câu nối bằng ". "
        Map<String, String> duplicateReasons = new LinkedHashMap<>();
        if (!existingCodes.isEmpty()) {
            duplicateReasons.put("userCode", "Mã người dùng đã tồn tại trong hệ thống");
        }
        if (!existingEmails.isEmpty()) {
            duplicateReasons.put("email", "Email đã tồn tại trong hệ thống");
        }
        if (!duplicateReasons.isEmpty()) {
            throw new DuplicateResourceException(String.join(". ", duplicateReasons.values()), duplicateReasons);
        }

        // BR-06: mật khẩu tạm dài max(12, PASSWORD_MIN_LENGTH), có chữ + số (BE-06)
        String tempPassword = newTemporaryPassword();
        String encodedPassword = passwordEncoder.encode(tempPassword);

        // 1. Process Face Registration with AI-Service & MinIO (VAL-05, BR-04, BR-08)
        FaceDataResponseDto faceResponse = faceDataService.registerFace(normUserCode, request.getFaceImage());

        // 2. Begin DB Transaction for User, FaceData
        try {
            int initialAccessLevel = requestedAccessLevel != null ? requestedAccessLevel : resolveDefaultAccessLevel(role);
            User user = User.builder()
                    .fullName(normFullName)
                    .userCode(normUserCode)
                    .email(normEmail)
                    .password(encodedPassword)
                    .role(role)
                    .accessLevel(initialAccessLevel)
                    .isActive(true) // BR-07: is_active = true by default
                    .createdAt(OffsetDateTime.now())
                    .updatedAt(OffsetDateTime.now())
                    .build();

            User savedUser = userRepository.save(user);
            // S4: khuôn mặt được đăng ký trước khi có User nên face_data.user_id còn trống -> gắn ngay (cùng transaction)
            faceDataService.linkToUser(normUserCode, savedUser);

            // PR-AUDIT (B3): CREATE / USER_ACCOUNT cùng transaction — lỗi ghi audit -> tài khoản không được tạo
            AuditActor creator = currentActor();
            recordAccountAudit(com.fa26se040.icss.enums.AuditAction.CREATE, savedUser, null, accountSnapshot(savedUser),
                    creator);
            // BR-AL-33: cấp ban đầu ghi thêm USER_ACCESS_LEVEL / CREATE (module ACCESS_CONTROL, V135) để cả FM tra được
            auditService.record(com.fa26se040.icss.enums.AuditTargetType.USER_ACCESS_LEVEL,
                    com.fa26se040.icss.enums.AuditAction.CREATE, savedUser.getId().toString(), null, savedUser, null,
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccessLevelAuditSnapshot(savedUser.getAccessLevel()),
                    INITIAL_ACCESS_LEVEL_AUDIT_REASON, creator);

            // 6b. Gửi email thông tin tài khoản và mật khẩu khởi tạo — M-04a: chỉ sau khi transaction commit
            sendAccountSetupEmailAfterCommit(savedUser.getEmail(), savedUser.getFullName(), savedUser.getUserCode(), tempPassword);
            // Tập khuôn mặt hợp lệ có thêm người: báo AI nạp lại kho khuôn mặt sau commit (rollback thì không báo)
            notifyAiServiceRefreshCache();

            return StaffAccountCreateResponse.builder()
                    .id(savedUser.getId())
                    .fullName(savedUser.getFullName())
                    .userCode(savedUser.getUserCode())
                    .email(savedUser.getEmail())
                    .role(savedUser.getRole())
                    .isActive(savedUser.getIsActive())
                    .faceData(StaffAccountCreateResponse.FaceDataInfo.builder()
                            .id(faceResponse.getId())
                            .imageFrontUrl(faceResponse.getImageFrontUrl())
                            .build())
                    .createdAt(savedUser.getCreatedAt() != null ? savedUser.getCreatedAt().toInstant() : Instant.now())
                    .build();
        } catch (Exception e) {
            // Ảnh vừa tải được FaceDataService xoá sau khi transaction rollback (afterCompletion); không xoá thêm ở đây
            log.error("DB Transaction failed for userCode {}. Uploaded face image is removed after rollback.", normUserCode, e);
            throw e;
        }
    }

    @Transactional(readOnly = true)
    public NextStaffCodeResponse getNextStaffCode(Role role) {
        String prefix;
        if (role == Role.FACILITY_MANAGER) {
            prefix = "FM";
        } else if (role == Role.GUARD) {
            prefix = "SO";
        } else {
            throw new IllegalArgumentException("Vai trò không hợp lệ. Chỉ hỗ trợ FACILITY_MANAGER hoặc GUARD");
        }

        List<String> existingCodes = userRepository.findActiveUserCodesByPrefix(prefix);
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
                "^" + java.util.regex.Pattern.quote(prefix) + "-?(\\d+)$",
                java.util.regex.Pattern.CASE_INSENSITIVE
        );
        int maxInRange = 0;
        Set<Integer> usedInRange = new HashSet<>();
        if (existingCodes != null) {
            for (String code : existingCodes) {
                if (code == null) continue;
                java.util.regex.Matcher matcher = pattern.matcher(code.trim());
                if (!matcher.matches()) continue;
                try {
                    int num = Integer.parseInt(matcher.group(1));
                    if (num >= 1 && num <= 999) {
                        usedInRange.add(num);
                        if (num > maxInRange) {
                            maxInRange = num;
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // Số quá lớn vượt Integer -> bỏ qua khỏi dải 3 chữ số
                }
            }
        }

        int next = maxInRange < 999 ? maxInRange + 1 : 999;
        if (maxInRange >= 999) {
            for (int candidate = 1; candidate <= 999; candidate++) {
                if (!usedInRange.contains(candidate)) {
                    next = candidate;
                    break;
                }
            }
        }

        String suggestedNumber = String.format("%03d", next);
        return new NextStaffCodeResponse(prefix, suggestedNumber, prefix + suggestedNumber);
    }

    @Transactional(readOnly = true)
    public UserInfo getUserByCode(String code) {
        User user = userRepository.findByUserCodeAndDeletedAtIsNull(code)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với mã: " + code));

        return UserInfo.builder()
                .id(user.getId())
                .fullName(user.getFullName())
                .userCode(user.getUserCode())
                .email(user.getEmail())
                .role(user.getRole() != null ? user.getRole().name() : null)
                .build();
    }

    /**
     * Chỉ ADMIN thấy toàn bộ user. Caller khác (thực tế là FACILITY_MANAGER ở màn quản lý đội bảo vệ —
     * GuardTeamManagementPage, GuardTeamsTab chỉ dùng role GUARD) bị ép về tài khoản GUARD,
     * bỏ qua accountType client gửi.
     */
    @Transactional(readOnly = true)
    public UserPageResponse getUsers(String keyword, String accountType, Boolean isActive, Pageable pageable, Role callerRole) {
        String kw = (keyword != null && !keyword.trim().isEmpty()) ? keyword.trim() : null;
        boolean guardScopeOnly = callerRole != Role.ADMIN;
        List<Role> guardScopeRoles = List.of(Role.GUARD);

        List<Role> roleFilter = null;
        if (guardScopeOnly) {
            roleFilter = guardScopeRoles;
        } else if ("SYSTEM".equalsIgnoreCase(accountType)) {
            roleFilter = SYSTEM_ROLES;
        } else if ("NORMAL".equalsIgnoreCase(accountType)) {
            roleFilter = NORMAL_ROLES;
        }

        Page<User> userPage;
        if (roleFilter != null && !roleFilter.isEmpty()) {
            userPage = userRepository.searchFilteredUsers(kw, roleFilter, isActive, pageable);
        } else {
            userPage = userRepository.searchUsers(kw, pageable);
        }

        // LT-03: chỉ ADMIN thấy thời điểm hết khoá đăng nhập (FM xem danh sách bảo vệ không cần)
        OffsetDateTime lockCheckAt = guardScopeOnly ? null : OffsetDateTime.now();
        Page<UserListResponse> dtoPage = userPage.map(u -> UserListResponse.fromEntity(u, lockCheckAt));

        // Caller giới hạn không được biết tổng số tài khoản thường/quản trị — chỉ đếm trong tập được xem.
        long normalCount = guardScopeOnly ? 0 : userRepository.countByRolesAndDeletedAtIsNull(NORMAL_ROLES);
        long systemCount = userRepository.countByRolesAndDeletedAtIsNull(guardScopeOnly ? guardScopeRoles : SYSTEM_ROLES);

        return UserPageResponse.builder()
                .users(dtoPage)
                .normalCount(normalCount)
                .systemCount(systemCount)
                .build();
    }

    @Transactional
    public UserListResponse toggleActive(UUID userId, String currentAdminEmail) {
        // BR-AP-27: khoá dòng users trước khi đọc -> gán AP đồng thời cho người này phải chờ (rồi bị BR-AP-04 chặn)
        userRepository.lockRowById(userId);
        User user = userRepository.findById(userId)
                .filter(u -> u.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với ID: " + userId));

        if (currentAdminEmail != null && currentAdminEmail.equalsIgnoreCase(user.getEmail())) {
            throw new IllegalArgumentException("Không thể tự vô hiệu hóa tài khoản của chính mình.");
        }

        boolean deactivating = Boolean.TRUE.equals(user.getIsActive());
        // face-gate 3: kích hoạt lại mà khuôn mặt trùng tài khoản đang hoạt động khác (hoặc khách lượt còn hiệu lực) -> 409,
        // không đổi gì. Khoá advisory giữ tới hết transaction, chung với đăng ký khuôn mặt.
        if (!deactivating) {
            faceDuplicateCheckService.findDuplicateForReactivation(user.getUserCode()).ifPresent(match -> {
                throw new FaceDuplicateException("Không thể kích hoạt lại tài khoản " + user.getUserCode() + ". "
                        + match.adminMessage());
            });
        }
        User actor = deactivating ? resolveAdminActor(currentAdminEmail) : null;
        UserAccountAuditSnapshot before = accountSnapshot(user);
        OffsetDateTime now = OffsetDateTime.now();
        user.setIsActive(!user.getIsActive());
        user.setUpdatedAt(now);
        User updatedUser = userRepository.save(user);
        if (deactivating) {
            // V160: mọi JWT phát trước lúc vô hiệu hoá hết hiệu lực vĩnh viễn, kể cả khi kích hoạt lại sau đó (cùng transaction)
            userTokenVersionRepository.increment(userId);
        }

        // BR-RQ-SP-05 + BR-AP-24: chỉ chiều vô hiệu hoá huỷ đơn và thu hồi AP; kích hoạt lại KHÔNG khôi phục gì
        // PR-AUDIT (B3): DEACTIVATE / REACTIVATE + hệ quả, chung correlation với các audit huỷ đơn / thu hồi AP
        if (deactivating) {
            int sessionsToClose = openSessionCount(userId);
            withActionCorrelation(() -> {
                int cancelled = accessRequestService.cancelActiveRequestsOfRequester(userId, AccessRequestService.REQUESTER_INACTIVE_CANCEL_REASON);
                int revoked = assignedPersonnelService.revokeAllOfUser(userId, actor, AreaAssignedPersonnelService.REVOKE_REASON_USER_DEACTIVATED, now);
                recordAccountAudit(com.fa26se040.icss.enums.AuditAction.DEACTIVATE, updatedUser, before,
                        accountSnapshot(updatedUser).withEffects(cancelled, revoked, sessionsToClose), AuditActor.user(actor));
            });
        } else {
            AuditActor reactivatedBy = actorByEmail(currentAdminEmail);
            withActionCorrelation(() -> recordAccountAudit(com.fa26se040.icss.enums.AuditAction.REACTIVATE, updatedUser, before,
                    accountSnapshot(updatedUser), reactivatedBy));
        }

        log.info("Toggled active state for user {}: now {}", userId, updatedUser.getIsActive());
        notifyAiServiceRefreshCache();
        if (deactivating) {
            closeWebSocketSessionsAfterCommit(List.of(userId));
        }
        return UserListResponse.fromEntity(updatedUser);
    }

    @Transactional
    public void softDelete(UUID userId, String currentAdminEmail) {
        // BR-AP-27: khoá dòng users trước khi đọc
        userRepository.lockRowById(userId);
        User user = userRepository.findById(userId)
                .filter(u -> u.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với ID: " + userId));

        if (currentAdminEmail != null && currentAdminEmail.equalsIgnoreCase(user.getEmail())) {
            throw new IllegalArgumentException("Không thể tự xóa tài khoản của chính mình.");
        }

        User actor = resolveAdminActor(currentAdminEmail);
        UserAccountAuditSnapshot before = accountSnapshot(user);
        int sessionsToClose = openSessionCount(userId);
        OffsetDateTime now = OffsetDateTime.now();
        user.setDeletedAt(now);
        user.setIsActive(false);
        user.setUpdatedAt(now);
        userRepository.save(user);
        // V160: token phát trước lúc xoá không dùng lại được nếu tài khoản được khôi phục sau đó (cùng transaction)
        userTokenVersionRepository.increment(userId);

        // BR-RQ-SP-05 + BR-AP-25: xoá tài khoản -> huỷ đơn người đó đứng tên và thu hồi AP (cùng transaction)
        // PR-AUDIT (B3): DELETE / USER_ACCOUNT + hệ quả, chung correlation
        withActionCorrelation(() -> {
            int cancelled = accessRequestService.cancelActiveRequestsOfRequester(userId, AccessRequestService.REQUESTER_INACTIVE_CANCEL_REASON);
            int revoked = assignedPersonnelService.revokeAllOfUser(userId, actor, AreaAssignedPersonnelService.REVOKE_REASON_USER_DELETED, now);
            recordAccountAudit(com.fa26se040.icss.enums.AuditAction.DELETE, user, before,
                    accountSnapshot(user).withEffects(cancelled, revoked, sessionsToClose), AuditActor.user(actor));
        });

        log.info("Soft-deleted user {}", userId);
        notifyAiServiceRefreshCache();
        closeWebSocketSessionsAfterCommit(List.of(userId));
    }

    // ------------------------------------------------------------------ PR-AUDIT helpers

    private UserAccountAuditSnapshot accountSnapshot(User u) {
        return UserAccountAuditSnapshot.of(u.getUserCode(), u.getRole() != null ? u.getRole().name() : null,
                u.getAccessLevel(), u.getIsActive(), u.getDeletedAt() != null, faceDataService.hasFaceData(u.getUserCode()));
    }

    /** Số phiên WebSocket đang mở của user (sẽ bị đóng sau commit, KI-1). */
    private int openSessionCount(UUID userId) {
        Set<String> sessions = webSocketSessionRegistry.sessionIdsOf(userId);
        return sessions != null ? sessions.size() : 0;
    }

    private AuditActor currentActor() {
        return auditService.resolveCurrentActor("ACCOUNT_SERVICE");
    }

    /** e-mail có tài khoản -> actor USER; không có -> người đăng nhập hiện hành hoặc SYSTEM. */
    private AuditActor actorByEmail(String email) {
        if (email != null) {
            User u = userRepository.findByEmail(email).orElse(null);
            if (u != null) {
                return AuditActor.user(u);
            }
        }
        return currentActor();
    }

    private void recordAccountAudit(com.fa26se040.icss.enums.AuditAction action, User subject,
                                    UserAccountAuditSnapshot before, UserAccountAuditSnapshot after, AuditActor actor) {
        auditService.record(com.fa26se040.icss.enums.AuditTargetType.USER_ACCOUNT, action, subject.getId().toString(),
                null, subject, before, after, null, actor);
    }

    private void recordBatchAudit(com.fa26se040.icss.enums.AuditAction action, UUID batchId,
                                  ImportBatchAuditSnapshot after, AuditActor actor) {
        auditService.record(com.fa26se040.icss.enums.AuditTargetType.USER_IMPORT_BATCH, action, batchId.toString(),
                null, null, null, after, null, actor);
    }

    /** BR-AP-24/25: ADMIN đang thao tác, ghi vào revoked_by và audit USER (chk_audit_actor cần changed_by). */
    private User resolveAdminActor(String currentAdminEmail) {
        if (currentAdminEmail == null) {
            throw new UnauthorizedException("Phiên đăng nhập không hợp lệ");
        }
        return userRepository.findByEmail(currentAdminEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));
    }

    /**
     * Mọi audit của một thao tác (huỷ đơn + thu hồi AP) dùng chung một correlation. Request HTTP đã có correlation
     * từ AuditCorrelationFilter; gọi trực tiếp (test, job) thì tự đặt rồi gỡ, như AreaService.
     */
    private void withActionCorrelation(Runnable task) {
        boolean ownCorrelation = com.fa26se040.icss.context.AuditContext.getCorrelationId() == null;
        if (ownCorrelation) {
            com.fa26se040.icss.context.AuditContext.setCorrelationId(UUID.randomUUID());
        }
        try {
            task.run();
        } finally {
            if (ownCorrelation) {
                com.fa26se040.icss.context.AuditContext.clearCorrelationId();
            }
        }
    }

    /**
     * Thông báo cho AI Service làm mới cache khuôn mặt và quyền truy cập sau khi giao dịch DB đã commit thành công.
     */
    void notifyAiServiceRefreshCache() {
        if (aiFaceCacheRefreshNotifier != null) {
            aiFaceCacheRefreshNotifier.notifyAfterCommit();
        }
        if (aiAccessCacheInvalidationNotifier != null) {
            aiAccessCacheInvalidationNotifier.notifyAfterCommit(null);
        }
    }

    /**
     * M-04a: gửi mail tài khoản mới SAU KHI transaction commit; rollback thì không gửi (không lộ mật khẩu của
     * tài khoản không tồn tại). Mail chạy nền (M-04b). Lỗi xếp hàng chỉ ghi WARN: tài khoản đã commit, request vẫn
     * thành công. Không có transaction (gọi trực tiếp) thì gửi ngay, cùng cách notifyAiServiceRefreshCache.
     */
    private void sendAccountSetupEmailAfterCommit(String email, String fullName, String userCode, String tempPassword) {
        Runnable task = () -> {
            try {
                notificationService.sendStaffAccountSetupEmail(email, fullName, userCode, tempPassword);
            } catch (Exception mailEx) {
                log.warn("Gửi email khởi tạo tài khoản cho [{}] thất bại nhưng giữ tài khoản: {}", userCode, mailEx.getClass().getSimpleName());
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    /**
     * KI-1: đóng phiên WebSocket của các user SAU KHI transaction commit; rollback thì không đóng.
     * Không có transaction (gọi trực tiếp) thì đóng ngay, cùng cách notifyAiServiceRefreshCache.
     */
    void closeWebSocketSessionsAfterCommit(Collection<UUID> userIds) {
        List<UUID> ids = List.copyOf(userIds);
        if (ids.isEmpty()) {
            return;
        }
        Runnable task = () -> ids.forEach(webSocketSessionRegistry::closeSessionsOf);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    @Transactional(readOnly = true)
    public Page<ImportBatchSummaryResponse> getImportBatches(Pageable pageable) {
        return userRepository.findImportBatchSummaries(pageable);
    }

    @Transactional(readOnly = true)
    public List<BatchUserResponse> getBatchDetails(UUID batchId) {
        if (!userRepository.existsByImportBatchId(batchId)) {
            throw new ResourceNotFoundException("Không tìm thấy lô import với mã: " + batchId);
        }
        return userRepository.findByImportBatchIdOrderByUserCodeAsc(batchId)
                .stream()
                .map(BatchUserResponse::fromEntity)
                .toList();
    }

    @Transactional
    public BatchDeleteResponse deleteBatch(UUID batchId, String currentAdminEmail) {
        if (!userRepository.existsByImportBatchId(batchId)) {
            throw new ResourceNotFoundException("Không tìm thấy lô import với mã: " + batchId);
        }
        User actor = resolveAdminActor(currentAdminEmail);
        // BR-RQ-SP-05 + BR-AP-25: huỷ đơn và thu hồi AP của từng tài khoản sắp bị gỡ (lấy trước câu UPDATE hàng loạt),
        // cùng transaction. BR-AP-27: khoá từng dòng users theo thứ tự id (cùng thứ tự với khoá người tham gia đơn).
        List<User> activeBatchUsers = userRepository.findByImportBatchIdOrderByUserCodeAsc(batchId).stream()
                .filter(u -> u.getDeletedAt() == null)
                .toList();
        List<UUID> usersToDelete = activeBatchUsers.stream()
                .map(User::getId)
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<String> codesToDelete = activeBatchUsers.stream().map(User::getUserCode).toList();
        OffsetDateTime now = OffsetDateTime.now();
        int[] deleted = new int[1];
        withActionCorrelation(() -> {
            for (UUID uid : usersToDelete) {
                userRepository.lockRowById(uid);
                accessRequestService.cancelActiveRequestsOfRequester(uid, AccessRequestService.REQUESTER_INACTIVE_CANCEL_REASON);
                assignedPersonnelService.revokeAllOfUser(uid, actor, AreaAssignedPersonnelService.REVOKE_REASON_USER_DELETED, now);
            }
            // V160: thu hồi JWT của các tài khoản bị gỡ (cùng transaction, trước khi câu UPDATE hàng loạt đánh dấu xoá)
            userTokenVersionRepository.incrementAll(usersToDelete);
            deleted[0] = userRepository.softDeleteByImportBatchId(batchId);
            // PR-AUDIT (B3): DELETE / USER_IMPORT_BATCH + danh sách mã, chung correlation với các audit huỷ đơn / thu hồi AP
            recordBatchAudit(com.fa26se040.icss.enums.AuditAction.DELETE, batchId,
                    ImportBatchAuditSnapshot.deleted(deleted[0], codesToDelete), AuditActor.user(actor));
        });
        int deletedCount = deleted[0];
        log.info("Soft-deleted import batch {}: {} users affected", batchId, deletedCount);
        if (deletedCount > 0) {
            notifyAiServiceRefreshCache();
            closeWebSocketSessionsAfterCommit(usersToDelete);
        }
        return new BatchDeleteResponse(batchId, deletedCount, "Đã gỡ " + deletedCount + " tài khoản trong lô.");
    }

    @Transactional
    public BatchRestoreResponse restoreBatch(UUID batchId) {
        return restoreBatch(batchId, null);
    }

    /** PR-AUDIT: actorEmail = ADMIN đang thao tác (ghi vào audit RESTORE); null -> người đăng nhập hiện hành / SYSTEM. */
    @Transactional
    public BatchRestoreResponse restoreBatch(UUID batchId, String actorEmail) {
        if (!userRepository.existsByImportBatchId(batchId)) {
            throw new ResourceNotFoundException("Không tìm thấy lô import với mã: " + batchId);
        }

        List<User> deletedUsers = userRepository.findByImportBatchIdAndDeletedAtIsNotNullOrderByUserCodeAsc(batchId);
        if (deletedUsers.isEmpty()) {
            return new BatchRestoreResponse(batchId, 0, 0, List.of());
        }

        Set<String> restoredCodes = new HashSet<>();
        List<String> restoredUserCodes = new ArrayList<>();
        Set<String> restoredEmails = new HashSet<>();
        List<BatchRestoreSkippedUser> skippedUsers = new ArrayList<>();
        int restoredCount = 0;

        for (User u : deletedUsers) {
            String normCode = StringNormalizer.normCode(u.getUserCode());
            String normEmail = StringNormalizer.normEmail(u.getEmail());

            boolean codeConflict = restoredCodes.contains(normCode) ||
                    userRepository.existsActiveByUserCodeUpperAndIdNot(normCode, u.getId());
            boolean emailConflict = restoredEmails.contains(normEmail) ||
                    userRepository.existsActiveByEmailLowerAndIdNot(normEmail, u.getId());

            if (codeConflict && emailConflict) {
                skippedUsers.add(new BatchRestoreSkippedUser(
                        u.getUserCode(),
                        u.getEmail(),
                        "Mã tài khoản và Email đã được sử dụng bởi tài khoản khác đang hoạt động."
                ));
                continue;
            }

            if (codeConflict) {
                skippedUsers.add(new BatchRestoreSkippedUser(
                        u.getUserCode(),
                        u.getEmail(),
                        "Mã tài khoản '" + u.getUserCode() + "' đã được sử dụng bởi một tài khoản khác đang hoạt động."
                ));
                continue;
            }

            if (emailConflict) {
                skippedUsers.add(new BatchRestoreSkippedUser(
                        u.getUserCode(),
                        u.getEmail(),
                        "Email '" + u.getEmail() + "' đã được sử dụng bởi một tài khoản khác đang hoạt động."
                ));
                continue;
            }

            // face-gate 3: khuôn mặt trùng tài khoản chưa xoá mềm (kể cả đang khoá, kể cả tài khoản vừa khôi phục ở vòng
            // trước) hoặc khách lượt còn hiệu lực -> bỏ qua dòng này kèm lý do, các dòng khác vẫn khôi phục
            Optional<FaceDuplicateCheckService.Match> faceDuplicate = faceDuplicateCheckService.findDuplicateForRestore(u.getUserCode());
            if (faceDuplicate.isPresent()) {
                skippedUsers.add(new BatchRestoreSkippedUser(
                        u.getUserCode(),
                        u.getEmail(),
                        faceDuplicate.get().adminMessage() + "."
                ));
                continue;
            }

            u.setDeletedAt(null);
            u.setIsActive(true);
            u.setUpdatedAt(OffsetDateTime.now());
            userRepository.save(u);
            // kiểm trùng đọc bằng JDBC: đẩy thay đổi xuống DB để vòng sau thấy tài khoản vừa khôi phục
            userRepository.flush();

            restoredCodes.add(normCode);
            restoredUserCodes.add(u.getUserCode());
            restoredEmails.add(normEmail);
            restoredCount++;
        }

        // PR-AUDIT (B3): RESTORE / USER_IMPORT_BATCH — số khôi phục, số bỏ qua, mã đã khôi phục
        int restoredTotal = restoredCount;
        AuditActor restoredBy = actorByEmail(actorEmail);
        withActionCorrelation(() -> recordBatchAudit(com.fa26se040.icss.enums.AuditAction.RESTORE, batchId,
                ImportBatchAuditSnapshot.restored(restoredTotal, skippedUsers.size(), restoredUserCodes), restoredBy));

        log.info("Restored import batch {}: {} restored, {} skipped", batchId, restoredCount, skippedUsers.size());
        if (restoredCount > 0) {
            notifyAiServiceRefreshCache();
        }
        return new BatchRestoreResponse(batchId, restoredCount, skippedUsers.size(), skippedUsers);
    }

    public String generateSampleCsv() {
        return "Số thứ tự,Mã người dùng,Tên người dùng,Email\n" +
                "1,SV001,Nguyễn Văn A,nva@example.com\n" +
                "2,SV002,Trần Thị B,ttb@example.com\n";
    }

    public byte[] generateSampleExcel() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            addZipEntry(zos, "[Content_Types].xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n" +
                    "  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n" +
                    "  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n" +
                    "  <Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>\n" +
                    "  <Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>\n" +
                    "</Types>");

            addZipEntry(zos, "_rels/.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n" +
                    "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>\n" +
                    "</Relationships>");

            addZipEntry(zos, "xl/_rels/workbook.xml.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n" +
                    "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>\n" +
                    "</Relationships>");

            addZipEntry(zos, "xl/workbook.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">\n" +
                    "  <sheets>\n" +
                    "    <sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/>\n" +
                    "  </sheets>\n" +
                    "</workbook>");

            addZipEntry(zos, "xl/worksheets/sheet1.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">\n" +
                    "  <sheetData>\n" +
                    "    <row r=\"1\">\n" +
                    "      <c r=\"A1\" t=\"inlineStr\"><is><t>Số thứ tự</t></is></c>\n" +
                    "      <c r=\"B1\" t=\"inlineStr\"><is><t>Mã người dùng</t></is></c>\n" +
                    "      <c r=\"C1\" t=\"inlineStr\"><is><t>Tên người dùng</t></is></c>\n" +
                    "      <c r=\"D1\" t=\"inlineStr\"><is><t>Email</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"2\">\n" +
                    "      <c r=\"A2\"><v>1</v></c>\n" +
                    "      <c r=\"B2\" t=\"inlineStr\"><is><t>SV001</t></is></c>\n" +
                    "      <c r=\"C2\" t=\"inlineStr\"><is><t>Nguyễn Văn A</t></is></c>\n" +
                    "      <c r=\"D2\" t=\"inlineStr\"><is><t>nva@example.com</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"3\">\n" +
                    "      <c r=\"A3\"><v>2</v></c>\n" +
                    "      <c r=\"B3\" t=\"inlineStr\"><is><t>SV002</t></is></c>\n" +
                    "      <c r=\"C3\" t=\"inlineStr\"><is><t>Trần Thị B</t></is></c>\n" +
                    "      <c r=\"D3\" t=\"inlineStr\"><is><t>ttb@example.com</t></is></c>\n" +
                    "    </row>\n" +
                    "  </sheetData>\n" +
                    "</worksheet>");
        } catch (IOException e) {
            log.error("Lỗi khi tạo file Excel mẫu: {}", e.getMessage(), e);
            throw new RuntimeException("Không thể tạo file Excel mẫu", e);
        }
        return baos.toByteArray();
    }

    public byte[] generateSampleStaffExcel() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            addZipEntry(zos, "[Content_Types].xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n" +
                    "  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n" +
                    "  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n" +
                    "  <Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>\n" +
                    "  <Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>\n" +
                    "</Types>");

            addZipEntry(zos, "_rels/.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n" +
                    "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>\n" +
                    "</Relationships>");

            addZipEntry(zos, "xl/_rels/workbook.xml.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n" +
                    "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>\n" +
                    "</Relationships>");

            addZipEntry(zos, "xl/workbook.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">\n" +
                    "  <sheets>\n" +
                    "    <sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/>\n" +
                    "  </sheets>\n" +
                    "</workbook>");

            addZipEntry(zos, "xl/worksheets/sheet1.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
                    "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">\n" +
                    "  <sheetData>\n" +
                    "    <row r=\"1\">\n" +
                    "      <c r=\"A1\" t=\"inlineStr\"><is><t>Số thứ tự</t></is></c>\n" +
                    "      <c r=\"B1\" t=\"inlineStr\"><is><t>Mã nhân viên</t></is></c>\n" +
                    "      <c r=\"C1\" t=\"inlineStr\"><is><t>Tên người dùng</t></is></c>\n" +
                    "      <c r=\"D1\" t=\"inlineStr\"><is><t>Email</t></is></c>\n" +
                    "      <c r=\"E1\" t=\"inlineStr\"><is><t>Vai trò</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"2\">\n" +
                    "      <c r=\"A2\"><v>1</v></c>\n" +
                    "      <c r=\"B2\" t=\"inlineStr\"><is><t>SO001</t></is></c>\n" +
                    "      <c r=\"C2\" t=\"inlineStr\"><is><t>Nguyễn Văn An</t></is></c>\n" +
                    "      <c r=\"D2\" t=\"inlineStr\"><is><t>nva@fpt.edu.vn</t></is></c>\n" +
                    "      <c r=\"E2\" t=\"inlineStr\"><is><t>GUARD</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"3\">\n" +
                    "      <c r=\"A3\"><v>2</v></c>\n" +
                    "      <c r=\"B3\" t=\"inlineStr\"><is><t>FM001</t></is></c>\n" +
                    "      <c r=\"C3\" t=\"inlineStr\"><is><t>Trần Thị Bình</t></is></c>\n" +
                    "      <c r=\"D3\" t=\"inlineStr\"><is><t>ttb@fpt.edu.vn</t></is></c>\n" +
                    "      <c r=\"E3\" t=\"inlineStr\"><is><t>FACILITY_MANAGER</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"4\">\n" +
                    "      <c r=\"A4\"><v>3</v></c>\n" +
                    "      <c r=\"B4\" t=\"inlineStr\"><is><t>SO002</t></is></c>\n" +
                    "      <c r=\"C4\" t=\"inlineStr\"><is><t>Lê Hoàng Cường</t></is></c>\n" +
                    "      <c r=\"D4\" t=\"inlineStr\"><is><t>lhc@fpt.edu.vn</t></is></c>\n" +
                    "      <c r=\"E4\" t=\"inlineStr\"><is><t>GUARD</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"5\">\n" +
                    "      <c r=\"A5\"><v>4</v></c>\n" +
                    "      <c r=\"B5\" t=\"inlineStr\"><is><t>FM002</t></is></c>\n" +
                    "      <c r=\"C5\" t=\"inlineStr\"><is><t>Phạm Minh Đức</t></is></c>\n" +
                    "      <c r=\"D5\" t=\"inlineStr\"><is><t>pmd@fpt.edu.vn</t></is></c>\n" +
                    "      <c r=\"E5\" t=\"inlineStr\"><is><t>FACILITY_MANAGER</t></is></c>\n" +
                    "    </row>\n" +
                    "    <row r=\"7\">\n" +
                    "      <c r=\"A7\" t=\"inlineStr\"><is><t>CHÚ THÍCH: Cột Vai trò bắt buộc nhập chính xác 1 trong các giá trị: FACILITY_MANAGER, GUARD. Không để trống. Không chấp nhận NORMAL_USER hoặc ADMIN. Cột Số thứ tự là tuỳ chọn. Xóa các dòng mẫu trước khi nạp.</t></is></c>\n" +
                    "    </row>\n" +
                    "  </sheetData>\n" +
                    "</worksheet>");
        } catch (IOException e) {
            log.error("Lỗi khi tạo file Excel mẫu cán bộ: {}", e.getMessage(), e);
            throw new RuntimeException("Không thể tạo file Excel mẫu cán bộ", e);
        }
        return baos.toByteArray();
    }

    private void addZipEntry(ZipOutputStream zos, String path, String content) throws IOException {
        ZipEntry entry = new ZipEntry(path);
        zos.putNextEntry(entry);
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    public BulkImportResponse bulkImportNormalUsers(MultipartFile zipFile) {
        return userBulkImportService.bulkImportNormalUsers(zipFile);
    }

    public BulkImportResponse bulkImportStaffUsers(MultipartFile zipFile) {
        return userBulkImportService.bulkImportStaffUsers(zipFile);
    }

    private String newTemporaryPassword() {
        return generateRandomPassword(com.fa26se040.icss.util.TemporaryPasswordGenerator.lengthFor(
                systemConfigService.getInt(com.fa26se040.icss.enums.ConfigKey.PASSWORD_MIN_LENGTH)));
    }

    // BE-06: luôn có ít nhất 1 chữ cái và 1 chữ số
    private String generateRandomPassword(int length) {
        return com.fa26se040.icss.util.TemporaryPasswordGenerator.generate(length, DATA_FOR_RANDOM_STRING, random);
    }

    @Transactional(readOnly = true)
    public Page<UserSearchResponse> searchUsers(String q, Pageable pageable) {
        String cleanQ = (q != null && !q.trim().isEmpty()) ? q.trim() : null;
        int cappedSize = Math.min(Math.max(1, pageable.getPageSize()), 20);
        Pageable cappedPageable = PageRequest.of(pageable.getPageNumber(), cappedSize, pageable.getSort());
        Page<User> page = userRepository.searchActiveUsers(cleanQ, cappedPageable);
        return page.map(u -> new UserSearchResponse(
                u.getId(),
                u.getUserCode(),
                u.getFullName(),
                u.getRole(),
                u.getAccessLevel()
        ));
    }

    /** BR-AL-23 + BR-AL-28: cùng quy tắc tìm kiếm, lọc thêm theo cấp hiện tại khi accessLevel khác null. */
    @Transactional(readOnly = true)
    public Page<UserSearchResponse> searchUsers(String q, Integer accessLevel, Pageable pageable) {
        if (accessLevel == null) {
            return searchUsers(q, pageable);
        }
        String cleanQ = (q != null && !q.trim().isEmpty()) ? q.trim() : null;
        int cappedSize = Math.min(Math.max(1, pageable.getPageSize()), 20);
        Pageable cappedPageable = PageRequest.of(pageable.getPageNumber(), cappedSize, pageable.getSort());
        return userRepository.searchActiveUsersByAccessLevel(cleanQ, accessLevel, cappedPageable)
                .map(u -> new UserSearchResponse(u.getId(), u.getUserCode(), u.getFullName(), u.getRole(), u.getAccessLevel()));
    }

    /** Lọc theo lô import ở màn Cấp truy cập: cùng quy tắc tìm kiếm, lọc thêm theo lô (bắt buộc) và cấp (tuỳ chọn). */
    @Transactional(readOnly = true)
    public Page<UserSearchResponse> searchUsers(String q, Integer accessLevel, UUID importBatchId, Pageable pageable) {
        if (importBatchId == null) {
            return searchUsers(q, accessLevel, pageable);
        }
        String cleanQ = (q != null && !q.trim().isEmpty()) ? q.trim() : null;
        int cappedSize = Math.min(Math.max(1, pageable.getPageSize()), 20);
        Pageable cappedPageable = PageRequest.of(pageable.getPageNumber(), cappedSize, pageable.getSort());
        return userRepository.searchActiveUsersByImportBatch(cleanQ, accessLevel, importBatchId, cappedPageable)
                .map(u -> new UserSearchResponse(u.getId(), u.getUserCode(), u.getFullName(), u.getRole(), u.getAccessLevel()));
    }

    /**
     * Ô lọc "Lô import" ở màn Cấp truy cập (FM, ADMIN): lô còn người hoạt động, mới nhất trước. Không trả tên / email người
     * trong lô. Tên file và luồng lấy từ audit IMPORT (một truy vấn cho mọi lô); lô không có audit đó thì để null.
     */
    @Transactional(readOnly = true)
    public List<com.fa26se040.icss.dto.user.ImportBatchOptionResponse> getImportBatchOptions() {
        List<UserRepository.ImportBatchActiveRow> rows = userRepository.findActiveImportBatchRows();
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> batchIds = rows.stream().map(r -> r.getImportBatchId().toString()).toList();
        Map<String, com.fasterxml.jackson.databind.JsonNode> importAudits = new HashMap<>();
        for (com.fa26se040.icss.entity.AuditLog a : auditLogRepository.findByTargetTypeAndActionAndTargetIdIn(
                com.fa26se040.icss.enums.AuditTargetType.USER_IMPORT_BATCH, com.fa26se040.icss.enums.AuditAction.IMPORT, batchIds)) {
            com.fasterxml.jackson.databind.JsonNode node = readJson(a.getNewValue());
            if (node != null) {
                importAudits.putIfAbsent(a.getTargetId(), node);
            }
        }
        return rows.stream().map(r -> {
            com.fasterxml.jackson.databind.JsonNode node = importAudits.get(r.getImportBatchId().toString());
            return new com.fa26se040.icss.dto.user.ImportBatchOptionResponse(
                    r.getImportBatchId(), r.getCreatedAt(), r.getActiveCount() != null ? r.getActiveCount() : 0L,
                    textOrNull(node, "flow"), textOrNull(node, "fileName"));
        }).toList();
    }

    /**
     * "Chọn tất cả kết quả lọc" ở màn Cấp truy cập (FM): id những người FM được đổi cấp theo bộ lọc — đang hoạt động, chưa xoá,
     * không phải ADMIN / FACILITY_MANAGER (BR-AL-32), không phải người gọi (BR-AL-21). Vượt giới hạn đổi cấp mỗi lần
     * (cùng khoá với đổi cấp nhiều người) -> 400, không cắt bớt.
     */
    @Transactional(readOnly = true)
    public List<UUID> findAccessLevelAssignableIds(String q, Integer accessLevel, UUID importBatchId, String actorEmail) {
        if (actorEmail == null) {
            throw new UnauthorizedException("Phiên đăng nhập không hợp lệ");
        }
        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));
        String cleanQ = (q != null && !q.trim().isEmpty()) ? q.trim() : null;
        boolean filterByBatch = importBatchId != null;
        Set<Role> roles = EnumSet.complementOf(EnumSet.of(Role.ADMIN, Role.FACILITY_MANAGER));
        int max = userBulkImportMaxRows;
        long total = userRepository.countAccessLevelAssignable(cleanQ, accessLevel, filterByBatch, importBatchId, roles, actor.getId());
        if (total > max) {
            throw new IllegalArgumentException("Kết quả lọc có " + total + " người, vượt giới hạn " + max
                    + " mỗi lần; hãy lọc hẹp hơn");
        }
        return userRepository.findAccessLevelAssignableIds(cleanQ, accessLevel, filterByBatch, importBatchId, roles, actor.getId());
    }

    private com.fasterxml.jackson.databind.JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("Import batch audit has unreadable new_value: {}", e.getMessage());
            return null;
        }
    }

    private static String textOrNull(com.fasterxml.jackson.databind.JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        com.fasterxml.jackson.databind.JsonNode v = node.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    public int resolveDefaultAccessLevel(Role role) {
        return userAccessLevelHelper.resolveDefaultAccessLevel(role);
    }

    /** ERR_AC_014: [1, 2] -> "1 hoặc 2" (nội suy từ hằng, không viết cứng con số vào câu). */
    private static String joinLevels(List<Integer> levels) {
        if (levels.size() <= 1) {
            return levels.isEmpty() ? "" : String.valueOf(levels.get(0));
        }
        String head = levels.subList(0, levels.size() - 1).stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(", "));
        return head + " hoặc " + levels.get(levels.size() - 1);
    }

    @Transactional
    public UserSearchResponse updateAccessLevel(UUID id, Integer accessLevel, String actorEmail) {
        return updateAccessLevel(id, accessLevel, "Cập nhật cấp độ truy cập", actorEmail);
    }

    @Transactional
    public UserSearchResponse updateAccessLevel(UUID id, Integer accessLevel, String reason, String actorEmail) {
        User actor = null;
        if (actorEmail != null) {
            actor = userRepository.findByEmail(actorEmail)
                    .orElseThrow(() -> new UnauthorizedException("Phiên đăng nhập không hợp lệ"));
            if (actor.getId().equals(id)) {
                throw new AccessDeniedException("Bạn không thể tự thay đổi cấp truy cập của chính mình");
            }
        }
        // BR-AL-30: khoá dòng users trước khi đọc -> tạo đơn đồng thời cho người này phải chờ (hoặc ngược lại)
        userRepository.lockRowById(id);
        User user = userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng"));
        if (user.getDeletedAt() != null) {
            throw new ResourceNotFoundException("Không tìm thấy người dùng");
        }
        // BR-AL-32: chỉ đổi cấp của NORMAL_USER và GUARD; ADMIN / FACILITY_MANAGER -> 403, không lưu, không audit.
        // Kiểm sau BR-AL-21 (tự đổi mình) và trước BR-AL-29 / BR-AL-30; đổi nhiều người -> người đó FAILED, người khác vẫn chạy.
        if (user.getRole() == Role.ADMIN || user.getRole() == Role.FACILITY_MANAGER) {
            throw new com.fa26se040.icss.exception.AccessControlException(
                    com.fa26se040.icss.exception.AccessControlErrorCode.ERR_AC_013, (Object) user.getUserCode());
        }
        // BR-AL-29: tài khoản đã vô hiệu hoá -> không đổi cấp (kể cả khi cấp mới trùng cấp cũ). Đổi nhiều người
        // (UserAccessLevelBulkService) gọi lại hàm này nên người đó FAILED kèm thông báo, người khác vẫn chạy.
        if (!Boolean.TRUE.equals(user.getIsActive())) {
            throw new com.fa26se040.icss.exception.AccessControlException(
                    com.fa26se040.icss.exception.AccessControlErrorCode.ERR_AC_009, (Object) user.getUserCode());
        }

        // BR-AL-06: Thao tác không làm thay đổi giá trị (new == old) -> không ghi log, trả về trạng thái hiện tại
        if (Objects.equals(user.getAccessLevel(), accessLevel)) {
            log.info("User {} accessLevel unchanged ({}), skipping audit log", id, accessLevel);
            return new UserSearchResponse(
                    user.getId(),
                    user.getUserCode(),
                    user.getFullName(),
                    user.getRole(),
                    user.getAccessLevel()
            );
        }

        // BR-AL-30: người tạo / thành viên của đơn PENDING -> 409, không lưu, không audit (cả nâng lẫn hạ; APPROVED không chặn).
        // Đổi nhiều người gọi lại hàm này nên người đó FAILED kèm thông báo, người khác vẫn chạy.
        List<String> pendingAreas = accessRequestRepository.findPendingAreaNamesForParticipant(id);
        if (pendingAreas != null && !pendingAreas.isEmpty()) {
            throw new com.fa26se040.icss.exception.AccessControlException(
                    com.fa26se040.icss.exception.AccessControlErrorCode.ERR_AC_011,
                    user.getUserCode(), user.getFullName(), pendingAreas.size(),
                    String.join(", ", new java.util.LinkedHashSet<>(pendingAreas)));
        }

        Integer oldLevel = user.getAccessLevel();
        user.setAccessLevel(accessLevel);
        user.setUpdatedAt(OffsetDateTime.now());
        User saved = userRepository.save(user);

        if (actor != null) {
            com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccessLevelAuditSnapshot oldSnapshot =
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccessLevelAuditSnapshot(oldLevel);
            com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccessLevelAuditSnapshot newSnapshot =
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccessLevelAuditSnapshot(saved.getAccessLevel());

            auditService.record(
                    com.fa26se040.icss.enums.AuditTargetType.USER_ACCESS_LEVEL,
                    com.fa26se040.icss.enums.AuditAction.UPDATE,
                    saved.getId().toString(),
                    (com.fa26se040.icss.entity.Area) null,
                    saved,
                    oldSnapshot,
                    newSnapshot,
                    reason,
                    actor
            );
        }

        return new UserSearchResponse(
                saved.getId(),
                saved.getUserCode(),
                saved.getFullName(),
                saved.getRole(),
                saved.getAccessLevel()
        );
    }
}
