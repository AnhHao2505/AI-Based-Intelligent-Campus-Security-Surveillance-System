-- ============================================================================
-- V158: Cấu hình giới hạn khoảng ngày tối đa khi tạo báo cáo an ninh
-- ============================================================================
INSERT INTO system_configurations (
    config_key,
    config_value,
    data_type,
    min_value,
    max_value,
    unit,
    config_group,
    display_order,
    description,
    editable,
    tooltip
) VALUES (
    'REPORT_MAX_RANGE_DAYS',
    '366',
    'INTEGER',
    1,
    3660,
    'ngày',
    'SECURITY',
    77,
    'Giới hạn khoảng ngày tối đa khi tạo báo cáo an ninh',
    true,
    'Số ngày tối đa cho phép trong một lần xuất báo cáo an ninh tổng hợp hoặc tải PDF (mặc định 366 ngày).'
)
ON CONFLICT (config_key) DO NOTHING;
