package com.fa26se040.icss.dto.aiprofile;

/** Một tham số khác nhau giữa hai version (oldValue / newValue null = không có ở version đó). */
public record AiProfileParamChange(
        String key,
        String label,
        Object oldValue,
        Object newValue
) {}
