package com.fa26se040.icss.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
 * V172 (G4 P1): AI Profile / model mà edge báo đang chạy cho một camera (từ heartbeat campus/edge/status/{edge_id}).
 * runningProfileVersion null = edge chưa báo (edge cũ) / không rõ.
 */
@Entity
@Table(name = "camera_ai_runtime_status")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CameraAiRuntimeStatus {

    @Id
    @Column(name = "camera_id", nullable = false)
    private UUID cameraId;

    @Column(name = "edge_id", length = 100)
    private String edgeId;

    @Column(name = "running_profile_version")
    private Integer runningProfileVersion;

    @Column(name = "running_model_name", length = 100)
    private String runningModelName;

    @Column(name = "running_model_sha256", length = 64)
    private String runningModelSha256;

    @Column(name = "apply_error", columnDefinition = "TEXT")
    private String applyError;

    @Column(name = "reported_at", nullable = false)
    private OffsetDateTime reportedAt;

    /** Version đã báo ADMIN là áp dụng thất bại trên camera này (job không báo lặp cho cùng version). */
    @Column(name = "failure_notified_for_version")
    private Integer failureNotifiedForVersion;
}
