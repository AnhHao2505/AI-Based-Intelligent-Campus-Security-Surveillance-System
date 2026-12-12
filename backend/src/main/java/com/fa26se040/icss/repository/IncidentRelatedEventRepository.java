package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.IncidentRelatedEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface IncidentRelatedEventRepository extends JpaRepository<IncidentRelatedEvent, UUID> {

    List<IncidentRelatedEvent> findByIncidentIdOrderByOccurredAtAsc(UUID incidentId);

    /**
     * Ghi idempotent theo event_id: MQTT gửi lại cùng tin (cùng event_id) không thêm dòng. Trả 1 khi vừa ghi, 0 khi đã có.
     * event_id NULL thì luôn ghi (không có khoá để chống trùng).
     */
    @Modifying
    @Query(value = "INSERT INTO incident_related_events (id, incident_id, event_id, camera_id, occurred_at, snapshot_key, "
            + "event_type, created_at) VALUES (gen_random_uuid(), :incidentId, CAST(:eventId AS VARCHAR), "
            + "CAST(:cameraId AS UUID), :occurredAt, CAST(:snapshotKey AS VARCHAR), :eventType, now()) "
            + "ON CONFLICT (event_id) DO NOTHING", nativeQuery = true)
    int insertIgnoringDuplicateEventId(
            @Param("incidentId") UUID incidentId,
            @Param("eventId") String eventId,
            @Param("cameraId") UUID cameraId,
            @Param("occurredAt") OffsetDateTime occurredAt,
            @Param("snapshotKey") String snapshotKey,
            @Param("eventType") String eventType);

    /** Job dọn file mồ côi: object key ảnh còn được sự kiện gắn sự cố tham chiếu. */
    boolean existsBySnapshotKey(String snapshotKey);

    boolean existsByEventId(String eventId);
}
