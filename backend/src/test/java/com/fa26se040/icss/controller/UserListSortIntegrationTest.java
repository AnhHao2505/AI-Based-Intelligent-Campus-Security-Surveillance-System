package com.fa26se040.icss.controller;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * GET /api/users với tham số sort trên DB thật (whitelist createdAt / fullName / userCode / email).
 * Fixture 3 tài khoản có thứ tự khác nhau theo fullName, createdAt và password, để phân biệt kết quả:
 * fullName asc = A, B, C; createdAt desc (mặc định) = C, B, A; password asc = B, A, C (không được xảy ra).
 * Lọc theo keyword = suffix để chỉ thấy fixture. @Transactional: rollback sau mỗi test.
 */
@Transactional
class UserListSortIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    private String suffix;
    private User admin;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        OffsetDateTime base = OffsetDateTime.now().minusDays(1).truncatedTo(ChronoUnit.SECONDS);
        user("A", "$2a$10$mmmm", base.plusMinutes(1));
        user("B", "$2a$10$aaaa", base.plusMinutes(2));
        user("C", "$2a$10$zzzz", base.plusMinutes(3));
        admin = userRepository.save(User.builder()
                .userCode("ADM-SORT-" + suffix)
                .fullName("Quản trị sắp xếp")
                .email("adm-sort-" + suffix + "@fpt.edu.vn")
                .role(Role.ADMIN)
                .accessLevel(3)
                .isActive(true)
                .build());
    }

    private void user(String tag, String password, OffsetDateTime createdAt) {
        userRepository.save(User.builder()
                .userCode("SORT-" + tag + "-" + suffix)
                .fullName("Sắp xếp " + tag + " " + suffix)
                .email("sort-" + tag.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .password(password)
                .role(Role.NORMAL_USER)
                .accessLevel(1)
                .isActive(true)
                .createdAt(createdAt)
                .build());
    }

    private MvcResult list(String sort) throws Exception {
        return mockMvc.perform(get("/api/users")
                        .param("keyword", suffix)
                        .param("size", "50")
                        .param("sort", sort)
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(admin)))
                .andReturn();
    }

    private List<String> tags(MvcResult r) throws Exception {
        JsonNode content = objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("users").path("content");
        List<String> out = new ArrayList<>();
        for (JsonNode n : content) {
            String code = n.path("userCode").asText();
            if (code.startsWith("SORT-")) {
                out.add(code.substring(5, 6));
            }
        }
        return out;
    }

    @Test
    @DisplayName("sort=fullName,asc -> 200, thứ tự A, B, C")
    void sortByFullNameAsc() throws Exception {
        MvcResult r = list("fullName,asc");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(tags(r)).containsExactly("A", "B", "C");
    }

    @Test
    @DisplayName("sort=password,asc -> 200, rơi về createdAt,desc (C, B, A), không sắp theo password (B, A, C)")
    void sortByPasswordFallsBackToDefault() throws Exception {
        MvcResult r = list("password,asc");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(tags(r)).containsExactly("C", "B", "A");
    }

    @Test
    @DisplayName("sort=abc,asc (cột không tồn tại) -> 200 với sắp xếp mặc định, không 500")
    void sortByUnknownFieldIsNot500() throws Exception {
        MvcResult r = list("abc,asc");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(tags(r)).containsExactly("C", "B", "A");
    }

    @Test
    @DisplayName("sort=fullName,sideways -> coi là không hợp lệ, rơi về createdAt,desc")
    void invalidDirectionFallsBackToDefault() throws Exception {
        MvcResult r = list("fullName,sideways");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(tags(r)).containsExactly("C", "B", "A");
    }
}
