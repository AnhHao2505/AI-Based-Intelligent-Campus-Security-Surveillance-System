package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.CameraRecording;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.RecordingStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface CameraRecordingRepository extends JpaRepository<CameraRecording, UUID> {

    Optional<CameraRecording> findByStorageKey(String storageKey);

    List<CameraRecording> findAllByStatusOrderByStartTimeDesc(RecordingStatus status);

    List<CameraRecording> findAllByStatusInOrderByStartTimeDesc(java.util.Collection<RecordingStatus> statuses);

    List<CameraRecording> findAllByCameraCodeIgnoreCaseAndStatusOrderByStartTimeDesc(
            String cameraCode,
            RecordingStatus status
    );

    List<CameraRecording> findAllByIncident_IdOrderByStartTimeDesc(UUID incidentId);

    // ------------------------------------------------------------------ G1: job dọn video (RecordingRetentionService)

    /** Video định kỳ KHÔNG gắn sự cố đã READY trên MinIO cloud, kết thúc trước {@code cutoff} (RECORDING_RETENTION_HOURS). */
    @Query("""
            select r from CameraRecording r
            where r.status = com.fa26se040.icss.enums.RecordingStatus.READY
              and r.storageLocation = com.fa26se040.icss.enums.RecordingStorageLocation.CLOUD_MINIO
              and r.incident is null
              and r.recordingType = com.fa26se040.icss.enums.RecordingType.PERIODIC_SEGMENT
              and r.endTime < :cutoff
            order by r.endTime asc
            """)
    List<CameraRecording> findExpiredPeriodicRecordings(@Param("cutoff") OffsetDateTime cutoff, Pageable pageable);

    /**
     * Video bằng chứng READY trên MinIO cloud quá hạn EVIDENCE_RETENTION_DAYS: gắn sự cố đã đóng (status trong
     * {@code closedStatuses}, resolved_at trước {@code cutoff}), hoặc video bằng chứng mất liên kết sự cố (kết thúc trước
     * {@code cutoff}). Sự cố NEW / CLAIMED, hoặc đã đóng mà resolved_at rỗng, không bao giờ nằm trong kết quả.
     */
    @Query("""
            select r from CameraRecording r left join fetch r.incident i
            where r.status = com.fa26se040.icss.enums.RecordingStatus.READY
              and r.storageLocation = com.fa26se040.icss.enums.RecordingStorageLocation.CLOUD_MINIO
              and ((i is not null and i.status in :closedStatuses and i.resolvedAt < :cutoff)
                   or (i is null
                       and r.recordingType = com.fa26se040.icss.enums.RecordingType.INCIDENT_EVIDENCE
                       and r.endTime < :cutoff))
            order by r.endTime asc
            """)
    List<CameraRecording> findExpiredEvidenceRecordings(@Param("cutoff") OffsetDateTime cutoff,
                                                        @Param("closedStatuses") Collection<IncidentStatus> closedStatuses,
                                                        Pageable pageable);

    /** Còn dòng chưa DELETED giữ object này (dùng khi dọn file mồ côi). */
    boolean existsByStorageKeyAndStatusNot(String storageKey, RecordingStatus status);

    /** Có dòng (kể cả đã DELETED) của sự cố ở một trong các trạng thái này giữ object: bằng chứng sự cố mở không bị dọn. */
    boolean existsByStorageKeyAndIncident_StatusIn(String storageKey, Collection<IncidentStatus> statuses);

    /**
     * Ảnh của sự cố (image_url / evidence_image_url) trỏ tới object này. Truy vấn nằm ở đây để không đụng
     * SecurityIncidentRepository; LIKE '%key%' có thể khớp rộng hơn (ký tự _ là ký tự đại diện) nên chỉ làm job giữ nhiều
     * hơn, không bao giờ xoá nhầm.
     */
    @Query("""
            select count(i) > 0 from SecurityIncident i
            where i.imageUrl like concat('%', :key, '%') or i.evidenceImageUrl like concat('%', :key, '%')
            """)
    boolean existsIncidentImageReference(@Param("key") String key);

    /**
     * G2 (V183): ảnh xác nhận đến nơi (security_incidents.on_site_manual_image_key) và ảnh sự kiện gắn sự cố
     * (incident_related_events.snapshot_key) lưu đúng object key trong bucket bằng chứng -> so khớp tuyệt đối.
     * Release xoá on_site_manual_image_key khỏi sự cố, nhưng audit CONFIRM_ON_SITE (nguồn của dashboard) vẫn giữ key trong
     * new_value.onSiteManualImageKey -> ảnh xác nhận của lượt đã release vẫn được giữ.
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM security_incidents WHERE on_site_manual_image_key = :key) "
            + "OR EXISTS (SELECT 1 FROM incident_related_events WHERE snapshot_key = :key) "
            + "OR EXISTS (SELECT 1 FROM audit_logs WHERE target_type = 'SECURITY_INCIDENT' AND action = 'CONFIRM_ON_SITE' "
            + "AND new_value ->> 'onSiteManualImageKey' = :key)", nativeQuery = true)
    boolean existsOnSiteImageReference(@Param("key") String key);
}
