package com.fa26se040.icss.dto.camera;

import com.fa26se040.icss.enums.LivenessMode;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * V178: cài đặt phát hiện của một camera.
 * saved = false: camera chưa có dòng cài đặt, giá trị là mặc định suy từ loại camera / cấp khu vực.
 * dayStart / dayEnd: khung "ban ngày" theo Cấu hình hệ thống (ngoài khung AI_AFTER_HOUR_START..END), chỉ để hiển thị.
 */
public record CameraDetectionSettingsResponse(
        UUID cameraId,
        String cameraCode,
        boolean aiEnabled,
        boolean dayEnabled,
        boolean nightEnabled,
        boolean unknownAlertEnabled,
        boolean unauthorizedAlertEnabled,
        boolean intrusionAlertEnabled,
        boolean suspiciousMotionEnabled,
        boolean tailgatingAlertEnabled,
        boolean animalAlertEnabled,
        boolean disguisedAlertEnabled,
        LivenessMode livenessMode,
        boolean saved,
        String nightStart,
        String nightEnd,
        String updatedByName,
        OffsetDateTime updatedAt
) {
}
