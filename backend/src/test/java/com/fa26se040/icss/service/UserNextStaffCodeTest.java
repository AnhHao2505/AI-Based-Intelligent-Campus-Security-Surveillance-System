package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.user.NextStaffCodeResponse;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserNextStaffCodeTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private UserService userService;

    @Test
    @DisplayName("FACILITY_MANAGER khi chưa có mã nào -> gợi ý FM001")
    void getNextStaffCode_FacilityManager_Empty_ReturnsFM001() {
        when(userRepository.findActiveUserCodesByPrefix("FM")).thenReturn(List.of());

        NextStaffCodeResponse res = userService.getNextStaffCode(Role.FACILITY_MANAGER);

        assertEquals("FM", res.prefix());
        assertEquals("001", res.suggestedNumber());
        assertEquals("FM001", res.suggestedCode());
    }

    @Test
    @DisplayName("FACILITY_MANAGER có FM-001 và FM002 -> gợi ý FM003")
    void getNextStaffCode_FacilityManager_IncrementsMax() {
        when(userRepository.findActiveUserCodesByPrefix("FM")).thenReturn(List.of("FM-001", "FM002"));

        NextStaffCodeResponse res = userService.getNextStaffCode(Role.FACILITY_MANAGER);

        assertEquals("FM", res.prefix());
        assertEquals("003", res.suggestedNumber());
        assertEquals("FM003", res.suggestedCode());
    }

    @Test
    @DisplayName("GUARD (Bảo vệ) dùng tiền tố SO và tăng theo số lớn nhất hiện có")
    void getNextStaffCode_Guard_UsesSOPrefixAndIncrements() {
        when(userRepository.findActiveUserCodesByPrefix("SO")).thenReturn(List.of("SO001", "SO004", "SO-DEMO"));

        NextStaffCodeResponse res = userService.getNextStaffCode(Role.GUARD);

        assertEquals("SO", res.prefix());
        assertEquals("005", res.suggestedNumber());
        assertEquals("SO005", res.suggestedCode());
    }

    @Test
    @DisplayName("GUARD khi đã có SO999 -> tìm số 3 chữ số trống nhỏ nhất trong 001..999")
    void getNextStaffCode_When999Taken_FindsFirstGap() {
        List<String> codes = new ArrayList<>();
        codes.add("SO001");
        codes.add("SO999");
        when(userRepository.findActiveUserCodesByPrefix("SO")).thenReturn(codes);

        NextStaffCodeResponse res = userService.getNextStaffCode(Role.GUARD);

        assertEquals("SO", res.prefix());
        assertEquals("002", res.suggestedNumber());
        assertEquals("SO002", res.suggestedCode());
    }

    @Test
    @DisplayName("ADMIN hoặc NORMAL_USER không hỗ trợ gợi ý mã cán bộ")
    void getNextStaffCode_UnsupportedRole_Throws() {
        assertThrows(IllegalArgumentException.class, () -> userService.getNextStaffCode(Role.ADMIN));
        assertThrows(IllegalArgumentException.class, () -> userService.getNextStaffCode(Role.NORMAL_USER));
    }
}
