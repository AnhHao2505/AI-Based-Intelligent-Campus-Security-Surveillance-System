-- ============================================================================
-- V165: Tổ chức lại nhóm (config_group) và thứ tự hiển thị (display_order)
--       cho toàn bộ 77 tham số cấu hình hệ thống theo 7 nhóm nghiệp vụ ưu tiên:
--         1. AI_CONFIG        (14): AI & Camera
--         2. INCIDENT         (12): Sự cố & Điều phối
--         3. GUARD            ( 7): Bảo vệ & Tuần tra
--         4. ACCESS_AND_EVENT (15): Truy cập & Sự kiện
--         5. GUEST            (12): Khách ghé thăm
--         6. NOTIFICATION     ( 5): Thông báo
--         7. ACCOUNT          (12): Tài khoản & Bảo mật
-- ============================================================================

-- 1. AI_CONFIG (14 tham số)
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  1 WHERE config_key = 'AI_FACE_MATCH_THRESHOLD';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  2 WHERE config_key = 'AI_DETECTION_CONFIDENCE';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  3 WHERE config_key = 'AI_FACE_CONFIDENCE';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  4 WHERE config_key = 'AI_AFTER_HOUR_START';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  5 WHERE config_key = 'AI_AFTER_HOUR_END';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  6 WHERE config_key = 'AI_NIGHT_ALLOWED_ACCESS_SOURCES';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  7 WHERE config_key = 'AI_UNKNOWN_ALERT_COOLDOWN_SECONDS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  8 WHERE config_key = 'AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order =  9 WHERE config_key = 'AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 10 WHERE config_key = 'INCIDENT_DEDUP_WINDOW_MINUTES';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 11 WHERE config_key = 'RECORDING_RETENTION_HOURS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 12 WHERE config_key = 'INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 13 WHERE config_key = 'RECORDING_STREAM_TOKEN_SECONDS';
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 14 WHERE config_key = 'ANNOTATED_STREAM_TOKEN_SECONDS';

-- 2. INCIDENT (12 tham số)
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  1 WHERE config_key = 'DISPATCH_ENABLED';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  2 WHERE config_key = 'DISPATCH_LOAD_WINDOW_MINUTES';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  3 WHERE config_key = 'DISPATCH_CHECK_SECONDS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  4 WHERE config_key = 'INCIDENT_SEVERITY_DEFAULT';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  5 WHERE config_key = 'INCIDENT_ESCALATE_FM_MINUTES';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  6 WHERE config_key = 'INCIDENT_ESCALATION_CHECK_SECONDS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  7 WHERE config_key = 'INCIDENT_CLAIM_MAX_CONCURRENT';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  8 WHERE config_key = 'ENTRY_LOG_DEBOUNCE_SECONDS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order =  9 WHERE config_key = 'ENTRY_LOG_RETENTION_DAYS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 10 WHERE config_key = 'INCIDENT_IMAGE_RETENTION_DAYS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 11 WHERE config_key = 'INCIDENT_DEAD_LETTER_RETENTION_DAYS';
UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 12 WHERE config_key = 'REPORT_MAX_RANGE_DAYS';

-- 3. GUARD (7 tham số)
UPDATE system_configurations SET config_group = 'GUARD', display_order = 1 WHERE config_key = 'GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 2 WHERE config_key = 'GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 3 WHERE config_key = 'GUARD_SHIFT_ABSENT_SCAN_MINUTES';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 4 WHERE config_key = 'GUARD_INCIDENT_ACCESS_MINUTES';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 5 WHERE config_key = 'GUARD_INCIDENT_EXIT_GRACE_MINUTES';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 6 WHERE config_key = 'WALKING_SPEED_MPS';
UPDATE system_configurations SET config_group = 'GUARD', display_order = 7 WHERE config_key = 'FLOOR_CHANGE_SECONDS';

