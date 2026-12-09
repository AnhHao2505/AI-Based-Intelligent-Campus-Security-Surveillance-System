-- ============================================================================
-- V168: Tách "ý định bật stream của người dùng" khỏi trạng thái kết nối hiển thị (operational_status)
--   stream_desired_enabled chỉ đổi theo hành động người dùng: bật stream thành công -> true;
--   ngắt stream, tắt (decommission), xoá camera -> false. Job đồng bộ trạng thái và heartbeat edge không ghi cột này.
--   Backend dùng cột này để gửi cấu hình stream retained (enabled) khi khởi động và khi edge kết nối lại.
--
--   BACKFILL LÀ ƯỚC LƯỢNG MỘT LẦN: lúc migrate không biết được ý định thật của người dùng, nên lấy camera
--   ACTIVE, chưa xoá, có cấu hình stream và đang operational_status = 'ONLINE' tại thời điểm migrate làm true.
--   Camera đang OFFLINE vì mất kết nối (không phải do người dùng ngắt) sẽ thành false và cần bấm bật stream lại một lần.
-- ============================================================================
ALTER TABLE cameras ADD COLUMN IF NOT EXISTS stream_desired_enabled BOOLEAN NOT NULL DEFAULT false;

UPDATE cameras c
SET stream_desired_enabled = true
WHERE c.status = 'ACTIVE'
  AND c.deleted_at IS NULL
  AND c.operational_status = 'ONLINE'
  AND EXISTS (SELECT 1 FROM camera_stream_configurations s WHERE s.camera_id = c.id);
