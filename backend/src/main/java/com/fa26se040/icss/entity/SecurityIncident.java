package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentDispatchStage;
import com.fa26se040.icss.enums.IncidentSeverity;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "security_incidents")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SecurityIncident {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "event_id", length = 100)
    private String eventId;

    @Column(name = "camera_code", nullable = false, length = 50)
    private String cameraCode;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "area_id", nullable = true)
    private Area area;

    @Column(name = "building", nullable = false, length = 50)
    private String building;

    @Column(name = "event_type", nullable = false, length = 50)
    private String eventType;

    @Column(name = "image_url", length = 512)
    private String imageUrl;

    @Column(name = "detected_at", nullable = false)
    private OffsetDateTime detectedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    @Builder.Default
    private IncidentStatus status = IncidentStatus.NEW;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "claimed_by")
    private User claimedBy;

    @Column(name = "claimed_at")
    private OffsetDateTime claimedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "resolved_by")
    private User resolvedBy;

    @Column(name = "resolved_at")
    private OffsetDateTime resolvedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", length = 20)
    private IncidentOutcome outcome;

    @Enumerated(EnumType.STRING)
    @Column(name = "resolution_category", length = 50)
    private IncidentResolutionCategory resolutionCategory;

    @Column(name = "resolution_notes", columnDefinition = "TEXT")
    private String resolutionNotes;

    @Column(name = "evidence_image_url", length = 512)
    private String evidenceImageUrl;

    // V90 (BR-SEV-01): gán lúc ingest theo luật severity; sự cố tạo trước V90 để NULL
    @Enumerated(EnumType.STRING)
    @Column(name = "severity", length = 10)
    private IncidentSeverity severity;

    // V93 (K6): STEP1 = đang mời một nhóm bảo vệ; BROADCAST = đã phát cho mọi bảo vệ đang trực (hành vi trước PR-2)
    @Enumerated(EnumType.STRING)
    @Column(name = "dispatch_stage", nullable = false, length = 12)
    @Builder.Default
    private IncidentDispatchStage dispatchStage = IncidentDispatchStage.BROADCAST;

    // V93: lúc phát cảnh báo toàn bộ; sự cố trước V93 để NULL
    @Column(name = "broadcast_at")
    private OffsetDateTime broadcastAt;

    // V93 (BR-DSP-02): mã người bị camera nhận diện, tách từ details lúc ingest; NULL = người lạ / không xác định
    @Column(name = "subject_user_code", length = 50)
    private String subjectUserCode;

    // V156: họ tên người bị nhận diện lúc ghi nhận / cập nhật danh tính sự cố, phục vụ tìm kiếm theo tên
    @Column(name = "subject_full_name", length = 150)
    private String subjectFullName;

    // V129: roi_session_id AI gửi kèm cảnh báo người lạ; IDENTITY_UPDATE gửi sau dùng mã này để tìm lại sự cố
    @Column(name = "ai_session_id", length = 64)
    private String aiSessionId;

    @Column(name = "repeat_count", nullable = false)
    @Builder.Default
    private Integer repeatCount = 1;

    @Column(name = "verification_status", length = 32)
    private String verificationStatus;

    // V172 (G4 P1): version AI Profile edge báo kèm cảnh báo; null với sự cố cũ / edge chưa gửi
    @Column(name = "ai_profile_version")
    private Integer aiProfileVersion;

    // G2: sự cố SUSPICIOUS_MOVING_OBJECT ở khu HIGHLY_CONFIDENTIAL phải ghi nhận đến nơi trước khi đóng
    @Column(name = "requires_on_site", nullable = false)
    @Builder.Default
    private boolean requiresOnSite = false;

    @Column(name = "on_site_at")
    private OffsetDateTime onSiteAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "on_site_by")
    private User onSiteBy;

    @Enumerated(EnumType.STRING)
    @Column(name = "on_site_method", length = 10)
    private OnSiteMethod onSiteMethod;

    @Enumerated(EnumType.STRING)
    @Column(name = "on_site_manual_reason", length = 20)
    private OnSiteManualReason onSiteManualReason;

    // Object key trong bucket bằng chứng, không phải link
    @Column(name = "on_site_manual_image_key", length = 512)
    private String onSiteManualImageKey;

    // NULL = chưa có kết quả đối chiếu
    @Enumerated(EnumType.STRING)
    @Column(name = "on_site_crosscheck", length = 20)
    private OnSiteCrosscheck onSiteCrosscheck;

    @Enumerated(EnumType.STRING)
    @Column(name = "false_alarm_reason", length = 20)
    private FalseAlarmReason falseAlarmReason;

    // V194: đóng mềm / gộp / nâng cấp tại chỗ thay cho xoá cứng V187 và lọc chuỗi
    @Column(name = "ai_superseded", nullable = false)
    @Builder.Default
    private boolean aiSuperseded = false;

    @Column(name = "merged_into_incident_id")
    private UUID mergedIntoIncidentId;

    @Column(name = "upgrade_event_id", length = 64)
    private String upgradeEventId;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Integer version = 0;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        OffsetDateTime now = OffsetDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
        if (this.detectedAt == null) {
            this.detectedAt = now;
        }
        if (this.status == null) {
            this.status = IncidentStatus.NEW;
        }
        if (this.version == null) {
            this.version = 0;
        }
        if (this.repeatCount == null || this.repeatCount < 1) {
            this.repeatCount = 1;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = OffsetDateTime.now();
    }
}
