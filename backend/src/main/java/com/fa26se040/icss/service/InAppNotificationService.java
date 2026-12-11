package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.notification.NotificationResponse;
import com.fa26se040.icss.entity.AccessRequest;
import com.fa26se040.icss.entity.Notification;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.RequestStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.AccessRequestRepository;
import com.fa26se040.icss.repository.NotificationRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fa26se040.icss.enums.ConfigKey;

@Slf4j
@Service
@RequiredArgsConstructor
public class InAppNotificationService {

    public static final String REF_TYPE_ACCESS_REQUEST = "ACCESS_REQUEST";
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter START_AT_FORMATTER = DateTimeFormatter.ofPattern("HH:mm dd/MM");

    private final NotificationRepository notificationRepository;
    private final UserRepository userRepository;
    private final AccessRequestRepository accessRequestRepository;
    private final SystemConfigService systemConfigService;

    /**
     * BR-NT-26: thông báo chỉ gửi cho role xử lý được. ADMIN không duyệt đơn truy cập, không duyệt / làm host lượt khách
     * -> bỏ ADMIN khỏi người nhận của thông báo ACCESS_REQUEST và GUEST_VISIT; GUEST_PHOTO_REQUIRED (ADMIN gắn ảnh khách) vẫn gửi.
     */
    static boolean adminExcluded(User recipient, NotificationType type, String referenceType) {
        if (recipient == null || recipient.getRole() != Role.ADMIN) {
            return false;
        }
        if (REF_TYPE_ACCESS_REQUEST.equals(referenceType)) {
            return true;
        }
        return "GUEST_VISIT".equals(referenceType) && type != NotificationType.GUEST_PHOTO_REQUIRED;
    }

