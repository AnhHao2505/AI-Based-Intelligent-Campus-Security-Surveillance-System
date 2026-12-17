-- ============================================================================
-- V196: Cấu hình chống giả mạo khuôn mặt (AI_LIVENESS_MODEL_THRESHOLD)
--       1) Đổi tên hiển thị "Ngưỡng nhận diện ảnh in giả mạo khuôn mặt" -> "Độ nhạy phát hiện giả mạo khuôn mặt".
--       2) Mở rộng khoảng chỉnh từ 0.30–0.40 thành 0.25–0.40 (giá trị đang lưu giữ nguyên).
--       Giá trị càng cao càng nhạy: điểm "người thật" của mô hình dưới giá trị này thì khuôn mặt bị coi là ảnh in.
-- ============================================================================

UPDATE system_configurations
SET min_value = 0.25,
    max_value = 0.40,
    description = 'Độ nhạy phát hiện giả mạo khuôn mặt',
    tooltip = 'Độ nhạy phát hiện khuôn mặt giả mạo bằng ảnh in hoặc màn hình (0.25–0.40). Tăng lên: bắt ảnh in chặt hơn nhưng dễ báo nhầm "Giả mạo khuôn mặt" cho người thật (quay mặt, chuyển động, ánh sáng yếu). Giảm xuống: ít báo nhầm người thật hơn nhưng ảnh in dễ lọt hơn. Áp dụng ngay cho cả camera đang chạy.'
WHERE config_key = 'AI_LIVENESS_MODEL_THRESHOLD';
