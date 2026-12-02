package com.fa26se040.icss.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Đổi mật khẩu của chính người đang đăng nhập (PUT /api/auth/change-password). Không có id người dùng: tài khoản
 * lấy từ phiên đăng nhập. Ô "nhập lại mật khẩu mới" chỉ kiểm ở client.
 */
public record ChangePasswordRequest(
        @NotBlank(message = "Vui lòng nhập mật khẩu hiện tại")
        String currentPassword,

        @NotBlank(message = "Vui lòng nhập mật khẩu mới")
        String newPassword
) {
    /** Không để mật khẩu lọt vào log nếu record bị in ra. */
    @Override
    public String toString() {
        return "ChangePasswordRequest[currentPassword=***, newPassword=***]";
    }
}
