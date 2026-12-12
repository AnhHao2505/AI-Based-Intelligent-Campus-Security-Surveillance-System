INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable)
VALUES ('animal_detection_confidence', 'DECIMAL', 0.25, 0.65, NULL, 'B', 5,
        'Ngưỡng phát hiện động vật',
        'Độ tin cậy tối thiểu để AI ghi nhận phát hiện động vật. Tăng ngưỡng giúp giảm phát hiện nhầm nhưng có thể bỏ sót động vật.',
        true)
ON CONFLICT (param_key) DO NOTHING;

DO $$
DECLARE
    cur ai_profile_versions%ROWTYPE;
BEGIN
    SELECT * INTO cur FROM ai_profile_versions WHERE status = 'ACTIVE';
    IF NOT FOUND OR cur.params ? 'animal_detection_confidence' THEN
        RETURN;
    END IF;

    -- V171 cho phép chuyển trạng thái ACTIVE -> SUPERSEDED.
    UPDATE ai_profile_versions SET status = 'SUPERSEDED' WHERE id = cur.id;

    INSERT INTO ai_profile_versions (version_no, status, model_id, params, class_policies, change_reason,
                                     based_on_version_no, created_by, created_at, activated_at)
    VALUES ((SELECT MAX(version_no) + 1 FROM ai_profile_versions),
            'ACTIVE',
            cur.model_id,
            cur.params || jsonb_build_object('animal_detection_confidence', 0.25),
            cur.class_policies,
            'V184: add animal detection confidence',
            cur.version_no,
            NULL,
            now(),
            now());
END $$;
