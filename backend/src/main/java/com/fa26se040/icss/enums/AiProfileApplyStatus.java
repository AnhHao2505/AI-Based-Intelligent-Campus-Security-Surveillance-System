package com.fa26se040.icss.enums;

/**
 * G4 P1: trạng thái áp dụng AI Profile đang ACTIVE trên một camera (tính lúc đọc, không lưu).
 * <ul>
 *   <li>APPLIED: edge báo đang chạy đúng version ACTIVE.</li>
 *   <li>PENDING: chưa khớp, còn trong AI_PROFILE_APPLY_TIMEOUT_SECONDS kể từ lúc kích hoạt / gửi lại cấu hình.</li>
 *   <li>WAITING_CAMERA: camera hoặc edge ngoại tuyến / chưa có heartbeat (không tính là lỗi).</li>
 *   <li>FAILED: edge báo lỗi áp dụng, hoặc camera trực tuyến mà quá thời gian chờ vẫn chạy version khác.</li>
 *   <li>UNKNOWN_VERSION: edge có heartbeat nhưng chưa từng báo {@code ai_profile_version} (bản edge chưa hỗ trợ).
 *   Không tính là lỗi, không báo ADMIN.</li>
 * </ul>
 */
public enum AiProfileApplyStatus {
    APPLIED,
    PENDING,
    WAITING_CAMERA,
    FAILED,
    UNKNOWN_VERSION
}
