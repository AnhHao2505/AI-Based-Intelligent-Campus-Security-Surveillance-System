-- ============================================================================
-- Migration V169: Bổ sung luật mức độ nghiêm trọng cho cảnh báo
--   - ANIMAL_INTRUSION (Động vật xâm nhập khu vực)
--   - DISGUISED_PERSON (Người hoá trang / che mặt)
-- ============================================================================

INSERT INTO incident_severity_rules (event_type, area_level_code, time_window, severity) VALUES
    ('ANIMAL_INTRUSION', 'PUBLIC',              'IN_HOURS',    'MEDIUM'),
    ('ANIMAL_INTRUSION', 'PUBLIC',              'AFTER_HOURS', 'MEDIUM'),
    ('ANIMAL_INTRUSION', 'CONFIDENTIAL',        'IN_HOURS',    'MEDIUM'),
    ('ANIMAL_INTRUSION', 'CONFIDENTIAL',        'AFTER_HOURS', 'HIGH'),
    ('ANIMAL_INTRUSION', 'HIGHLY_CONFIDENTIAL', 'ANY',         'HIGH'),

    ('DISGUISED_PERSON', 'PUBLIC',              'IN_HOURS',    'MEDIUM'),
    ('DISGUISED_PERSON', 'PUBLIC',              'AFTER_HOURS', 'HIGH'),
    ('DISGUISED_PERSON', 'CONFIDENTIAL',        'IN_HOURS',    'HIGH'),
    ('DISGUISED_PERSON', 'CONFIDENTIAL',        'AFTER_HOURS', 'CRITICAL'),
    ('DISGUISED_PERSON', 'HIGHLY_CONFIDENTIAL', 'ANY',         'CRITICAL')
ON CONFLICT (event_type, area_level_code, time_window) DO NOTHING;
