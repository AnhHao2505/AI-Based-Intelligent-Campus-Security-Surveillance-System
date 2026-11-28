package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.OnDutyGuardQueryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * BR-IE-02 (C1): bảo vệ đang trực = tài khoản hoạt động và có ca CHECKED_IN với start − N ≤ now &lt; end, hoặc ca SCHEDULED
 * với start − N ≤ now ≤ start + N (N = GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES, giờ Việt Nam), kể cả ca qua đêm; mỗi bảo vệ
 * một lần. Query hỏi cả SCHEDULED và CHECKED_IN của hôm qua và hôm nay; lọc khung giờ ở {@link IncidentRecipientResolver#isOnShift}.
 */
@ExtendWith(MockitoExtension.class)
class IncidentRecipientResolverTest {

    private static final ZoneOffset VN = ZoneOffset.ofHours(7);
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 17);
    private static final LocalDate YESTERDAY = TODAY.minusDays(1);
    private static final int WINDOW = 5;

    @Mock
    private OnDutyGuardQueryRepository onDutyGuardQueryRepository;

    @Mock
    private SystemConfigService systemConfigService;

    @InjectMocks
    private IncidentRecipientResolver resolver;

    @BeforeEach
    void stubCheckInWindow() {
        lenient().when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES))
                .thenReturn(WINDOW);
    }

    private static User guard(String name) {
        return User.builder().id(UUID.randomUUID()).fullName(name).role(Role.GUARD).build();
    }

    private static GuardShift shift(User guard, LocalDate date, String start, String end, ShiftStatus status) {
        return GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard)
                .shiftDate(date)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.parse(start))
                .endTime(LocalTime.parse(end))
                .status(status)
                .build();
    }

    private static OffsetDateTime vnTime(LocalDate date, String time) {
        return OffsetDateTime.of(date, LocalTime.parse(time), VN);
    }

    private void givenCheckedInShifts(GuardShift... shifts) {
        givenActiveShifts(shifts);
    }

    /** Ca SCHEDULED / CHECKED_IN của hôm qua và hôm nay mà findOnDutyGuards đọc. */
    private void givenActiveShifts(GuardShift... shifts) {
        when(onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                eq(IncidentRecipientResolver.ACTIVE_ASSIGNED_STATUSES), any(), any()))
                .thenReturn(List.of(shifts));
    }

    /** Ca SCHEDULED / CHECKED_IN của một bảo vệ mà isGuardOnShift đọc. */
    private void givenGuardShifts(User guard, GuardShift... shifts) {
        when(onDutyGuardQueryRepository.findByGuardIdAndStatusInAndShiftDateBetween(
                eq(guard.getId()), eq(IncidentRecipientResolver.ACTIVE_ASSIGNED_STATUSES), any(), any()))
                .thenReturn(List.of(shifts));
    }

    private static LocalDateTime local(LocalDate date, String time) {
        return LocalDateTime.of(date, LocalTime.parse(time));
    }

    @Test
    @DisplayName("CHECKED_IN trong khung giờ -> có")
    void checkedInWithinWindow_included() {
        User a = guard("A");
        givenCheckedInShifts(shift(a, TODAY, "08:00", "12:00", ShiftStatus.CHECKED_IN));

        List<User> result = resolver.findOnDutyGuards(vnTime(TODAY, "10:00"));

        assertEquals(List.of(a), result);
    }

    @Test
    @DisplayName("Mốc kết thúc không tính: đúng giờ hết ca -> không")
    void endTimeExclusive() {
        givenCheckedInShifts(shift(guard("A"), TODAY, "08:00", "12:00", ShiftStatus.CHECKED_IN));

        assertTrue(resolver.findOnDutyGuards(vnTime(TODAY, "12:00")).isEmpty());
    }

    @Test
    @DisplayName("C1: hỏi ca SCHEDULED và CHECKED_IN của hôm nay và hôm qua (giờ Việt Nam)")
    void scheduledAndCheckedInShiftsOfTodayAndYesterdayAreQueried() {
        givenActiveShifts();

        // 19:00 UTC ngày 16 = 02:00 ngày 17 giờ Việt Nam -> "hôm nay" là ngày 17
        resolver.findOnDutyGuards(OffsetDateTime.of(YESTERDAY, LocalTime.of(19, 0), ZoneOffset.UTC));

        verify(onDutyGuardQueryRepository).findByStatusInAndShiftDateBetween(
                Set.of(ShiftStatus.SCHEDULED, ShiftStatus.CHECKED_IN), YESTERDAY, TODAY);
    }

    @Test
    @DisplayName("C1: SCHEDULED tại start − N, start + N, start + N + 1 phút -> có, có, không")
    void scheduledWithinCheckInWindowOnly() {
        GuardShift scheduled = shift(guard("A"), TODAY, "06:00", "14:00", ShiftStatus.SCHEDULED);

        assertTrue(IncidentRecipientResolver.isOnShift(scheduled, local(TODAY, "05:55"), WINDOW));
        assertTrue(IncidentRecipientResolver.isOnShift(scheduled, local(TODAY, "06:05"), WINDOW));
        assertFalse(IncidentRecipientResolver.isOnShift(scheduled, local(TODAY, "06:06"), WINDOW));
        assertFalse(IncidentRecipientResolver.isOnShift(scheduled, local(TODAY, "05:54"), WINDOW));
    }

    @Test
    @DisplayName("C1: findOnDutyGuards giữ SCHEDULED còn trong khung nhận ca, bỏ SCHEDULED đã quá start + N")
    void findOnDutyGuards_scheduledInsideWindowIncluded_overdueExcluded() {
        User early = guard("Đến sớm, chưa nhận ca");
        User overdue = guard("Quá giờ nhận ca");
        givenActiveShifts(
                shift(early, TODAY, "10:00", "14:00", ShiftStatus.SCHEDULED),
                shift(overdue, TODAY, "09:50", "14:00", ShiftStatus.SCHEDULED));

        assertEquals(List.of(early), resolver.findOnDutyGuards(vnTime(TODAY, "09:57")));
    }

    @Test
    @DisplayName("C1: CHECKED_IN lúc 21:56 cho ca 22:00 (N = 5) -> có")
    void checkedInBeforeStartWithinWindow_included() {
        User a = guard("A");
        GuardShift night = shift(a, TODAY, "22:00", "06:00", ShiftStatus.CHECKED_IN);

        assertTrue(IncidentRecipientResolver.isOnShift(night, local(TODAY, "21:56"), WINDOW));
        givenActiveShifts(night);
        assertEquals(List.of(a), resolver.findOnDutyGuards(vnTime(TODAY, "21:56")));
    }

    @Test
    @DisplayName("C1: ca đêm CHECKED_IN, 05:59 hôm sau -> có; 06:00 hôm sau -> không")
    void overnightCheckedIn_endsNextDayExclusive() {
        GuardShift night = shift(guard("A"), YESTERDAY, "22:00", "06:00", ShiftStatus.CHECKED_IN);

        assertTrue(IncidentRecipientResolver.isOnShift(night, local(TODAY, "05:59"), WINDOW));
        assertFalse(IncidentRecipientResolver.isOnShift(night, local(TODAY, "06:00"), WINDOW));
    }

    @Test
    @DisplayName("C1: trạng thái khác SCHEDULED / CHECKED_IN -> không")
    void otherStatuses_notOnShift() {
        for (ShiftStatus status : List.of(ShiftStatus.ABSENT, ShiftStatus.COMPLETED, ShiftStatus.CANCELLED)) {
            GuardShift s = shift(guard("A"), TODAY, "06:00", "14:00", status);
            assertFalse(IncidentRecipientResolver.isOnShift(s, local(TODAY, "06:00"), WINDOW), status.name());
        }
    }

    @Test
    @DisplayName("C1 isGuardOnShift: CHECKED_IN trong khung -> có; tài khoản bị khoá dù có ca CHECKED_IN -> không, không truy vấn ca")
    void isGuardOnShift_activeVsLocked() {
        User active = guard("Đang hoạt động");
        givenGuardShifts(active, shift(active, TODAY, "06:00", "14:00", ShiftStatus.CHECKED_IN));
        assertTrue(resolver.isGuardOnShift(active, vnTime(TODAY, "10:00")));

        User locked = guard("Bị khoá");
        locked.setIsActive(false);
        assertFalse(resolver.isGuardOnShift(locked, vnTime(TODAY, "10:00")));

        User softDeleted = guard("Đã xoá mềm");
        softDeleted.setDeletedAt(vnTime(YESTERDAY, "09:00"));
        assertFalse(resolver.isGuardOnShift(softDeleted, vnTime(TODAY, "10:00")));

        verify(onDutyGuardQueryRepository).findByGuardIdAndStatusInAndShiftDateBetween(
                active.getId(), Set.of(ShiftStatus.SCHEDULED, ShiftStatus.CHECKED_IN), YESTERDAY, TODAY);
        org.mockito.Mockito.verifyNoMoreInteractions(onDutyGuardQueryRepository);
    }

    @Test
    @DisplayName("C1 isGuardOnShift: SCHEDULED đã quá start + N, chưa nhận ca -> không; ca đêm hôm qua CHECKED_IN lúc 02:00 -> có")
    void isGuardOnShift_overdueScheduledFalse_overnightTrue() {
        User late = guard("Chưa nhận ca");
        givenGuardShifts(late, shift(late, TODAY, "06:00", "14:00", ShiftStatus.SCHEDULED));
        assertFalse(resolver.isGuardOnShift(late, vnTime(TODAY, "06:06")));

        User night = guard("Ca đêm");
        givenGuardShifts(night, shift(night, YESTERDAY, "22:00", "06:00", ShiftStatus.CHECKED_IN));
        assertTrue(resolver.isGuardOnShift(night, vnTime(TODAY, "02:00")));
    }

    @Test
    @DisplayName("CHECKED_IN từ hôm qua đã hết giờ (quên trả ca) -> không")
    void stuckCheckedInFromYesterday_excluded() {
        givenCheckedInShifts(shift(guard("A"), YESTERDAY, "08:00", "16:00", ShiftStatus.CHECKED_IN));

        assertTrue(resolver.findOnDutyGuards(vnTime(TODAY, "10:00")).isEmpty());
    }

    @Test
    @DisplayName("Ca qua đêm 22:00–06:00 (ngày ca hôm qua) lúc 02:00 -> có")
    void overnightShiftAt0200_included() {
        User a = guard("A");
        givenCheckedInShifts(shift(a, YESTERDAY, "22:00", "06:00", ShiftStatus.CHECKED_IN));

        assertEquals(List.of(a), resolver.findOnDutyGuards(vnTime(TODAY, "02:00")));
    }

    @Test
    @DisplayName("Ca qua đêm 22:00–06:00: 23:00 cùng ngày ca -> có; 07:00 hôm sau -> không")
    void overnightShiftBoundaries() {
        User a = guard("A");
        givenCheckedInShifts(shift(a, TODAY, "22:00", "06:00", ShiftStatus.CHECKED_IN));
        assertEquals(List.of(a), resolver.findOnDutyGuards(vnTime(TODAY, "23:00")));

        givenCheckedInShifts(shift(a, YESTERDAY, "22:00", "06:00", ShiftStatus.CHECKED_IN));
        assertTrue(resolver.findOnDutyGuards(vnTime(TODAY, "07:00")).isEmpty());
    }

    @Test
    @DisplayName("Bảo vệ bị vô hiệu hoá / xoá mềm còn ca CHECKED_IN trong khung giờ -> không")
    void inactiveOrSoftDeletedGuard_excluded() {
        User active = guard("Đang hoạt động");
        User disabled = guard("Bị vô hiệu hoá");
        disabled.setIsActive(false);
        User softDeleted = guard("Đã xoá mềm");
        softDeleted.setDeletedAt(vnTime(YESTERDAY, "09:00"));
        givenCheckedInShifts(
                shift(disabled, TODAY, "08:00", "12:00", ShiftStatus.CHECKED_IN),
                shift(active, TODAY, "08:00", "12:00", ShiftStatus.CHECKED_IN),
                shift(softDeleted, TODAY, "08:00", "12:00", ShiftStatus.CHECKED_IN));

        assertEquals(List.of(active), resolver.findOnDutyGuards(vnTime(TODAY, "10:00")));
    }

    @Test
    @DisplayName("2 ca trùng của cùng bảo vệ -> 1 lần")
    void overlappingShiftsOfSameGuard_once() {
        User a = guard("A");
        User b = guard("B");
        givenCheckedInShifts(
                shift(a, TODAY, "06:00", "14:00", ShiftStatus.CHECKED_IN),
                shift(b, TODAY, "08:00", "16:00", ShiftStatus.CHECKED_IN),
                shift(a, TODAY, "09:00", "17:00", ShiftStatus.CHECKED_IN));

        assertEquals(List.of(a, b), resolver.findOnDutyGuards(vnTime(TODAY, "10:00")));
    }

    @Test
    @DisplayName("findAssignedGuardsAt: chỉ bảo vệ được phân công (SCHEDULED/CHECKED_IN) trong ca mới nhận cảnh báo")
    void findAssignedGuardsAt_onlyAssignedGuardsWithinShift() {
        User guardAn = guard("Nguyễn Văn An");
        when(onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                eq(Set.of(ShiftStatus.SCHEDULED, ShiftStatus.CHECKED_IN)), any(), any()))
                .thenReturn(List.of(
                        shift(guardAn, TODAY, "06:00", "14:00", ShiftStatus.SCHEDULED)));

        assertEquals(List.of(guardAn), resolver.findAssignedGuardsAt(vnTime(TODAY, "09:50")));
        assertTrue(resolver.findAssignedGuardsAt(vnTime(TODAY, "14:00")).isEmpty());
        assertTrue(resolver.findAssignedGuardsAt(vnTime(TODAY, "05:59")).isEmpty());
    }

    @Test
    @DisplayName("filterIncidentsForAssignedShifts: chỉ giữ sự cố phát sinh trong ca được phân công")
    void filterIncidentsForAssignedShifts_filtersByShiftWindowAndStatus() {
        User guardAn = guard("Nguyễn Văn An");
        User guardDemo = guard("Bảo Vệ Trong Ca (Demo)");

        SecurityIncident insideMorning = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .detectedAt(vnTime(TODAY, "09:30"))
                .build();
        SecurityIncident outsideAfternoon = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .detectedAt(vnTime(TODAY, "15:00"))
                .build();
        SecurityIncident overnightAlert = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .detectedAt(vnTime(TODAY, "02:00"))
                .build();

        when(onDutyGuardQueryRepository.findByGuardIdAndStatusInAndShiftDateBetween(
                eq(guardAn.getId()), eq(IncidentRecipientResolver.ASSIGNED_SHIFT_STATUSES), any(), any()))
                .thenReturn(List.of(
                        shift(guardAn, TODAY, "06:00", "14:00", ShiftStatus.SCHEDULED),
                        shift(guardAn, YESTERDAY, "22:00", "06:00", ShiftStatus.COMPLETED)));
        when(onDutyGuardQueryRepository.findByGuardIdAndStatusInAndShiftDateBetween(
                eq(guardDemo.getId()), eq(IncidentRecipientResolver.ASSIGNED_SHIFT_STATUSES), any(), any()))
                .thenReturn(List.of());

        List<SecurityIncident> all = List.of(insideMorning, outsideAfternoon, overnightAlert);

        assertEquals(List.of(insideMorning, overnightAlert),
                resolver.filterIncidentsForAssignedShifts(all, guardAn.getId()));
        assertTrue(resolver.filterIncidentsForAssignedShifts(all, guardDemo.getId()).isEmpty());
    }
}
