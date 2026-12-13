package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.LivenessMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * V178: cài đặt phát hiện của một camera (AI làm gì, lúc nào). Camera chưa có dòng thì dùng mặc định suy từ loại
 * camera / cấp khu vực (CameraDetectionSettingsService.defaultsFor).
 */
@Entity
@Table(name = "camera_detection_settings")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CameraDetectionSettings {

    @Id
    @Column(name = "camera_id", nullable = false)
    private UUID cameraId;

    /** V186: công tắc tổng. Tắt -> AI nghỉ ở mọi khung giờ (luồng xem / ghi hình vẫn chạy). */
    @Column(name = "ai_enabled", nullable = false)
    private boolean aiEnabled;

    /** Chạy AI trong giờ hành chính (ngoài khung AI_AFTER_HOUR_START..END). */
    @Column(name = "day_enabled", nullable = false)
    private boolean dayEnabled;

    /** Chạy AI trong khung ngoài giờ (AI_AFTER_HOUR_START..END). */
    @Column(name = "night_enabled", nullable = false)
    private boolean nightEnabled;

    @Column(name = "unknown_alert_enabled", nullable = false)
    private boolean unknownAlertEnabled;

    @Column(name = "unauthorized_alert_enabled", nullable = false)
    private boolean unauthorizedAlertEnabled;

    @Column(name = "intrusion_alert_enabled", nullable = false)
    private boolean intrusionAlertEnabled;

    @Column(name = "suspicious_motion_enabled", nullable = false)
    private boolean suspiciousMotionEnabled;

    /** V180: nghi ngờ người nấp sau người có quyền. Mặc định tắt. */
    @Column(name = "tailgating_alert_enabled", nullable = false)
    private boolean tailgatingAlertEnabled;

    /** V185: cảnh báo động vật xâm nhập (ANIMAL_INTRUSION). Mặc định bật. */
    @Column(name = "animal_alert_enabled", nullable = false)
    private boolean animalAlertEnabled;

    /** V185: cảnh báo người hoá trang / che mặt (DISGUISED_PERSON). Mặc định bật. */
    @Column(name = "disguised_alert_enabled", nullable = false)
    private boolean disguisedAlertEnabled;

    @Enumerated(EnumType.STRING)
    @Column(name = "liveness_mode", nullable = false, length = 10)
    private LivenessMode livenessMode;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;
}
