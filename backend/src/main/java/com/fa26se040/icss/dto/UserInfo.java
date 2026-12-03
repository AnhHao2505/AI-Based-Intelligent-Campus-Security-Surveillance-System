package com.fa26se040.icss.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserInfo {
    private UUID id;
    private String fullName;
    private String email;
    private String role;
    private String userCode;
    // B-04: cấp truy cập hiện tại (FE dùng để giải thích điều kiện mời khách); null ở nơi không điền
    private Integer accessLevel;
    // Ngày thêm vào hệ thống (trang Hồ sơ cá nhân); chỉ điền ở GET /api/auth/me, null ở nơi không điền
    private OffsetDateTime createdAt;
}
