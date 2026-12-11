-- ============================================================================
-- V180: Nghi ngờ người nấp sau người có quyền (TAILGATING_SUSPECTED)
--   AI gửi sự kiện nghi ngờ qua topic cảnh báo hiện có; Backend KHÔNG tạo sự cố mà lưu bản ghi nghi ngờ riêng.
--   GUARD / ADMIN xem rồi nâng thành sự cố hoặc bỏ qua; quá hạn thì tự chuyển EXPIRED.
--   Mặc định mọi camera TẮT phát hiện này (camera_detection_settings.tailgating_alert_enabled = false).
-- ============================================================================
CREATE TABLE surveillance_suspicions (
    id             UUID PRIMARY KEY,
    event_id       VARCHAR(64)  NOT NULL,
    camera_id      UUID         NOT NULL REFERENCES cameras (id),
    suspicion_type VARCHAR(40)  NOT NULL,
    trigger        VARCHAR(30)  NOT NULL,
    status         VARCHAR(20)  NOT NULL,
    evidence       JSONB,
    snapshot_path  VARCHAR(500),
    crop_path      VARCHAR(500),
    detected_at    TIMESTAMPTZ  NOT NULL,
    expires_at     TIMESTAMPTZ  NOT NULL,
    handled_by     UUID         NULL REFERENCES users (id),
    handled_at     TIMESTAMPTZ  NULL,
    dismiss_reason VARCHAR(500) NULL,
    incident_id    UUID         NULL REFERENCES security_incidents (id) ON DELETE SET NULL,
    CONSTRAINT uq_surveillance_suspicions_event_id UNIQUE (event_id),
    CONSTRAINT chk_surveillance_suspicions_trigger CHECK (trigger IN ('OCCLUSION', 'SUDDEN_APPEARANCE')),
    CONSTRAINT chk_surveillance_suspicions_status CHECK (status IN ('PENDING', 'ESCALATED', 'DISMISSED', 'EXPIRED'))
);

CREATE INDEX idx_surveillance_suspicions_status_detected ON surveillance_suspicions (status, detected_at);
CREATE INDEX idx_surveillance_suspicions_camera_detected ON surveillance_suspicions (camera_id, detected_at);

ALTER TABLE camera_detection_settings
    ADD COLUMN tailgating_alert_enabled BOOLEAN NOT NULL DEFAULT false;

INSERT INTO system_configurations (
    config_key, config_value, data_type, min_value, max_value, unit, config_group, display_order, description, editable, tooltip
) VALUES
    ('AI_TAILGATING_OCCLUSION_RATIO', '0.5', 'DECIMAL', 0.1, 1.0, NULL, 'AI_CONFIG', 19,
     'Nghi ngờ người nấp: tỷ lệ bị che tối thiểu', true,
     'Người phía sau phải bị người có quyền che ít nhất tỷ lệ này (0,5 = một nửa khung người) mới bị nghi ngờ. Tăng: ít báo nhầm, dễ bỏ sót. Giảm: nhạy hơn.'),
    ('AI_TAILGATING_MIN_DURATION_SECONDS', '1.0', 'DECIMAL', 0.2, 10.0, 'giây', 'AI_CONFIG', 20,
     'Nghi ngờ người nấp: thời gian tối thiểu', true,
     'Tình huống phải kéo dài ít nhất số giây này, và người bị nghi ngờ vẫn chưa nhận diện được khuôn mặt, mới tạo nghi ngờ.'),
    ('AI_TAILGATING_MIN_FRAMES', '5', 'INTEGER', 1, 100, 'frame', 'AI_CONFIG', 21,
     'Nghi ngờ người nấp: số frame tối thiểu', true,
     'Số frame tối thiểu phải thấy tình huống, để loại các khung người chỉ nhấp nháy.'),
    ('AI_TAILGATING_EDGE_MARGIN_RATIO', '0.3', 'DECIMAL', 0.05, 2.0, NULL, 'AI_CONFIG', 22,
     'Nghi ngờ người nấp: khoảng cách tới mép vùng giám sát', true,
     'Người mới xuất hiện chỉ bị nghi ngờ khi cách mép vùng giám sát và mép khung hình ít nhất tỷ lệ này nhân chiều cao người. Gần mép hơn được coi là đi từ ngoài vào.'),
    ('AI_TAILGATING_REAPPEAR_SECONDS', '2.0', 'DECIMAL', 0.2, 10.0, 'giây', 'AI_CONFIG', 23,
     'Nghi ngờ người nấp: cửa sổ loại trừ mất dấu', true,
     'Nếu trong số giây này vừa có một người mất dấu ngay gần đó thì coi là camera nhận lại cùng một người, không nghi ngờ.'),
    ('AI_TAILGATING_REAPPEAR_RADIUS_RATIO', '0.5', 'DECIMAL', 0.1, 3.0, NULL, 'AI_CONFIG', 24,
     'Nghi ngờ người nấp: bán kính loại trừ mất dấu', true,
     'Bán kính quanh vị trí xuất hiện (nhân chiều cao người) dùng để tìm người vừa mất dấu.'),
    ('AI_TAILGATING_COOLDOWN_SECONDS', '30', 'INTEGER', 1, 3600, 'giây', 'AI_CONFIG', 25,
     'Nghi ngờ người nấp: giãn cách giữa hai lần báo', true,
     'Khoảng cách tối thiểu giữa hai nghi ngờ của cùng một camera.'),
    ('AI_TAILGATING_GAP_TOLERANCE_SECONDS', '0.5', 'DECIMAL', 0.0, 5.0, 'giây', 'AI_CONFIG', 26,
     'Nghi ngờ người nấp: khoảng gián đoạn cho phép', true,
     'Trong lúc đang đếm, nếu camera mất dấu người trong thời gian không quá số giây này thì đếm tiếp, lâu hơn thì đếm lại từ đầu. 0 = phải thấy liên tục.'),
    ('SUSPICION_TTL_MINUTES', '10', 'INTEGER', 1, 1440, 'phút', 'AI_CONFIG', 27,
     'Thời hạn xử lý một nghi ngờ', true,
     'Nghi ngờ chưa được nâng thành sự cố hoặc bỏ qua sau số phút này sẽ tự chuyển sang Hết hạn. Chỉ áp dụng cho nghi ngờ tạo sau khi lưu.'),
    ('SUSPICION_DEDUP_SECONDS', '30', 'INTEGER', 0, 3600, 'giây', 'AI_CONFIG', 28,
     'Thời gian gộp nghi ngờ cùng camera', true,
     'Nghi ngờ mới của cùng camera trong số giây này được gộp vào nghi ngờ đang chờ xử lý. 0 = không gộp.')
ON CONFLICT (config_key) DO NOTHING;

-- audit_logs có FK (target_type, action) -> audit_event_types (V55). Module INCIDENT: ADMIN, FACILITY_MANAGER đọc (V149).
INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('SURVEILLANCE_SUSPICION', 'ESCALATE', 'INCIDENT', 'Nâng nghi ngờ người nấp thành sự cố an ninh'),
    ('SURVEILLANCE_SUSPICION', 'DISMISS', 'INCIDENT', 'Bỏ qua nghi ngờ người nấp')
ON CONFLICT (target_type, action) DO NOTHING;
