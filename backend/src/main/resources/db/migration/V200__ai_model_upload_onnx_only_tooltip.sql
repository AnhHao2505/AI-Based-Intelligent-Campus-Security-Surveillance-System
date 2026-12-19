-- V200: upload model AI chỉ nhận .onnx (file .pt cũ vẫn kiểm tra lại / chuyển đổi được, nhưng không tải lên mới).
--   Sửa tooltip AI_MODEL_MAX_UPLOAD_MB (V192) bỏ chữ ".pt". Không đổi giá trị, khoảng, nhóm hay thứ tự hiển thị.
UPDATE system_configurations
SET tooltip = 'Giới hạn kích thước tệp mô hình AI (.onnx) khi tải lên hệ thống. Tăng để cho phép tải mô hình nặng hơn nhưng tốn thời gian đồng bộ xuống máy xử lý; giảm để chặn sớm tệp quá lớn.'
WHERE config_key = 'AI_MODEL_MAX_UPLOAD_MB';
