package com.fa26se040.icss.dto.aiprofile;

/** POST /api/ai-profile/republish: published = false khi MQTT chưa kết nối (đã thử REST sang AI nếu có cấu hình). */
public record AiProfileRepublishResponse(
        Integer versionNo,
        boolean published
) {}
