package com.fa26se040.icss.entity;

import com.fa26se040.icss.enums.Role;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "users")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "full_name", nullable = false, length = 100)
    private String fullName;

    @Column(name = "user_code", nullable = false, length = 50)
    private String userCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 50)
    private Role role;

    @Column(name = "email", nullable = false, length = 255)
    private String email;

    @Column(name = "password", length = 60)
    private String password;

    @Column(name = "is_active", nullable = false)
    @Builder.Default
    private Boolean isActive = true;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(name = "access_level", nullable = false)
    @Builder.Default
    private Integer accessLevel = 1;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "team_id")
    private GuardTeam team;

    @Column(name = "created_at")
    private OffsetDateTime createdAt;

    @Column(name = "updated_at")
    private OffsetDateTime updatedAt;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;

    @Column(name = "import_batch_id")
    private UUID importBatchId;

    /**
     * V114 (L3): khoá đăng nhập tới thời điểm này. Chỉ đọc qua JPA: ghi bằng UPDATE nguyên tử ở UserLoginLockRepository,
     * để save() của luồng khác (sửa hồ sơ, đổi mật khẩu) không ghi đè trạng thái khoá bằng giá trị cũ.
     */
    @Column(name = "login_locked_until", insertable = false, updatable = false)
    private OffsetDateTime loginLockedUntil;

    /**
     * V160: phiên bản phiên đăng nhập, gắn vào JWT (claim "tv"). Chỉ đọc qua JPA: tăng bằng UPDATE nguyên tử ở
     * UserTokenVersionRepository khi đổi / đặt lại mật khẩu. Null (entity vừa tạo, chưa đọc lại từ DB) coi như 0.
     */
    @Column(name = "token_version", insertable = false, updatable = false)
    private Integer tokenVersion;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
        if (isActive == null) {
            isActive = true;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = OffsetDateTime.now();
    }
}
