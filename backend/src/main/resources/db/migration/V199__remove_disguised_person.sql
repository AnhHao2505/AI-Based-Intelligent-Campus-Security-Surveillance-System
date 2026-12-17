-- V199: Bỏ hẳn loại cảnh báo DISGUISED_PERSON (người hoá trang / che mặt).
--   - Xoá sự cố DISGUISED_PERSON cùng dữ liệu con (thứ tự theo khoá ngoại của security_incidents, như V166 / V187)
--   - Xoá nhật ký ra vào có access_result = 'DISGUISED_PERSON' và thông báo trỏ tới các sự cố đó
--   - Xoá luật mức độ nghiêm trọng của loại này (incident_severity_rules, V181)
--   - Bỏ cột camera_detection_settings.disguised_alert_enabled (V185)
-- Bản ghi quay camera (camera_recordings) được giữ lại, chỉ gỡ liên kết tới sự cố đã xoá.
DO $$
DECLARE
    v_ids UUID[];
BEGIN
    IF to_regclass('public.security_incidents') IS NOT NULL THEN
        SELECT COALESCE(ARRAY_AGG(id), ARRAY[]::UUID[])
        INTO v_ids
        FROM security_incidents
        WHERE event_type = 'DISGUISED_PERSON';

        IF COALESCE(ARRAY_LENGTH(v_ids, 1), 0) > 0 THEN
            IF to_regclass('public.camera_access_logs') IS NOT NULL THEN
                DELETE FROM camera_access_logs WHERE source_reference_id = ANY(v_ids);
            END IF;

            IF to_regclass('public.notifications') IS NOT NULL THEN
                DELETE FROM notifications WHERE reference_id = ANY(v_ids);
            END IF;

            IF to_regclass('public.incident_dispatch_offers') IS NOT NULL THEN
                DELETE FROM incident_dispatch_offers WHERE incident_id = ANY(v_ids);
            END IF;

            IF to_regclass('public.incident_escalations') IS NOT NULL THEN
                DELETE FROM incident_escalations WHERE incident_id = ANY(v_ids);
            END IF;

            IF to_regclass('public.incident_related_events') IS NOT NULL THEN
                DELETE FROM incident_related_events WHERE incident_id = ANY(v_ids);
            END IF;

            IF to_regclass('public.camera_recordings') IS NOT NULL THEN
                UPDATE camera_recordings SET incident_id = NULL WHERE incident_id = ANY(v_ids);
            END IF;

            DELETE FROM security_incidents WHERE id = ANY(v_ids);
        END IF;
    END IF;

    IF to_regclass('public.camera_access_logs') IS NOT NULL THEN
        DELETE FROM camera_access_logs WHERE access_result = 'DISGUISED_PERSON';
    END IF;

    IF to_regclass('public.incident_severity_rules') IS NOT NULL THEN
        DELETE FROM incident_severity_rules WHERE event_type = 'DISGUISED_PERSON';
    END IF;
END $$;

ALTER TABLE camera_detection_settings
    DROP COLUMN IF EXISTS disguised_alert_enabled;
