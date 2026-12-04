package com.fa26se040.icss.dto.user;

/**
 * Gợi ý mã cán bộ/nhân viên tiếp theo theo vai trò (FM001, SO001...).
 */
public record NextStaffCodeResponse(
        String prefix,
        String suggestedNumber,
        String suggestedCode
) {
}
