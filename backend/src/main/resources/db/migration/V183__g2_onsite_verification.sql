-- ============================================================================
-- V183 (G2): xác minh tại chỗ cho sự cố SUSPICIOUS_MOVING_OBJECT và ANIMAL_INTRUSION.
--   Sự cố vật thể bao gồm lớp vật thể đặt "Cảnh báo" trong AI Profile;
--   sự cố người giữ nguyên luồng cũ. Khu PUBLIC / CONFIDENTIAL xử lý từ xa; khu HIGHLY_CONFIDENTIAL bắt buộc
--   bảo vệ đến tận nơi (requires_on_site = true) trước khi kết luận.
--   1. security_incidents thêm cột:
--      requires_on_site          true = phải ghi nhận đến nơi trước khi đóng sự cố
--      on_site_at / on_site_by   lúc và người được ghi nhận đã đến nơi
--      on_site_method            CAMERA (camera khu nhận ra bảo vệ, nguồn INCIDENT_RESPONSE) / MANUAL (bảo vệ tự xác nhận kèm ảnh)
--      on_site_manual_reason     lý do camera không nhận ra (chỉ với MANUAL)
--      on_site_manual_image_key  object key ảnh xác nhận trong bucket bằng chứng (không lưu link)
--      on_site_crosscheck        đối chiếu camera của khu quanh lúc xác nhận thủ công; NULL = chưa có kết quả
--      false_alarm_reason        lý do bác bỏ dạng FALSE_ALARM của sự cố G2
--   2. Ba tham số nhóm INCIDENT (chỉ Backend đọc, không gửi xuống AI):
--      ONSITE_ARRIVAL_DEADLINE_MINUTES  thời hạn bảo vệ phải đến nơi sau khi nhận sự cố
--      ONSITE_CROSSCHECK_SECONDS        nửa cửa sổ đối chiếu camera quanh lúc xác nhận thủ công
--      ONSITE_IMAGE_MAX_MB             kích thước ảnh xác nhận tối đa
--   3. Cặp audit SECURITY_INCIDENT / CONFIRM_ON_SITE (bảo vệ xác nhận thủ công) và ON_SITE_ARRIVED_CAMERA (camera ghi
--      nhận bảo vệ đến nơi, actor SYSTEM).
--   4. incident_related_events (E3): cảnh báo người lạ mới ở khu đang có sự cố vật thể CLAIMED (trong thời hạn quyền
--      INCIDENT_RESPONSE) được gắn vào sự cố đó thay vì tạo sự cố mới. event_id UNIQUE: MQTT gửi lại cùng tin chỉ có 1 dòng.
--      snapshot_key: object key ảnh trong bucket bằng chứng (job dọn file mồ côi coi là có tham chiếu).
--   5. (G2-B, gộp từ V185) index một phần cho job quá hạn đến nơi: sự cố CLAIMED, phải đến nơi, chưa có on_site_at.
--   6. (G2-B, gộp từ V186) trả lại sự cố (release): một lượt phân phối mới được mời lại cùng bảo vệ -> bỏ UNIQUE
--      (incident_id, guard_id) của incident_dispatch_offers, thay bằng UNIQUE một phần chỉ cho lời mời còn chờ
--      (response IS NULL): mỗi bảo vệ vẫn có tối đa một lời mời đang chờ cho mỗi sự cố. Audit SECURITY_INCIDENT / REVOKE.
--   7. Index biểu thức trên audit_logs (CONFIRM_ON_SITE) theo new_value.onSiteManualImageKey: job dọn file mồ côi giữ ảnh
--      xác nhận của lượt đã release (sự cố không còn key, audit vẫn còn).
-- ============================================================================
ALTER TABLE security_incidents
    ADD COLUMN IF NOT EXISTS requires_on_site         BOOLEAN      NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS on_site_at               TIMESTAMPTZ  NULL,
    ADD COLUMN IF NOT EXISTS on_site_by               UUID         NULL REFERENCES users (id),
    ADD COLUMN IF NOT EXISTS on_site_method           VARCHAR(10)  NULL,
    ADD COLUMN IF NOT EXISTS on_site_manual_reason    VARCHAR(20)  NULL,
    ADD COLUMN IF NOT EXISTS on_site_manual_image_key VARCHAR(512) NULL,
    ADD COLUMN IF NOT EXISTS on_site_crosscheck       VARCHAR(20)  NULL,
    ADD COLUMN IF NOT EXISTS false_alarm_reason       VARCHAR(20)  NULL;

UPDATE security_incidents AS i
SET requires_on_site = true
FROM areas AS a
WHERE i.area_id = a.id
  AND a.area_level = 'HIGHLY_CONFIDENTIAL'
  AND i.status IN ('NEW', 'CLAIMED')
  AND i.event_type IN ('SUSPICIOUS_MOVING_OBJECT', 'ANIMAL_INTRUSION');

