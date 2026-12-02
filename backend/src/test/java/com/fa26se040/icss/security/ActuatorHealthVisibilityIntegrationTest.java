package com.fa26se040.icss.security;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * PR #321: management.endpoint.health.show-details = when-authorized, roles = ADMIN.
 * GET /actuator/health luôn 200 + status UP cho healthcheck (Dockerfile, script NFR); chỉ ADMIN thấy components
 * (db, diskSpace...). Người chưa đăng nhập và các role khác chỉ nhận đúng {"status":"UP"}.
 */
class ActuatorHealthVisibilityIntegrationTest extends AbstractIntegrationTest {

    private static final String HEALTH = "/actuator/health";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;

    private final List<UUID> createdIds = new ArrayList<>();

    @AfterAll
    void cleanUp() {
        userRepository.deleteAllById(createdIds);
    }

    private User newUser(Role role) {
        String tag = role.name().toLowerCase(Locale.ROOT);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User saved = userRepository.save(User.builder()
                .email("act." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("ACT-" + role.name() + "-" + suffix)
                .fullName("Actuator " + tag + " " + suffix)
                .role(role)
                .accessLevel(1)
                .isActive(true)
                .build());
        createdIds.add(saved.getId());
        return saved;
    }

    /** Gọi health (kèm Bearer nếu có user), bắt buộc HTTP 200 và status UP, trả body JSON. */
    private JsonNode healthAs(User user) throws Exception {
        MockHttpServletRequestBuilder request = get(HEALTH);
        if (user != null) {
            request.header("Authorization", "Bearer " + jwtTokenProvider.generateToken(user));
        }
        MvcResult result = mockMvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("status").asText()).isEqualTo("UP");
        return body;
    }

    private static void assertStatusOnly(JsonNode body) {
        assertThat(body.size()).as("chỉ có trường status, không có components / details").isEqualTo(1);
        assertThat(body.has("components")).isFalse();
        assertThat(body.has("details")).isFalse();
    }

    @Test
    @DisplayName("Chưa đăng nhập: 200, chỉ {\"status\":\"UP\"}")
    void anonymous_statusOnly() throws Exception {
        assertStatusOnly(healthAs(null));
    }

    @ParameterizedTest(name = "{0}: 200, chỉ '{'\"status\":\"UP\"'}'")
    @EnumSource(value = Role.class, names = {"NORMAL_USER", "FACILITY_MANAGER", "GUARD"})
    void nonAdminRoles_statusOnly(Role role) throws Exception {
        assertStatusOnly(healthAs(newUser(role)));
    }

    @Test
    @DisplayName("ADMIN: 200, thấy components (có db)")
    void admin_seesComponents() throws Exception {
        JsonNode body = healthAs(newUser(Role.ADMIN));
        assertThat(body.has("components")).isTrue();
        assertThat(body.path("components").path("db").path("status").asText()).isEqualTo("UP");
    }
}
