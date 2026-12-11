package com.fa26se040.icss.dto.suspicion;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SuspicionDismissRequest(
        @NotBlank(message = "Vui lòng nhập lý do bỏ qua")
        @Size(max = 500, message = "Lý do bỏ qua tối đa 500 ký tự")
        String reason
) {
}