-- 4. ACCESS_AND_EVENT (15 tham số)
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  1 WHERE config_key = 'ACCESS_REQUEST_MAX_GROUP_MEMBERS';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  2 WHERE config_key = 'ACCESS_REQUEST_MAX_DURATION_HOURS';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  3 WHERE config_key = 'ACCESS_REQUEST_MAX_ADVANCE_DAYS';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  4 WHERE config_key = 'ACCESS_REQUEST_PAST_START_BUFFER_MINUTES';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  5 WHERE config_key = 'ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  6 WHERE config_key = 'ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  7 WHERE config_key = 'ACCESS_REQUEST_MAX_LEVEL_GAP';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  8 WHERE config_key = 'ACCESS_LEVEL_DEFAULT_NORMAL_USER';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order =  9 WHERE config_key = 'ACCESS_LEVEL_DEFAULT_GUARD';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 10 WHERE config_key = 'ACCESS_LEVEL_DEFAULT_FACILITY_MANAGER';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 11 WHERE config_key = 'ACCESS_LEVEL_DEFAULT_ADMIN';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 12 WHERE config_key = 'EVENT_MODE_MIN_MINUTES';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 13 WHERE config_key = 'EVENT_MODE_EXPIRY_REMINDER_MINUTES';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 14 WHERE config_key = 'EVENT_MODE_SCHEDULE_MAX_LEAD_DAYS';
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 15 WHERE config_key = 'EVENT_MODE_SCHEDULE_REMINDER_MINUTES';

-- 5. GUEST (12 tham số)
UPDATE system_configurations SET config_group = 'GUEST', display_order =  1 WHERE config_key = 'GUEST_HOST_MIN_LEVEL';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  2 WHERE config_key = 'GUEST_MAX_PER_VISIT';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  3 WHERE config_key = 'GUEST_VISIT_MAX_HOURS';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  4 WHERE config_key = 'GUEST_MAX_ADVANCE_DAYS';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  5 WHERE config_key = 'GUEST_PHOTO_MAX_KB';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  6 WHERE config_key = 'GUEST_PHOTO_URL_TTL_SECONDS';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  7 WHERE config_key = 'GUEST_PHOTO_REMINDER_MINUTES_BEFORE';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  8 WHERE config_key = 'GUEST_PURPOSE_MIN_LENGTH';
UPDATE system_configurations SET config_group = 'GUEST', display_order =  9 WHERE config_key = 'GUEST_PURPOSE_MAX_LENGTH';
UPDATE system_configurations SET config_group = 'GUEST', display_order = 10 WHERE config_key = 'GUEST_FACE_RETENTION_HOURS';
UPDATE system_configurations SET config_group = 'GUEST', display_order = 11 WHERE config_key = 'GUEST_RECORD_RETENTION_DAYS';
UPDATE system_configurations SET config_group = 'GUEST', display_order = 12 WHERE config_key = 'GUEST_CONSENT_NOTICE_VERSION';

-- 6. NOTIFICATION (5 tham số)
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 1 WHERE config_key = 'NOTIFICATION_PENDING_OVERDUE_HOURS';
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 2 WHERE config_key = 'NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES';
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 3 WHERE config_key = 'NOTIFICATION_STARTING_SOON_SCAN_MINUTES';
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 4 WHERE config_key = 'NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES';
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 5 WHERE config_key = 'NOTIFICATION_CAMERA_OFFLINE_SECONDS';

-- 7. ACCOUNT (12 tham số)
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  1 WHERE config_key = 'LOGIN_MAX_FAILED_ATTEMPTS';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  2 WHERE config_key = 'LOGIN_FAILED_WINDOW_MINUTES';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  3 WHERE config_key = 'LOGIN_LOCK_MINUTES';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  4 WHERE config_key = 'LOGIN_IP_RATE_PER_MINUTE';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  5 WHERE config_key = 'PASSWORD_MIN_LENGTH';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  6 WHERE config_key = 'PASSWORD_RESET_TOKEN_MINUTES';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  7 WHERE config_key = 'REASON_MIN_LENGTH';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  8 WHERE config_key = 'REASON_MAX_LENGTH';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order =  9 WHERE config_key = 'USER_BULK_IMPORT_MAX_ROWS';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 10 WHERE config_key = 'USER_FACE_IMAGE_MAX_KB';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 11 WHERE config_key = 'DELETED_USER_FACE_RETENTION_DAYS';
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 12 WHERE config_key = 'SECURITY_MEMBER_LOOKUP_RATE_PER_MINUTE';
