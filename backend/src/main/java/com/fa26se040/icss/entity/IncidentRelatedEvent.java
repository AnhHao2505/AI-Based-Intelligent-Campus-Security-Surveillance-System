package com.fa26se040.icss.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.UUID;

/** G2 (E3, V183): sự kiện camera gắn vào một sự cố đang xử lý thay vì tạo sự cố mới (vd. người lạ khi bảo vệ kiểm tra). */
@Entity
@Table(name = "incident_related_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class IncidentRelatedEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "incident_id", nullable = false)
    private UUID incidentId;

    @Column(name = "event_id", length = 100)
    private String eventId;

    @Column(name = "camera_id")
    private UUID cameraId;

    @Column(name = "occurred_at", nullable = false)
    private OffsetDateTime occurredAt;

    // Object key trong bucket bằng chứng, không phải link
    @Column(name = "snapshot_key", length = 512)
    private String snapshotKey;

    @Column(name = "event_type", nullable = false, length = 50)
    private String eventType;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
    }
}
