package com.fa26se040.icss.dto.camera;

import com.fa26se040.icss.enums.LivenessMode;
import jakarta.validation.constraints.NotNull;

/**
 * V178: ADMIN cập nhật cài đặt phát hiện của một camera (gửi đủ mọi trường).
 * tailgatingAlertEnabled (V180), animalAlertEnabled (V185) được phép thiếu: giữ giá trị hiện
 * tại, để client cũ không bị lỗi. aiEnabled (V186) cũng vậy.
 */
public record CameraDetectionSettingsRequest(
        @NotNull Boolean dayEnabled,
        @NotNull Boolean nightEnabled,
        @NotNull Boolean unknownAlertEnabled,
        @NotNull Boolean unauthorizedAlertEnabled,
        @NotNull Boolean intrusionAlertEnabled,
        @NotNull Boolean suspiciousMotionEnabled,
        @NotNull LivenessMode livenessMode,
        Boolean tailgatingAlertEnabled,
        Boolean animalAlertEnabled,
        Boolean aiEnabled
) {
    /** Client trước V185 (không có công tắc động vật). */
    public CameraDetectionSettingsRequest(Boolean dayEnabled, Boolean nightEnabled, Boolean unknownAlertEnabled,
                                          Boolean unauthorizedAlertEnabled, Boolean intrusionAlertEnabled,
                                          Boolean suspiciousMotionEnabled, LivenessMode livenessMode,
                                          Boolean tailgatingAlertEnabled) {
        this(dayEnabled, nightEnabled, unknownAlertEnabled, unauthorizedAlertEnabled, intrusionAlertEnabled,
                suspiciousMotionEnabled, livenessMode, tailgatingAlertEnabled, null, null);
    }

    /** Client V185 (chưa có công tắc "Chạy AI"). */
    public CameraDetectionSettingsRequest(Boolean dayEnabled, Boolean nightEnabled, Boolean unknownAlertEnabled,
                                          Boolean unauthorizedAlertEnabled, Boolean intrusionAlertEnabled,
                                          Boolean suspiciousMotionEnabled, LivenessMode livenessMode,
                                          Boolean tailgatingAlertEnabled, Boolean animalAlertEnabled) {
        this(dayEnabled, nightEnabled, unknownAlertEnabled, unauthorizedAlertEnabled, intrusionAlertEnabled,
                suspiciousMotionEnabled, livenessMode, tailgatingAlertEnabled, animalAlertEnabled, null);
    }

}
