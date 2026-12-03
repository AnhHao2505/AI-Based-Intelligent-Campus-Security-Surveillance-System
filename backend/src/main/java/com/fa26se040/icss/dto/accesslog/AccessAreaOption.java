package com.fa26se040.icss.dto.accesslog;

import java.util.UUID;

/**
 * Tùy chọn khu vực xuất hiện trong lịch sử ra vào của chính người dùng.
 */
public record AccessAreaOption(
        UUID id,
        String name
) {
}
