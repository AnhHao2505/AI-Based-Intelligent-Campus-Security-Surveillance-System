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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** V169 (G4 P1): model AI (file pt / onnx) dùng trong AI Profile. P1 chỉ có model dựng sẵn yolo26n. */
@Entity
@Table(name = "ai_models")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AiModel {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "name", length = 100, nullable = false)
    private String name;

    /** pt | onnx */
    @Column(name = "format", length = 10, nullable = false)
    private String format;

    @Column(name = "sha256", length = 64)
    private String sha256;

    @Column(name = "file_object_key", length = 500)
    private String fileObjectKey;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "class_names", columnDefinition = "jsonb", nullable = false)
    private List<String> classNames;

    @Column(name = "imgsz", nullable = false)
    private Integer imgsz;

    @Column(name = "task", length = 30, nullable = false)
    private String task;

    @Column(name = "ultralytics_version", length = 30)
    private String ultralyticsVersion;

    /** BUILT_IN | UPLOADED | CONVERTING | VALIDATED | REJECTED | RETIRED */
    @Column(name = "status", length = 20, nullable = false)
    private String status;

    @Column(name = "reject_reason", columnDefinition = "TEXT")
    private String rejectReason;

    @Column(name = "uploaded_by")
    private UUID uploadedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
    }
}
