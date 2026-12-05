package com.fa26se040.icss.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public interface UserRepository extends JpaRepository<User, UUID> {
    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND LOWER(u.email) = LOWER(:email)")
    Optional<User> findByEmail(@Param("email") String email);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NOT NULL AND LOWER(u.email) = LOWER(:email) ORDER BY u.deletedAt DESC")
    List<User> findDeletedByEmail(@Param("email") String email);

    /**
     * PR-AUDIT: MỘT truy vấn cho đăng nhập — tài khoản chưa xoá đứng trước, rồi tới bản đã xoá mới nhất. Dùng để ghi lý do
     * nội bộ DELETED mà không thêm truy vấn thứ hai cho e-mail không có tài khoản (giữ thời gian phản hồi như nhau, PR-AU).
     */
    @Query("SELECT u FROM User u WHERE LOWER(u.email) = LOWER(:email) "
            + "ORDER BY CASE WHEN u.deletedAt IS NULL THEN 0 ELSE 1 END, u.deletedAt DESC")
    List<User> findAllByEmailIncludingDeleted(@Param("email") String email);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND u.isActive = true AND LOWER(u.email) = LOWER(:email)")
    Optional<User> findByEmailAndIsActiveTrue(@Param("email") String email);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND UPPER(u.userCode) = UPPER(:userCode)")
    Optional<User> findByUserCode(@Param("userCode") String userCode);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND UPPER(u.userCode) = UPPER(:userCode)")
    Optional<User> findByUserCodeAndDeletedAtIsNull(@Param("userCode") String userCode);

    boolean existsByUserCode(String userCode);
    boolean existsByEmail(String email);

    boolean existsByUserCodeAndDeletedAtIsNull(String userCode);
    boolean existsByEmailAndDeletedAtIsNull(String email);

    @Query("SELECT UPPER(u.userCode) FROM User u WHERE u.deletedAt IS NULL AND UPPER(u.userCode) IN :userCodes")
    Set<String> findExistingUserCodes(@Param("userCodes") Collection<String> userCodes);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND (u.userCode IN :userCodes OR UPPER(u.userCode) IN :userCodes)")
    List<User> findAllByUserCodeIn(@Param("userCodes") Collection<String> userCodes);

    /**
     * Gợi ý mã thành viên: mã bắt đầu bằng tiền tố (không phân biệt hoa thường), đúng role, đang hoạt động, chưa xoá,
     * sắp theo mã. Spring Data tự escape các ký tự đặc biệt của LIKE trong tham số StartingWith.
     * Service vẫn lọc lại bằng AccessRequestService.isEligibleMember.
     */
    List<User> findTop50ByUserCodeStartingWithIgnoreCaseAndRoleAndIsActiveTrueAndDeletedAtIsNullOrderByUserCodeAsc(
            String userCodePrefix, Role role);

    @Query("SELECT LOWER(u.email) FROM User u WHERE u.deletedAt IS NULL AND LOWER(u.email) IN :emails")
    Set<String> findExistingEmails(@Param("emails") Collection<String> emails);

    @Query(
        value = """
            SELECT u FROM User u
            WHERE u.deletedAt IS NULL
              AND (CAST(:keyword AS string) IS NULL OR :keyword = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.email) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(u) FROM User u
            WHERE u.deletedAt IS NULL
              AND (CAST(:keyword AS string) IS NULL OR :keyword = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.email) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))
            """
    )
    Page<User> searchUsers(@Param("keyword") String keyword, Pageable pageable);

    @Query(
        value = """
            SELECT u FROM User u
            WHERE u.deletedAt IS NULL
              AND u.role IN :roles
              AND (:isActive IS NULL OR u.isActive = :isActive)
              AND (CAST(:keyword AS string) IS NULL OR :keyword = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.email) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(u) FROM User u
            WHERE u.deletedAt IS NULL
              AND u.role IN :roles
              AND (:isActive IS NULL OR u.isActive = :isActive)
              AND (CAST(:keyword AS string) IS NULL OR :keyword = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                   OR LOWER(u.email) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))
            """
    )
    Page<User> searchFilteredUsers(
        @Param("keyword") String keyword,
        @Param("roles") Collection<Role> roles,
        @Param("isActive") Boolean isActive,
        Pageable pageable
    );

    @Query("SELECT COUNT(u) FROM User u WHERE u.deletedAt IS NULL AND u.role = :role")
    long countByRoleAndDeletedAtIsNull(@Param("role") Role role);

    @Query("SELECT COUNT(u) FROM User u WHERE u.deletedAt IS NULL AND u.role IN :roles")
    long countByRolesAndDeletedAtIsNull(@Param("roles") Collection<Role> roles);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND u.isActive = true AND u.role = :role")
    java.util.List<User> findActiveUsersByRole(@Param("role") Role role);

    @Query("SELECT u FROM User u WHERE u.deletedAt IS NULL AND u.isActive = true AND u.role IN :roles")
    java.util.List<User> findActiveUsersByRoleIn(@Param("roles") Collection<Role> roles);

    @Query(
        value = """
            SELECT u FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(u) FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """
    )
    Page<User> searchActiveUsers(@Param("q") String q, Pageable pageable);

    /** BR-AL-28: lọc thêm theo cấp hiện tại cho màn Cấp truy cập (đổi cấp nhiều người). */
    @Query(
        value = """
            SELECT u FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND u.accessLevel = :accessLevel
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(u) FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND u.accessLevel = :accessLevel
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """
    )
    Page<User> searchActiveUsersByAccessLevel(@Param("q") String q, @Param("accessLevel") Integer accessLevel, Pageable pageable);

    @Query(
        value = """
            SELECT new com.fa26se040.icss.dto.user.ImportBatchSummaryResponse(
                u.importBatchId,
                COUNT(CASE WHEN u.deletedAt IS NULL THEN 1 ELSE null END),
                COUNT(CASE WHEN u.deletedAt IS NOT NULL THEN 1 ELSE null END),
                MIN(u.createdAt)
            )
            FROM User u
            WHERE u.importBatchId IS NOT NULL
            GROUP BY u.importBatchId
            ORDER BY MIN(u.createdAt) DESC
            """,
        countQuery = "SELECT COUNT(DISTINCT u.importBatchId) FROM User u WHERE u.importBatchId IS NOT NULL"
    )
    Page<com.fa26se040.icss.dto.user.ImportBatchSummaryResponse> findImportBatchSummaries(Pageable pageable);

    /** Tóm tắt lô cho ô lọc ở màn Cấp truy cập: chỉ lô còn ít nhất một người hoạt động, chưa xoá. */
    interface ImportBatchActiveRow {
        UUID getImportBatchId();
        java.time.OffsetDateTime getCreatedAt();
        Long getActiveCount();
    }

    @Query("""
            SELECT u.importBatchId AS importBatchId,
                   MIN(u.createdAt) AS createdAt,
                   COUNT(CASE WHEN u.deletedAt IS NULL AND u.isActive = true THEN 1 ELSE null END) AS activeCount
            FROM User u
            WHERE u.importBatchId IS NOT NULL
            GROUP BY u.importBatchId
            HAVING COUNT(CASE WHEN u.deletedAt IS NULL AND u.isActive = true THEN 1 ELSE null END) > 0
            ORDER BY MIN(u.createdAt) DESC
            """)
    List<ImportBatchActiveRow> findActiveImportBatchRows();

    /** Lọc theo lô import ở màn Cấp truy cập: cùng điều kiện searchActiveUsers, thêm lô bắt buộc và cấp tuỳ chọn. */
    @Query(
        value = """
            SELECT u FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND u.importBatchId = :importBatchId
              AND (:accessLevel IS NULL OR u.accessLevel = :accessLevel)
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(u) FROM User u
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND u.importBatchId = :importBatchId
              AND (:accessLevel IS NULL OR u.accessLevel = :accessLevel)
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """
    )
    Page<User> searchActiveUsersByImportBatch(@Param("q") String q, @Param("accessLevel") Integer accessLevel,
                                              @Param("importBatchId") UUID importBatchId, Pageable pageable);

    /**
     * Chọn tất cả kết quả lọc (màn Cấp truy cập): người hoạt động, chưa xoá, thuộc role FM được đổi cấp, trừ người gọi.
     * filterByBatch = false thì bỏ điều kiện lô (không dùng ":importBatchId IS NULL" vì PostgreSQL không suy ra kiểu uuid).
     */
    String ACCESS_LEVEL_ASSIGNABLE_WHERE = """
            WHERE u.deletedAt IS NULL
              AND u.isActive = true
              AND u.role IN :roles
              AND u.id <> :excludeUserId
              AND (:accessLevel IS NULL OR u.accessLevel = :accessLevel)
              AND (:filterByBatch = false OR u.importBatchId = :importBatchId)
              AND (CAST(:q AS string) IS NULL OR :q = ''
                   OR LOWER(u.userCode) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%'))
                   OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')))
            """;

    @Query("SELECT COUNT(u) FROM User u " + ACCESS_LEVEL_ASSIGNABLE_WHERE)
    long countAccessLevelAssignable(@Param("q") String q, @Param("accessLevel") Integer accessLevel,
                                    @Param("filterByBatch") boolean filterByBatch, @Param("importBatchId") UUID importBatchId,
                                    @Param("roles") Collection<Role> roles, @Param("excludeUserId") UUID excludeUserId);

    @Query("SELECT u.id FROM User u " + ACCESS_LEVEL_ASSIGNABLE_WHERE + " ORDER BY u.userCode ASC")
    List<UUID> findAccessLevelAssignableIds(@Param("q") String q, @Param("accessLevel") Integer accessLevel,
                                            @Param("filterByBatch") boolean filterByBatch, @Param("importBatchId") UUID importBatchId,
                                            @Param("roles") Collection<Role> roles, @Param("excludeUserId") UUID excludeUserId);

    boolean existsByImportBatchId(UUID importBatchId);

    java.util.List<User> findByImportBatchIdOrderByUserCodeAsc(UUID importBatchId);

    java.util.List<User> findByImportBatchIdAndDeletedAtIsNotNullOrderByUserCodeAsc(UUID importBatchId);

    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "UPDATE users SET deleted_at = NOW(), is_active = false, updated_at = NOW() WHERE import_batch_id = :batchId AND deleted_at IS NULL", nativeQuery = true)
    int softDeleteByImportBatchId(@Param("batchId") UUID batchId);

    @Query("SELECT COUNT(u) > 0 FROM User u WHERE u.deletedAt IS NULL AND u.id <> :userId AND UPPER(TRIM(u.userCode)) = :userCode")
    boolean existsActiveByUserCodeUpperAndIdNot(@Param("userCode") String userCode, @Param("userId") UUID userId);

    @Query("SELECT COUNT(u) > 0 FROM User u WHERE u.deletedAt IS NULL AND u.id <> :userId AND LOWER(TRIM(u.email)) = :email")
    boolean existsActiveByEmailLowerAndIdNot(@Param("email") String email, @Param("userId") UUID userId);

    List<User> findByRoleAndDeletedAtIsNullAndIsActiveTrue(Role role);
    List<User> findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(UUID teamId);
    List<User> findByRoleAndTeamIsNullAndDeletedAtIsNullAndIsActiveTrue(Role role);

    @Query("SELECT u.userCode FROM User u WHERE u.deletedAt IS NULL AND UPPER(u.userCode) LIKE UPPER(CONCAT(:prefix, '%'))")
    List<String> findActiveUserCodesByPrefix(@Param("prefix") String prefix);

    /**
     * BR-AL-30: khoá dòng users (SELECT ... FOR UPDATE) trong giao dịch hiện tại TRƯỚC khi nạp entity, để đổi cấp và tạo đơn
     * cho cùng người dùng chạy tuần tự. Chỉ trả id dạng chuỗi (không nạp entity nên lần findById sau đọc dữ liệu mới nhất).
     */
    @Query(value = "SELECT CAST(id AS text) FROM users WHERE id = :id FOR UPDATE", nativeQuery = true)
    java.util.Optional<String> lockRowById(@org.springframework.data.repository.query.Param("id") java.util.UUID id);

    /**
     * BE-07: khoá chia sẻ dòng users (SELECT ... FOR SHARE) của người tạo khi FM duyệt đơn. Xung đột với khoá ghi của
     * vô hiệu hoá / xoá tài khoản (lockRowById) nên duyệt và huỷ hệ thống chạy tuần tự.
     */
    @Query(value = "SELECT CAST(id AS text) FROM users WHERE id = :id FOR SHARE", nativeQuery = true)
    java.util.Optional<String> lockRowForShareById(@org.springframework.data.repository.query.Param("id") java.util.UUID id);
}
