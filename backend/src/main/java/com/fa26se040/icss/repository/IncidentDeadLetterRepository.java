package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.IncidentDeadLetter;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.UUID;

public interface IncidentDeadLetterRepository
        extends JpaRepository<IncidentDeadLetter, UUID>, JpaSpecificationExecutor<IncidentDeadLetter> {

    /**
     * V161: xóa tin đã xem (REVIEWED) có mốc xem (thiếu thì mốc nhận) trước {@code cutoff}.
     * Trạng thái viết thẳng trong câu lệnh để không nơi gọi nào xóa được tin NEW.
     */
    @Modifying
    @Query("DELETE FROM IncidentDeadLetter d "
            + "WHERE d.status = com.fa26se040.icss.enums.IncidentDeadLetterStatus.REVIEWED "
            + "AND COALESCE(d.reviewedAt, d.receivedAt) < :cutoff")
    int deleteReviewedBefore(@Param("cutoff") OffsetDateTime cutoff);
}
