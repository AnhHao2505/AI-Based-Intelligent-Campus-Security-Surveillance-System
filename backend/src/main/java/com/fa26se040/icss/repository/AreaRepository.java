package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.enums.AreaLevel;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AreaRepository extends JpaRepository<Area, UUID> {

    boolean existsByIdAndDeletedAtIsNull(UUID id);

    @Query("SELECT COUNT(a) > 0 FROM Area a " +
            "WHERE a.floorEntity.id = :floorId " +
            "AND LOWER(a.name) = LOWER(:name) " +
            "AND a.deletedAt IS NULL")
    boolean existsByFloorIdAndNameIgnoreCase(
            @Param("floorId") UUID floorId,
            @Param("name") String name
    );

    @Query("SELECT COUNT(a) > 0 FROM Area a " +
            "WHERE a.id != :id " +
            "AND a.floorEntity.id = :floorId " +
            "AND LOWER(a.name) = LOWER(:name) " +
            "AND a.deletedAt IS NULL")
    boolean existsByFloorIdAndNameIgnoreCaseExcludingId(
            @Param("id") UUID id,
            @Param("floorId") UUID floorId,
            @Param("name") String name
    );

    Optional<Area> findByIdAndDeletedAtIsNull(UUID id);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Area a WHERE a.id = :id")
    Optional<Area> findByIdWithLock(@Param("id") UUID id);

    /**
     * BE-07: khoá chia sẻ dòng areas (SELECT ... FOR SHARE) khi FM duyệt đơn. Xung đột với khoá ghi của vô hiệu hoá /
     * đổi loại khu (findByIdWithLock) nên duyệt và huỷ hệ thống chạy tuần tự; nhiều FM duyệt cùng khu vẫn song song.
     * Chỉ trả id (không nạp entity) để lần đọc sau thấy dữ liệu mới nhất.
     */
    @Query(value = "SELECT CAST(id AS text) FROM areas WHERE id = :id FOR SHARE", nativeQuery = true)
    Optional<String> lockRowForShareById(@Param("id") UUID id);

    /** Step 5b: đọc loại hiện tại (không khoá, không nạp entity) để kiểm dữ liệu trước khi khoá. */
    @Query("SELECT a.areaLevel FROM Area a WHERE a.id = :id AND a.deletedAt IS NULL")
    Optional<com.fa26se040.icss.enums.AreaLevel> findAreaLevelById(@Param("id") UUID id);

    java.util.List<Area> findByBuildingIgnoreCaseAndFloorIgnoreCaseAndDeletedAtIsNull(String building, String floor);

    java.util.List<Area> findByBuildingIgnoreCaseAndDeletedAtIsNull(String building);

    @Query("SELECT a FROM Area a WHERE a.deletedAt IS NULL AND a.isActive = true AND a.areaLevel <> com.fa26se040.icss.enums.AreaLevel.PUBLIC ORDER BY a.building ASC, a.floor ASC, a.name ASC")
    java.util.List<Area> findAvailableForRequest();

    @Query("SELECT a FROM Area a WHERE a.deletedAt IS NULL AND a.areaLevel IN :levels ORDER BY a.building ASC, a.floor ASC, a.name ASC")
    java.util.List<Area> findAvailableForRequest(@Param("levels") Collection<AreaLevel> levels);

    java.util.List<Area> findByOpenToMembersTrueAndOpenUntilAfterAndDeletedAtIsNull(java.time.OffsetDateTime now);

    @Query(
        value = """
            SELECT a FROM Area a
            WHERE (:isActive IS NULL
                   OR (:isActive = true  AND a.deletedAt IS NULL)
                   OR (:isActive = false AND a.deletedAt IS NOT NULL))
              AND (:areaLevel IS NULL OR a.areaLevel = :areaLevel)
              AND (CAST(:building AS string) IS NULL OR LOWER(a.building) = LOWER(CAST(:building AS string)))
              AND (CAST(:keyword AS string) IS NULL OR (
                    LOWER(a.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                  ))
            """,
        countQuery = """
            SELECT COUNT(a) FROM Area a
            WHERE (:isActive IS NULL
                   OR (:isActive = true  AND a.deletedAt IS NULL)
                   OR (:isActive = false AND a.deletedAt IS NOT NULL))
              AND (:areaLevel IS NULL OR a.areaLevel = :areaLevel)
              AND (CAST(:building AS string) IS NULL OR LOWER(a.building) = LOWER(CAST(:building AS string)))
              AND (CAST(:keyword AS string) IS NULL OR (
                    LOWER(a.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%'))
                  ))
            """
    )
    Page<Area> searchAreas(
        @Param("keyword") String keyword,
        @Param("areaLevel") AreaLevel areaLevel,
        @Param("building") String building,
        @Param("isActive") Boolean isActive,
        Pageable pageable
    );

    @Query("""
        SELECT a FROM Area a
        WHERE a.deletedAt IS NULL
          AND a.isActive = true
          AND a.centerLatitude IS NOT NULL
          AND a.centerLongitude IS NOT NULL
        ORDER BY a.name ASC
    """)
    java.util.List<Area> findAllAreaMapPins();

    @Query("""
        SELECT a FROM Area a
        WHERE a.deletedAt IS NULL
          AND a.isActive = true
          AND a.centerLatitude IS NOT NULL
          AND a.centerLongitude IS NOT NULL
          AND LOWER(a.building) = LOWER(:building)
        ORDER BY a.name ASC
    """)
    java.util.List<Area> findAreaMapPinsByBuilding(@Param("building") String building);

    @Query("""
        SELECT a FROM Area a
        WHERE a.deletedAt IS NULL
          AND a.isActive = true
          AND a.centerLatitude IS NOT NULL
          AND a.centerLongitude IS NOT NULL
          AND (CAST(:building AS string) IS NULL OR LOWER(a.building) = LOWER(CAST(:building AS string)))
        ORDER BY a.name ASC
    """)
    java.util.List<Area> findAreaMapPins(@Param("building") String building);

    @Query("""
        SELECT a FROM Area a
        WHERE a.deletedAt IS NULL
          AND a.isActive = true
          AND a.floorEntity.id = :floorId
          AND a.id <> :excludeId
          AND a.centerLatitude IS NOT NULL
          AND a.centerLongitude IS NOT NULL
    """)
    java.util.List<Area> findActivePositionedByFloorIdExcludingId(@Param("floorId") UUID floorId,
                                                                  @Param("excludeId") UUID excludeId);

    /**
     * Step 6 (BR-AD-02): số sự cố của khu vực theo trạng thái (sự cố mở = NEW, CLAIMED).
     * Đặt ở đây để luồng khu vực không phụ thuộc SecurityIncidentService.
     */
    @Query("SELECT COUNT(i) FROM SecurityIncident i WHERE i.area.id = :areaId AND i.status IN :statuses")
    long countIncidentsByAreaIdAndStatusIn(@Param("areaId") UUID areaId,
                                           @Param("statuses") Collection<com.fa26se040.icss.enums.IncidentStatus> statuses);

    java.util.List<Area> findByDeletedAtIsNullOrderByNameAsc();
}
