package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.SystemConfiguration;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import com.fa26se040.icss.repository.SystemConfigurationChangeLogRepository;
import com.fa26se040.icss.repository.SystemConfigurationRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V161: mốc cắt = now - INCIDENT_DEAD_LETTER_RETENTION_DAYS, đọc qua getIntWithinBounds (SystemConfigService thật,
 * metadata min/max như dòng cấu hình trong DB).
 */
class IncidentDeadLetterRetentionServiceTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-03T02:45:00+07:00");

    private static SystemConfigService configWith(String value, Integer min, Integer max) {
        SystemConfiguration row = SystemConfiguration.builder()
                .configKey(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS.getKey())
                .configValue(value)
                .dataType("INTEGER")
                .minValue(min != null ? BigDecimal.valueOf(min) : null)
                .maxValue(max != null ? BigDecimal.valueOf(max) : null)
                .build();
        SystemConfigurationRepository repo = mock(SystemConfigurationRepository.class);
        when(repo.findAll()).thenReturn(List.of(row));
        SystemConfigService service = new SystemConfigService(repo, mock(SystemConfigurationChangeLogRepository.class),
                mock(UserRepository.class), null, null, null);
        service.refreshCache();
        return service;
    }

    private static OffsetDateTime cutoffUsed(SystemConfigService config) {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);
        when(repository.deleteReviewedBefore(any())).thenReturn(2);
        int deleted = new IncidentDeadLetterRetentionService(repository, config).purgeExpiredReviewed(NOW);
        assertEquals(2, deleted);
        ArgumentCaptor<OffsetDateTime> captor = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(repository).deleteReviewedBefore(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("Mốc cắt = now - số ngày đọc từ cấu hình; đổi cấu hình thì mốc cắt đổi theo")
    void cutoff_followsConfiguredDays() {
        SystemConfigService fortyFive = configWith("45", 7, 365);
        SystemConfigService ten = configWith("10", 7, 365);

        OffsetDateTime cutoffA = cutoffUsed(fortyFive);
        OffsetDateTime cutoffB = cutoffUsed(ten);

        assertEquals(NOW.minusDays(fortyFive.getIntWithinBounds(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS)), cutoffA);
        assertEquals(NOW.minusDays(ten.getIntWithinBounds(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS)), cutoffB);
        assertNotEquals(cutoffA, cutoffB);
    }

    @Test
    @DisplayName("Giá trị ngoài khoảng min/max trong DB -> dùng mặc định của ConfigKey (getIntWithinBounds)")
    void outOfBounds_usesConfigKeyDefault() {
        int fallback = Integer.parseInt(ConfigKey.INCIDENT_DEAD_LETTER_RETENTION_DAYS.getDefaultValue());

        assertEquals(NOW.minusDays(fallback), cutoffUsed(configWith("3", 7, 365)));
        assertEquals(NOW.minusDays(fallback), cutoffUsed(configWith("400", 7, 365)));
    }

    @Test
    @DisplayName("Giá trị < 1 (dòng cấu hình thiếu min/max) -> cảnh báo và bỏ qua lần dọn, không xóa gì")
    void nonPositive_skipsPurge() {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);

        int deleted = new IncidentDeadLetterRetentionService(repository, configWith("0", null, null)).purgeExpiredReviewed(NOW);

        assertEquals(0, deleted);
        verify(repository, never()).deleteReviewedBefore(any());
    }
}
