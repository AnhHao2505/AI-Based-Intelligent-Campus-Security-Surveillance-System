package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.AuthResponse;
import com.fa26se040.icss.dto.LoginRequest;
import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.PasswordResetTokenRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.repository.UserTokenVersionRepository;
import com.fa26se040.icss.security.GoogleTokenVerifier;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.security.LoginAttemptLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Trang Hồ sơ cá nhân cần "Ngày thêm vào": chỉ GET /api/auth/me (fetchCurrentUser) trả createdAt.
 * Đăng nhập và tra cứu theo mã người dùng (getUserByCode) vẫn không trả createdAt (LC-04). Không cần DB.
 */
class UserInfoCreatedAtTest {

    private static final String PASSWORD = "RealPass123";

    private UserRepository userRepository;
    private LoginAttemptLimiter loginAttemptLimiter;
    private JwtTokenProvider jwtTokenProvider;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        loginAttemptLimiter = mock(LoginAttemptLimiter.class);
        jwtTokenProvider = mock(JwtTokenProvider.class);
        authService = new AuthService(userRepository, mock(GoogleTokenVerifier.class), jwtTokenProvider,
                new BCryptPasswordEncoder(), mock(PasswordResetTokenRepository.class), mock(NotificationService.class),
                mock(SystemConfigService.class), loginAttemptLimiter, mock(InAppNotificationService.class),
                mock(UserTokenVersionRepository.class));
    }

    private User user(Role role, OffsetDateTime createdAt) {
        String email = "created-at-" + UUID.randomUUID() + "@fpt.edu.vn";
        User u = User.builder().id(UUID.randomUUID()).email(email).fullName("Người Dùng Thử").userCode("U" + role.ordinal())
                .password(new BCryptPasswordEncoder().encode(PASSWORD)).role(role).isActive(true).accessLevel(1)
                .createdAt(createdAt).build();
        when(userRepository.findByEmailAndIsActiveTrue(email)).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    @DisplayName("fetchCurrentUser: createdAt trả về đúng bằng ngày tạo của user, với mọi vai trò")
    void fetchCurrentUser_returnsCreatedAtForEveryRole() {
        // 00:30 ngày 04/12 giờ Việt Nam = 17:30 UTC ngày 03/12: mốc thời gian phải giữ nguyên
        OffsetDateTime created = OffsetDateTime.of(2026, 12, 3, 17, 30, 0, 0, ZoneOffset.UTC);
        for (Role role : Role.values()) {
            User u = user(role, created);

            UserInfo info = authService.fetchCurrentUser(u.getEmail());

            assertThat(info.getCreatedAt()).as("role %s", role).isEqualTo(created);
            assertThat(info.getCreatedAt().toInstant()).isEqualTo(created.toInstant());
            assertThat(info.getEmail()).isEqualTo(u.getEmail());
            assertThat(info.getRole()).isEqualTo(role.name());
        }
    }

    @Test
    @DisplayName("fetchCurrentUser: user có createdAt = null thì trả null, không lỗi")
    void fetchCurrentUser_nullCreatedAt_returnsNull() {
        User u = user(Role.NORMAL_USER, null);

        UserInfo info = authService.fetchCurrentUser(u.getEmail());

        assertThat(info.getCreatedAt()).isNull();
        assertThat(info.getId()).isEqualTo(u.getId());
    }

    @Test
    @DisplayName("Đăng nhập (authenticateLocalUser): UserInfo trong AuthResponse không có createdAt dù user có ngày tạo")
    void login_doesNotExposeCreatedAt() {
        User u = user(Role.ADMIN, OffsetDateTime.of(2026, 12, 3, 17, 30, 0, 0, ZoneOffset.UTC));
        when(userRepository.findAllByEmailIncludingDeleted(u.getEmail())).thenReturn(List.of(u));
        when(loginAttemptLimiter.reserveAccountAttempt(u)).thenReturn(OptionalInt.of(1));
        when(loginAttemptLimiter.resetAccountIfNotLocked(u)).thenReturn(true);
        when(jwtTokenProvider.generateToken(any(User.class))).thenReturn("test-jwt");
        LoginRequest request = new LoginRequest();
        request.setEmail(u.getEmail());
        request.setPassword(PASSWORD);

        AuthResponse response = authService.authenticateLocalUser(request);

        assertThat(response.getUser()).isNotNull();
        assertThat(response.getUser().getEmail()).isEqualTo(u.getEmail());
        assertThat(response.getUser().getCreatedAt()).isNull();
    }
}
