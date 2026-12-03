package com.fa26se040.icss.security;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.PasswordResetToken;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.PasswordResetTokenRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.service.NotificationService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * V160: đổi mật khẩu (PUT /api/auth/change-password) hoặc đặt lại mật khẩu qua link (PUT /api/auth/reset-password) làm
 * mọi JWT phát trước đó của tài khoản mất hiệu lực (users.token_version tăng, claim "tv" không còn khớp). Cùng bộ mock với
 * AuthLoginIntegrationTest để dùng chung Spring context. Không in token ra log.
 */
class TokenRevocationIntegrationTest extends AbstractIntegrationTest {

    /** Endpoint cần đăng nhập (anyRequest().authenticated()), mọi role gọi được. */
    private static final String PROTECTED_URL = "/api/notifications/unread-count";
    private static final String ME_URL = "/api/auth/me";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordResetTokenRepository passwordResetTokenRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    @MockBean private NotificationService notificationService;
    @MockBean private GoogleTokenVerifier googleTokenVerifier;

    @Value("${app.jwt.secret}")
    private String jwtSecret;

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
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User u = userRepository.save(User.builder()
                .email("tv." + role.name().toLowerCase() + "." + suffix + "@fpt.edu.vn")
                .userCode("TV-" + suffix)
                .fullName("TV " + suffix)
                .password(passwordEncoder.encode(oldPassword))
                .role(role)
                .accessLevel(1)
                .isActive(true)
                .build());
        createdIds.add(u.getId());
        return u;
    }

    private String validNewPassword() {
        int minLength = systemConfigService.getInt(ConfigKey.PASSWORD_MIN_LENGTH);
        StringBuilder sb = new StringBuilder("New1");
        while (sb.length() < minLength + 2) {
            sb.append('x');
        }
        return sb.append(ThreadLocalRandom.current().nextInt(1000, 9999)).toString();
    }

    /** IP riêng mỗi lời gọi để không chạm giới hạn theo IP (AuthIpRateLimiter) của các test khác. */
    private static MockHttpServletRequestBuilder fromUniqueIp(MockHttpServletRequestBuilder builder) {
        String ip = "10.160." + ThreadLocalRandom.current().nextInt(1, 255) + "." + ThreadLocalRandom.current().nextInt(1, 255);
        return builder.with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    private int status(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private MvcResult changePassword(String token, String current, String next) throws Exception {
        return mockMvc.perform(put("/api/auth/change-password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("currentPassword", current, "newPassword", next))))
                .andReturn();
    }

    private MvcResult login(String email, String password) throws Exception {
        return mockMvc.perform(fromUniqueIp(post("/api/auth/login"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andReturn();
    }

    private JsonNode json(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int dbTokenVersion(User user) {
        Integer v = jdbc.queryForObject("SELECT token_version FROM users WHERE id = ?", Integer.class, user.getId());
        return v != null ? v : -1;
    }

    /** Token phát trước V160: không có claim "tv", ký bằng cùng khoá của hệ thống. */
    private String legacyTokenWithoutVersion(User user) {
        Date now = new Date();
        return Jwts.builder()
                .subject(user.getId().toString())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .claim("fullName", user.getFullName())
                .issuedAt(now)
                .expiration(new Date(now.getTime() + 3_600_000L))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    @Test
    @DisplayName("V160: đổi mật khẩu -> mọi token cũ bị 401; token mới trong response dùng được ngay, mang phiên bản mới")
    void changePassword_RevokesOldTokens_ReturnsWorkingNewToken() throws Exception {
        User user = newUser(Role.NORMAL_USER);
        String tabToken = jwtTokenProvider.generateToken(user);
        String otherDeviceToken = jwtTokenProvider.generateToken(user);
        assertThat(status(PROTECTED_URL, tabToken)).isEqualTo(200);
        assertThat(dbTokenVersion(user)).isZero();

        MvcResult result = changePassword(tabToken, oldPassword, validNewPassword());

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = json(result).path("data");
        String newToken = data.path("accessToken").asText();
        assertThat(newToken).isNotBlank().isNotEqualTo(tabToken);
        assertThat(data.path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(data.path("expiresIn").asLong()).isPositive();
        assertThat(dbTokenVersion(user)).isEqualTo(1);
        assertThat(jwtTokenProvider.getTokenVersionFromToken(newToken)).isEqualTo(1);

        // Token cũ (tab đang dùng và thiết bị khác) bị từ chối như token không hợp lệ
        assertThat(status(PROTECTED_URL, tabToken)).isEqualTo(401);
        assertThat(status(PROTECTED_URL, otherDeviceToken)).isEqualTo(401);
        assertThat(status(ME_URL, otherDeviceToken)).isEqualTo(401);
        // Token cũ cũng không đổi được mật khẩu lần nữa
        assertThat(changePassword(otherDeviceToken, oldPassword, validNewPassword()).getResponse().getStatus())
                .isEqualTo(401);
        // Token mới dùng được ngay
        assertThat(status(PROTECTED_URL, newToken)).isEqualTo(200);
        assertThat(json(mockMvc.perform(get(ME_URL).header("Authorization", "Bearer " + newToken)).andReturn())
                .path("data").path("email").asText()).isEqualTo(user.getEmail());
    }

    @Test
    @DisplayName("V160: đổi mật khẩu thất bại (sai mật khẩu hiện tại) -> không tăng phiên bản, token cũ vẫn dùng được")
    void changePassword_Failure_KeepsTokens() throws Exception {
        User user = newUser(Role.GUARD);
        String token = jwtTokenProvider.generateToken(user);

        assertThat(changePassword(token, "Wrong" + oldPassword, validNewPassword()).getResponse().getStatus()).isEqualTo(400);

        assertThat(dbTokenVersion(user)).isZero();
        assertThat(status(PROTECTED_URL, token)).isEqualTo(200);
    }

    @Test
    @DisplayName("V160: đặt lại mật khẩu qua link -> token cũ bị 401; đăng nhập lại nhận token mang phiên bản mới")
    void resetPassword_RevokesOldTokens() throws Exception {
        User user = newUser(Role.FACILITY_MANAGER);
        String oldToken = jwtTokenProvider.generateToken(user);
        assertThat(status(PROTECTED_URL, oldToken)).isEqualTo(200);
        PasswordResetToken link = passwordResetTokenRepository.save(PasswordResetToken.builder()
                .token(UUID.randomUUID().toString())
                .email(user.getEmail())
                .expiredAt(OffsetDateTime.now().plusMinutes(10))
                .isUsed(false)
                .build());
        String newPassword = validNewPassword();

        MvcResult reset = mockMvc.perform(fromUniqueIp(put("/api/auth/reset-password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("token", link.getToken(), "newPassword", newPassword))))
                .andReturn();

        assertThat(reset.getResponse().getStatus()).isEqualTo(200);
        assertThat(dbTokenVersion(user)).isEqualTo(1);
        assertThat(status(PROTECTED_URL, oldToken)).isEqualTo(401);
        assertThat(status(ME_URL, oldToken)).isEqualTo(401);

        MvcResult loggedIn = login(user.getEmail(), newPassword);
        assertThat(loggedIn.getResponse().getStatus()).isEqualTo(200);
        String loginToken = json(loggedIn).path("data").path("accessToken").asText();
        assertThat(jwtTokenProvider.getTokenVersionFromToken(loginToken)).isEqualTo(1);
        assertThat(status(PROTECTED_URL, loginToken)).isEqualTo(200);
    }

    @Test
    @DisplayName("V160: token không có claim phiên bản (phát trước V160) dùng được khi token_version = 0, bị từ chối sau khi đổi mật khẩu")
    void legacyTokenWithoutClaim_AcceptedAtVersionZero_RejectedAfterChange() throws Exception {
        User user = newUser(Role.ADMIN);
        String legacy = legacyTokenWithoutVersion(user);
        assertThat(jwtTokenProvider.getTokenVersionFromToken(legacy)).isZero();

        assertThat(status(PROTECTED_URL, legacy)).isEqualTo(200);
        assertThat(status(ME_URL, legacy)).isEqualTo(200);

        assertThat(changePassword(legacy, oldPassword, validNewPassword()).getResponse().getStatus()).isEqualTo(200);

        assertThat(status(PROTECTED_URL, legacy)).isEqualTo(401);
    }

    @Test
    @DisplayName("V160: người dùng khác không bị ảnh hưởng khi một tài khoản đổi mật khẩu")
    void otherUsersTokens_NotAffected() throws Exception {
        User changer = newUser(Role.NORMAL_USER);
        User bystander = newUser(Role.NORMAL_USER);
        String bystanderToken = jwtTokenProvider.generateToken(bystander);

        assertThat(changePassword(jwtTokenProvider.generateToken(changer), oldPassword, validNewPassword())
                .getResponse().getStatus()).isEqualTo(200);

        assertThat(dbTokenVersion(bystander)).isZero();
        assertThat(status(PROTECTED_URL, bystanderToken)).isEqualTo(200);
    }

    @Test
    @DisplayName("V160: save() bằng entity cũ và bộ đếm đăng nhập sai (V114) không ghi đè token_version")
    void tokenVersion_NotOverwrittenByOtherUserUpdates() throws Exception {
        User user = newUser(Role.GUARD);
        User staleEntity = userRepository.findById(user.getId()).orElseThrow();
        assertThat(staleEntity.getTokenVersion()).isZero();
        String newPassword = validNewPassword();
        assertThat(changePassword(jwtTokenProvider.generateToken(user), oldPassword, newPassword)
                .getResponse().getStatus()).isEqualTo(200);
        assertThat(dbTokenVersion(user)).isEqualTo(1);

        // Bộ đếm đăng nhập sai rồi đăng nhập đúng (UPDATE nguyên tử của LoginAttemptLimiter trên cùng dòng users)
        assertThat(login(user.getEmail(), "Wrong" + newPassword).getResponse().getStatus()).isEqualTo(401);
        Integer failed = jdbc.queryForObject("SELECT failed_login_count FROM users WHERE id = ?", Integer.class, user.getId());
        assertThat(failed).isEqualTo(1);
        assertThat(login(user.getEmail(), newPassword).getResponse().getStatus()).isEqualTo(200);
        assertThat(dbTokenVersion(user)).isEqualTo(1);

        // Luồng khác lưu entity đọc từ trước khi đổi mật khẩu (token_version = 0 trong bộ nhớ): cột không ghi qua JPA.
        // (save() này ghi lại cả các cột khác của dòng, kể cả password cũ: hành vi có sẵn của JPA, không thuộc V160.)
        staleEntity.setFullName(staleEntity.getFullName() + " (sửa)");
        userRepository.save(staleEntity);
        assertThat(dbTokenVersion(user)).isEqualTo(1);
    }
}
