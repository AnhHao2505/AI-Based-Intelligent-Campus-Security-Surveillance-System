package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.validation.ReasonLength;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record AiProfileRollbackRequest(
        @NotNull(message = "Thiếu version gốc")
        Integer baseVersionNo,

        @NotBlank(message = "Vui lòng nhập mật khẩu để xác nhận")
        String password,

        @NotBlank(message = "Vui lòng nhập lý do khôi phục")
        @ReasonLength(subject = "Lý do khôi phục")
        String reason
) {}
