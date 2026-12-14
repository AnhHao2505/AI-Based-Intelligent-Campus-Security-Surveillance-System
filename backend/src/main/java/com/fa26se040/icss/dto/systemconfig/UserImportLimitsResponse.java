package com.fa26se040.icss.dto.systemconfig;

/**
 * Giới hạn nhập tài khoản theo lô và ảnh khuôn mặt tài khoản đọc từ cấu hình vận hành Backend.
 */
public record UserImportLimitsResponse(int bulkMaxRows, int faceImageMaxKb) {
}
