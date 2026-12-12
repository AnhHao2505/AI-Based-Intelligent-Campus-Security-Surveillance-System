-- ============================================================================
-- V182 (G4 P2+P3): ADMIN tải model YOLO (.onnx / .pt) lên và đổi model qua AI Profile version
--   1. Ba tham số mới (nhóm AI_CONFIG):
--      AI_MODEL_MAX_UPLOAD_MB            dung lượng tối đa một file model (10-500 MB; giới hạn cứng multipart 500MB)
--      AI_MODEL_CONVERT_TIMEOUT_SECONDS  thời gian chờ edge chuyển .pt -> .onnx / kiểm tra model, quá thì REJECTED
--      (hai khoá trên chỉ Backend đọc, không gửi xuống AI)
--      AI_MODEL_SWAP_MAX_WAIT_SECONDS    gửi xuống edge (model_swap_max_wait_seconds): thời gian tối đa chờ khung không còn
--                                        phát hiện để thay model; Backend cộng vào thời hạn PENDING khi version đổi model
--   2. ai_models thêm cột:
--      note, validated_by_edge_id, infer_ms (ms chạy 1 khung lúc kiểm tra), source_model_id (bản .onnx chuyển từ .pt nào),
--      updated_at; rpc_correlation_id / rpc_edge_id / rpc_sent_at: lệnh RPC đang chờ edge trả lời (NULL = không chờ).
--      imgsz / task bỏ NOT NULL: model vừa tải lên chưa biết, edge báo lại khi kiểm tra (CHECK imgsz > 0 vẫn giữ).
--      last_check_status / message / edge_id / at: kết quả lần kiểm (chuyển đổi / kiểm tra) gần nhất, ghi mọi lần kể cả
--      lần đầu. Kiểm lại model version ACTIVE đang dùng chỉ ghi các cột này, không đổi status.
--      Trạng thái thêm VALIDATING và CONVERTED (file .pt đã chuyển xong, bản chạy được là dòng .onnx có source_model_id).
--   3. Không cho hai model còn dùng (khác RETIRED) cùng sha256 (BR-AIM-02).
--   4. Cặp audit AI_MODEL (module SYSTEM_CONFIG, chỉ ADMIN đọc - V112).
-- Bucket MinIO riêng tư "ai-models" do Backend tạo lúc khởi động (AiModelStorageService), không có trong migration.
-- ============================================================================
INSERT INTO system_configurations (
    config_key,
    config_value,
    data_type,
    min_value,
    max_value,
    unit,
    config_group,
    display_order,
    description,
    editable,
    tooltip
) VALUES (
    'AI_MODEL_MAX_UPLOAD_MB',
    '200',
    'INTEGER',
    10,
    500,
    'MB',
    'AI_CONFIG',
    29,
    'Dung lượng tối đa của file model AI tải lên',
    true,
    'File model YOLO (.onnx hoặc .pt) ADMIN tải lên không được lớn hơn số MB này. Áp dụng ngay cho lần tải lên kế tiếp. Tăng: tải được model lớn hơn, nhưng tốn dung lượng lưu trữ và thiết bị biên tải về lâu hơn. Giảm: chặn sớm file quá lớn. Khuyến nghị 200 MB.'
), (
    'AI_MODEL_CONVERT_TIMEOUT_SECONDS',
    '300',
    'INTEGER',
    60,
    1800,
    'giây',
    'AI_CONFIG',
    30,
    'Thời gian chờ thiết bị biên chuyển đổi và kiểm tra model AI',
    true,
    'Sau khi tải model lên, thiết bị biên phải chuyển .pt sang .onnx hoặc kiểm tra model trong số giây này. Quá thời gian mà chưa có kết quả thì model bị từ chối với lý do "Edge không phản hồi"; ADMIN có thể bấm kiểm tra lại. Tăng: đủ thời gian cho model lớn hoặc thiết bị biên chậm. Giảm: biết sớm khi thiết bị biên bị treo. Khuyến nghị 300 giây.'
), (
    'AI_MODEL_SWAP_MAX_WAIT_SECONDS',
    '120',
    'INTEGER',
    0,
    1800,
    'giây',
    'AI_CONFIG',
    31,
    'Maximum seconds the edge waits for a frame with no tracked objects before switching to a new detection model; 0 switches immediately',
    true,
    'Maximum seconds the edge waits for a frame with no tracked objects before switching to a new detection model; 0 switches immediately. The apply status of a version that changes the model stays PENDING for AI_PROFILE_APPLY_TIMEOUT_SECONDS plus this value. Recommended: 120 seconds.'
)
ON CONFLICT (config_key) DO NOTHING;

ALTER TABLE ai_models
    ADD COLUMN IF NOT EXISTS note                 VARCHAR(500)     NULL,
    ADD COLUMN IF NOT EXISTS validated_by_edge_id VARCHAR(100)     NULL,
    ADD COLUMN IF NOT EXISTS infer_ms             DOUBLE PRECISION NULL,
    ADD COLUMN IF NOT EXISTS source_model_id      UUID             NULL REFERENCES ai_models (id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS updated_at           TIMESTAMPTZ      NULL,
    ADD COLUMN IF NOT EXISTS rpc_correlation_id   VARCHAR(64)      NULL,
    ADD COLUMN IF NOT EXISTS rpc_edge_id          VARCHAR(100)     NULL,
    ADD COLUMN IF NOT EXISTS rpc_sent_at          TIMESTAMPTZ      NULL,
    ADD COLUMN IF NOT EXISTS last_check_status    VARCHAR(20)      NULL,
    ADD COLUMN IF NOT EXISTS last_check_message   TEXT             NULL,
    ADD COLUMN IF NOT EXISTS last_check_edge_id   VARCHAR(100)     NULL,
    ADD COLUMN IF NOT EXISTS last_check_at        TIMESTAMPTZ      NULL;

ALTER TABLE ai_models
    ALTER COLUMN imgsz DROP NOT NULL,
    ALTER COLUMN task DROP NOT NULL;

ALTER TABLE ai_models
    DROP CONSTRAINT IF EXISTS chk_ai_models_status,
    ADD CONSTRAINT chk_ai_models_status CHECK (status IN (
        'BUILT_IN', 'UPLOADED', 'CONVERTING', 'CONVERTED', 'VALIDATING', 'VALIDATED', 'REJECTED', 'RETIRED'));

ALTER TABLE ai_models
    ADD CONSTRAINT chk_ai_models_infer_ms CHECK (infer_ms IS NULL OR infer_ms >= 0),
    ADD CONSTRAINT chk_ai_models_last_check_status CHECK (last_check_status IS NULL OR last_check_status IN ('PASSED', 'FAILED'));

CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_models_sha256_live
    ON ai_models (sha256) WHERE sha256 IS NOT NULL AND status <> 'RETIRED';

CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_models_rpc_correlation_id
    ON ai_models (rpc_correlation_id) WHERE rpc_correlation_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ai_models_source_model_id ON ai_models (source_model_id);

INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('AI_MODEL', 'UPLOAD', 'SYSTEM_CONFIG', 'Tải model AI lên'),
    ('AI_MODEL', 'VALIDATE', 'SYSTEM_CONFIG', 'Thiết bị biên kiểm tra model AI đạt'),
    ('AI_MODEL', 'REJECT', 'SYSTEM_CONFIG', 'Model AI bị từ chối (kiểm tra / chuyển đổi lỗi, edge không phản hồi)'),
    ('AI_MODEL', 'DELETE', 'SYSTEM_CONFIG', 'Xoá model AI đã tải lên')
ON CONFLICT (target_type, action) DO NOTHING;
