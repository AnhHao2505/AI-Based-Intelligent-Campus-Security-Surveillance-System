-- ============================================================================
-- V192: Tách 2 màn hình "Quản lý model AI" (Phần A) & "Cấu hình hệ thống" (Phần B)
--   1) Chuyển 7 tham số hành vi AI (face_confidence, face_match_threshold,
--      identity_grace_seconds, identity_hold_seconds, unknown_marker_seconds,
--      suspicious_motion_min_duration, suspicious_motion_confirm_seconds) từ
--      ai_profile_param_specs (+ giá trị ACTIVE hiện tại) về system_configurations.
--   2) Gỡ 9 khoá không thuộc mô hình khỏi ai_profile_param_specs (gồm 7 khoá trên +
--      2 khoá kỹ thuật access_check_timeout_seconds, alert_target_seconds chuyển code).
--      Tạo version ACTIVE mới chỉ giữ các tham số mô hình (detection_confidence,
--      animal_detection_confidence, imgsz).
--   3) Chuyển 4 khoá vận hành mô hình sang nhóm 'AI_MODEL'; tách 4 khoá
--      'CAMERA_RECORDING' thành tab riêng; cập nhật tên hiển thị + tooltip rõ
--      nghĩa nghiệp vụ cho toàn bộ Phần A (7 mục) và Phần B (62 mục, 8 tab).
-- ============================================================================

