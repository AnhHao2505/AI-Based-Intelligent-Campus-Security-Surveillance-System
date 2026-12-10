package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.AiProfileVersionStatus;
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
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * V171 (G4 P1): một version AI Profile. Bảng chỉ được thêm (trigger DB chặn UPDATE trừ ACTIVE -> SUPERSEDED, chặn DELETE),
 * nên entity là {@link Immutable}: Hibernate không bao giờ sinh UPDATE. Chuyển ACTIVE -> SUPERSEDED đi bằng câu UPDATE
 * có điều kiện ở {@code AiProfileVersionRepository#supersedeActive}.
 */
@Entity
@Immutable
@Table(name = "ai_profile_versions")
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AiProfileVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "version_no", nullable = false, updatable = false)
    private Integer versionNo;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 20, nullable = false)
    private AiProfileVersionStatus status;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "model_id", nullable = false, updatable = false)
    private AiModel model;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "params", columnDefinition = "jsonb", nullable = false, updatable = false)
    private Map<String, Object> params;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "class_policies", columnDefinition = "jsonb", nullable = false, updatable = false)
    private List<Map<String, Object>> classPolicies;

    @Column(name = "change_reason", length = 500, nullable = false, updatable = false)
    private String changeReason;

    @Column(name = "based_on_version_no", updatable = false)
    private Integer basedOnVersionNo;

    @Column(name = "rollback_of_version_no", updatable = false)
    private Integer rollbackOfVersionNo;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by", updatable = false)
    private User createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "activated_at", updatable = false)
    private OffsetDateTime activatedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
    }
}
