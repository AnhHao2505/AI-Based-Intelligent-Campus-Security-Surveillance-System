package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.ChangePasswordRequest;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.NoLocalPasswordException;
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
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Đổi mật khẩu khi tài khoản chưa có mật khẩu cục bộ (chỉ đăng nhập Google): từ chối bằng mã NO_LOCAL_PASSWORD ngay,
 * không so mật khẩu, không giữ lượt / đếm / khoá (bộ đếm dùng chung với đăng nhập), không đổi token_version.
 * Tài khoản có mật khẩu mà nhập sai mật khẩu hiện tại vẫn đi qua bộ đếm như trước. Không cần DB.
 */
class AuthServiceChangePasswordUnitTest {

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private LoginAttemptLimiter loginAttemptLimiter;
    private UserTokenVersionRepository tokenVersionRepository;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        passwordEncoder = spy(new BCryptPasswordEncoder());
        loginAttemptLimiter = mock(LoginAttemptLimiter.class);
        tokenVersionRepository = mock(UserTokenVersionRepository.class);
        authService = new AuthService(userRepository, mock(GoogleTokenVerifier.class), mock(JwtTokenProvider.class),
                passwordEncoder, mock(PasswordResetTokenRepository.class), mock(NotificationService.class),
                mock(SystemConfigService.class), loginAttemptLimiter, mock(InAppNotificationService.class),
                tokenVersionRepository);
    }

    private User user(String passwordHash) {
        String email = "cp-unit-" + UUID.randomUUID() + "@fpt.edu.vn";
        User u = User.builder().id(UUID.randomUUID()).email(email).password(passwordHash)
                .role(Role.NORMAL_USER).isActive(true).accessLevel(1).build();
        when(userRepository.findByEmailAndIsActiveTrue(email)).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    @DisplayName("Không có mật khẩu cục bộ (null hoặc rỗng): NO_LOCAL_PASSWORD, không chạm bộ đếm khoá, không so mật khẩu, không đổi phiên bản token")
    void noLocalPassword_rejectedWithoutCounting() {
        for (String hash : new String[] {null, "", "   "}) {
            User u = user(hash);

            assertThatThrownBy(() -> authService.changePassword(u.getEmail(), new ChangePasswordRequest("whatever1", "NewPass123")))
                    .isInstanceOf(NoLocalPasswordException.class)
                    .hasMessage(AuthService.NO_LOCAL_PASSWORD_MESSAGE);
        }

        verifyNoInteractions(loginAttemptLimiter, tokenVersionRepository);
        verify(passwordEncoder, never()).matches(any(), any());
        verify(passwordEncoder, never()).encode(any());
        assertThat(NoLocalPasswordException.ERROR_CODE).isEqualTo("NO_LOCAL_PASSWORD");
    }

    @Test
    @DisplayName("Có mật khẩu nhưng sai mật khẩu hiện tại: giữ nguyên hành vi cũ (giữ lượt trên bộ đếm chung, 400 câu cũ)")
    void wrongCurrentPassword_stillCounted() {
        User u = user(new BCryptPasswordEncoder().encode("RealPass123"));
        when(loginAttemptLimiter.reserveAccountAttempt(u)).thenReturn(OptionalInt.of(1));

        assertThatThrownBy(() -> authService.changePassword(u.getEmail(), new ChangePasswordRequest("WrongPass123", "NewPass123")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(AuthService.CURRENT_PASSWORD_INCORRECT_MESSAGE);

        verify(loginAttemptLimiter).reserveAccountAttempt(u);
        verify(loginAttemptLimiter).lockAccountIfThresholdReached(u, 1);
        verifyNoInteractions(tokenVersionRepository);
    }
}