ALTER TABLE security_incidents
    ADD CONSTRAINT chk_security_incidents_on_site_method
        CHECK (on_site_method IS NULL OR on_site_method IN ('CAMERA', 'MANUAL')),
    ADD CONSTRAINT chk_security_incidents_on_site_manual_reason
        CHECK (on_site_manual_reason IS NULL OR on_site_manual_reason IN ('BACKLIGHT', 'FACE_COVERED', 'TOO_FAR', 'OTHER')),
    ADD CONSTRAINT chk_security_incidents_on_site_crosscheck
        CHECK (on_site_crosscheck IS NULL OR on_site_crosscheck IN ('PERSON_SEEN', 'NO_PERSON', 'CAMERA_OFFLINE')),
    ADD CONSTRAINT chk_security_incidents_false_alarm_reason
        CHECK (false_alarm_reason IS NULL OR false_alarm_reason IN ('ANIMAL', 'HANGING_OBJECT', 'LIGHTING', 'OTHER')),
    ADD CONSTRAINT chk_security_incidents_on_site_consistent
        CHECK ((on_site_at IS NULL AND on_site_method IS NULL) OR (on_site_at IS NOT NULL AND on_site_method IS NOT NULL));

INSERT INTO system_configurations (
    config_key, config_value, data_type, min_value, max_value, unit, config_group, display_order, description, editable, tooltip
) VALUES
    ('ONSITE_ARRIVAL_DEADLINE_MINUTES', '5', 'INTEGER', 1, 60, 'phút', 'INCIDENT', 13,
     'Minutes a guard has to arrive on site after claiming an on-site verification incident in a highly confidential area', true,
     'Moving-object and animal intrusion incidents in highly confidential areas must be verified on site before they can be closed. The guard who claimed the incident should be recognised by an area camera, or confirm arrival manually with a photo, within this many minutes. Recommended: 5 minutes.'),
    ('ONSITE_CROSSCHECK_SECONDS', '60', 'INTEGER', 10, 600, 'giây', 'INCIDENT', 14,
     'Seconds before and after a manual on-site confirmation in which the area cameras are checked for a detected person', true,
     'When a guard confirms arrival manually, the system looks for a person detected by the cameras of the area within this many seconds before and after the confirmation, and records PERSON_SEEN, NO_PERSON or CAMERA_OFFLINE. Recommended: 60 seconds.'),
    ('ONSITE_IMAGE_MAX_MB', '10', 'INTEGER', 1, 50, 'MB', 'INCIDENT', 15,
     'Maximum size in megabytes of a manual on-site confirmation photo', true,
     'The maximum allowed size of a JPEG photo uploaded to confirm on-site arrival manually.')
ON CONFLICT (config_key) DO NOTHING;

INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('SECURITY_INCIDENT', 'CONFIRM_ON_SITE', 'INCIDENT', 'Bảo vệ xác nhận đã đến nơi xử lý sự cố'),
    ('SECURITY_INCIDENT', 'ON_SITE_ARRIVED_CAMERA', 'INCIDENT', 'Camera ghi nhận bảo vệ đã đến nơi xử lý sự cố')
ON CONFLICT (target_type, action) DO NOTHING;

CREATE TABLE IF NOT EXISTS incident_related_events (
    id           UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id  UUID         NOT NULL REFERENCES security_incidents (id) ON DELETE CASCADE,
    event_id     VARCHAR(100) NULL,
    camera_id    UUID         NULL REFERENCES cameras (id) ON DELETE SET NULL,
    occurred_at  TIMESTAMPTZ  NOT NULL,
    snapshot_key VARCHAR(512) NULL,
    event_type   VARCHAR(50)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_incident_related_events_event_id UNIQUE (event_id)
);

CREATE INDEX IF NOT EXISTS idx_incident_related_events_incident
    ON incident_related_events (incident_id, occurred_at);

-- 5. (G2-B) job quá hạn đến nơi
CREATE INDEX IF NOT EXISTS idx_security_incidents_onsite_arrival_due
    ON security_incidents (claimed_at, id)
    WHERE status = 'CLAIMED' AND requires_on_site AND on_site_at IS NULL;

-- 6. (G2-B) trả lại sự cố: lượt phân phối mới được mời lại cùng bảo vệ; mỗi bảo vệ tối đa một lời mời đang chờ / sự cố
ALTER TABLE incident_dispatch_offers DROP CONSTRAINT IF EXISTS uq_incident_dispatch_offers;
CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_dispatch_offers_pending
    ON incident_dispatch_offers (incident_id, guard_id) WHERE response IS NULL;

INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('SECURITY_INCIDENT', 'REVOKE', 'INCIDENT', 'Bảo vệ trả lại sự cố đang tiếp nhận')
ON CONFLICT (target_type, action) DO NOTHING;

-- 7. Job dọn file mồ côi tra ảnh xác nhận theo audit CONFIRM_ON_SITE
CREATE INDEX IF NOT EXISTS idx_audit_logs_onsite_image_key
    ON audit_logs ((new_value ->> 'onSiteManualImageKey'))
    WHERE target_type = 'SECURITY_INCIDENT' AND action = 'CONFIRM_ON_SITE';
