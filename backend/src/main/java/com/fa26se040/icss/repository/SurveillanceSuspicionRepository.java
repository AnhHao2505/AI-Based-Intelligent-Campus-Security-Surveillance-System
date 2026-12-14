package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.SurveillanceSuspicion;
import com.fa26se040.icss.enums.SuspicionStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SurveillanceSuspicionRepository extends JpaRepository<SurveillanceSuspicion, UUID> {

    /**
     * Chống trùng: event_id đã tạo bản ghi, hoặc đã được gộp vào evidence của một bản ghi.
     *
     * @param probe JSON {"events":[{"event_id":"..."}]}
     */
    @Query(value = "SELECT count(*) > 0 FROM surveillance_suspicions "
            + "WHERE event_id = :eventId OR evidence @> CAST(:probe AS jsonb)", nativeQuery = true)
    boolean existsEvent(@Param("eventId") String eventId, @Param("probe") String probe);

    /** Tìm bản ghi nghi ngờ theo event_id gốc hoặc event_id đã gộp trong evidence.events. */
    @Query(value = "SELECT id FROM surveillance_suspicions "
            + "WHERE event_id = :eventId OR evidence @> CAST(:probe AS jsonb) "
            + "ORDER BY detected_at DESC LIMIT 1", nativeQuery = true)
    Optional<UUID> findIdByEventOrMergedEvent(@Param("eventId") String eventId, @Param("probe") String probe);

    /** Bản ghi còn chờ xử lý của camera, phát hiện từ {@code since} trở lại đây (để gộp). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM SurveillanceSuspicion s WHERE s.camera.id = :cameraId AND s.status = :status "
            + "AND s.detectedAt >= :since AND s.expiresAt > :now ORDER BY s.detectedAt DESC")
    List<SurveillanceSuspicion> findMergeCandidates(@Param("cameraId") UUID cameraId,
                                                    @Param("status") SuspicionStatus status,
                                                    @Param("since") OffsetDateTime since,
                                                    @Param("now") OffsetDateTime now);

    /** Khoá dòng khi nâng cấp / bỏ qua: hai người bấm cùng lúc thì người sau nhận 409. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM SurveillanceSuspicion s WHERE s.id = :id")
    Optional<SurveillanceSuspicion> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM SurveillanceSuspicion s WHERE s.status = :status")
    List<SurveillanceSuspicion> findByStatusForUpdate(@Param("status") SuspicionStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM SurveillanceSuspicion s WHERE s.status = :status AND s.expiresAt <= :now")
    List<SurveillanceSuspicion> findExpiredForUpdate(@Param("status") SuspicionStatus status,
                                                     @Param("now") OffsetDateTime now);

    @Query("SELECT s FROM SurveillanceSuspicion s WHERE (:status IS NULL OR s.status = :status) "
            + "AND (:cameraId IS NULL OR s.camera.id = :cameraId)")
    Page<SurveillanceSuspicion> search(@Param("status") SuspicionStatus status,
                                       @Param("cameraId") UUID cameraId,
                                       Pageable pageable);
}
