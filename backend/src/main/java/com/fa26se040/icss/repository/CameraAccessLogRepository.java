package com.fa26se040.icss.repository;

import com.fa26se040.icss.dto.accesslog.AccessAreaOption;
import com.fa26se040.icss.entity.CameraAccessLog;
import com.fa26se040.icss.enums.AccessResult;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface CameraAccessLogRepository extends JpaRepository<CameraAccessLog, UUID>, JpaSpecificationExecutor<CameraAccessLog> {

    @Query("SELECT l FROM CameraAccessLog l " +
           "WHERE l.cameraCode = :cameraCode " +
           "AND (:accessResult IS NULL OR l.accessResult = :accessResult) " +
           "AND (:search IS NULL OR LOWER(l.userCode) LIKE :search OR LOWER(l.fullName) LIKE :search) " +
           "AND (cast(:from as timestamp) IS NULL OR l.loggedAt >= :from) " +
           "AND (cast(:to as timestamp) IS NULL OR l.loggedAt <= :to) " +
           "ORDER BY l.loggedAt DESC")
    Page<CameraAccessLog> findFiltered(
            @Param("cameraCode") String cameraCode,
            @Param("accessResult") AccessResult accessResult,
            @Param("search") String search,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            Pageable pageable
    );

    long countByCameraCodeAndLoggedAtBetween(String cameraCode, OffsetDateTime from, OffsetDateTime to);

    /** G2: số lượt camera ghi nhận người (nhật ký ra vào) của các camera trong khoảng thời gian, dùng đối chiếu đến nơi. */
    long countByCameraCodeInAndLoggedAtBetween(java.util.Collection<String> cameraCodes, OffsetDateTime from, OffsetDateTime to);

    long countByCameraCodeAndLoggedAtBetweenAndAccessResult(
            String cameraCode,
            OffsetDateTime from,
            OffsetDateTime to,
            AccessResult accessResult
    );

    /**
     * Lịch sử ra vào (AccessHistoryService): lọc động, nạp sẵn area để map tên khu vực không phát sinh N+1.
     */
    @Override
    @EntityGraph(attributePaths = "area")
    Page<CameraAccessLog> findAll(Specification<CameraAccessLog> spec, Pageable pageable);

    /**
     * Job dọn nhật ký: xoá bản ghi có loggedAt trước mốc cutoff. Trả số dòng đã xoá.
     */
    @Modifying
    @Query("DELETE FROM CameraAccessLog l WHERE l.loggedAt < :cutoff")
    int deleteByLoggedAtBefore(@Param("cutoff") OffsetDateTime cutoff);

    @Query("SELECT DISTINCT new com.fa26se040.icss.dto.accesslog.AccessAreaOption(a.id, a.name) " +
           "FROM CameraAccessLog l JOIN l.area a " +
           "WHERE l.user.id = :userId AND a.deletedAt IS NULL " +
           "ORDER BY a.name ASC")
    List<AccessAreaOption> findDistinctAreaOptionsByUserId(@Param("userId") UUID userId);

    List<CameraAccessLog> findBySourceReferenceId(UUID sourceReferenceId);

    @Query("SELECT l FROM CameraAccessLog l " +
           "WHERE l.cameraCode = :cameraCode " +
           "AND l.loggedAt = :loggedAt " +
           "AND l.userCode = 'UNKNOWN' " +
           "AND l.accessResult IN ('UNKNOWN_PERSON', 'PERSON_INTRUSION', 'TAILGATING')")
    List<CameraAccessLog> findUnknownLogsAt(@Param("cameraCode") String cameraCode,
                                            @Param("loggedAt") OffsetDateTime loggedAt);

    @Query("SELECT CASE WHEN COUNT(l) > 0 THEN true ELSE false END FROM CameraAccessLog l " +
           "WHERE l.cameraCode = :cameraCode " +
           "AND l.accessResult = 'AUTHORIZED_PERSON' " +
           "AND l.loggedAt >= :from AND l.loggedAt <= :to " +
           "AND (:userCode IS NULL OR LOWER(l.userCode) = LOWER(:userCode) OR LOWER(l.fullName) = LOWER(:fullName))")
    boolean existsAuthorizedLogInWindow(@Param("cameraCode") String cameraCode,
                                        @Param("userCode") String userCode,
                                        @Param("fullName") String fullName,
                                        @Param("from") OffsetDateTime from,
                                        @Param("to") OffsetDateTime to);

    @Query("SELECT CASE WHEN COUNT(l) > 0 THEN true ELSE false END FROM CameraAccessLog l " +
           "WHERE l.cameraCode = :cameraCode " +
           "AND l.accessResult IN ('UNAUTHORIZED_PERSON', 'PERSON_INTRUSION', 'UNAUTHORIZED_ACCESS', 'ACCESS_OUT_OF_TIME', 'INTRUSION') " +
           "AND l.loggedAt >= :from AND l.loggedAt <= :to " +
           "AND (:userCode IS NULL OR LOWER(l.userCode) = LOWER(:userCode) OR LOWER(l.fullName) = LOWER(:fullName))")
    boolean existsUnauthorizedLogInWindow(@Param("cameraCode") String cameraCode,
                                          @Param("userCode") String userCode,
                                          @Param("fullName") String fullName,
                                          @Param("from") OffsetDateTime from,
                                          @Param("to") OffsetDateTime to);
}
