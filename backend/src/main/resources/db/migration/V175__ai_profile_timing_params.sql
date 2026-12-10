-- ============================================================================
-- V175 (G1): 4 tham số thời gian mới trong AI Profile
--   access_check_timeout_seconds     (A) thời gian chờ Backend trả quyết định vào khu vực; gửi edge (khoá có sẵn ở ai-service)
--   suspicious_motion_min_duration   (B) chuyển động liên tục tối thiểu mới tính là "lạ"; gửi edge (khoá có sẵn ở ai-service)
--   suspicious_motion_confirm_seconds(B) thời gian xác nhận không có người sau khi thấy chuyển động; gửi edge (khoá MỚI ở ai-service)
--   alert_target_seconds             (A) mục tiêu tổng thời gian từ lúc thấy người tới lúc cảnh báo; CHỈ để kiểm, KHÔNG gửi edge
--   Luật tổng (AiProfileService): identity_grace_seconds + identity_hold_seconds + access_check_timeout_seconds <= alert_target_seconds.
--   alert_target_seconds = 4.0 (Lucas chốt 11/12): bằng tổng mặc định 1.5 + 1.0 + 1.5 trong trường hợp xấu nhất
--   (backend không phản hồi, chờ hết timeout); thực tế thường khoảng 2 s.
--
-- Giá trị đi kèm một version MỚI tạo từ version ACTIVE (ai_profile_versions chỉ được thêm: trigger V171 chặn sửa / xoá,
-- chỉ cho ACTIVE -> SUPERSEDED), không sửa version cũ. Không có version ACTIVE (DB thiếu seed V171) thì không tạo version.
-- Khoá ACCESS_CHECK_TIMEOUT / SUSPICIOUS_MOTION_MIN_DURATION không còn trong system_configurations (V142 đã xoá,
-- khoá thứ hai chưa từng có) nên không cần xoá nguồn cũ ở bảng đó.
-- ============================================================================
INSERT INTO ai_profile_param_specs (param_key, data_type, min_value, max_value, unit, group_code, display_order, label_vi, tooltip_vi, editable) VALUES
    ('access_check_timeout_seconds', 'DECIMAL', 0.5, 3.0, 'giây', 'A', 6,
     'Thời gian chờ kiểm tra quyền vào khu vực',
     'Thời gian tối đa camera chờ Backend trả quyết định quyền vào khu vực. Quá thời gian này AI coi như chưa xác định được quyền. Tăng: ít bỏ sót khi mạng chậm, nhưng cảnh báo đến chậm hơn. Giảm: cảnh báo nhanh hơn, dễ thiếu quyết định khi mạng chậm. Khuyến nghị 1,5 s.',
     true),
    ('alert_target_seconds', 'DECIMAL', 1.0, 10.0, 'giây', 'A', 7,
     'Mục tiêu tổng thời gian ra cảnh báo',
     'Tổng "thời gian chờ xác định danh tính" + "thời gian giữ thêm khi chưa khớp khuôn mặt" + "thời gian chờ kiểm tra quyền vào khu vực" không được vượt số giây này. Đây là thời gian tối đa trong trường hợp xấu nhất (backend không phản hồi); thường khoảng 2 s. Chỉ dùng để kiểm tra khi lưu, không gửi xuống camera. Khuyến nghị 4 s.',
     true),
    ('suspicious_motion_min_duration', 'DECIMAL', 0.2, 3.0, 'giây', 'B', 3,
     'Thời gian chuyển động tối thiểu',
     'Chuyển động trong vùng giám sát phải kéo dài liên tục ít nhất số giây này mới được xét là chuyển động lạ. Tăng: ít báo nhầm do rèm, bóng, côn trùng, nhưng chậm phát hiện. Giảm: nhạy hơn, dễ báo nhầm. Khuyến nghị 0,5 s.',
     true),
    ('suspicious_motion_confirm_seconds', 'DECIMAL', 0.0, 3.0, 'giây', 'B', 4,
     'Thời gian xác nhận không có người',
     'Sau khi thấy chuyển động, AI chờ thêm số giây này để chắc chắn không có người đi vào rồi mới báo chuyển động lạ. 0 = báo ngay. Tăng: ít báo nhầm khi người vừa bước vào khung hình, nhưng cảnh báo đến chậm hơn. Khuyến nghị 1 s.',
     true)
ON CONFLICT (param_key) DO NOTHING;

DO $$
DECLARE
    cur ai_profile_versions%ROWTYPE;
BEGIN
    SELECT * INTO cur FROM ai_profile_versions WHERE status = 'ACTIVE';
    IF NOT FOUND OR cur.params -> 'access_check_timeout_seconds' IS NOT NULL THEN
        RETURN;
    END IF;

    -- Trigger V171 cho phép đúng một kiểu UPDATE: ACTIVE -> SUPERSEDED (các cột khác giữ nguyên)
    UPDATE ai_profile_versions SET status = 'SUPERSEDED' WHERE id = cur.id;

    INSERT INTO ai_profile_versions (version_no, status, model_id, params, class_policies, change_reason,
                                     based_on_version_no, created_by, created_at, activated_at)
    VALUES ((SELECT MAX(version_no) + 1 FROM ai_profile_versions),
            'ACTIVE',
            cur.model_id,
            cur.params || jsonb_build_object(
                'access_check_timeout_seconds', 1.5,
                'suspicious_motion_min_duration', 0.5,
                'suspicious_motion_confirm_seconds', 1.0,
                'alert_target_seconds', 4.0),
            cur.class_policies,
            'G1: add timing parameters',
            cur.version_no,
            NULL,
            now(),
            now());
END $$;
