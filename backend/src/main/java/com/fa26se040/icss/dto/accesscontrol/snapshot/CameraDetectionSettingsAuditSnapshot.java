package com.fa26se040.icss.dto.accesscontrol.snapshot;

import com.fa26se040.icss.entity.CameraDetectionSettings;
import com.fa26se040.icss.enums.LivenessMode;

/** V178: ảnh chụp cài đặt phát hiện của camera cho nhật ký kiểm toán (CAMERA / UPDATE). */
public record CameraDetectionSettingsAuditSnapshot(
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
        LivenessMode livenessMode
) implements AuditSnapshot {

    public static CameraDetectionSettingsAuditSnapshot from(String cameraCode, CameraDetectionSettings s) {
        return new CameraDetectionSettingsAuditSnapshot(cameraCode, s.isAiEnabled(), s.isDayEnabled(), s.isNightEnabled(),
                s.isUnknownAlertEnabled(), s.isUnauthorizedAlertEnabled(), s.isIntrusionAlertEnabled(),
                s.isSuspiciousMotionEnabled(), s.isTailgatingAlertEnabled(), s.isAnimalAlertEnabled(),
                s.isDisguisedAlertEnabled(), s.getLivenessMode());
    }
}
