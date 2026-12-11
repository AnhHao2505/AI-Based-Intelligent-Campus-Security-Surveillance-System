package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.OnSiteMethod;
import com.fa26se040.icss.exception.IncidentOnSiteException;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * G2: xác minh tại chỗ cho sự cố vật thể chuyển động bất thường (SUSPICIOUS_MOVING_OBJECT, gồm lớp vật thể đặt
 * "Cảnh báo" trong AI Profile). Sự cố người giữ nguyên luồng cũ. Không chặn theo cấp khu ở bước sinh cảnh báo (cài đặt
 * phát hiện theo camera quyết định); khu PUBLIC / CONFIDENTIAL xử lý từ xa, khu HIGHLY_CONFIDENTIAL bắt buộc bảo vệ đến
 * tận nơi trước khi kết luận.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IncidentOnSiteService {

    public static final String G2_EVENT_TYPE = "SUSPICIOUS_MOVING_OBJECT";
    static final String UPDATES_TOPIC = "/topic/incidents/updates";
    private static final DateTimeFormatter NOTE_TIME = DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final SecurityIncidentRepository incidentRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;

    /** Sự cố đi theo luồng G2. */
    public static boolean isG2(String eventType) {
        return G2_EVENT_TYPE.equals(eventType);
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
     * khu, chưa có on_site_at -> ghi on_site_at, on_site_method = CAMERA, thêm ghi chú, đẩy realtime sau commit.
     * Transaction riêng: lỗi ở đây không ảnh hưởng quyết định vào khu. Trả số sự cố vừa ghi nhận.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int recordCameraArrival(UUID guardId, UUID areaId, String cameraCode, OffsetDateTime at) {
        if (guardId == null || areaId == null) {
            return 0;
        }
        List<SecurityIncident> pending = incidentRepository.findOnSitePendingByGuardInArea(guardId, areaId, G2_EVENT_TYPE);
        if (pending.isEmpty()) {
            return 0;
        }
        User guard = userRepository.findById(guardId).orElse(null);
        if (guard == null) {
            return 0;
        }
        OffsetDateTime arrivedAt = at != null ? at : OffsetDateTime.now();
        String note = "[Đến nơi " + NOTE_TIME.format(arrivedAt) + "] Camera " + cameraCode + " nhận ra bảo vệ "
                + guard.getFullName() + " (" + guard.getUserCode() + ") tại khu vực sự cố.";
        int recorded = 0;
        for (SecurityIncident incident : pending) {
            if (incidentRepository.markOnSite(incident.getId(), guardId, arrivedAt, OnSiteMethod.CAMERA.name(),
                    null, null, note) == 1) {
                recorded++;
                pushOnSiteUpdate(incident, guard, arrivedAt, OnSiteMethod.CAMERA, null);
                log.info("[G2] Sự cố [{}]: camera [{}] ghi nhận bảo vệ [{}] đã đến nơi", incident.getId(), cameraCode,
                        guard.getUserCode());
            }
        }
        return recorded;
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
