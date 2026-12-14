package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.IncidentStatus;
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
                        "WHERE (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%') " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findAllIncidents();

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE LOWER(i.building) = LOWER(:building) " +
                        "AND (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%') " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsByBuilding(@Param("building") String building);

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE i.status = :status " +
                        "AND (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%') " +
                        "ORDER BY i.detectedAt DESC")
        List<SecurityIncident> findIncidentsByStatus(@Param("status") IncidentStatus status);

        @Query("SELECT i FROM SecurityIncident i " +
                        "LEFT JOIN FETCH i.area " +
                        "LEFT JOIN FETCH i.claimedBy " +
                        "LEFT JOIN FETCH i.resolvedBy " +
                        "WHERE LOWER(i.building) = LOWER(:building) AND i.status = :status " +
                        "AND (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%') " +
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
                        SELECT 1 FROM IncidentEscalation e WHERE e.incident.id = i.id AND e.fmEscalatedAt >= i.claimedAt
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
                        "AND (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%') " +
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

        /** G2: sự cố loại eventType bảo vệ đang giữ (CLAIMED) ở khu, chưa ghi nhận đến nơi. */
        @Query("SELECT i FROM SecurityIncident i WHERE i.claimedBy.id = :guardId AND i.area.id = :areaId "
                        + "AND i.status = com.fa26se040.icss.enums.IncidentStatus.CLAIMED AND i.eventType IN :eventTypes "
                        + "AND i.onSiteAt IS NULL")
        List<SecurityIncident> findOnSitePendingByGuardInArea(
                        @Param("guardId") UUID guardId,
                        @Param("areaId") UUID areaId,
                        @Param("eventTypes") List<String> eventTypes);

        /**
         * G2: ghi nhận đến nơi một lần duy nhất (MF3-style conditional UPDATE): chỉ khi sự cố còn CLAIMED, đúng người giữ
         * và chưa có on_site_at. Không đụng resolution_notes (chi tiết sự cố đọc cột on_site_*). Tăng version như một lần
         * lưu entity. Trả số dòng cập nhật.
         */
        @Modifying(clearAutomatically = true, flushAutomatically = true)
        @Query(value = "UPDATE security_incidents SET on_site_at = :at, on_site_by = :guardId, on_site_method = :method, "
                        + "on_site_manual_reason = CAST(:manualReason AS VARCHAR), "
                        + "on_site_manual_image_key = CAST(:imageKey AS VARCHAR), "
                        + "version = version + 1, updated_at = now() "
                        + "WHERE id = :id AND status = 'CLAIMED' AND claimed_by = :guardId AND on_site_at IS NULL",
                        nativeQuery = true)
        int markOnSite(
                        @Param("id") UUID id,
                        @Param("guardId") UUID guardId,
                        @Param("at") java.time.OffsetDateTime at,
                        @Param("method") String method,
                        @Param("manualReason") String manualReason,
                        @Param("imageKey") String imageKey);

        /** G2: ghi kết quả đối chiếu một lần (chỉ khi đã có on_site_at và chưa có kết quả). */
        @Modifying(clearAutomatically = true, flushAutomatically = true)
        @Query(value = "UPDATE security_incidents SET on_site_crosscheck = :crosscheck, version = version + 1, "
                        + "updated_at = now() WHERE id = :id AND on_site_at IS NOT NULL AND on_site_crosscheck IS NULL",
                        nativeQuery = true)
        int setOnSiteCrosscheck(@Param("id") UUID id, @Param("crosscheck") String crosscheck);

        /**
         * G2: xác nhận thủ công chưa có kết quả đối chiếu mà cửa sổ đã qua (on_site_at <= cutoff = now - S), cũ trước.
         * Xác nhận qua camera không cần đối chiếu nên không lấy.
         */
        @Query(value = "SELECT id FROM security_incidents WHERE on_site_method = 'MANUAL' AND on_site_at IS NOT NULL "
                        + "AND on_site_crosscheck IS NULL AND on_site_at <= :cutoff ORDER BY on_site_at LIMIT :limit",
                        nativeQuery = true)
        List<UUID> findManualOnSiteCrosscheckDue(
                        @Param("cutoff") java.time.OffsetDateTime cutoff,
                        @Param("limit") int limit);

        /** G2 (E3): sự cố loại eventType đang CLAIMED ở khu, mới nhận trước. */
        @Query("SELECT i FROM SecurityIncident i WHERE i.area.id = :areaId "
                        + "AND i.status = com.fa26se040.icss.enums.IncidentStatus.CLAIMED AND i.eventType IN :eventTypes "
                        + "AND i.claimedAt IS NOT NULL ORDER BY i.claimedAt DESC")
        List<SecurityIncident> findClaimedInAreaByEventTypes(
                        @Param("areaId") UUID areaId,
                        @Param("eventTypes") List<String> eventTypes);

        @Modifying(flushAutomatically = true)
        @Query(value = "DELETE FROM incident_dispatch_offers WHERE incident_id = :incidentId", nativeQuery = true)
        void deleteDispatchOffersByIncidentId(@Param("incidentId") UUID incidentId);

        @Modifying(flushAutomatically = true)
        @Query(value = "DELETE FROM incident_escalations WHERE incident_id = :incidentId", nativeQuery = true)
        void deleteEscalationsByIncidentId(@Param("incidentId") UUID incidentId);

        @Modifying(flushAutomatically = true)
        @Query(value = "DELETE FROM incident_related_events WHERE incident_id = :incidentId", nativeQuery = true)
        void deleteRelatedEventsByIncidentId(@Param("incidentId") UUID incidentId);

        @Modifying(flushAutomatically = true)
        @Query(value = "UPDATE camera_recordings SET incident_id = NULL WHERE incident_id = :incidentId", nativeQuery = true)
        void unlinkRecordingsByIncidentId(@Param("incidentId") UUID incidentId);

        @Modifying(flushAutomatically = true)
        @Query(value = "UPDATE surveillance_suspicions SET incident_id = NULL WHERE incident_id = :incidentId", nativeQuery = true)
        void unlinkSuspicionsByIncidentId(@Param("incidentId") UUID incidentId);

        @Modifying(flushAutomatically = true)
        @Query(value = "DELETE FROM security_incidents WHERE id = :incidentId", nativeQuery = true)
        void deleteIncidentById(@Param("incidentId") UUID incidentId);
}
