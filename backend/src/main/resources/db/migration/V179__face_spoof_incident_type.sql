-- V179: Thêm nhãn sự cố riêng FACE_SPOOF cho hành vi giả mạo khuôn mặt bằng ảnh in
INSERT INTO incident_severity_rules (event_type, area_level_code, time_window, severity) VALUES
    ('FACE_SPOOF', 'PUBLIC',              'ANY', 'HIGH'),
    ('FACE_SPOOF', 'CONFIDENTIAL',        'ANY', 'CRITICAL'),
    ('FACE_SPOOF', 'HIGHLY_CONFIDENTIAL', 'ANY', 'CRITICAL')
ON CONFLICT (event_type, area_level_code, time_window) DO NOTHING;
