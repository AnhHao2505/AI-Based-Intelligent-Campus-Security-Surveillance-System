package com.fa26se040.icss.security;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.controller.SystemConfigController;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.service.SystemConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P-MAP-2 (V123 + V191): GET /api/system-configurations/route-settings — tham số ước tính thời gian lộ trình
 * đọc từ application.yml / TechnicalDefaults (WALKING_SPEED_MPS, FLOOR_CHANGE_SECONDS) cho mọi tài khoản đã đăng nhập.
 */
class RouteSettingsEndpointTest extends AbstractIntegrationTest {

    private static final String URL = "/api/system-configurations/route-settings";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private SystemConfigController systemConfigController;

    private final Map<Role, User> users = new EnumMap<>(Role.class);

    private User user(Role role) {
        return users.computeIfAbsent(role, r -> {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            return userRepository.save(User.builder()
                    .userCode("RTE-" + r.name().substring(0, 3) + "-" + suffix)
                    .email("route.settings." + r.name().toLowerCase() + "." + suffix + "@fpt.edu.vn")
                    .fullName("Route Settings " + r.name())
                    .role(r)
                    .accessLevel(3)
                    .isActive(true)
                    .build());
        });
    }

    private String bearer(Role role) {
        return "Bearer " + jwtTokenProvider.generateToken(user(role));
    }

    @AfterEach
    void restoreConfig() {
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigController);
        ReflectionTestUtils.setField(target, "walkingSpeedMps", TechnicalDefaults.WALKING_SPEED_MPS);
        ReflectionTestUtils.setField(target, "floorChangeSeconds", TechnicalDefaults.FLOOR_CHANGE_SECONDS);
        for (User u : users.values()) {
            u.setIsActive(false);
            userRepository.save(u);
        }
        users.clear();
    }

    @Test
    @DisplayName("Không token → 401")
    void noToken_unauthorized() throws Exception {
        mockMvc.perform(get(URL)).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Mặc định TechnicalDefaults; GUARD (và mọi vai trò) → 200, đúng 2 giá trị, không lộ trường khác")
    void guardReadsDefaults() throws Exception {
        mockMvc.perform(get(URL).header("Authorization", bearer(Role.GUARD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.walkingSpeedMps").value(TechnicalDefaults.WALKING_SPEED_MPS))
                .andExpect(jsonPath("$.data.floorChangeSeconds").value(TechnicalDefaults.FLOOR_CHANGE_SECONDS))
                .andExpect(jsonPath("$.data.configKey").doesNotExist());
        for (Role role : Role.values()) {
            mockMvc.perform(get(URL).header("Authorization", bearer(role))).andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("Đổi cấu hình walkingSpeedMps / floorChangeSeconds → phản hồi đổi ngay")
    void configChange_reflectedImmediately() throws Exception {
        Object target = AopTestUtils.getUltimateTargetObject(systemConfigController);
        ReflectionTestUtils.setField(target, "walkingSpeedMps", 1.2);
        ReflectionTestUtils.setField(target, "floorChangeSeconds", 30);
        mockMvc.perform(get(URL).header("Authorization", bearer(Role.GUARD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.walkingSpeedMps").value(1.2))
                .andExpect(jsonPath("$.data.floorChangeSeconds").value(30));
    }

    @Test
    @DisplayName("V191: 2 khoá route không còn trong system_configurations mà dùng hằng số TechnicalDefaults")
    void migrationRemovedFromDb() {
        var all = systemConfigService.getAll();
        org.assertj.core.api.Assertions.assertThat(all)
                .noneMatch(c -> c.configKey().equals("WALKING_SPEED_MPS") || c.configKey().equals("FLOOR_CHANGE_SECONDS"));
        org.assertj.core.api.Assertions.assertThat(TechnicalDefaults.WALKING_SPEED_MPS).isEqualTo(1.45);
        org.assertj.core.api.Assertions.assertThat(TechnicalDefaults.FLOOR_CHANGE_SECONDS).isEqualTo(14);
    }
}
