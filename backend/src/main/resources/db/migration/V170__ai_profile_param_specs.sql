-- ============================================================================
-- V170 (G4 P1): khoảng hợp lệ của từng tham số AI Profile
--   group_code: A = nhận diện danh tính (khuôn mặt, chốt người lạ), B = phát hiện người.
--   editable = false: chỉ hiển thị (imgsz lấy theo model, không sửa trong profile).
--   3 ngưỡng chép min / max / mô tả / tooltip từ system_configurations (V142, V147) trước khi V171 xoá 3 khoá đó;
--   COALESCE giữ giá trị V147 nếu DB thiếu dòng.
-- ============================================================================
CREATE TABLE ai_profile_param_specs (
    param_key     VARCHAR(60) PRIMARY KEY,
    data_type     VARCHAR(20) NOT NULL,
    min_value     NUMERIC(12, 4) NULL,
    max_value     NUMERIC(12, 4) NULL,
    unit          VARCHAR(20) NULL,
    group_code    VARCHAR(1)  NOT NULL,
    display_order INTEGER     NOT NULL,
    label_vi      VARCHAR(150) NOT NULL,
    tooltip_vi    TEXT        NULL,
    editable      BOOLEAN     NOT NULL DEFAULT true,
    CONSTRAINT chk_ai_profile_param_specs_type CHECK (data_type IN ('INTEGER', 'DECIMAL')),
    CONSTRAINT chk_ai_profile_param_specs_group CHECK (group_code IN ('A', 'B')),
    CONSTRAINT chk_ai_profile_param_specs_range CHECK (min_value IS NULL OR max_value IS NULL OR min_value <= max_value)
);

INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable)
SELECT 'face_match_threshold', 'DECIMAL',
       COALESCE((SELECT min_value FROM system_configurations WHERE config_key = 'AI_FACE_MATCH_THRESHOLD'), 0.50),
       COALESCE((SELECT max_value FROM system_configurations WHERE config_key = 'AI_FACE_MATCH_THRESHOLD'), 0.65),
       NULL, 'A', 1,
       COALESCE((SELECT description FROM system_configurations WHERE config_key = 'AI_FACE_MATCH_THRESHOLD'), 'Ngưỡng trùng khớp danh tính'),
       (SELECT tooltip FROM system_configurations WHERE config_key = 'AI_FACE_MATCH_THRESHOLD'),
       true;

INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable)
SELECT 'face_confidence', 'DECIMAL',
       COALESCE((SELECT min_value FROM system_configurations WHERE config_key = 'AI_FACE_CONFIDENCE'), 0.30),
       COALESCE((SELECT max_value FROM system_configurations WHERE config_key = 'AI_FACE_CONFIDENCE'), 0.65),
       NULL, 'A', 2,
       COALESCE((SELECT description FROM system_configurations WHERE config_key = 'AI_FACE_CONFIDENCE'), 'Ngưỡng phát hiện khuôn mặt'),
       (SELECT tooltip FROM system_configurations WHERE config_key = 'AI_FACE_CONFIDENCE'),
       true;

INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable)
SELECT 'detection_confidence', 'DECIMAL',
       COALESCE((SELECT min_value FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'), 0.30),
       COALESCE((SELECT max_value FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'), 0.65),
       NULL, 'B', 1,
       COALESCE((SELECT description FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'), 'Ngưỡng phát hiện người'),
       (SELECT tooltip FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'),
       true;

INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable) VALUES
    ('identity_grace_seconds', 'DECIMAL', 0.5, 3.0, 'giây', 'A', 3,
     'Thời gian chờ xác định danh tính',
     'Sau khi phát hiện người, AI chờ tối đa số giây này để nhận diện khuôn mặt trước khi đánh giá quyền vào khu vực. Tăng: ít báo nhầm người lạ khi mặt chưa rõ, nhưng cảnh báo đến chậm hơn. Giảm: cảnh báo nhanh hơn, dễ báo nhầm.',
     true),
    ('identity_hold_seconds', 'DECIMAL', 0.0, 3.0, 'giây', 'A', 4,
     'Thời gian giữ thêm khi chưa khớp khuôn mặt',
     'Khi đã thấy khuôn mặt nhưng chưa khớp ai, AI giữ thêm số giây này trước khi chốt là người lạ. 0 = chốt ngay.',
     true),
    ('unknown_marker_seconds', 'INTEGER', 1, 10, 'giây', 'A', 5,
     'Thời gian hiển thị nhãn người lạ',
     'Số giây nhãn "người lạ" được giữ trên khung hình của một đối tượng sau khi AI chốt người lạ.',
     true),
    ('imgsz', 'INTEGER', NULL, NULL, 'px', 'B', 2,
     'Kích thước ảnh đầu vào model',
     'Kích thước cạnh ảnh đưa vào model phát hiện người, cố định theo model đang dùng (chỉ xem).',
     false);
