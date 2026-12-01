package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.FaceData;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface FaceDataRepository extends JpaRepository<FaceData, UUID> {

    Page<FaceData> findByCodeContainingIgnoreCase(String code, Pageable pageable);

    Optional<FaceData> findByCode(String code);

    Optional<FaceData> findByUserId(UUID userId);

    boolean existsByCode(String code);

    List<FaceData> findTop10ByOrderByCreatedAtDesc();

    @Query("SELECT f FROM FaceData f JOIN FETCH f.user u " +
           "WHERE u.deletedAt IS NOT NULL AND u.deletedAt < :cutoff " +
           "AND NOT EXISTS (SELECT 1 FROM User u2 WHERE UPPER(u2.userCode) = UPPER(f.code) AND u2.deletedAt IS NULL) " +
           "ORDER BY u.deletedAt ASC")
    List<FaceData> findExpiredDeletedUserFaces(@Param("cutoff") OffsetDateTime cutoff, Pageable pageable);
}