    public static String formatTimeRange(OffsetDateTime startTime, OffsetDateTime endTime) {
        if (startTime == null || endTime == null) {
            return "";
        }
        String startDay = startTime.atZoneSameInstant(VN_ZONE).format(DATE_FORMATTER);
        String endDay = endTime.atZoneSameInstant(VN_ZONE).format(DATE_FORMATTER);
        String startClock = startTime.atZoneSameInstant(VN_ZONE).format(TIME_FORMATTER);
        String endClock = endTime.atZoneSameInstant(VN_ZONE).format(TIME_FORMATTER);

        if (startDay.equals(endDay)) {
            return startDay + ", " + startClock + "-" + endClock;
        } else {
            return startDay + " " + startClock + " - " + endDay + " " + endClock;
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Notification createForUser(User recipient, NotificationType type, String title, String message, UUID referenceId) {
        return createForUser(recipient, type, title, message, referenceId, REF_TYPE_ACCESS_REQUEST);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Notification createForUser(User recipient, NotificationType type, String title, String message, UUID referenceId, String referenceType) {
        if (recipient == null) {
            log.warn("Cannot create notification {}: recipient is null", type);
            return null;
        }
        if (adminExcluded(recipient, type, referenceType)) {
            log.info("Skip notification {} ({}) for ADMIN {} (BR-NT-26)", type, referenceType, recipient.getId());
            return null;
        }

        Notification notification = Notification.builder()
                .recipient(recipient)
                .type(type)
                .title(title)
                .message(message)
                .referenceId(referenceId)
                .referenceType(referenceType)
                .isRead(false)
                .createdAt(OffsetDateTime.now())
                .build();

        Notification saved = notificationRepository.save(notification);
        log.info("In-app notification created for user {} with type: {}", recipient.getEmail(), type);
        return saved;
    }

    /** Use the caller's transaction when a notification must commit with its domain state. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Notification> createForUsersInTransaction(List<User> recipients, NotificationType type, String title,
                                                          String message, UUID referenceId, String referenceType) {
        return createForUsers(recipients, type, title, message, referenceId, referenceType);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Notification> createForUsers(List<User> recipients, NotificationType type, String title, String message, UUID referenceId) {
        return createForUsers(recipients, type, title, message, referenceId, REF_TYPE_ACCESS_REQUEST);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Notification> createForUsers(List<User> recipients, NotificationType type, String title, String message, UUID referenceId, String referenceType) {
        if (recipients == null || recipients.isEmpty()) {
            log.debug("createForUsers called with empty recipients for type {}", type);
            return List.of();
        }

        // Deduplicate recipients by user ID and filter out ADMIN if excluded (BR-NT-26)
        Map<UUID, User> uniqueRecipients = new LinkedHashMap<>();
        for (User user : recipients) {
            if (user != null && user.getId() != null && !adminExcluded(user, type, referenceType)) {
                uniqueRecipients.putIfAbsent(user.getId(), user);
            }
        }

        if (uniqueRecipients.isEmpty()) {
            return List.of();
        }

        OffsetDateTime now = OffsetDateTime.now();
        List<Notification> notifications = new ArrayList<>();
        for (User user : uniqueRecipients.values()) {
            notifications.add(Notification.builder()
                    .recipient(user)
                    .type(type)
                    .title(title)
                    .message(message)
                    .referenceId(referenceId)
                    .referenceType(referenceType)
                    .isRead(false)
                    .createdAt(now)
                    .build());
        }

        List<Notification> savedList = notificationRepository.saveAll(notifications);
        log.info("Batch saved {} in-app notifications with type: {}", savedList.size(), type);
        return savedList;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Notification> upsertUnreadByReferenceAndType(
            List<User> recipients,
            NotificationType type,
            String title,
            String message,
            UUID referenceId,
            String referenceType) {
        if (recipients == null || recipients.isEmpty()) {
            return List.of();
        }
        Map<UUID, User> uniqueRecipients = new LinkedHashMap<>();
        for (User user : recipients) {
            if (user != null && user.getId() != null && !adminExcluded(user, type, referenceType)) {
                uniqueRecipients.putIfAbsent(user.getId(), user);
            }
        }
        if (uniqueRecipients.isEmpty()) {
            return List.of();
        }
        OffsetDateTime now = OffsetDateTime.now();
        List<Notification> toSave = new ArrayList<>();
        for (User user : uniqueRecipients.values()) {
            Notification existing = referenceId != null
                    ? notificationRepository
                            .findFirstByRecipientIdAndReferenceIdAndTypeAndIsReadFalseOrderByCreatedAtDesc(
                                    user.getId(), referenceId, type)
                            .orElse(null)
                    : null;
            if (existing != null) {
                existing.setTitle(title);
                existing.setMessage(message);
                existing.setCreatedAt(now);
                toSave.add(existing);
            } else {
                toSave.add(Notification.builder()
                        .recipient(user)
                        .type(type)
                        .title(title)
                        .message(message)
                        .referenceId(referenceId)
                        .referenceType(referenceType)
                        .isRead(false)
                        .createdAt(now)
                        .build());
            }
        }
        return notificationRepository.saveAll(toSave);
    }

    @Transactional(readOnly = true)
    public Page<NotificationResponse> getMyNotifications(String email, Pageable pageable) {
        return getMyNotifications(email, null, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<NotificationResponse> getMyNotifications(String email, Boolean isRead, String category, Pageable pageable) {
        User user = getUser(email);
        List<NotificationType> types = resolveCategoryTypes(category);
        boolean filterByTypes = types != null && !types.isEmpty();
        if (!filterByTypes && isRead == null) {
            return notificationRepository.findByRecipientIdOrderByCreatedAtDesc(user.getId(), pageable)
                    .map(this::mapToResponse);
        }
        List<NotificationType> safeTypes = filterByTypes ? types : List.of(NotificationType.CAMERA_OFFLINE);
        return notificationRepository.findFilteredNotifications(user.getId(), isRead, filterByTypes, safeTypes, pageable)
                .map(this::mapToResponse);
    }

    private static List<NotificationType> resolveCategoryTypes(String category) {
        if (category == null || category.isBlank() || "ALL".equalsIgnoreCase(category.trim())) {
            return List.of();
        }
        return switch (category.trim().toUpperCase()) {
            case "CAMERA" -> List.of(NotificationType.CAMERA_OFFLINE);
            case "INCIDENT" -> List.of(
                    NotificationType.INCIDENT_ESCALATED,
                    NotificationType.INCIDENT_ESCALATION_NO_FM
            );
            case "ACCESS" -> List.of(
                    NotificationType.REQUEST_APPROVED,
                    NotificationType.REQUEST_REJECTED,
                    NotificationType.EXPIRING_SOON,
                    NotificationType.ACCESS_DENIED,
                    NotificationType.ADDED_TO_GROUP,
                    NotificationType.NEW_REQUEST_PENDING,
                    NotificationType.REQUEST_CANCELLED,
                    NotificationType.PENDING_OVERDUE,
                    NotificationType.REQUEST_SYSTEM_CANCELLED,
                    NotificationType.REQUEST_FINISHED,
                    NotificationType.ACCESS_PERMISSION_REVOKED,
                    NotificationType.GUEST_VISIT_PENDING,
                    NotificationType.GUEST_VISIT_APPROVED,
                    NotificationType.GUEST_VISIT_REJECTED,
                    NotificationType.GUEST_VISIT_REVOKED,
                    NotificationType.GUEST_VISIT_EXPIRED,
                    NotificationType.GUEST_PHOTO_REQUIRED,
                    NotificationType.GUEST_VISIT_CANCELLED_BY_SYSTEM
            );
            case "SYSTEM" -> List.of(
                    NotificationType.EVENT_MODE_LIMIT_CHANGED,
                    NotificationType.EVENT_MODE_CHANGED,
                    NotificationType.EVENT_MODE_EXPIRING,
                    NotificationType.EVENT_MODE_SCHEDULED,
                    NotificationType.EVENT_MODE_SCHEDULE_STARTING,
                    NotificationType.EVENT_MODE_SCHEDULE_FAILED,
                    NotificationType.AREA_TYPE_CHANGED,
                    NotificationType.ACCOUNT_LOCKED,
                    NotificationType.SHIFT_PRESENCE_CONFIRMED,
                    NotificationType.AI_PROFILE_ACTIVATED,
                    NotificationType.AI_PROFILE_APPLY_FAILED
            );
            default -> List.of();
        };
    }

    @Transactional(readOnly = true)
    public long getUnreadCount(String email) {
        User user = getUser(email);
        return notificationRepository.countByRecipientIdAndIsReadFalse(user.getId());
    }

    @Transactional
    public NotificationResponse markAsRead(UUID id, String email) {
        User user = getUser(email);
        Notification notification = notificationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thông báo với mã: " + id));

        if (!notification.getRecipient().getId().equals(user.getId())) {
            throw new AccessDeniedException("Bạn không có quyền truy cập thông báo này");
        }

        if (!Boolean.TRUE.equals(notification.getIsRead())) {
            notification.setIsRead(true);
            notification.setReadAt(OffsetDateTime.now());
            notification = notificationRepository.save(notification);
        }

        return mapToResponse(notification);
    }

    @Transactional
    public int markAllAsRead(String email) {
        User user = getUser(email);
        return notificationRepository.markAllAsRead(user.getId(), OffsetDateTime.now());
    }

    @Transactional(readOnly = true)
    public boolean existsByReferenceIdAndType(UUID referenceId, NotificationType type) {
        if (referenceId == null || type == null) {
            return false;
        }
        return notificationRepository.existsByReferenceIdAndType(referenceId, type);
    }

    /** Chống gửi trùng theo lượt: đã có thông báo loại này cho đối tượng, tạo từ {@code since} trở đi. since null = mọi lúc. */
    public boolean existsByReferenceIdAndTypeSince(UUID referenceId, NotificationType type, OffsetDateTime since) {
        if (since == null) {
            return existsByReferenceIdAndType(referenceId, type);
        }
        if (referenceId == null || type == null) {
            return false;
        }
        return notificationRepository.existsByReferenceIdAndTypeAndCreatedAtGreaterThanEqual(referenceId, type, since);
    }

    /**
     * Nhắc "sắp đến giờ truy cập" (type EXPIRING_SOON, nghĩa thực là "sắp BẮT ĐẦU"): đơn APPROVED có
     * {@code now < startTime ≤ now + L}, L = NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES. Người tạo đơn + mọi thành viên nhận
     * đúng 1 thông báo trong (startTime − L, startTime), không bao giờ sau giờ bắt đầu; chống trùng bằng
     * existsByReferenceIdAndType nên quét lại nhiều lần vẫn 1.
     * Không còn cửa sổ ±5 phút: chu kỳ quét (NOTIFICATION_STARTING_SOON_SCAN_MINUTES) luôn &lt; L nên mọi đơn đều rơi vào
     * ít nhất một lần quét trước giờ bắt đầu. Lịch chạy: {@link com.fa26se040.icss.scheduler.NotificationScanScheduler}.
     */
    @Transactional
    public void scanAndNotifyExpiringSoonRequests(OffsetDateTime now) {
        int leadMinutes = systemConfigService.getInt(ConfigKey.NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES);

        List<AccessRequest> startingRequests = accessRequestRepository.findRequestsStartingAfterAndUpTo(
                RequestStatus.APPROVED,
                now,
                now.plusMinutes(leadMinutes)
        );

        if (startingRequests.isEmpty()) {
            return;
        }

        for (AccessRequest req : startingRequests) {
            try {
                if (existsByReferenceIdAndType(req.getId(), NotificationType.EXPIRING_SOON)) {
                    continue;
                }

                List<User> recipients = new ArrayList<>();
                if (req.getRequester() != null) {
                    recipients.add(req.getRequester());
                }
                if (req.getMembers() != null) {
                    for (var member : req.getMembers()) {
                        if (member.getUser() != null) {
                            recipients.add(member.getUser());
                        }
                    }
                }

                String areaName = req.getArea() != null ? req.getArea().getName() : "khu vực";
                String timeRange = formatTimeRange(req.getStartTime(), req.getEndTime());
                String title = "Sắp đến giờ truy cập khu vực";
                String startAt = req.getStartTime().atZoneSameInstant(VN_ZONE).format(START_AT_FORMATTER);
                String message = "Yêu cầu vào " + areaName + " (" + timeRange + ") bắt đầu lúc " + startAt + ". Vui lòng chuẩn bị.";

                createForUsers(recipients, NotificationType.EXPIRING_SOON, title, message, req.getId(), REF_TYPE_ACCESS_REQUEST);
            } catch (Exception e) {
                log.error("Failed to process EXPIRING_SOON notification for request {}", req.getId(), e);
            }
        }
    }

    /**
     * Quét các yêu cầu PENDING tồn đọng quá NOTIFICATION_PENDING_OVERDUE_HOURS giờ để gửi PENDING_OVERDUE cho Facility Manager.
     * Chu kỳ: NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES, lịch chạy ở {@link com.fa26se040.icss.scheduler.NotificationScanScheduler}.
     */
    @Transactional
    public void scanAndNotifyPendingOverdueRequests(OffsetDateTime now) {
        int overdueHours = systemConfigService.getInt(ConfigKey.NOTIFICATION_PENDING_OVERDUE_HOURS);
        OffsetDateTime threshold = now.minusHours(overdueHours);

        List<AccessRequest> overdueRequests = accessRequestRepository.findPendingRequestsCreatedBefore(
                RequestStatus.PENDING,
                threshold
        );

        if (overdueRequests.isEmpty()) {
            return;
        }

        List<User> fms = userRepository.findActiveUsersByRole(Role.FACILITY_MANAGER);
        if (fms.isEmpty()) {
            log.warn("No active Facility Managers found to send PENDING_OVERDUE notifications");
            return;
        }

        for (AccessRequest req : overdueRequests) {
            try {
                if (existsByReferenceIdAndType(req.getId(), NotificationType.PENDING_OVERDUE)) {
                    continue;
                }

                String areaName = req.getArea() != null ? req.getArea().getName() : "khu vực";
                String requesterName = req.getRequester() != null ? req.getRequester().getFullName() : "Người dùng";
                String timeRange = formatTimeRange(req.getStartTime(), req.getEndTime());
                String title = "Yêu cầu tồn đọng quá " + overdueHours + " giờ";
                String message = "Yêu cầu truy cập khu vực " + areaName + " của " + requesterName + " (" + timeRange + ") chưa được xử lý quá " + overdueHours + " giờ.";

                createForUsers(fms, NotificationType.PENDING_OVERDUE, title, message, req.getId(), REF_TYPE_ACCESS_REQUEST);
            } catch (Exception e) {
                log.error("Failed to process PENDING_OVERDUE notification for request {}", req.getId(), e);
            }
        }
    }

    private User getUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new UnauthorizedException("Không tìm thấy thông tin người dùng"));
    }

    private NotificationResponse mapToResponse(Notification n) {
        return new NotificationResponse(
                n.getId(),
                n.getType(),
                n.getTitle(),
                n.getMessage(),
                n.getReferenceId(),
                n.getReferenceType(),
                Boolean.TRUE.equals(n.getIsRead()),
                n.getCreatedAt()
        );
    }
}
