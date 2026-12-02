package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.IncidentDeadLetterStatus;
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
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * V157: tin MQTT sự cố lỗi vĩnh viễn (payload hỏng, vi phạm ràng buộc không phải trùng event_id, camera không tồn tại,
 * lỗi không phân loại được). Consumer lưu bản ghi này rồi mới ack tin, để ADMIN xem lại thay vì mất hẳn.
 */
@Entity
@Table(name = "incident_dead_letters")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class IncidentDeadLetter {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "topic", length = 255)
    private String topic;

    /** Payload đã làm sạch và cắt (xem IncidentDeadLetterService). */
    @Column(name = "payload", nullable = false, length = 16384)
    private String payload;

    /** Kích thước payload gốc (byte UTF-8), trước khi làm sạch và cắt. */
    @Column(name = "payload_size_bytes", nullable = false)
    private Integer payloadSizeBytes;

    @Column(name = "payload_truncated", nullable = false)
    private boolean payloadTruncated;

    /** true nếu đã bỏ ảnh base64 / embedding khỏi payload. */
    @Column(name = "payload_redacted", nullable = false)
    private boolean payloadRedacted;

    @Column(name = "event_id", length = 100)
    private String eventId;

    @Column(name = "error_type", nullable = false, length = 100)
    private String errorType;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "received_at", nullable = false)
    private OffsetDateTime receivedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private IncidentDeadLetterStatus status;

    @Column(name = "reviewed_at")
    private OffsetDateTime reviewedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reviewed_by")
    private User reviewedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = OffsetDateTime.now();
        }
        if (this.status == null) {
            this.status = IncidentDeadLetterStatus.NEW;
        }
    }
}
