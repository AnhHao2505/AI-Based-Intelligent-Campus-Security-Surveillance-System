package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.GuardShift;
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
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** V93 (BR-DSP-02, BR-GB-07): IncidentRecipientResolver.findDispatchCandidates; V155 không còn lọc vị trí trực. */
@ExtendWith(MockitoExtension.class)
class IncidentRecipientResolverDispatchTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 1);
    private static final OffsetDateTime NOW = OffsetDateTime.of(TODAY, LocalTime.of(10, 0), ZoneOffset.ofHours(7));
    private static final Building ALPHA = Building.builder().id(UUID.randomUUID()).name("Tòa Alpha").build();
    private static final Building BETA = Building.builder().id(UUID.randomUUID()).name("Tòa Beta").build();
    private static final Predicate<UUID> ALL_MOBILE = id -> true;

    @Mock
    private OnDutyGuardQueryRepository onDutyGuardQueryRepository;

    @Mock
    private SystemConfigService systemConfigService;

    @InjectMocks
    private IncidentRecipientResolver resolver;

    @BeforeEach
    void stubCheckInWindow() {
        lenient().when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES)).thenReturn(5);
    }

    private static User guard(String code) {
        return User.builder().id(UUID.randomUUID()).userCode(code).fullName("Bảo vệ " + code).role(Role.GUARD).build();
    }

    private static GuardShift shift(User guard, Building building) {
        return GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard)
                .building(building)
                .shiftDate(TODAY)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(8, 0))
                .endTime(LocalTime.of(12, 0))
                .status(ShiftStatus.CHECKED_IN)
                .build();
    }

    private void given(GuardShift... shifts) {
        when(onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                eq(IncidentRecipientResolver.ACTIVE_ASSIGNED_STATUSES), any(), any()))
                .thenReturn(List.of(shifts));
    }

    @Test
    @DisplayName("BR-GB-07: chỉ bảo vệ có ca ở toà của sự cố; ca không có toà bị loại")
    void onlySameBuilding() {
        User a = guard("A");
        User b = guard("B");
        User noBuilding = guard("C");
        given(shift(a, ALPHA), shift(b, BETA), shift(noBuilding, null));

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), null, Set.of(), ALL_MOBILE);

        assertEquals(List.of(a), result);
    }

    @Test
    @DisplayName("Toà của sự cố null (khu không gắn tầng) -> không có ứng viên, không truy vấn ca")
    void nullIncidentBuilding_empty() {
        List<User> result = resolver.findDispatchCandidates(NOW, null, null, Set.of(), ALL_MOBILE);
        assertTrue(result.isEmpty());
        verifyNoInteractions(onDutyGuardQueryRepository);
    }

    @Test
    @DisplayName("X10: chỉ bảo vệ có phiên mobile")
    void onlyMobileSession() {
        User mobile = guard("M");
        User webOnly = guard("W");
        given(shift(mobile, ALPHA), shift(webOnly, ALPHA));

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), null, Set.of(),
                id -> id.equals(mobile.getId()));

        assertEquals(List.of(mobile), result);
    }

    @Test
    @DisplayName("BR-DSP-02: loại người bận / có lời mời chờ (excluded) và người bị nhận diện trong sự cố")
    void excludesBusyAndSubject() {
        User free = guard("FREE");
        User busy = guard("BUSY");
        User subject = guard("nv001");
        given(shift(free, ALPHA), shift(busy, ALPHA), shift(subject, ALPHA));

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), " NV001 ", Set.of(busy.getId()),
                ALL_MOBILE);

        assertEquals(List.of(free), result);
    }

    @Test
    @DisplayName("V155 (F1): không còn lọc vị trí trực -> mọi bảo vệ cùng toà, có phiên mobile đều là ứng viên, giữ thứ tự ca")
    void noDutyPostFilter() {
        User first = guard("P");
        User second = guard("G");
        User third = guard("CR");
        given(shift(first, ALPHA), shift(second, ALPHA), shift(third, ALPHA));

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), null, Set.of(), ALL_MOBILE);

        assertEquals(List.of(first, second, third), result);
    }

    @Test
    @DisplayName("C1: ca SCHEDULED còn trong khung nhận ca là ứng viên; SCHEDULED đã quá start + N thì không")
    void scheduledWithinCheckInWindow_isCandidate() {
        User arriving = guard("ARR");
        User late = guard("LATE");
        GuardShift arrivingShift = shift(arriving, ALPHA);
        arrivingShift.setStatus(ShiftStatus.SCHEDULED);
        arrivingShift.setStartTime(LocalTime.of(10, 3));
        GuardShift lateShift = shift(late, ALPHA);
        lateShift.setStatus(ShiftStatus.SCHEDULED);
        lateShift.setStartTime(LocalTime.of(9, 50));
        given(arrivingShift, lateShift);

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), null, Set.of(), ALL_MOBILE);

        assertEquals(List.of(arriving), result);
    }

    @Test
    @DisplayName("Ca đã quá giờ hoặc tài khoản bị vô hiệu hoá -> loại như findOnDutyGuards")
    void offShiftOrInactive_excluded() {
        User onDuty = guard("ON");
        User inactive = guard("OFF");
        inactive.setIsActive(false);
        GuardShift ended = shift(guard("END"), ALPHA);
        ended.setStartTime(LocalTime.of(6, 0));
        ended.setEndTime(LocalTime.of(9, 0));
        given(shift(onDuty, ALPHA), shift(inactive, ALPHA), ended);

        List<User> result = resolver.findDispatchCandidates(NOW, ALPHA.getId(), null, Set.of(), ALL_MOBILE);

        assertEquals(List.of(onDuty), result);
    }
}
