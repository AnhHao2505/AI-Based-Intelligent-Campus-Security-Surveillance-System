package com.fa26se040.icss.security;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.service.AuthService;
import com.fa26se040.icss.service.NotificationService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Đổi mật khẩu khi đang đăng nhập (PUT /api/auth/change-password) qua HTTP thật: mọi role đổi được mật khẩu của chính mình,
 * phải đúng mật khẩu hiện tại, mật khẩu mới đạt chính sách và khác mật khẩu cũ, sai nhiều lần thì khoá chung với đăng
 * nhập, ghi audit PASSWORD_CHANGED, không lộ mật khẩu / hash. Cùng bộ mock với AuthLoginIntegrationTest để dùng chung
 * Spring context.
 */
class ChangePasswordIntegrationTest extends AbstractIntegrationTest {

    private static final String URL = "/api/auth/change-password";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    @MockBean private NotificationService notificationService;
    @MockBean private GoogleTokenVerifier googleTokenVerifier;

    private final String oldPassword = "Old" + UUID.randomUUID().toString().substring(0, 8) + "1a";
    private final List<UUID> createdIds = new ArrayList<>();

    @AfterAll
    void cleanUp() {
        for (UUID id : createdIds) {
            userRepository.findById(id).ifPresent(u -> {
                u.setIsActive(false);
                userRepository.save(u);
            });
        }
    }

    private User newUser(Role role) {
        return newUserWithHash(role, passwordEncoder.encode(oldPassword));
    }

    private User newUserWithHash(Role role, String hash) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tag = role.name().toLowerCase(Locale.ROOT);
        User u = userRepository.save(User.builder()
                .email("cp." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("CP-" + suffix)
                .fullName("CP " + tag + " " + suffix)
                .password(hash)
                .role(role)
                .accessLevel(1)
                .isActive(true)
                .build());
        createdIds.add(u.getId());
        return u;
    }

    /** Mật khẩu mới đạt chính sách hiện hành (độ dài đọc từ cấu hình, có chữ và số). */
    private String validNewPassword() {
        int minLength = systemConfigService.getInt(ConfigKey.PASSWORD_MIN_LENGTH);
        StringBuilder sb = new StringBuilder("New1");
        while (sb.length() < minLength + 2) {
            sb.append('x');
        }
        return sb.append(ThreadLocalRandom.current().nextInt(1000, 9999)).toString();
    }

