package com.fa26se040.icss.security;

import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JWT đăng nhập chỉ nhận qua header Authorization: Bearer. Query param `token` không được dùng để xác thực.
 */
class JwtAuthenticationFilterTest {

    private static final String TEST_SECRET = "unit-test-jwt-secret-0123456789abcdef";

    private final JwtTokenProvider tokenProvider = new JwtTokenProvider(TEST_SECRET, 60_000L);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(tokenProvider, userRepository);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private User activeAdmin() {
        return User.builder()
                .id(UUID.randomUUID())
                .email("jwt.filter.admin@fpt.edu.vn")
                .userCode("JWT-ADM-001")
                .fullName("JWT Filter Admin")
                .role(Role.ADMIN)
                .accessLevel(1)
                .isActive(true)
                .build();
    }

    @Test
    @DisplayName("JWT hợp lệ trong header Authorization: Bearer -> được xác thực")
    void validJwtInHeader_authenticated() throws Exception {
        User admin = activeAdmin();
        when(userRepository.findByEmail(admin.getEmail())).thenReturn(Optional.of(admin));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/users/SV-001");
        request.addHeader("Authorization", "Bearer " + tokenProvider.generateToken(admin));

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals(admin.getEmail(), auth.getName());
    }

    @Test
    @DisplayName("JWT hợp lệ chỉ nằm ở query ?token=, không có header -> không được xác thực")
    void validJwtInQueryParam_withoutHeader_notAuthenticated() throws Exception {
        User admin = activeAdmin();
        when(userRepository.findByEmail(admin.getEmail())).thenReturn(Optional.of(admin));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/users/SV-001");
        request.setParameter("token", tokenProvider.generateToken(admin));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(userRepository, never()).findByEmail(anyString());
        assertNotNull(chain.getRequest(), "filter vẫn phải chuyển request cho chain");
    }
}
