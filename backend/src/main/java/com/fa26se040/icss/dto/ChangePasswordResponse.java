package com.fa26se040.icss.dto;

/**
 * Kết quả đổi mật khẩu (PUT /api/auth/change-password): JWT MỚI mang phiên bản phiên đăng nhập vừa tăng (V160), để tab
 * đang đổi mật khẩu dùng tiếp; mọi JWT phát trước đó đã hết hiệu lực. Không chứa thông tin người dùng (đã có ở /me).
 */
public record ChangePasswordResponse(
        String accessToken,
        String tokenType,
        long expiresIn
) {
    /** Không để token lọt vào log nếu record bị in ra. */
    @Override
    public String toString() {
        return "ChangePasswordResponse[accessToken=***, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}
