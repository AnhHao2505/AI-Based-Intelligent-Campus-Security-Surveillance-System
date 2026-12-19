package com.fa26se040.icss.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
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

/**
 * V169 (G4 P1): model AI (file pt / onnx) dùng trong AI Profile. P1 chỉ có model dựng sẵn yolo26n.
 * V182 (G4 P2+P3): ADMIN chỉ tải .onnx lên; .pt là dữ liệu cũ; trạng thái theo {@link com.fa26se040.icss.enums.AiModelStatus}. imgsz / task
 * NULL cho tới khi edge kiểm tra xong. rpc_*: lệnh RPC đang chờ edge trả lời (NULL = không chờ). last_check_*: kết quả lần
 * chuyển đổi / kiểm tra gần nhất (kiểm lại model version ACTIVE đang dùng chỉ ghi các cột này, không đổi status).
 */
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

    @Column(name = "imgsz")
    private Integer imgsz;

    @Column(name = "task", length = 30)
    private String task;

    @Column(name = "ultralytics_version", length = 30)
    private String ultralyticsVersion;

    /** BUILT_IN | UPLOADED | CONVERTING | CONVERTED | VALIDATING | VALIDATED | REJECTED | RETIRED (AiModelStatus) */
    @Column(name = "status", length = 20, nullable = false)
    private String status;

    @Column(name = "reject_reason", columnDefinition = "TEXT")
    private String rejectReason;

    @Column(name = "uploaded_by")
    private UUID uploadedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    /** V182: ghi chú của ADMIN lúc tải lên. */
    @Column(name = "note", length = 500)
    private String note;

    /** V182: edge đã kiểm tra model (kết quả VALIDATED / REJECTED gần nhất). */
    @Column(name = "validated_by_edge_id", length = 100)
    private String validatedByEdgeId;

    /** V182: thời gian chạy 1 khung (ms) edge đo lúc kiểm tra. */
    @Column(name = "infer_ms")
    private Double inferMs;

    /** V182: bản .onnx này chuyển từ model .pt nào (NULL nếu tải .onnx trực tiếp). */
    @Column(name = "source_model_id")
    private UUID sourceModelId;

    @Column(name = "updated_at")
    private OffsetDateTime updatedAt;

    /** V182: correlationId của lệnh RPC convert / validate đang chờ; reply khác id này bị bỏ qua. */
    @Column(name = "rpc_correlation_id", length = 64)
    private String rpcCorrelationId;

    @Column(name = "rpc_edge_id", length = 100)
    private String rpcEdgeId;

    @Column(name = "rpc_sent_at")
    private OffsetDateTime rpcSentAt;

    /** V182: PASSED | FAILED - kết quả lần chuyển đổi / kiểm tra gần nhất (NULL = chưa kiểm lần nào). */
    @Column(name = "last_check_status", length = 20)
    private String lastCheckStatus;

    @Column(name = "last_check_message", columnDefinition = "TEXT")
    private String lastCheckMessage;

    @Column(name = "last_check_edge_id", length = 100)
    private String lastCheckEdgeId;

    @Column(name = "last_check_at")
    private OffsetDateTime lastCheckAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
        if (updatedAt == null) {
            updatedAt = createdAt;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = OffsetDateTime.now();
    }
}
