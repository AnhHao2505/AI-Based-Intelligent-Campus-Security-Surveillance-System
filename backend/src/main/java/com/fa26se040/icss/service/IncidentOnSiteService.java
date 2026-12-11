package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.exception.IncidentOnSiteException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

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
}
