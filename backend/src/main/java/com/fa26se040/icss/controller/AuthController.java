package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.AuthResponse;
import com.fa26se040.icss.dto.ChangePasswordRequest;
import com.fa26se040.icss.dto.ChangePasswordResponse;
import com.fa26se040.icss.dto.ForgotPasswordRequest;
import com.fa26se040.icss.dto.GoogleLoginRequest;
import com.fa26se040.icss.dto.LoginRequest;
import com.fa26se040.icss.dto.PasswordPolicyResponse;
import com.fa26se040.icss.dto.ResetPasswordRequest;
import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.security.AuthIpRateLimiter;
import com.fa26se040.icss.service.AuthService;
import com.fa26se040.icss.util.LogMasker;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    static final String FORGOT_PASSWORD_MESSAGE =
            "Nếu e-mail tồn tại trong hệ thống, bạn sẽ nhận được hướng dẫn đặt lại mật khẩu qua e-mail.";

    private final AuthService authService;
    // PR-AU (P4): giới hạn số lần gọi theo IP cho 4 API xác thực không cần đăng nhập; vượt ngưỡng -> 429
    private final AuthIpRateLimiter authIpRateLimiter;

    @PostMapping("/send-reset-link")
    public ResponseEntity<ApiResponse<Void>> sendResetLink(@Valid @RequestBody ForgotPasswordRequest request,
                                                           HttpServletRequest httpRequest) {
        authIpRateLimiter.check(httpRequest.getRemoteAddr());
        log.info("Received request to send reset password link to: {}", LogMasker.maskEmail(request.getEmail()));
        authService.sendResetLink(request);
        // S2: cùng status và cùng câu dù e-mail có tồn tại hay không
        return ResponseEntity.ok(ApiResponse.success(FORGOT_PASSWORD_MESSAGE));
    }

    /**
     * KT-01: chính sách mật khẩu mới (độ dài tối thiểu PASSWORD_MIN_LENGTH + bắt buộc có chữ và số) cho form đặt lại
     * mật khẩu, gọi khi chưa đăng nhập (permitAll ở SecurityConfig). Chỉ trả 2 giá trị này, không lộ cấu hình khác.
     */
    @GetMapping("/password-policy")
    public ResponseEntity<ApiResponse<PasswordPolicyResponse>> getPasswordPolicy() {
        return ResponseEntity.ok(ApiResponse.success(authService.passwordPolicy(), "Lấy chính sách mật khẩu thành công"));
    }

    @PutMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(@Valid @RequestBody ResetPasswordRequest request,
                                                           HttpServletRequest httpRequest) {
        authIpRateLimiter.check(httpRequest.getRemoteAddr());
        log.info("Received request to reset password using token");
        authService.resetPassword(request);
        return ResponseEntity.ok(ApiResponse.success("Đặt lại mật khẩu thành công"));
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> localLogin(@Valid @RequestBody LoginRequest request,
                                                                HttpServletRequest httpRequest) {
        authIpRateLimiter.check(httpRequest.getRemoteAddr());
        log.info("Received local login request for email: {}", LogMasker.maskEmail(request.getEmail()));
        AuthResponse response = authService.authenticateLocalUser(request);
        return ResponseEntity.ok(ApiResponse.success(response, "Đăng nhập thành công"));
    }

    @PostMapping("/google")
    public ResponseEntity<ApiResponse<AuthResponse>> googleLogin(@Valid @RequestBody GoogleLoginRequest request,
                                                                 HttpServletRequest httpRequest) {
        authIpRateLimiter.check(httpRequest.getRemoteAddr());
        log.info("Received Google login request");
        AuthResponse response = authService.authenticateGoogleUser(request);
        return ResponseEntity.ok(ApiResponse.success(response, "Đăng nhập bằng Google thành công"));
    }

    @GetMapping("/me")
    public ResponseEntity<ApiResponse<UserInfo>> getCurrentUser(@AuthenticationPrincipal String email) {
        UserInfo userInfo = authService.fetchCurrentUser(email);
        return ResponseEntity.ok(ApiResponse.success(userInfo, "Lấy thông tin người dùng hiện tại thành công"));
    }

    /**
     * Người đang đăng nhập (mọi role) đổi mật khẩu của chính mình. Chưa đăng nhập -> 401 (rule riêng ở SecurityConfig).
     * Tài khoản lấy từ phiên, không nhận id người dùng từ client.
     * V160: mọi JWT cũ của tài khoản hết hiệu lực; response trả JWT mới để phiên hiện tại dùng tiếp.
     */
    @PutMapping("/change-password")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<ChangePasswordResponse>> changePassword(@AuthenticationPrincipal String email,
                                                            @Valid @RequestBody ChangePasswordRequest request) {
        ChangePasswordResponse response = authService.changePassword(email, request);
        return ResponseEntity.ok(ApiResponse.success(response, "Đổi mật khẩu thành công"));
    }
}
