package com.fa26se040.icss.controller;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.SystemConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReportControllerSecurityIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private SystemConfigService systemConfigService;

    private User guardUser;
    private User normalUser;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        guardUser = userRepository.save(User.builder()
                .userCode("GD-RPT-" + suffix)
                .fullName("Guard Report " + suffix)
                .email("gd-rpt-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(2)
                .isActive(true)
                .build());
        normalUser = userRepository.save(User.builder()
                .userCode("NU-RPT-" + suffix)
                .fullName("Normal Report " + suffix)
                .email("nu-rpt-" + suffix + "@fpt.edu.vn")
                .role(Role.NORMAL_USER)
                .accessLevel(1)
                .isActive(true)
                .build());
    }

    @AfterEach
    void tearDown() {
        userRepository.deleteById(guardUser.getId());
        userRepository.deleteById(normalUser.getId());
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenProvider.generateToken(user);
    }

    @Test
    @DisplayName("V158: REPORT_MAX_RANGE_DAYS mặc định 366 ngày được nạp vào SystemConfigService")
    void v158ReportMaxRangeConfig_loadedWithDefault() {
        systemConfigService.refreshCache();
        assertEquals(366, systemConfigService.getIntWithinBounds(ConfigKey.REPORT_MAX_RANGE_DAYS));
    }

    @Test
    @DisplayName("GUARD được xem báo cáo và tải PDF (200); NORMAL_USER bị chặn (403)")
    void guardAllowed_normalUserForbidden() throws Exception {
        mockMvc.perform(get("/api/reports/security-summary")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200));

        mockMvc.perform(get("/api/reports/download-pdf")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf"));

        mockMvc.perform(get("/api/reports/security-summary")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02")
                        .header("Authorization", bearer(normalUser)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/reports/download-pdf")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02")
                        .header("Authorization", bearer(normalUser)))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Khoảng ngày vượt quá 366 ngày hoặc startDate > endDate trả 400 rõ ràng")
    void invalidOrOversizedDateRange_returns400() throws Exception {
        mockMvc.perform(get("/api/reports/security-summary")
                        .param("startDate", "2025-01-01")
                        .param("endDate", "2026-01-02")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").exists());

        mockMvc.perform(get("/api/reports/download-pdf")
                        .param("startDate", "2025-01-01")
                        .param("endDate", "2026-01-02")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/reports/download-pdf")
                        .param("startDate", "2026-11-05")
                        .param("endDate", "2026-11-01")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isBadRequest());
    }
}
