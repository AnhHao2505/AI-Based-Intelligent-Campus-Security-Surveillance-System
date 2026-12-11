package com.fa26se040.icss.dto.camera;

import com.fa26se040.icss.enums.LivenessMode;
import jakarta.validation.constraints.NotNull;

/**
 * V178: ADMIN cập nhật cài đặt phát hiện của một camera (gửi đủ mọi trường).
 * tailgatingAlertEnabled (V180) được phép thiếu: giữ giá trị hiện tại, để client cũ không bị lỗi.
 */
public record CameraDetectionSettingsRequest(
        @NotNull Boolean dayEnabled,
        @NotNull Boolean nightEnabled,
        @NotNull Boolean unknownAlertEnabled,
        @NotNull Boolean unauthorizedAlertEnabled,
        @NotNull Boolean intrusionAlertEnabled,
        @NotNull Boolean suspiciousMotionEnabled,
        @NotNull LivenessMode livenessMode,
        Boolean tailgatingAlertEnabled
) {
}
