package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.IncidentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SecurityIncidentRepository extends JpaRepository<SecurityIncident, UUID>, JpaSpecificationExecutor<SecurityIncident> {

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE i.status IN ('NEW', 'CLAIMED') " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findActiveIncidents();

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE i.status IN ('NEW', 'CLAIMED') " +
                        "AND LOWER(i.building) = LOWER(:building) " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findActiveIncidentsByBuilding(@Param("building") String building);

        default List<SecurityIncident> findActiveIncidents(String building) {
                if (building == null || building.isBlank()) {
                        return findActiveIncidents();
                }
                return findActiveIncidentsByBuilding(building.trim());
        }

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findAllIncidents();

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE LOWER(i.building) = LOWER(:building) " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsByBuilding(@Param("building") String building);

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE i.status = :status " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsByStatus(@Param("status") IncidentStatus status);

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE LOWER(i.building) = LOWER(:building) AND i.status = :status " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsByBuildingAndStatus(
                        @Param("building") String building,
                        @Param("status") IncidentStatus status);

        default List<SecurityIncident> findIncidents(String building, IncidentStatus status) {
                boolean hasBuilding = building != null && !building.isBlank();
                if (hasBuilding && status != null) {
                        return findIncidentsByBuildingAndStatus(building.trim(), status);
                } else if (hasBuilding) {
                        return findIncidentsByBuilding(building.trim());
                } else if (status != null) {
                        return findIncidentsByStatus(status);
                } else {
                        return findAllIncidents();
                }
        }

        @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
        @Query("SELECT i FROM SecurityIncident i WHERE i.id = :id")
        Optional<SecurityIncident> findForG2Update(@Param("id") UUID id);

        @Query("""
                SELECT i.id FROM SecurityIncident i
                WHERE i.status = 'CLAIMED' AND i.requiresOnSite = true AND i.onSiteAt IS NULL
                    AND i.claimedAt <= :cutoff
                    AND NOT EXISTS (
                        SELECT 1 FROM IncidentEscalation e WHERE e.incident.id = i.id AND e.fmEscalatedAt IS NOT NULL
                    )
                ORDER BY i.claimedAt, i.id
                """)
        List<UUID> findOverdueOnSiteIncidentIds(@Param("cutoff") java.time.OffsetDateTime cutoff);

        Optional<SecurityIncident> findByEventId(String eventId);

        /** V129: sự cố mới nhất của một phiên AI trên camera (IDENTITY_UPDATE tìm lại sự cố người lạ đã tạo). */
        Optional<SecurityIncident> findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(String aiSessionId, String cameraCode);

        /** Gộp sự cố đang mở (NEW / IN_PROGRESS) cho cùng cá nhân có danh tính trên cùng camera trong cửa sổ thời gian ngắn. */
        Optional<SecurityIncident> findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                        String cameraCode,
                        String eventType,
                        String subjectUserCode,
                        List<IncidentStatus> statuses,
                        java.time.OffsetDateTime since);

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area a " +
                        "LEFT JOIN FETCH i.claimedBy cb " +
                        "LEFT JOIN FETCH i.resolvedBy rb " +
                        "WHERE i.detectedAt >= :from AND i.detectedAt <= :to " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsInPeriod(
                        @Param("from") java.time.OffsetDateTime from,
                        @Param("to") java.time.OffsetDateTime to);

        @Override
        @EntityGraph(attributePaths = {"area", "claimedBy", "resolvedBy"})
        Page<SecurityIncident> findAll(Specification<SecurityIncident> spec, Pageable pageable);

        @Query("SELECT i FROM SecurityIncident i " +
                        "WHERE i.detectedAt < :cutoff " +
                        "AND (i.imageUrl IS NOT NULL OR i.evidenceImageUrl IS NOT NULL) " +
                        "ORDER BY i.detectedAt ASC")
        List<SecurityIncident> findIncidentsWithImagesBefore(
                        @Param("cutoff") java.time.OffsetDateTime cutoff,
                        Pageable pageable);
}