    private MvcResult change(User user, String current, String next) throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("currentPassword", current);
        body.put("newPassword", next);
        var request = put(URL).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        if (user != null) {
            request = request.header("Authorization", "Bearer " + jwtTokenProvider.generateToken(user));
        }
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode json(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String storedHash(User user) {
        return userRepository.findById(user.getId()).orElseThrow().getPassword();
    }

    private List<Map<String, Object>> passwordChangedAudits(User user) {
        return jdbc.queryForList("SELECT target_id, subject_user_id, changed_by, actor_type, new_value::text AS new_json, "
                + "old_value::text AS old_json FROM audit_logs WHERE target_type = 'AUTH' AND action = 'PASSWORD_CHANGED' "
                + "AND target_id = ?", user.getId().toString());
    }

    private int loginStatus(User user, String pwd) throws Exception {
        String ip = "10.61." + ThreadLocalRandom.current().nextInt(256) + "." + (1 + ThreadLocalRandom.current().nextInt(254));
        return mockMvc.perform(post("/api/auth/login").with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", user.getEmail(), "password", pwd))))
                .andReturn().getResponse().getStatus();
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    @DisplayName("Mọi role đổi được mật khẩu của chính mình; đăng nhập bằng mật khẩu mới được, mật khẩu cũ thì không")
    void everyRole_changesOwnPassword(Role role) throws Exception {
        User user = newUser(role);
        String next = validNewPassword();

        MvcResult r = change(user, oldPassword, next);

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(r).path("message").asText()).isEqualTo("Đổi mật khẩu thành công");
        assertThat(passwordEncoder.matches(next, storedHash(user))).isTrue();
        assertThat(loginStatus(user, next)).isEqualTo(200);
        assertThat(loginStatus(user, oldPassword)).isEqualTo(401);
    }

    @Test
    @DisplayName("Thành công: ghi audit PASSWORD_CHANGED của chính người gọi; response và audit không có mật khẩu / hash")
    void success_writesAudit_withoutSecrets() throws Exception {
        User user = newUser(Role.NORMAL_USER);
        String next = validNewPassword();

        MvcResult r = change(user, oldPassword, next);

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String newHash = storedHash(user);
        assertThat(body).doesNotContain(oldPassword, next, newHash, "$2a$", "$2b$", "password\"");

        List<Map<String, Object>> rows = passwordChangedAudits(user);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.get("subject_user_id")).isEqualTo(user.getId());
            assertThat(row.get("changed_by")).isEqualTo(user.getId());
            assertThat(row.get("actor_type")).isEqualTo("USER");
            String snapshot = String.valueOf(row.get("new_json")) + row.get("old_json");
            assertThat(snapshot).contains(user.getEmail());
            assertThat(snapshot).doesNotContain(oldPassword, next, newHash, "$2a$", "$2b$");
        });
    }

    @Test
    @DisplayName("Sai mật khẩu hiện tại: 400, mật khẩu không đổi, không ghi audit PASSWORD_CHANGED, đếm 1 lần sai")
    void wrongCurrentPassword_rejected() throws Exception {
        User user = newUser(Role.GUARD);
        String before = storedHash(user);

        MvcResult r = change(user, oldPassword + "x", validNewPassword());

        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(r).path("message").asText()).isEqualTo(AuthService.CURRENT_PASSWORD_INCORRECT_MESSAGE);
        assertThat(storedHash(user)).isEqualTo(before);
        assertThat(passwordChangedAudits(user)).isEmpty();
        Integer failed = jdbc.queryForObject("SELECT failed_login_count FROM users WHERE id = ?", Integer.class, user.getId());
        assertThat(failed).isEqualTo(1);
    }

    @Test
    @DisplayName("Mật khẩu mới trùng mật khẩu hiện tại: 400, không đổi")
    void sameAsCurrent_rejected() throws Exception {
        String current = validNewPassword();
        User user = newUserWithHash(Role.FACILITY_MANAGER, passwordEncoder.encode(current));
        String before = storedHash(user);

        MvcResult r = change(user, current, current);

        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(r).path("message").asText()).isEqualTo(AuthService.NEW_PASSWORD_SAME_AS_CURRENT_MESSAGE);
        assertThat(storedHash(user)).isEqualTo(before);
        assertThat(passwordChangedAudits(user)).isEmpty();
    }

    @Test
    @DisplayName("Mật khẩu mới không đạt chính sách (ngắn hơn PASSWORD_MIN_LENGTH / thiếu số): 400 với câu nội suy cấu hình")
    void weakNewPassword_rejected() throws Exception {
        User user = newUser(Role.ADMIN);
        String before = storedHash(user);
        int minLength = systemConfigService.getInt(ConfigKey.PASSWORD_MIN_LENGTH);
        String expected = "Mật khẩu mới phải có ít nhất " + minLength + " ký tự, gồm cả chữ cái và chữ số.";

        MvcResult tooShort = change(user, oldPassword, "a1");
        MvcResult noDigit = change(user, oldPassword, "a".repeat(minLength + 2));

        assertThat(tooShort.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(tooShort).path("message").asText()).isEqualTo(expected);
        assertThat(noDigit.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(noDigit).path("message").asText()).isEqualTo(expected);
        assertThat(storedHash(user)).isEqualTo(before);
    }

    @Test
    @DisplayName("Thiếu trường: 400 VALIDATION_ERROR theo từng ô")
    void blankFields_validationError() throws Exception {
        User user = newUser(Role.NORMAL_USER);

        MvcResult r = change(user, "", "");

        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        JsonNode body = json(r);
        assertThat(body.path("errorCode").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(body.path("data").path("currentPassword").asText()).isEqualTo("Vui lòng nhập mật khẩu hiện tại");
        assertThat(body.path("data").path("newPassword").asText()).isEqualTo("Vui lòng nhập mật khẩu mới");
    }

    @Test
    @DisplayName("Chưa đăng nhập: 401")
    void anonymous_unauthorized() throws Exception {
        MvcResult r = change(null, oldPassword, validNewPassword());

        assertThat(r.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("Tài khoản không có mật khẩu cục bộ: luôn 400 NO_LOCAL_PASSWORD, không đếm / khoá / audit, đăng nhập Google vẫn được")
    void accountWithoutLocalPassword_rejectedWithOwnCode_neverCounted() throws Exception {
        User user = newUserWithHash(Role.NORMAL_USER, null);
        int attempts = systemConfigService.getInt(ConfigKey.LOGIN_MAX_FAILED_ATTEMPTS) + 2;

        for (int i = 0; i < attempts; i++) {
            MvcResult r = change(user, "anything1", validNewPassword());
            assertThat(r.getResponse().getStatus()).isEqualTo(400);
            assertThat(json(r).path("errorCode").asText()).isEqualTo("NO_LOCAL_PASSWORD");
            assertThat(json(r).path("message").asText()).isEqualTo(AuthService.NO_LOCAL_PASSWORD_MESSAGE);
        }

        assertThat(storedHash(user)).isNull();
        assertThat(passwordChangedAudits(user)).isEmpty();
        Integer failed = jdbc.queryForObject("SELECT failed_login_count FROM users WHERE id = ?", Integer.class, user.getId());
        assertThat(failed).isZero();
        Integer lockedUntil = jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id = ? AND login_locked_until IS NOT NULL",
                Integer.class, user.getId());
        assertThat(lockedUntil).isZero();
        Integer lockedRows = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target_type = 'AUTH' "
                + "AND action = 'ACCOUNT_LOCKED' AND target_id = ?", Integer.class, user.getId().toString());
        assertThat(lockedRows).isZero();
        Integer tokenVersion = jdbc.queryForObject("SELECT token_version FROM users WHERE id = ?", Integer.class, user.getId());
        assertThat(tokenVersion).isZero();

        GoogleIdToken.Payload payload = new GoogleIdToken.Payload();
        payload.setEmail(user.getEmail());
        payload.setEmailVerified(true);
        when(googleTokenVerifier.verify("tok-google-only")).thenReturn(payload);
        String ip = "10.62." + ThreadLocalRandom.current().nextInt(256) + "." + (1 + ThreadLocalRandom.current().nextInt(254));
        int googleStatus = mockMvc.perform(post("/api/auth/google").with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idToken\":\"tok-google-only\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(googleStatus).isEqualTo(200);
    }

    @Test
    @DisplayName("Sai mật khẩu hiện tại đủ LOGIN_MAX_FAILED_ATTEMPTS lần: khoá chung với đăng nhập, lần sau 429 kể cả đúng mật khẩu")
    void repeatedWrongCurrentPassword_locksLikeLogin() throws Exception {
        User user = newUser(Role.NORMAL_USER);
        int max = systemConfigService.getInt(ConfigKey.LOGIN_MAX_FAILED_ATTEMPTS);

        for (int i = 0; i < max; i++) {
            assertThat(change(user, oldPassword + "x", validNewPassword()).getResponse().getStatus()).isEqualTo(400);
        }
        MvcResult locked = change(user, oldPassword, validNewPassword());

        assertThat(locked.getResponse().getStatus()).isEqualTo(429);
        assertThat(json(locked).path("message").asText()).isEqualTo(AuthService.CHANGE_PASSWORD_LOCKED_MESSAGE);
        assertThat(passwordEncoder.matches(oldPassword, storedHash(user))).isTrue();
        assertThat(loginStatus(user, oldPassword)).isEqualTo(401);
        Integer lockedRows = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target_type = 'AUTH' "
                + "AND action = 'ACCOUNT_LOCKED' AND target_id = ?", Integer.class, user.getId().toString());
        assertThat(lockedRows).isEqualTo(1);
    }

    @Test
    @DisplayName("Đổi đúng sau vài lần sai: xoá bộ đếm như đăng nhập thành công")
    void correctAfterWrong_resetsCounter() throws Exception {
        User user = newUser(Role.GUARD);
        change(user, oldPassword + "x", validNewPassword());

        MvcResult r = change(user, oldPassword, validNewPassword());

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        Integer failed = jdbc.queryForObject("SELECT failed_login_count FROM users WHERE id = ?", Integer.class, user.getId());
        assertThat(failed).isZero();
    }
}
