package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.service.GuardScheduleService;
import com.fa26se040.icss.service.SystemConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** L4 (V154): nhịp 60 giây, chỉ quét khi đủ GUARD_SHIFT_ABSENT_SCAN_MINUTES, đọc lại chu kỳ mỗi nhịp. */
@ExtendWith(MockitoExtension.class)
class GuardShiftAbsentScanJobTest {

    private static final OffsetDateTime T0 = OffsetDateTime.of(2026, 11, 28, 22, 0, 7, 0, ZoneOffset.ofHours(7));

    @Mock private GuardScheduleService guardScheduleService;
    @Mock private SystemConfigService systemConfigService;

    @InjectMocks private GuardShiftAbsentScanJob job;

    @Test
    @DisplayName("Nhịp đầu tiên luôn quét; chưa đủ chu kỳ (3 phút) -> không quét; đủ chu kỳ -> quét")
    void scansOnlyWhenIntervalElapsed() {
        when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_ABSENT_SCAN_MINUTES)).thenReturn(3);

        assertTrue(job.tick(T0));
        assertFalse(job.tick(T0.plusMinutes(1)));
        assertFalse(job.tick(T0.plusMinutes(2)));
        assertTrue(job.tick(T0.plusMinutes(3)));

        verify(guardScheduleService).markOverdueShiftsAbsent(T0);
        verify(guardScheduleService).markOverdueShiftsAbsent(T0.plusMinutes(3));
        verify(guardScheduleService, times(2)).markOverdueShiftsAbsent(any());
        verify(guardScheduleService).completeOverdueCheckedInShifts(T0);
        verify(guardScheduleService).completeOverdueCheckedInShifts(T0.plusMinutes(3));
        verify(guardScheduleService, times(2)).completeOverdueCheckedInShifts(any());
    }

    @Test
    @DisplayName("Sửa chu kỳ trên màn Cấu hình có hiệu lực từ nhịp kế (5 phút -> 1 phút)")
    void intervalReadEveryTick() {
        when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_ABSENT_SCAN_MINUTES)).thenReturn(5, 1);

        assertTrue(job.tick(T0));
        assertFalse(job.tick(T0.plusMinutes(1)));
        assertTrue(job.tick(T0.plusMinutes(2)));
    }

    @Test
    @DisplayName("Quét lỗi -> chỉ ghi log, nhịp vẫn chạy và lần quét vẫn được tính")
    void failureDoesNotKillTick() {
        when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_ABSENT_SCAN_MINUTES)).thenReturn(1);
        when(guardScheduleService.markOverdueShiftsAbsent(any())).thenThrow(new IllegalStateException("DB lỗi"));

        assertTrue(job.tick(T0));
        assertFalse(job.tick(T0.plusSeconds(30)));
        assertTrue(job.tick(T0.plusMinutes(1)));
    }
}