-- 1. Thêm 7 tham số hành vi AI vào system_configurations (lấy giá trị đang chạy từ ACTIVE version nếu có)
INSERT INTO system_configurations (config_key, config_value, data_type, min_value, max_value, unit, config_group, display_order, description, tooltip, editable)
VALUES
    ('AI_FACE_CONFIDENCE',
     COALESCE((SELECT params ->> 'face_confidence' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '0.45'),
     'DECIMAL', 0.30, 0.65, NULL, 'AI_CONFIG', 4,
     'Độ nhạy phát hiện khuôn mặt',
     'Mức chắc chắn tối thiểu để hệ thống tách và đọc khuôn mặt từ người xuất hiện trên camera. Tăng lên sẽ chỉ nhận mặt rõ nét (giảm nhận nhầm mặt mờ/nghiêng); giảm xuống giúp đọc được mặt ở góc khó hoặc xa hơn.',
     true),
    ('AI_FACE_MATCH_THRESHOLD',
     COALESCE((SELECT params ->> 'face_match_threshold' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '0.50'),
     'DECIMAL', 0.50, 0.65, NULL, 'AI_CONFIG', 5,
     'Ngưỡng trùng khớp danh tính',
     'Độ giống nhau tối thiểu giữa khuôn mặt trên camera và dữ liệu đăng ký để xác nhận đúng người. Tăng lên giúp nhận diện chính xác hơn, tránh nhận nhầm người này sang người khác nhưng dễ từ chối khi ánh sáng xấu.',
     true),
    ('AI_IDENTITY_GRACE_SECONDS',
     COALESCE((SELECT params ->> 'identity_grace_seconds' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '1.5'),
     'DECIMAL', 0.0, 3.0, 'giây', 'AI_CONFIG', 6,
     'Thời gian chờ nhận diện khuôn mặt',
     'Khi thấy người đi vào vùng giám sát, hệ thống chờ tối đa số giây này để lấy được khuôn mặt trước khi xét quyền. Tăng lên để tránh báo nhầm người lạ khi mặt chưa kịp quay rõ; đặt 0 để xét ngay lập tức.',
     true),
    ('AI_IDENTITY_HOLD_SECONDS',
     COALESCE((SELECT params ->> 'identity_hold_seconds' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '1.0'),
     'DECIMAL', 0.0, 3.0, 'giây', 'AI_CONFIG', 7,
     'Thời gian chờ trước khi chốt kết quả nhận diện',
     'Khi đã thấy khuôn mặt nhưng chưa khớp ai trong hệ thống, hệ thống giữ lại thêm số giây này để thử đối chiếu tiếp trước khi kết luận là người lạ. Đặt 0 để chốt ngay.',
     true),
    ('AI_UNKNOWN_MARKER_SECONDS',
     COALESCE((SELECT params ->> 'unknown_marker_seconds' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '3'),
     'INTEGER', 1, 10, 'giây', 'AI_CONFIG', 8,
     'Thời gian hiển thị nhãn "Người lạ" trên màn hình',
     'Số giây khung chữ cảnh báo "Người lạ" tiếp tục hiện theo đối tượng trên luồng xem trực tiếp sau khi đã chốt cảnh báo.',
     true),
    ('AI_SUSPICIOUS_MOTION_MIN_DURATION',
     COALESCE((SELECT params ->> 'suspicious_motion_min_duration' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '0.5'),
     'DECIMAL', 0.2, 3.0, 'giây', 'AI_CONFIG', 9,
     'Thời gian kéo dài tối thiểu của chuyển động của vật thể lạ',
     'Chuyển động trong vùng cấm phải xuất hiện liên tục ít nhất số giây này mới được tính là chuyển động bất thường. Tăng lên để lọc nhiễu do gió, rèm cửa, ánh đèn hay côn trùng.',
     true),
    ('AI_SUSPICIOUS_MOTION_CONFIRM_SECONDS',
     COALESCE((SELECT params ->> 'suspicious_motion_confirm_seconds' FROM ai_profile_versions WHERE status = 'ACTIVE' LIMIT 1), '1.0'),
     'DECIMAL', 0.0, 3.0, 'giây', 'AI_CONFIG', 10,
     'Thời gian chờ xác nhận không phải người',
     'Sau khi ghi nhận chuyển động lạ, hệ thống chờ thêm số giây này để chắc chắn không phải người vừa bước vào rồi mới phát cảnh báo. Đặt 0 để báo ngay.',
     true)
ON CONFLICT (config_key) DO UPDATE SET
    config_value  = EXCLUDED.config_value,
    min_value     = EXCLUDED.min_value,
    max_value     = EXCLUDED.max_value,
    unit          = EXCLUDED.unit,
    config_group  = EXCLUDED.config_group,
    display_order = EXCLUDED.display_order,
    description   = EXCLUDED.description,
    tooltip       = EXCLUDED.tooltip;

-- 2. Chỉ giữ 3 tham số thuộc mô hình trong ai_profile_param_specs và cập nhật tên + tooltip
DELETE FROM ai_profile_param_specs
WHERE param_key IN (
    'face_confidence',
    'face_match_threshold',
    'identity_grace_seconds',
    'identity_hold_seconds',
    'unknown_marker_seconds',
    'suspicious_motion_min_duration',
    'suspicious_motion_confirm_seconds',
    'access_check_timeout_seconds',
    'alert_target_seconds'
);

UPDATE ai_profile_param_specs
SET group_code    = 'B',
    display_order = 1,
    label_vi      = 'Kích thước ảnh xử lý của mô hình',
    tooltip_vi    = 'Độ phân giải ảnh mà mô hình đang dùng để phân tích từng khung hình, tự động lấy theo tệp mô hình hiện tại (chỉ xem).'
WHERE param_key = 'imgsz';

UPDATE ai_profile_param_specs
SET group_code    = 'B',
    display_order = 2,
    label_vi      = 'Độ nhạy phát hiện người',
    tooltip_vi    = 'Mức độ chắc chắn tối thiểu để hệ thống ghi nhận có người trong khung hình. Tăng lên sẽ bớt nhận nhầm bóng/đồ vật thành người nhưng dễ bỏ sót người ở xa; giảm xuống sẽ bắt nhạy hơn nhưng dễ báo nhầm.'
WHERE param_key = 'detection_confidence';

UPDATE ai_profile_param_specs
SET group_code    = 'B',
    display_order = 3,
    label_vi      = 'Độ nhạy phát hiện động vật',
    tooltip_vi    = 'Mức độ chắc chắn tối thiểu để hệ thống ghi nhận có động vật đi vào vùng giám sát. Tăng lên để tránh nhận nhầm vật thể khác; giảm xuống để phát hiện nhạy hơn.'
WHERE param_key = 'animal_detection_confidence';

-- Dọn 9 khoá đã chuyển khỏi ACTIVE ai_profile_versions.params (tôn trọng trigger append-only V171)
DO $$
DECLARE
    cur ai_profile_versions%ROWTYPE;
    cleaned JSONB;
BEGIN
    SELECT * INTO cur FROM ai_profile_versions WHERE status = 'ACTIVE';
    IF NOT FOUND THEN
        RETURN;
    END IF;
    cleaned := cur.params
        - 'face_confidence'
        - 'face_match_threshold'
        - 'identity_grace_seconds'
        - 'identity_hold_seconds'
        - 'unknown_marker_seconds'
        - 'suspicious_motion_min_duration'
        - 'suspicious_motion_confirm_seconds'
        - 'access_check_timeout_seconds'
        - 'alert_target_seconds';
    IF cleaned = cur.params THEN
        RETURN;
    END IF;

    UPDATE ai_profile_versions SET status = 'SUPERSEDED' WHERE id = cur.id;

    INSERT INTO ai_profile_versions (version_no, status, model_id, params, class_policies, change_reason,
                                     based_on_version_no, created_by, created_at, activated_at)
    VALUES ((SELECT COALESCE(MAX(version_no), 0) + 1 FROM ai_profile_versions),
            'ACTIVE',
            cur.model_id,
            cleaned,
            cur.class_policies,
            'V192: tách tham số hành vi sang cấu hình hệ thống',
            cur.version_no,
            NULL,
            now(),
            now());
END $$;

-- 3. Phần A2: 4 cấu hình vận hành mô hình -> nhóm 'AI_MODEL' (màn hình "Quản lý model AI")
UPDATE system_configurations SET config_group = 'AI_MODEL', display_order = 1,
    description = 'Dung lượng tối đa tệp mô hình tải lên',
    tooltip     = 'Giới hạn kích thước tệp mô hình AI (.onnx hoặc .pt) khi tải lên hệ thống. Tăng để cho phép tải mô hình nặng hơn nhưng tốn thời gian đồng bộ xuống máy xử lý; giảm để chặn sớm tệp quá lớn.'
WHERE config_key = 'AI_MODEL_MAX_UPLOAD_MB';

UPDATE system_configurations SET config_group = 'AI_MODEL', display_order = 2,
    description = 'Thời gian chờ xử lý và kiểm tra mô hình mới',
    tooltip     = 'Thời gian tối đa hệ thống chờ chuyển đổi tệp .pt sang .onnx và chạy thử kiểm tra tương thích. Quá hạn chưa xong sẽ đánh dấu kiểm tra thất bại (có thể bấm Kiểm tra lại). Tăng nếu máy xử lý chậm hoặc mô hình lớn.'
WHERE config_key = 'AI_MODEL_CONVERT_TIMEOUT_SECONDS';

UPDATE system_configurations SET config_group = 'AI_MODEL', display_order = 3,
    description = 'Thời gian chờ camera xác nhận cấu hình mới',
    tooltip     = 'Sau khi kích hoạt thay đổi mô hình/cấu hình, các camera đang kết nối phải xác nhận đã áp dụng trong khoảng thời gian này. Quá hạn mà chưa phản hồi sẽ báo áp dụng thất bại để quản trị viên xử lý.'
WHERE config_key = 'AI_PROFILE_APPLY_TIMEOUT_SECONDS';

UPDATE system_configurations SET config_group = 'AI_MODEL', display_order = 4,
    description = 'Thời gian chờ khung hình trống trước khi đổi mô hình',
    tooltip     = 'Trước khi chuyển sang mô hình mới, camera chờ tối đa số giây này để tránh cắt ngang lúc đang theo dõi người/vật. Hết giờ chờ sẽ tự động đổi ngay. Đặt 0 để đổi tức thì.'
WHERE config_key = 'AI_MODEL_SWAP_MAX_WAIT_SECONDS';

-- 4. Phần B — Tab 1: AI_CONFIG (15 mục, cập nhật thứ tự & câu chữ)
UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 1,
    description = 'Giờ bắt đầu khung giờ hạn chế (ngoài giờ)',
    tooltip     = 'Từ mốc giờ này, các khu vực chỉ cho phép bảo vệ, nhân sự được phân công, người có đơn đã duyệt và khách có lịch hẹn ra vào; người dùng thông thường không có quyền sẽ bị cảnh báo xâm nhập.'
WHERE config_key = 'AI_AFTER_HOUR_START';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 2,
    description = 'Giờ kết thúc khung giờ hạn chế (ngoài giờ)',
    tooltip     = 'Sau mốc giờ này, quy định ra vào trở lại bình thường theo cấp truy cập. Hỗ trợ qua đêm (ví dụ 22:00 đến 06:00), không được trùng giờ bắt đầu.'
WHERE config_key = 'AI_AFTER_HOUR_END';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 3,
    description = 'Nhóm đối tượng được vào ngoài giờ',
    tooltip     = 'Các nhóm quyền hợp lệ được miễn cảnh báo xâm nhập trong khung giờ hạn chế (nhân sự được phân công, người có đơn đã duyệt, khách có lịch hẹn, bảo vệ đi xử lý sự cố). Áp dụng ngay sau khi lưu.'
WHERE config_key = 'AI_NIGHT_ALLOWED_ACCESS_SOURCES';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 11,
    description = 'Thời gian giãn cách báo lặp "Người lạ"',
    tooltip     = 'Nếu cùng một người lạ vẫn ở trong vùng giám sát, hệ thống chờ ít nhất số giây này mới gửi thêm cảnh báo tiếp theo trên cùng camera, giúp tránh lặp thông báo liên tục. Người lạ khác vẫn báo bình thường.'
WHERE config_key = 'AI_UNKNOWN_ALERT_COOLDOWN_SECONDS';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 12,
    description = 'Thời gian giãn cách báo lặp "Người không có quyền"',
    tooltip     = 'Với người đã nhận diện danh tính nhưng không có quyền vào khu vực, sau số giây này mới nhắc lại cảnh báo nếu họ vẫn chưa rời đi.'
WHERE config_key = 'AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 13,
    description = 'Thời gian giãn cách báo lặp "Vật thể chuyển động nghi ngờ"',
    tooltip     = 'Sau khi camera báo chuyển động bất thường, hệ thống tạm nghỉ số giây này trước khi phát cảnh báo chuyển động lạ tiếp theo trên cùng camera.'
WHERE config_key = 'AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 14,
    description = 'Thời gian giãn cách báo lặp "Nghi ngờ ẩn nấp"',
    tooltip     = 'Khoảng thời gian chờ tối thiểu trước khi cùng một camera phát thêm một nghi ngờ người ẩn nấp sau người khác mới.'
WHERE config_key = 'AI_TAILGATING_COOLDOWN_SECONDS';

UPDATE system_configurations SET config_group = 'AI_CONFIG', display_order = 15,
    description = 'Thời gian chờ bảo vệ xác minh trước khi nâng "Nghi ngờ" thành "Sự cố"',
    tooltip     = 'Nếu bảo vệ chưa xác nhận hoặc bỏ qua nghi ngờ ẩn nấp trong khoảng thời gian này, hệ thống sẽ tự động chuyển nghi ngờ đó thành sự cố an ninh để tránh bỏ lọt. Áp dụng ngay cho cả nghi ngờ đang chờ.'
WHERE config_key = 'SUSPICION_TTL_MINUTES';

-- 5. Phần B — Tab 2: CAMERA_RECORDING (4 mục)
UPDATE system_configurations SET config_group = 'CAMERA_RECORDING', display_order = 1,
    description = 'Thời gian chờ xác nhận trạng thái camera mất kết nối',
    tooltip     = 'Camera phải mất tín hiệu liên tục đủ số giây này mới bị đổi trạng thái hiển thị sang Ngoại tuyến trên bản đồ và màn hình giám sát. Tăng lên để tránh đổi trạng thái liên tục khi mạng chập chờn ngắn.'
WHERE config_key = 'CAMERA_OFFLINE_CONFIRM_SECONDS';

UPDATE system_configurations SET config_group = 'CAMERA_RECORDING', display_order = 2,
    description = 'Thời gian lưu video ghi hình liên tục',
    tooltip     = 'Video ghi liên tục hằng ngày của camera sẽ được giữ trong số giờ này trước khi tự xóa để giải phóng bộ nhớ. Video bằng chứng sự cố được lưu ở kho riêng nên không bị ảnh hưởng.'
WHERE config_key = 'RECORDING_RETENTION_HOURS';

UPDATE system_configurations SET config_group = 'CAMERA_RECORDING', display_order = 3,
    description = 'Thời gian lưu video bằng chứng của sự cố đã đóng',
    tooltip     = 'Video trích xuất của các sự cố đã xử lý xong (xác nhận hoặc bỏ qua) sẽ tự xóa sau số ngày này kể từ lúc đóng. Sự cố chưa xử lý xong luôn được giữ lại video.'
WHERE config_key = 'EVIDENCE_RETENTION_DAYS';

UPDATE system_configurations SET config_group = 'CAMERA_RECORDING', display_order = 4,
    description = 'Thời gian quay nối thêm sau khi kết thúc sự cố',
    tooltip     = 'Khi không còn thấy đối tượng vi phạm trong khung hình, video sự cố vẫn tiếp tục ghi thêm số giây này rồi mới dừng để theo dõi hướng di chuyển sau đó. Đặt 0 để dừng ngay.'
WHERE config_key = 'INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS';

-- 6. Phần B — Tab 3: INCIDENT (8 mục)
UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 1,
    description = 'Bật điều phối mời bảo vệ xử lý theo đợt',
    tooltip     = 'Khi bật, sự cố mới sẽ ưu tiên chọn bảo vệ phù hợp đang trong ca trực để mời tiếp nhận trước khi phát cảnh báo tới toàn bộ đội bảo vệ.'
WHERE config_key = 'DISPATCH_ENABLED';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 2,
    description = 'Mức độ nghiêm trọng mặc định của sự cố',
    tooltip     = 'Mức độ được gán tự động cho sự cố an ninh khi tình huống đó chưa được cài đặt quy tắc phân loại riêng (Trung bình, Cao hoặc Nghiêm trọng).'
WHERE config_key = 'INCIDENT_SEVERITY_DEFAULT';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 3,
    description = 'Số sự cố tối đa mỗi bảo vệ được nhận cùng lúc',
    tooltip     = 'Khi một bảo vệ đang giữ đủ số sự cố chưa xử lý xong này, hệ thống sẽ không mời hoặc cho nhận thêm sự cố mới cho đến khi họ hoàn tất một vụ hiện tại.'
WHERE config_key = 'INCIDENT_CLAIM_MAX_CONCURRENT';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 4,
    description = 'Thời gian chờ chuyển cấp sự cố lên Quản lý',
    tooltip     = 'Nếu sau số phút này vẫn chưa có bảo vệ nào tiếp nhận sự cố, hệ thống sẽ tự động báo vượt cấp lên Quản lý cơ sở vật chất để xử lý kịp thời.'
WHERE config_key = 'INCIDENT_ESCALATE_FM_MINUTES';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 5,
    description = 'Thời hạn bảo vệ phải có mặt tại hiện trường',
    tooltip     = 'Áp dụng cho sự cố chuyển động lạ hoặc động vật ở khu vực Bảo mật cao: kể từ lúc nhận việc, bảo vệ có số phút này để đến hiện trường (qua camera khu vực hoặc chụp ảnh xác nhận tại chỗ).'
WHERE config_key = 'ONSITE_ARRIVAL_DEADLINE_MINUTES';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 6,
    description = 'Thời gian gộp cảnh báo trùng đối tượng',
    tooltip     = 'Nếu cùng một người tiếp tục vi phạm tại cùng camera trong khoảng thời gian này khi sự cố trước đó chưa đóng, hệ thống sẽ gộp thành một hồ sơ sự cố thay vì tạo nhiều thẻ trùng lặp.'
WHERE config_key = 'INCIDENT_DEDUP_WINDOW_MINUTES';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 7,
    description = 'Thời gian lưu ảnh chụp bằng chứng sự cố',
    tooltip     = 'Ảnh chụp hiện trường và ảnh đính kèm khi xử lý sự cố cũ hơn số ngày này sẽ tự động xóa khỏi kho ảnh để tiết kiệm dung lượng (thông tin sự cố trên sổ vẫn giữ lại).'
WHERE config_key = 'INCIDENT_IMAGE_RETENTION_DAYS';

UPDATE system_configurations SET config_group = 'INCIDENT', display_order = 8,
    description = 'Thời gian lưu lịch sử nhận diện ra vào khu vực',
    tooltip     = 'Dữ liệu lịch sử người ra vào qua camera cũ hơn số ngày này sẽ được tác vụ dọn dẹp hằng ngày tự động xóa.'
WHERE config_key = 'ENTRY_LOG_RETENTION_DAYS';

-- 7. Phần B — Tab 4: GUARD (4 mục)
UPDATE system_configurations SET config_group = 'GUARD', display_order = 1,
    description = 'Khoảng thời gian cho phép điểm danh vào ca',
    tooltip     = 'Bảo vệ có thể bấm nhận ca trước hoặc sau giờ bắt đầu ca trong phạm vi số phút này. Quá mốc sau giờ bắt đầu mà chưa nhận ca, hệ thống sẽ đánh dấu Vắng mặt.'
WHERE config_key = 'GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES';

UPDATE system_configurations SET config_group = 'GUARD', display_order = 2,
    description = 'Khoảng thời gian cho phép điểm danh kết thúc ca',
    tooltip     = 'Bảo vệ cần xác nhận kết thúc ca kể từ đúng giờ tan ca đến tối đa số phút này sau đó.'
WHERE config_key = 'GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES';

UPDATE system_configurations SET config_group = 'GUARD', display_order = 3,
    description = 'Thời hạn quyền vào khu vực khi bảo vệ đi xử lý sự cố',
    tooltip     = 'Ngay khi nhận sự cố, bảo vệ được cấp quyền tạm thời vào khu vực xảy ra sự cố trong khoảng thời gian này để kiểm tra hiện trường.'
WHERE config_key = 'GUARD_INCIDENT_ACCESS_MINUTES';

UPDATE system_configurations SET config_group = 'GUARD', display_order = 4,
    description = 'Thời gian gia hạn rời khu vực sau khi đóng sự cố',
    tooltip     = 'Sau khi hoàn tất xử lý và đóng sự cố, bảo vệ vẫn có thêm số phút này để di chuyển ra khỏi khu vực mà không bị camera báo xâm nhập.'
WHERE config_key = 'GUARD_INCIDENT_EXIT_GRACE_MINUTES';

-- 8. Phần B — Tab 5: ACCESS_AND_EVENT (15 mục)
UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 1,
    description = 'Số thành viên tối đa mỗi đơn xin vào theo nhóm',
    tooltip     = 'Giới hạn số người đi cùng có thể thêm vào trong một đơn nhóm (không tính người đứng tên tạo đơn).'
WHERE config_key = 'ACCESS_REQUEST_MAX_GROUP_MEMBERS';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 2,
    description = 'Thời lượng tối đa cho một lần xin quyền vào khu vực',
    tooltip     = 'Khoảng thời gian hiệu lực dài nhất từ lúc bắt đầu đến lúc kết thúc mà người dùng được phép đăng ký trong một đơn.'
WHERE config_key = 'ACCESS_REQUEST_MAX_DURATION_HOURS';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 3,
    description = 'Số ngày được phép tạo đơn đăng ký trước tối đa',
    tooltip     = 'Người dùng chỉ có thể gửi đơn xin vào khu vực trước ngày sử dụng tối đa trong giới hạn số ngày này.'
WHERE config_key = 'ACCESS_REQUEST_MAX_ADVANCE_DAYS';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 4,
    description = 'Độ trễ tối đa cho phép so với giờ hiện tại khi gửi đơn',
    tooltip     = 'Khi gửi đơn vào khu vực ngay lúc này, giờ bắt đầu ghi trên đơn có thể trễ trước giờ hệ thống hiện tại tối đa số phút này (tránh lỗi do thao tác chậm).'
WHERE config_key = 'ACCESS_REQUEST_PAST_START_BUFFER_MINUTES';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 5,
    description = 'Cho phép tạo đơn nhóm vào khu vực Bảo mật cao',
    tooltip     = 'Khi bật, người dùng có thể lập đơn xin vào theo nhóm đối với khu vực Bảo mật cao; nếu tắt, các khu vực này chỉ nhận đơn cá nhân.'
WHERE config_key = 'ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 6,
    description = 'Loại khu vực được phép bảo lãnh thành viên chưa đủ cấp',
    tooltip     = 'Xác định loại khu vực mà người tạo đơn nhóm có thể đứng ra bảo lãnh cho thành viên có cấp truy cập thấp hơn quy định (hiện áp dụng cho khu vực Bảo mật).'
WHERE config_key = 'ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 7,
    description = 'Mức chênh lệch cấp tối đa khi tạo đơn cá nhân',
    tooltip     = 'Người dùng chỉ được gửi đơn cá nhân xin vào khu vực có yêu cầu cấp truy cập cao hơn cấp hiện tại của mình tối đa bằng số bậc này.'
WHERE config_key = 'ACCESS_REQUEST_MAX_LEVEL_GAP';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 8,
    description = 'Cấp truy cập mặc định — Người dùng thường',
    tooltip     = 'Cấp truy cập gán sẵn khi tạo mới tài khoản người dùng phổ thông (sinh viên, giảng viên, nhân viên).'
WHERE config_key = 'ACCESS_LEVEL_DEFAULT_NORMAL_USER';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 9,
    description = 'Cấp truy cập mặc định — Bảo vệ',
    tooltip     = 'Cấp truy cập gán sẵn khi tạo mới tài khoản nhân viên bảo vệ.'
WHERE config_key = 'ACCESS_LEVEL_DEFAULT_GUARD';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 10,
    description = 'Cấp truy cập mặc định — Quản lý cơ sở vật chất',
    tooltip     = 'Cấp truy cập gán sẵn khi tạo mới tài khoản Quản lý cơ sở vật chất.'
WHERE config_key = 'ACCESS_LEVEL_DEFAULT_FACILITY_MANAGER';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 11,
    description = 'Cấp truy cập mặc định — Quản trị viên',
    tooltip     = 'Cấp truy cập gán sẵn khi tạo mới tài khoản Quản trị viên hệ thống.'
WHERE config_key = 'ACCESS_LEVEL_DEFAULT_ADMIN';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 12,
    description = 'Thời lượng tối thiểu của một phiên chế độ sự kiện',
    tooltip     = 'Mỗi lần bật chế độ mở cửa sự kiện cho khu vực (cả bật ngay lẫn đặt lịch) phải kéo dài ít nhất số phút này.'
WHERE config_key = 'EVENT_MODE_MIN_MINUTES';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 13,
    description = 'Thời gian nhắc trước khi chế độ sự kiện kết thúc',
    tooltip     = 'Gửi thông báo nhắc Quản lý cơ sở vật chất trước khi phiên sự kiện tự tắt để kịp gia hạn nếu cần. Đặt 0 để tắt nhắc.'
WHERE config_key = 'EVENT_MODE_EXPIRY_REMINDER_MINUTES';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 14,
    description = 'Số ngày được phép đặt lịch chế độ sự kiện trước tối đa',
    tooltip     = 'Quản lý cơ sở vật chất chỉ có thể lên lịch chế độ sự kiện cho ngày diễn ra trong vòng số ngày tới này.'
WHERE config_key = 'EVENT_MODE_SCHEDULE_MAX_LEAD_DAYS';

UPDATE system_configurations SET config_group = 'ACCESS_AND_EVENT', display_order = 15,
    description = 'Thời gian nhắc Quản lý trước khi lịch sự kiện tự bật',
    tooltip     = 'Gửi thông báo nhắc trước khi một lịch sự kiện đã tạo tự động có hiệu lực. Đặt 0 để tắt nhắc.'
WHERE config_key = 'EVENT_MODE_SCHEDULE_REMINDER_MINUTES';

-- 9. Phần B — Tab 6: GUEST (7 mục)
UPDATE system_configurations SET config_group = 'GUEST', display_order = 1,
    description = 'Cấp truy cập tối thiểu được phép đăng ký đón khách',
    tooltip     = 'Chỉ những tài khoản có cấp truy cập đạt từ mức này trở lên mới được quyền tạo lịch đăng ký khách tham quan.'
WHERE config_key = 'GUEST_HOST_MIN_LEVEL';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 2,
    description = 'Số lượng khách tối đa mỗi lượt đăng ký',
    tooltip     = 'Giới hạn tổng số khách được khai báo trong cùng một hồ sơ lượt khách ghé thăm.'
WHERE config_key = 'GUEST_MAX_PER_VISIT';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 3,
    description = 'Thời lượng tối đa một lượt khách tham quan',
    tooltip     = 'Khoảng thời gian dài nhất được phép đăng ký từ giờ khách đến đến giờ khách rời khỏi khuôn viên.'
WHERE config_key = 'GUEST_VISIT_MAX_HOURS';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 4,
    description = 'Số ngày được phép đặt lịch khách trước tối đa',
    tooltip     = 'Người bảo lãnh chỉ được tạo lịch đón khách trước ngày hẹn trong phạm vi số ngày này.'
WHERE config_key = 'GUEST_MAX_ADVANCE_DAYS';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 5,
    description = 'Thời gian giữ dữ liệu khuôn mặt sau khi khách kết thúc lượt',
    tooltip     = 'Ảnh chân dung và dữ liệu nhận diện của khách được giữ thêm số giờ này sau khi lượt kết thúc, bị thu hồi hoặc hủy muộn, rồi mới tự động xóa.'
WHERE config_key = 'GUEST_FACE_RETENTION_HOURS';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 6,
    description = 'Thời hạn tự động ẩn danh họ tên khách',
    tooltip     = 'Sau số ngày này kể từ khi lượt tham quan kết thúc, hệ thống tự động ẩn danh thông tin họ tên khách để bảo đảm riêng tư.'
WHERE config_key = 'GUEST_RECORD_RETENTION_DAYS';

UPDATE system_configurations SET config_group = 'GUEST', display_order = 7,
    description = 'Thời gian nhắc bổ sung ảnh khách trước giờ hẹn',
    tooltip     = 'Nếu lượt khách đã duyệt sắp đến giờ hẹn trong khoảng phút này mà vẫn chưa có ảnh nhận diện, hệ thống gửi nhắc nhở tới quản trị viên / người phụ trách.'
WHERE config_key = 'GUEST_PHOTO_REMINDER_MINUTES_BEFORE';

-- 10. Phần B — Tab 7: NOTIFICATION (3 mục)
UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 1,
    description = 'Ngưỡng cảnh báo đơn chờ duyệt bị quá hạn',
    tooltip     = 'Đơn xin vào khu vực gửi lên nhưng chưa được xử lý quá số giờ này sẽ gửi thông báo nhắc tới Quản lý cơ sở vật chất.'
WHERE config_key = 'NOTIFICATION_PENDING_OVERDUE_HOURS';

UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 2,
    description = 'Thời gian nhắc người đăng ký trước giờ vào khu vực',
    tooltip     = 'Gửi thông báo nhắc nhở cho người tạo và các thành viên trong đơn đã duyệt trước thời điểm bắt đầu lượt vào số phút này (phải lớn hơn chu kỳ quét 5 phút).'
WHERE config_key = 'NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES';

UPDATE system_configurations SET config_group = 'NOTIFICATION', display_order = 3,
    description = 'Thời gian mất kết nối trước khi gửi thông báo báo động camera ngoại tuyến',
    tooltip     = 'Nếu camera vẫn mất tín hiệu liên tục đạt đủ số giây này, hệ thống mới phát thông báo cảnh báo tới Quản trị viên, Quản lý cơ sở vật chất và Bảo vệ (tránh báo nhầm khi mạng chập chờn).'
WHERE config_key = 'NOTIFICATION_CAMERA_OFFLINE_SECONDS';

-- 11. Phần B — Tab 8: ACCOUNT (6 mục)
UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 1,
    description = 'Số lần nhập sai mật khẩu tối đa trước khi khóa tạm',
    tooltip     = 'Tài khoản sẽ tự động bị tạm khóa đăng nhập nếu nhập sai mật khẩu đạt số lần này trong khung thời gian theo dõi.'
WHERE config_key = 'LOGIN_MAX_FAILED_ATTEMPTS';

UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 2,
    description = 'Khung thời gian tính dồn số lần đăng nhập sai',
    tooltip     = 'Hệ thống cộng dồn số lần nhập sai mật khẩu của cùng một tài khoản trong khoảng số phút này để xét tạm khóa.'
WHERE config_key = 'LOGIN_FAILED_WINDOW_MINUTES';

UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 3,
    description = 'Thời gian tạm khóa tài khoản khi sai mật khẩu quá ngưỡng',
    tooltip     = 'Khoảng thời gian tài khoản bị tạm chặn mọi lượt đăng nhập sau khi nhập sai vượt quá giới hạn cho phép.'
WHERE config_key = 'LOGIN_LOCK_MINUTES';

UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 4,
    description = 'Độ dài tối thiểu của mật khẩu người dùng',
    tooltip     = 'Số ký tự ít nhất bắt buộc phải có khi đặt hoặc đổi mật khẩu mới (kèm quy định có chữ cái và chữ số).'
WHERE config_key = 'PASSWORD_MIN_LENGTH';

UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 5,
    description = 'Thời hạn hiệu lực của liên kết đặt lại mật khẩu',
    tooltip     = 'Đường dẫn đặt lại mật khẩu gửi qua email chỉ sử dụng được trong khoảng thời gian này kể từ lúc gửi.'
WHERE config_key = 'PASSWORD_RESET_TOKEN_MINUTES';

UPDATE system_configurations SET config_group = 'ACCOUNT', display_order = 6,
    description = 'Thời gian lưu dữ liệu khuôn mặt sau khi xóa tài khoản',
    tooltip     = 'Khi tài khoản người dùng bị xóa hẳn quá số ngày này, tác vụ dọn dẹp hằng ngày sẽ tự động xóa nốt ảnh chân dung và dữ liệu khuôn mặt lưu trữ.'
WHERE config_key = 'DELETED_USER_FACE_RETENTION_DAYS';
