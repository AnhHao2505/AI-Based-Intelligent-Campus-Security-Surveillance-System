-- Chuẩn hóa tên camera cũ về camera_code (đồng bộ với cơ chế định danh theo mã camera)
UPDATE cameras
SET name = camera_code
WHERE camera_code IS NOT NULL
  AND name IS DISTINCT FROM camera_code;

-- Chuẩn hóa ghi chú sự cố cũ của camera hành lang (CORRIDOR) còn lưu tên hành lang cũ
UPDATE security_incidents si
SET resolution_notes = regexp_replace(
    si.resolution_notes,
    'Vị trí:\s*Hành lang[^\n]*',
    'Vị trí: Hành lang',
    'gi'
)
FROM cameras c
WHERE si.camera_code = c.camera_code
  AND c.camera_type = 'CORRIDOR'
  AND si.resolution_notes ~* 'Vị trí:\s*Hành lang\s+\S+';
