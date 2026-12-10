-- ============================================================================
-- V171 (G4 P1): AI Profile có version
--   Mỗi lần ADMIN đổi tham số AI (hoặc rollback) = 1 dòng mới, version_no tăng dần; luôn đúng 1 dòng ACTIVE.
--   Bảng chỉ được thêm: trigger chặn mọi UPDATE trừ ACTIVE -> SUPERSEDED (không đổi cột nào khác) và chặn DELETE.
--   v1 lấy 3 ngưỡng đang có trong system_configurations, sau đó xoá 3 khoá đó (mọi chỗ đọc đã chuyển sang
--   AiProfileService). Lịch sử sửa 3 khoá vẫn còn trong system_configuration_change_logs (không có FK).
-- ============================================================================
CREATE TABLE ai_profile_versions (
    id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    version_no             INTEGER      NOT NULL,
    status                 VARCHAR(20)  NOT NULL,
    model_id               UUID         NOT NULL REFERENCES ai_models (id),
    params                 JSONB        NOT NULL,
    class_policies         JSONB        NOT NULL DEFAULT '[]'::jsonb,
    change_reason          VARCHAR(500) NOT NULL,
    based_on_version_no    INTEGER      NULL,
    rollback_of_version_no INTEGER      NULL,
    created_by             UUID         NULL REFERENCES users (id),
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    activated_at           TIMESTAMPTZ  NULL,
    CONSTRAINT uq_ai_profile_versions_version_no UNIQUE (version_no),
    CONSTRAINT chk_ai_profile_versions_status CHECK (status IN ('ACTIVE', 'SUPERSEDED')),
    CONSTRAINT chk_ai_profile_versions_version_no CHECK (version_no > 0)
);

CREATE UNIQUE INDEX uq_ai_profile_versions_single_active
    ON ai_profile_versions (status) WHERE status = 'ACTIVE';

CREATE OR REPLACE FUNCTION trg_ai_profile_versions_guard()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'ai_profile_versions is append-only: delete is prohibited';
    END IF;
    IF OLD.status = 'ACTIVE' AND NEW.status = 'SUPERSEDED'
       AND NEW.id = OLD.id
       AND NEW.version_no = OLD.version_no
       AND NEW.model_id = OLD.model_id
       AND NEW.params = OLD.params
       AND NEW.class_policies = OLD.class_policies
       AND NEW.change_reason = OLD.change_reason
       AND NEW.based_on_version_no IS NOT DISTINCT FROM OLD.based_on_version_no
       AND NEW.rollback_of_version_no IS NOT DISTINCT FROM OLD.rollback_of_version_no
       AND NEW.created_by IS NOT DISTINCT FROM OLD.created_by
       AND NEW.created_at = OLD.created_at
       AND NEW.activated_at IS NOT DISTINCT FROM OLD.activated_at THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'ai_profile_versions is append-only: only status ACTIVE -> SUPERSEDED is allowed';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ai_profile_versions_append_only
    BEFORE UPDATE OR DELETE ON ai_profile_versions
    FOR EACH ROW EXECUTE FUNCTION trg_ai_profile_versions_guard();

-- v1: 3 ngưỡng = giá trị hiện tại trong system_configurations (thiếu / sai kiểu -> mặc định của ConfigKey);
-- grace / hold = mặc định ai-service (config.py), unknown_marker = 3 giây.
INSERT INTO ai_profile_versions (version_no, status, model_id, params, class_policies, change_reason, activated_at)
SELECT 1,
       'ACTIVE',
       m.id,
       jsonb_build_object(
           'face_match_threshold', COALESCE((SELECT CASE WHEN config_value ~ '^[0-9]+(\.[0-9]+)?$' THEN config_value::numeric END
                                             FROM system_configurations WHERE config_key = 'AI_FACE_MATCH_THRESHOLD'), 0.50),
           'detection_confidence', COALESCE((SELECT CASE WHEN config_value ~ '^[0-9]+(\.[0-9]+)?$' THEN config_value::numeric END
                                             FROM system_configurations WHERE config_key = 'AI_DETECTION_CONFIDENCE'), 0.35),
           'face_confidence',      COALESCE((SELECT CASE WHEN config_value ~ '^[0-9]+(\.[0-9]+)?$' THEN config_value::numeric END
                                             FROM system_configurations WHERE config_key = 'AI_FACE_CONFIDENCE'), 0.45),
           'identity_grace_seconds', 1.5,
           'identity_hold_seconds', 1.0,
           'unknown_marker_seconds', 3
       ),
       '[{"class_name":"person","action":"EVALUATE_ACCESS"}]'::jsonb,
       'Initial version migrated from system configuration',
       now()
FROM ai_models m
WHERE m.name = 'yolo26n' AND m.status = 'BUILT_IN';

DELETE FROM system_configurations
WHERE config_key IN ('AI_FACE_MATCH_THRESHOLD', 'AI_DETECTION_CONFIDENCE', 'AI_FACE_CONFIDENCE');
