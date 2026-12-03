package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.IncidentDeadLetter;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentDeadLetterStatus;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V161: câu DELETE thật trên DB test. Chỉ xóa REVIEWED quá hạn (reviewed_at, thiếu thì received_at); NEW không bao giờ bị xóa.
 * Số ngày đọc từ cấu hình, không viết cứng. @Transactional: fixture và lần xóa rollback sau test.
 */
@Transactional
class IncidentDeadLetterRetentionIntegrationTest extends AbstractIntegrationTest {

    @Autowired private IncidentDeadLetterRepository repository;
    @Autowired private IncidentDeadLetterRetentionService retentionService;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private JdbcTemplate jdbc;

    private OffsetDateTime now;
    private int days;
    private String suffix;

    @BeforeEach
    void setUp() {
        now = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        days = systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS);
        suffix = UUID.randomUUID().toString().substring(0, 8);
    }

    private IncidentDeadLetter deadLetter(IncidentDeadLetterStatus status, OffsetDateTime receivedAt, OffsetDateTime reviewedAt) {
        return repository.saveAndFlush(IncidentDeadLetter.builder()
                .topic("icss/incidents")
                .payload("{\"event_id\":\"dl-ret-" + suffix + "\"}")
                .payloadSizeBytes(30)
                .eventId("dl-ret-" + suffix)
                .errorType("JsonParseException")
                .receivedAt(receivedAt)
                .status(status)
                .reviewedAt(reviewedAt)
                .build());
    }

    private boolean existsInDb(IncidentDeadLetter d) {
        // Đọc thẳng DB: bulk DELETE không gỡ entity khỏi persistence context
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM incident_dead_letters WHERE id = ?", Integer.class, d.getId());
        return n != null && n > 0;
    }

    @Test
    @DisplayName("Dòng cấu hình V161 có đúng metadata (mặc định, khoảng, nhóm, thứ tự)")
    void migrationRowExists() {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT config_value, data_type, min_value, max_value, unit, config_group, display_order, editable "
                        + "FROM system_configurations WHERE config_key = ?",
                ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS.getKey());
        assertThat(row.get("data_type")).isEqualTo("INTEGER");
        assertThat(((Number) row.get("min_value")).intValue()).isEqualTo(7);
        assertThat(((Number) row.get("max_value")).intValue()).isEqualTo(365);
        assertThat(row.get("unit")).isEqualTo("ngày");
        assertThat(row.get("config_group")).isEqualTo("SECURITY");
        assertThat(((Number) row.get("display_order")).intValue()).isEqualTo(78);
        assertThat(row.get("editable")).isEqualTo(Boolean.TRUE);
        assertThat(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS.getDefaultValue()).isEqualTo("30");
    }

    @Test
    @DisplayName("Xóa REVIEWED quá hạn; giữ REVIEWED trong hạn; giữ NEW rất cũ")
    void purge_deletesOnlyExpiredReviewed() {
        IncidentDeadLetter reviewedExpired = deadLetter(IncidentDeadLetterStatus.REVIEWED,
                now.minusDays(days + 10L), now.minusDays(days + 1L));
        // Nhận rất lâu nhưng mới xem gần đây: tính từ reviewed_at nên chưa quá hạn
        IncidentDeadLetter reviewedRecently = deadLetter(IncidentDeadLetterStatus.REVIEWED,
                now.minusDays(days + 100L), now.minusDays(days - 1L));
        // reviewed_at null (dữ liệu sửa tay) -> dùng received_at
        IncidentDeadLetter reviewedNoTimestamp = deadLetter(IncidentDeadLetterStatus.REVIEWED,
                now.minusDays(days + 1L), null);
        IncidentDeadLetter newVeryOld = deadLetter(IncidentDeadLetterStatus.NEW,
                now.minusDays(days * 10L + 1000L), null);

        int deleted = retentionService.purgeExpiredReviewed(now);

        assertThat(deleted).isGreaterThanOrEqualTo(2);
        assertThat(existsInDb(reviewedExpired)).isFalse();
        assertThat(existsInDb(reviewedNoTimestamp)).isFalse();
        assertThat(existsInDb(reviewedRecently)).isTrue();
        assertThat(existsInDb(newVeryOld)).isTrue();
    }

    private int purgeAuditCount() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target_type = 'INCIDENT_DEAD_LETTER' AND action = 'PURGE'",
                Integer.class);
        return n != null ? n : 0;
    }

    @Test
    @DisplayName("V162: lần chạy có xoá ghi đúng 1 audit PURGE (SYSTEM, số bản ghi xoá khớp); lần chạy không còn gì để xoá không ghi thêm")
    void purge_writesOneAuditPerRunThatDeleted() {
        deadLetter(IncidentDeadLetterStatus.REVIEWED, now.minusDays(days + 10L), now.minusDays(days + 1L));
        int before = purgeAuditCount();

        int deleted = retentionService.purgeExpiredReviewed(now);

        assertThat(deleted).isGreaterThanOrEqualTo(1);
        assertThat(purgeAuditCount()).isEqualTo(before + 1);
        Map<String, Object> row = jdbc.queryForMap("SELECT actor_type, actor_source, changed_by, "
                + "(new_value->>'deletedCount')::int AS deleted_count, (new_value->>'retentionDays')::int AS retention_days "
                + "FROM audit_logs WHERE target_type = 'INCIDENT_DEAD_LETTER' AND action = 'PURGE' ORDER BY changed_at DESC LIMIT 1");
        assertThat(row.get("actor_type")).isEqualTo("SYSTEM");
        assertThat(row.get("actor_source")).isEqualTo("INCIDENT_DEAD_LETTER_RETENTION");
        assertThat(row.get("changed_by")).isNull();
        assertThat(((Number) row.get("deleted_count")).intValue()).isEqualTo(deleted);
        assertThat(((Number) row.get("retention_days")).intValue()).isEqualTo(days);

        assertThat(retentionService.purgeExpiredReviewed(now)).isZero();
        assertThat(purgeAuditCount()).isEqualTo(before + 1);
    }
}
