package com.fa26se040.icss.dto.aiprofile;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Tạo version mới. params: các tham số muốn đổi (khoá như ai_profile_param_specs.param_key); khoá không gửi giữ giá trị
 * của version ACTIVE. baseVersionNo: version ACTIVE mà người sửa đang xem (khác -> 409).
 */
public record AiProfileCreateVersionRequest(
        @NotNull(message = "Thiếu version gốc")
        Integer baseVersionNo,

        @NotEmpty(message = "Chưa có tham số nào")
        Map<String, Object> params,

        @NotBlank(message = "Vui lòng nhập mật khẩu để xác nhận")
        String password,

        @NotBlank(message = "Vui lòng nhập lý do thay đổi")
        @Size(min = 10, max = 500, message = "Lý do thay đổi phải từ 10 đến 500 ký tự")
        String reason
) {}
