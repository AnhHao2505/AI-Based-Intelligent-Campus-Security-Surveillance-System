package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.AiProfileVersion;
import com.fa26se040.icss.enums.AiProfileVersionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AiProfileVersionRepository extends JpaRepository<AiProfileVersion, UUID> {

    @EntityGraph(attributePaths = {"model", "createdBy"})
    Optional<AiProfileVersion> findFirstByStatus(AiProfileVersionStatus status);

    @EntityGraph(attributePaths = {"model", "createdBy"})
    Optional<AiProfileVersion> findByVersionNo(Integer versionNo);

    @EntityGraph(attributePaths = {"model", "createdBy"})
    Page<AiProfileVersion> findAllByOrderByVersionNoDesc(Pageable pageable);

    @Query("SELECT COALESCE(MAX(v.versionNo), 0) FROM AiProfileVersion v")
    int findMaxVersionNo();

    /** V178 (BR-AIM-06): số version (mọi trạng thái) trỏ tới model. */
    long countByModel_Id(UUID modelId);

    /** V178: [model_id, số version] cho danh sách model. */
    @Query("SELECT v.model.id, COUNT(v) FROM AiProfileVersion v GROUP BY v.model.id")
    List<Object[]> countVersionsByModel();

    /**
     * Chuyển version đang ACTIVE (đúng versionNo người dùng đã xem) sang SUPERSEDED. 1 dòng = giành được quyền tạo version
     * mới; 0 dòng = người khác đã kích hoạt version khác trước (409). Câu SQL thuần vì entity là @Immutable; trigger DB chỉ
     * cho đổi đúng cột status theo chiều này.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ai_profile_versions SET status = 'SUPERSEDED' WHERE version_no = :versionNo AND status = 'ACTIVE'",
            nativeQuery = true)
    int supersedeActive(@Param("versionNo") int versionNo);
}
