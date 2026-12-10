package com.fa26se040.icss.dto.aiprofile;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record AiProfileRollbackRequest(
        @NotNull(message = "Thiếu version gốc")
        Integer baseVersionNo,

        @NotBlank(message = "Vui lòng nhập mật khẩu để xác nhận")
        String password,

        @NotBlank(message = "Vui lòng nhập lý do khôi phục")
        @Size(min = 10, max = 500, message = "Lý do khôi phục phải từ 10 đến 500 ký tự")
        String reason
) {}
