package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.entity.IncidentEscalation;
import com.fa26se040.icss.entity.Notification;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.EscalationCloseReason;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.entity.IncidentDispatchPolicy;
import com.fa26se040.icss.service.InAppNotificationService;
import com.fa26se040.icss.service.IncidentDispatchService;
import com.fa26se040.icss.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.TriggerContext;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Job leo thang sự cố lên Quản lý cơ sở vật chất (BR-IE-04..10).
 *
 * <p>Chu kỳ đọc INCIDENT_ESCALATION_CHECK_SECONDS mỗi lần tính lần chạy kế (Trigger động, BR-IE-09) nên sửa cấu hình
 * có hiệu lực từ lần chạy sau, không cần restart. Cờ vận hành {@code icss.scheduler.incident-escalation-enabled}
 * chỉ bật / tắt job (profile test tắt, test gọi thẳng {@link #runOnce} / {@link #processEscalation}).</p>
 *
 * <p>Mỗi bản ghi xử lý trong transaction riêng; lỗi một sự cố không chặn sự cố khác.
 * Quyền báo FM giành bằng conditional UPDATE {@code WHERE closed_at IS NULL} (BR-IE-07), không pre-check rồi ghi.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IncidentEscalationJob implements SchedulingConfigurer {

    public static final String REF_TYPE_SECURITY_INCIDENT = "SECURITY_INCIDENT";
    public static final String FM_TOPIC = "/topic/escalations/facility-managers";

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");

    /** Kết quả xử lý một bản ghi (phục vụ test và log). */
    public enum Outcome {
        /** Không có bản ghi, hoặc đã đóng trước đó (kể cả do lần chạy khác vừa đóng). */
        SKIPPED,
        /** Còn NEW nhưng chưa tới hạn. */
        NOT_DUE,
        /** Sự cố rời NEW -> đóng, không báo FM (BR-IE-06). */
        CLOSED,
        /** Đã báo FM (BR-IE-04 / BR-IE-05). */
        ESCALATED,
        /** Tới hạn nhưng không có FM nào đang hoạt động: bản ghi giữ mở để lần sau thử lại, ADMIN được báo 1 lần (S5, V84). */
        WAITING_FOR_FM,
        /** Lỗi, transaction của bản ghi này rollback; lần chạy sau thử lại. */
        FAILED
    }

    private final IncidentEscalationRepository escalationRepository;
    private final UserRepository userRepository;
    private final SystemConfigService systemConfigService;
    private final InAppNotificationService inAppNotificationService;
    private final SimpMessagingTemplate messagingTemplate;
    private final PlatformTransactionManager transactionManager;

    @Value("${icss.scheduler.incident-escalation-enabled:true}")
    private boolean enabled;

    // V93 (BR-DSP-09): số phút leo thang theo mức sự cố. Inject qua field để không đổi constructor (test @InjectMocks để null)
    @Autowired(required = false)
    private IncidentDispatchService incidentDispatchService;

    @Autowired(required = false)
    private com.fa26se040.icss.repository.CameraRepository cameraRepository;

    @Value("${icss.technical.incident-escalation-check-seconds:30}")
    private int escalationCheckSeconds = TechnicalDefaults.INCIDENT_ESCALATION_CHECK_SECONDS;

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (!enabled) {
            log.info("[INCIDENT-ESCALATION] job tắt (icss.scheduler.incident-escalation-enabled=false)");
            return;
        }
        registrar.addTriggerTask(this::tick, this::nextExecution);
    }

    /** BR-IE-09: lần chạy kế = lần chạy trước kết thúc + INCIDENT_ESCALATION_CHECK_SECONDS (đọc lại mỗi lần). */
    Instant nextExecution(TriggerContext context) {
        Instant lastCompletion = context.lastCompletion();
        Instant base = lastCompletion != null ? lastCompletion : context.getClock().instant();
        return base.plusSeconds(checkIntervalSeconds());
    }

    int checkIntervalSeconds() {
        int seconds = escalationCheckSeconds;
        if (seconds <= 0) {
            int fallback = TechnicalDefaults.INCIDENT_ESCALATION_CHECK_SECONDS;
            log.warn("[INCIDENT-ESCALATION] icss.technical.incident-escalation-check-seconds={} không hợp lệ, dùng mặc định {}",
                    seconds, fallback);
            return fallback;
        }
        return seconds;
    }

    void tick() {
        try {
            runOnce(OffsetDateTime.now());
        } catch (Exception ex) {
            log.error("[INCIDENT-ESCALATION] lần chạy lỗi: {}", ex.getMessage(), ex);
        }
    }

    /** Một lần kiểm tra: mọi bản ghi còn mở. Trả về số sự cố đã báo FM. */
    public int runOnce(OffsetDateTime now) {
        int escalated = 0;
        for (UUID escalationId : escalationRepository.findOpenIds()) {
            if (processEscalation(escalationId, now) == Outcome.ESCALATED) {
                escalated++;
            }
        }
        return escalated;
    }

    /** Xử lý một bản ghi trong transaction riêng (REQUIRES_NEW). */
    public Outcome processEscalation(UUID escalationId, OffsetDateTime now) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            Outcome outcome = tx.execute(status -> doProcess(escalationId, now));
            return outcome != null ? outcome : Outcome.SKIPPED;
        } catch (Exception ex) {
            log.error("[INCIDENT-ESCALATION] bản ghi {} lỗi: {}", escalationId, ex.getMessage(), ex);
            return Outcome.FAILED;
        }
    }

    private Outcome doProcess(UUID escalationId, OffsetDateTime now) {
        IncidentEscalation escalation = escalationRepository.findByIdWithIncident(escalationId).orElse(null);
        if (escalation == null || escalation.getClosedAt() != null) {
            return Outcome.SKIPPED;
        }
        SecurityIncident incident = escalation.getIncident();

        // BR-IE-06: sự cố đã rời NEW -> đóng với lý do tương ứng, không báo FM
        if (incident.getStatus() != IncidentStatus.NEW) {
            EscalationCloseReason reason = closeReasonOf(incident.getStatus());
            int rows = escalationRepository.closeIfOpen(escalation.getId(), reason, now);
            if (rows == 1) {
                log.info("[INCIDENT-ESCALATION] incident={} rời NEW ({}) -> đóng {}", incident.getId(), incident.getStatus(), reason);
                return Outcome.CLOSED;
            }
            return Outcome.SKIPPED;
        }

        // BR-IE-04 / BR-IE-05 / BR-IE-08: hạn tính lại từ lúc tạo sự cố theo FM_MINUTES hiện tại; 0 bảo vệ -> tới hạn ngay
        int fmMinutes = escalationMinutesFor(incident);
        OffsetDateTime incidentCreatedAt = incident.getCreatedAt();
        boolean noGuardNotified = escalation.getGuardRecipientCount() == null || escalation.getGuardRecipientCount() == 0;
        boolean due = noGuardNotified || !now.isBefore(incidentCreatedAt.plusMinutes(fmMinutes));
        if (!due) {
            return Outcome.NOT_DUE;
        }

        // S5 (V84): không có FM active -> không đóng bản ghi (lần chạy sau thử lại), báo ADMIN một lần cho sự cố này
        List<User> fms = userRepository.findActiveUsersByRole(Role.FACILITY_MANAGER);
        if (fms.isEmpty()) {
            notifyAdminsNoFacilityManagerOnce(escalation, incident, now);
            return Outcome.WAITING_FOR_FM;
        }

        // BR-IE-07: kết quả conditional UPDATE là nguồn chân lý duy nhất
        int rows = escalationRepository.markEscalatedIfOpen(escalation.getId(), now);
        if (rows != 1) {
            log.info("[INCIDENT-ESCALATION] incident={} đã được lần chạy khác xử lý, bỏ qua", incident.getId());
            return Outcome.SKIPPED;
        }

        // [RÀNG BUỘC NOTIFICATION / SIDE-EFFECTS] chỉ gửi ở nhánh UPDATE trả về 1 dòng.
        // Lỗi tạo thông báo in-app -> ném ra, transaction rollback, bản ghi còn mở để lần chạy sau thử lại.
        long minutesElapsed = Duration.between(incidentCreatedAt, now).toMinutes();
        int fmRecipientCount = notifyFacilityManagers(fms, incident, incidentCreatedAt, minutesElapsed, noGuardNotified);
        escalationRepository.updateFmRecipientCount(escalation.getId(), fmRecipientCount);

        long escalationDelaySeconds = Duration.between(incidentCreatedAt, now).getSeconds();
        log.info("[INCIDENT-ESCALATION] incident={} báo {} FM, guardRecipientCount={}, escalationDelaySeconds={}",
                incident.getId(), fmRecipientCount, escalation.getGuardRecipientCount(), escalationDelaySeconds);
        return Outcome.ESCALATED;
    }

    /**
     * BR-IE-08 + V93 (BR-DSP-09): số phút chờ trước khi báo FM. Mặc định INCIDENT_ESCALATE_FM_MINUTES như trước V93.
     * Chỉ khi DISPATCH_ENABLED = true và sự cố có severity mới dùng escalate_fm_minutes của chính sách theo mức (giữ bất
     * biến "tắt dispatch thì hệ thống chạy giống hệt trước"). Thiếu chính sách / lỗi -> giá trị mặc định.
     */
    int escalationMinutesFor(SecurityIncident incident) {
        int fallback = systemConfigService.getInt(ConfigKey.INCIDENT_ESCALATE_FM_MINUTES);
        if (incidentDispatchService == null || incident.getSeverity() == null) {
            return fallback;
        }
        try {
            if (!incidentDispatchService.isEnabled()) {
                return fallback;
            }
            return incidentDispatchService.policyFor(incident.getSeverity())
                    .map(IncidentDispatchPolicy::getEscalateFmMinutes)
                    .filter(minutes -> minutes != null && minutes > 0)
                    .orElse(fallback);
        } catch (Exception e) {
            log.warn("[INCIDENT-ESCALATION] incident={}: không đọc được chính sách theo mức, dùng {} phút: {}",
                    incident.getId(), fallback, e.getMessage());
            return fallback;
        }
    }

    /**
     * BR-IE-10: chỉ FM đang hoạt động, chưa xoá (danh sách khác rỗng, đã lấy ở doProcess); ADMIN không nhận.
     * Trả về số FM nhận thông báo in-app.
     */
    private String resolveLocationName(SecurityIncident incident) {
        if (incident.getArea() != null && incident.getArea().getName() != null) {
            return incident.getArea().getName();
        }
        if (cameraRepository != null && incident.getCameraCode() != null) {
            return cameraRepository.findByCameraCode(incident.getCameraCode())
                    .map(c -> c.getName() != null && !c.getName().isBlank() ? c.getName() : incident.getCameraCode())
                    .orElse("khu vực");
        }
        return "khu vực";
    }

    private int notifyFacilityManagers(List<User> fms, SecurityIncident incident, OffsetDateTime incidentCreatedAt,
                                       long minutesElapsed, boolean noGuardNotified) {
        String areaName = resolveLocationName(incident);
        String building = incident.getBuilding();

        int fmRecipientCount;
        if (inAppNotificationService.existsByReferenceIdAndType(incident.getId(), NotificationType.INCIDENT_ESCALATED)) {
            // Chỉ xảy ra khi lần trước đã tạo thông báo nhưng transaction của bản ghi rollback
            log.warn("[INCIDENT-ESCALATION] incident={}: đã có thông báo INCIDENT_ESCALATED, không tạo lại", incident.getId());
            fmRecipientCount = fms.size();
        } else {
            String createdAtText = incidentCreatedAt.atZoneSameInstant(VN_ZONE).format(TIME_FORMATTER);
            String reason = noGuardNotified
                    ? "chưa có bảo vệ tiếp nhận vì không có bảo vệ nào đang trực khi sự cố xảy ra"
                    : "đã chờ " + minutesElapsed + " phút nhưng chưa có bảo vệ tiếp nhận";
            String title = "Sự cố an ninh chưa được tiếp nhận";
            String message = "Sự cố \"" + eventTypeLabel(incident.getEventType()) + "\" tại khu vực " + areaName + " (" + building + ") lúc "
                    + createdAtText + " " + reason + ". Vui lòng liên hệ trực tiếp bảo vệ qua bộ đàm hoặc điện thoại.";
            List<Notification> created = inAppNotificationService.createForUsers(
                    fms, NotificationType.INCIDENT_ESCALATED, title, message, incident.getId(), REF_TYPE_SECURITY_INCIDENT);
            fmRecipientCount = created.size();
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("incidentId", incident.getId());
        payload.put("areaName", areaName);
        payload.put("building", building);
        payload.put("eventType", incident.getEventType());
        payload.put("createdAt", incidentCreatedAt);
        payload.put("minutesElapsed", minutesElapsed);
        try {
            messagingTemplate.convertAndSend(FM_TOPIC, payload);
        } catch (Exception ex) {
            log.error("[INCIDENT-ESCALATION] incident={}: gửi real-time {} lỗi: {}", incident.getId(), FM_TOPIC, ex.getMessage(), ex);
        }
        return fmRecipientCount;
    }

    /**
     * S5 (V84): sự cố cần leo thang nhưng không có FM nào đang hoạt động. Mỗi sự cố chỉ báo mọi ADMIN đang hoạt động
     * một lần: lần chạy giành được conditional UPDATE trên admin_no_fm_notified_at mới gửi. Lỗi tạo thông báo -> ném ra,
     * transaction rollback cả mốc, lần sau thử lại.
     */
    private void notifyAdminsNoFacilityManagerOnce(IncidentEscalation escalation, SecurityIncident incident,
                                                   OffsetDateTime now) {
        if (escalationRepository.markAdminNoFmNotifiedIfNot(escalation.getId(), now) != 1) {
            log.debug("[INCIDENT-ESCALATION] incident={}: vẫn chưa có FM đang hoạt động, đã báo ADMIN trước đó", incident.getId());
            return;
        }
        log.warn("[INCIDENT-ESCALATION] incident={}: không có Quản lý cơ sở vật chất nào đang hoạt động, giữ bản ghi mở và báo ADMIN",
                incident.getId());
        List<User> admins = userRepository.findActiveUsersByRole(Role.ADMIN);
        if (admins.isEmpty()) {
            log.warn("[INCIDENT-ESCALATION] incident={}: cũng không có ADMIN nào đang hoạt động để báo", incident.getId());
            return;
        }
        String areaName = resolveLocationName(incident);
        String createdAtText = incident.getCreatedAt().atZoneSameInstant(VN_ZONE).format(TIME_FORMATTER);
        String title = "Không có Quản lý CSVC nhận leo thang sự cố";
        String message = "Không có Quản lý CSVC nào đang hoạt động để nhận leo thang sự cố \"" + eventTypeLabel(incident.getEventType())
                + "\" tại khu vực " + areaName + " (" + incident.getBuilding() + ") lúc " + createdAtText
                + ". Hệ thống sẽ báo Quản lý CSVC ngay khi có tài khoản Quản lý CSVC đang hoạt động.";
        inAppNotificationService.createForUsers(
                admins, NotificationType.INCIDENT_ESCALATION_NO_FM, title, message, incident.getId(), REF_TYPE_SECURITY_INCIDENT);
    }

    /**
     * Nhãn tiếng Việt của loại sự cố trong nội dung thông báo, lấy từ AccessResult (nguồn nhãn duy nhất phía backend).
     * ingestIncident chuẩn hoá về 5 nhãn (03/11) trước khi lưu; tên cũ của sự cố lưu trước V95 (INTRUSION, AFTER_HOURS_*,
     * UNAUTHORIZED_ACCESS, UNAUTHORIZED, ACCESS_OUT_OF_TIME, UNKNOWN) dùng nhãn của mã mới tương ứng. Loại khác giữ nguyên mã.
     */
    static String eventTypeLabel(String eventType) {
        if (eventType == null) {
            return "";
        }
        AccessResult label = eventType.startsWith("AFTER_HOURS")
                ? AccessResult.PERSON_INTRUSION
                : switch (eventType) {
                    case "AUTHORIZED_PERSON" -> AccessResult.AUTHORIZED_PERSON;
                    case "UNAUTHORIZED_PERSON", "UNAUTHORIZED_ACCESS", "UNAUTHORIZED", "ACCESS_OUT_OF_TIME" -> AccessResult.UNAUTHORIZED_PERSON;
                    case "UNKNOWN_PERSON", "UNKNOWN" -> AccessResult.UNKNOWN_PERSON;
                    case "PERSON_INTRUSION", "INTRUSION" -> AccessResult.PERSON_INTRUSION;
                    case "SUSPICIOUS_MOVING_OBJECT" -> AccessResult.SUSPICIOUS_MOVING_OBJECT;
                    case "ANIMAL_INTRUSION" -> AccessResult.ANIMAL_INTRUSION;
                    case "DISGUISED_PERSON" -> AccessResult.DISGUISED_PERSON;
                    case "FACE_SPOOF" -> AccessResult.FACE_SPOOF;
                    case "TAILGATING" -> AccessResult.TAILGATING;
                    default -> null;
                };
        return label != null ? label.getDescription() : eventType;
    }

    /**
     * G2: called while the on-site job holds the incident row. The deadline is measured by that job from the current
     * claim; FM (or ADMIN when no FM) is told once per claim round, so a release and a new claim can escalate again.
     */
    boolean escalateOverdueArrival(SecurityIncident incident, OffsetDateTime now) {
        UUID id = incident.getId();
        OffsetDateTime claimedAt = incident.getClaimedAt();
        List<User> fms = userRepository.findActiveUsersByRole(Role.FACILITY_MANAGER);
        if (fms.isEmpty()) {
            List<User> admins = userRepository.findActiveUsersByRole(Role.ADMIN);
            if (!admins.isEmpty() && escalationRepository.markOnSiteNoFmNotifiedOnce(id, claimedAt, now) == 1) {
                inAppNotificationService.createForUsersInTransaction(admins, NotificationType.INCIDENT_ESCALATION_NO_FM,
                        "Không có Quản lý CSVC nhận leo thang sự cố",
                        "Bảo vệ chưa đến nơi xử lý sự cố " + id + " tại " + resolveLocationName(incident)
                                + ". Hệ thống sẽ báo Quản lý CSVC khi có tài khoản đang hoạt động.",
                        id, REF_TYPE_SECURITY_INCIDENT);
            }
            return false;
        }
        if (escalationRepository.markOnSiteEscalatedOnce(id, claimedAt, now, fms.size()) != 1) {
            return false;
        }

        String areaName = resolveLocationName(incident);
        long elapsedMinutes = Duration.between(incident.getClaimedAt(), now).toMinutes();
        if (!inAppNotificationService.existsByReferenceIdAndTypeSince(id, NotificationType.INCIDENT_ESCALATED, claimedAt)) {
            inAppNotificationService.createForUsersInTransaction(fms, NotificationType.INCIDENT_ESCALATED,
                    "Bảo vệ chưa đến nơi xử lý sự cố",
                    "Bảo vệ chưa được ghi nhận đến nơi xử lý sự cố \"" + eventTypeLabel(incident.getEventType())
                            + "\" tại " + areaName + " (" + incident.getBuilding() + ") sau " + elapsedMinutes
                            + " phút kể từ khi tiếp nhận. Vui lòng liên hệ trực tiếp bảo vệ.",
                    id, REF_TYPE_SECURITY_INCIDENT);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("incidentId", id);
        payload.put("areaName", areaName);
        payload.put("building", incident.getBuilding());
        payload.put("eventType", incident.getEventType());
        payload.put("createdAt", incident.getCreatedAt());
        payload.put("claimedAt", incident.getClaimedAt());
        payload.put("minutesElapsed", elapsedMinutes);
        payload.put("reason", "ONSITE_ARRIVAL_OVERDUE");
        IncidentDispatchService.runAfterCommit(() -> {
            try {
                messagingTemplate.convertAndSend(FM_TOPIC, payload);
            } catch (Exception ex) {
                log.warn("[INCIDENT-ESCALATION] incident={}: không gửi được thông báo đến nơi quá hạn", id, ex);
            }
        });
        return true;
    }

    /** IncidentStatus -> close_reason: CLAIMED / RESOLVED_VERIFIED -> RESOLVED / RESOLVED_DISMISSED -> DISMISSED. */
    static EscalationCloseReason closeReasonOf(IncidentStatus status) {
        return switch (status) {
            case CLAIMED -> EscalationCloseReason.CLAIMED;
            case RESOLVED_VERIFIED -> EscalationCloseReason.RESOLVED;
            case RESOLVED_DISMISSED -> EscalationCloseReason.DISMISSED;
            case NEW -> throw new IllegalArgumentException("Sự cố còn NEW, không có lý do đóng");
        };
    }
}
