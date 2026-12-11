package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.enums.SuspicionTrigger;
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
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * V180: một nghi ngờ do AI gửi lên (hiện chỉ có "người nấp sau người có quyền"). Không phải sự cố: bảo vệ xem rồi
 * quyết định nâng thành sự cố hoặc bỏ qua; quá {@code expiresAt} thì tự hết hạn.
 */
@Entity
@Table(name = "surveillance_suspicions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SurveillanceSuspicion {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    /** event_id của tin AI đầu tiên tạo bản ghi; các tin gộp vào sau nằm trong evidence.events. */
    @Column(name = "event_id", nullable = false, updatable = false, length = 64)
    private String eventId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "camera_id", nullable = false, updatable = false)
    private Camera camera;

    @Column(name = "suspicion_type", nullable = false, updatable = false, length = 40)
    private String suspicionType;

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger", nullable = false, updatable = false, length = 30)
    private SuspicionTrigger trigger;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private SuspicionStatus status;

    /** {"events": [ {event_id, trigger, track_ids, ...}, ... ]} */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence", columnDefinition = "jsonb")
    private Map<String, Object> evidence;

    @Column(name = "snapshot_path", length = 500)
    private String snapshotPath;

    @Column(name = "crop_path", length = 500)
    private String cropPath;

    @Column(name = "detected_at", nullable = false, updatable = false)
    private OffsetDateTime detectedAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private OffsetDateTime expiresAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "handled_by")
    private User handledBy;

    @Column(name = "handled_at")
    private OffsetDateTime handledAt;

    @Column(name = "dismiss_reason", length = 500)
    private String dismissReason;

    /** Sự cố tạo ra khi nâng cấp. Giữ dạng id: module này không đọc / sửa bảng sự cố. */
    @Column(name = "incident_id")
    private UUID incidentId;
}
