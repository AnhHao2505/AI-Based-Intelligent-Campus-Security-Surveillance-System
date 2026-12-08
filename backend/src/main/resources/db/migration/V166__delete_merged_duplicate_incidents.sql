-- V166: Xóa các bản ghi sự cố cũ đã bị đóng do gộp trùng ("Đã gộp vào sự cố #...")
-- Thứ tự xóa tuân thủ khóa ngoại trên security_incidents (incident_dispatch_offers dùng NO ACTION).
DO $$
DECLARE
    v_merged_ids UUID[];
BEGIN
    IF to_regclass('public.security_incidents') IS NULL THEN
        RETURN;
    END IF;

    SELECT COALESCE(ARRAY_AGG(id), ARRAY[]::UUID[])
    INTO v_merged_ids
    FROM security_incidents
    WHERE resolution_notes IS NOT NULL
      AND LOWER(BTRIM(resolution_notes)) LIKE 'đã gộp vào sự cố%';

    IF COALESCE(ARRAY_LENGTH(v_merged_ids, 1), 0) = 0 THEN
        RETURN;
    END IF;

    IF to_regclass('public.incident_dispatch_offers') IS NOT NULL THEN
        DELETE FROM incident_dispatch_offers
        WHERE incident_id = ANY(v_merged_ids);
    END IF;

    IF to_regclass('public.incident_escalations') IS NOT NULL THEN
        DELETE FROM incident_escalations
        WHERE incident_id = ANY(v_merged_ids);
    END IF;

    IF to_regclass('public.camera_recordings') IS NOT NULL THEN
        UPDATE camera_recordings
        SET incident_id = NULL
        WHERE incident_id = ANY(v_merged_ids);
    END IF;

    DELETE FROM security_incidents
    WHERE id = ANY(v_merged_ids);
END $$;
