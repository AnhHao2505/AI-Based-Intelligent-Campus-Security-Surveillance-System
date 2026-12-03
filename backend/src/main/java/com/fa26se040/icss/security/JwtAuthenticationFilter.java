package com.fa26se040.icss.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;

@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider tokenProvider;
    private final UserRepository userRepository;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            String jwt = getJwtFromRequest(request);

            if (StringUtils.hasText(jwt) && tokenProvider.validateToken(jwt)) {
                String email = tokenProvider.getEmailFromToken(jwt);
                // Tra user mỗi request: tài khoản đã xoá / vô hiệu hoá không còn dùng được token cũ,
                // role lấy từ DB nên đổi role có hiệu lực ngay (không tin role trong token)
                User user = email != null ? userRepository.findByEmail(email).orElse(null) : null;
                // V160: token phát trước lần đổi / đặt lại mật khẩu gần nhất (sai phiên bản) xử lý như token không hợp lệ
                if (user != null && user.getDeletedAt() == null && Boolean.TRUE.equals(user.getIsActive())
                        && user.getRole() != null
                        && tokenProvider.getTokenVersionFromToken(jwt) == JwtTokenProvider.versionOf(user)) {
                    SimpleGrantedAuthority authority = new SimpleGrantedAuthority("ROLE_" + user.getRole().name());

                    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                            user.getEmail(),
                            null,
                            Collections.singletonList(authority)
                    );
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            }
        } catch (Exception ex) {
            logger.error("Could not set user authentication in security context", ex);
        }

        filterChain.doFilter(request, response);
    }

    // Chỉ nhận JWT qua header Authorization: Bearer. Không đọc query param `token` (JWT trong URL lọt vào
    // access log, lịch sử trình duyệt, Referer). Query `token` của stream / ghi hình là token HMAC ngắn hạn,
    // CameraController tự kiểm.
    private String getJwtFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}
