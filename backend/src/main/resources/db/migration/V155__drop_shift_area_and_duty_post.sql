-- ============================================================================
-- V155 (F1): Bỏ "Vị trí trực" (duty post) và "Khu vực" của ca trực
-- ============================================================================
-- FM chỉ gán toà cho đội / ca, bảo vệ tự chia vị trí với nhau. Ca chỉ còn toà (guard_shifts.building_id) kèm cờ luân
-- chuyển is_cross_building / cross_building_reason. Không đụng khu vực của sự cố, của camera, của module ra vào.
--
-- ⚠ Xoá cột và bảng, KHÔNG hoàn tác được: phải pg_dump DB trước khi áp migration này lên DB thật.
--
-- Giữ audit_event_types ('DUTY_POST_TYPE', 'UPDATE'): audit_logs có FK (target_type, action) tới bảng đó và nhật ký cũ
-- loại DUTY_POST_TYPE vẫn phải đọc được (AuditTargetType.DUTY_POST_TYPE giữ lại trong code).

-- 1. Điền toà cho ca cũ còn thiếu (building_id IS NULL), lần lượt 3 bước, bước sau chỉ xét ca bước trước chưa điền được

-- 1a. Khu vực -> tầng -> toà (giống bước 4.1 của V91)
UPDATE guard_shifts gs
SET building_id = f.building_id
FROM areas a
JOIN floors f ON a.floor_id = f.id
WHERE gs.building_id IS NULL
  AND gs.area_id = a.id
  AND f.building_id IS NOT NULL;

-- 1b. Tên toà ghi trên khu vực khớp tên toà (bỏ khoảng trắng hai đầu, không phân biệt hoa thường)
UPDATE guard_shifts gs
SET building_id = b.id
FROM areas a
JOIN buildings b ON lower(trim(a.building)) = lower(trim(b.name))
WHERE gs.building_id IS NULL
  AND gs.area_id = a.id;

-- 1c. Toà của đội của bảo vệ (giống bước 4.2 của V91)
UPDATE guard_shifts gs
SET building_id = gt.building_id
FROM users u
JOIN guard_teams gt ON u.team_id = gt.id
WHERE gs.building_id IS NULL
  AND gs.guard_id = u.id
  AND gt.building_id IS NOT NULL;

DO $$
DECLARE
    remaining BIGINT;
BEGIN
    SELECT COUNT(*) INTO remaining FROM guard_shifts WHERE building_id IS NULL;
    RAISE NOTICE 'V155: % ca trực vẫn chưa có building_id sau khi điền (khi hiển thị lấy theo mô tả đội)', remaining;
END $$;

-- 2. Bỏ khu vực của ca
DROP INDEX IF EXISTS idx_guard_shifts_date_area;
ALTER TABLE guard_shifts DROP COLUMN IF EXISTS area_id;

-- 3. Bỏ vị trí trực của ca
ALTER TABLE guard_shifts DROP CONSTRAINT IF EXISTS fk_guard_shifts_duty_post;
ALTER TABLE guard_shifts DROP COLUMN IF EXISTS duty_post_code;

-- 4. Bỏ danh mục vị trí trực
DROP TABLE IF EXISTS duty_post_types;

-- 5. KHÔNG xoá dòng audit_event_types của DUTY_POST_TYPE (nhật ký cũ trỏ tới)
