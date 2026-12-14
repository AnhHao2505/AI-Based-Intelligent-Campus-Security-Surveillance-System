-- V187: Xóa bản ghi sự cố tạm đã gộp ("Đã gộp vào sự cố #...") và sự cố tự đóng do AI xác minh danh tính muộn
-- ("Tự đóng: AI xác minh danh tính muộn..."), kèm xóa nhật ký ra vào người lạ tương ứng khi đã có lượt hợp lệ.
-- Thứ tự xóa tuân thủ khóa ngoại trên security_incidents (incident_dispatch_offers dùng NO ACTION).
DO $$
DECLARE
    v_target_ids UUID[];
BEGIN
    IF to_regclass('public.security_incidents') IS NULL THEN
        RETURN;
    END IF;

    IF to_regclass('public.camera_access_logs') IS NOT NULL THEN
        DELETE FROM camera_access_logs l
        USING security_incidents si
        WHERE si.status = 'RESOLVED_DISMISSED'
          AND si.resolution_notes IS NOT NULL
          AND (
              (
                  si.resolution_notes LIKE '%Tự đóng: AI xác minh danh tính muộn%'
                  AND (
                      l.source_reference_id = si.id
                      OR (
                          l.camera_code = si.camera_code
                          AND l.logged_at = si.detected_at
                          AND l.user_code = 'UNKNOWN'
                          AND l.access_result IN ('UNKNOWN_PERSON', 'PERSON_INTRUSION')
                          AND EXISTS (
                              SELECT 1
                              FROM camera_access_logs auth_log
                              WHERE auth_log.camera_code = si.camera_code
                                AND auth_log.access_result = 'AUTHORIZED_PERSON'
                                AND auth_log.logged_at >= si.detected_at - INTERVAL '5 seconds'
                                AND auth_log.logged_at <= COALESCE(si.resolved_at, si.detected_at) + INTERVAL '5 seconds'
                          )
                      )
                  )
              )
              OR (
                  LOWER(BTRIM(si.resolution_notes)) LIKE 'đã gộp vào sự cố%'
                  AND l.source_reference_id = si.id
              )
          );
    END IF;

    SELECT COALESCE(ARRAY_AGG(id), ARRAY[]::UUID[])
    INTO v_target_ids
    FROM security_incidents
    WHERE status = 'RESOLVED_DISMISSED'
      AND resolution_notes IS NOT NULL
      AND (
          LOWER(BTRIM(resolution_notes)) LIKE 'đã gộp vào sự cố%'
          OR resolution_notes LIKE '%Tự đóng: AI xác minh danh tính muộn%'
      );

    IF COALESCE(ARRAY_LENGTH(v_target_ids, 1), 0) = 0 THEN
        RETURN;
    END IF;

    IF to_regclass('public.incident_dispatch_offers') IS NOT NULL THEN
        DELETE FROM incident_dispatch_offers
        WHERE incident_id = ANY(v_target_ids);
    END IF;

    IF to_regclass('public.incident_escalations') IS NOT NULL THEN
        DELETE FROM incident_escalations
        WHERE incident_id = ANY(v_target_ids);
    END IF;

    IF to_regclass('public.incident_related_events') IS NOT NULL THEN
        DELETE FROM incident_related_events
        WHERE incident_id = ANY(v_target_ids);
    END IF;

    IF to_regclass('public.camera_recordings') IS NOT NULL THEN
        UPDATE camera_recordings
        SET incident_id = NULL
        WHERE incident_id = ANY(v_target_ids);
    END IF;

    IF to_regclass('public.surveillance_suspicions') IS NOT NULL THEN
        UPDATE surveillance_suspicions
        SET incident_id = NULL
        WHERE incident_id = ANY(v_target_ids);
    END IF;

    DELETE FROM security_incidents
    WHERE id = ANY(v_target_ids);
END $$;
