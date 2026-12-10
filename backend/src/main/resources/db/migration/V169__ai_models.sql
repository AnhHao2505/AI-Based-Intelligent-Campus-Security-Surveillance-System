-- ============================================================================
-- V169 (G4 P1): danh mục model AI dùng cho AI Profile có version
--   Mỗi dòng là một file model (pt / onnx). P1 chỉ có model dựng sẵn yolo26n (BUILT_IN); tải lên / chuyển đổi
--   (UPLOADED, CONVERTING, VALIDATED, REJECTED) dành cho các phần sau.
--   sha256 của model dựng sẵn để NULL: backend điền từ heartbeat đầu tiên của edge báo model này.
-- ============================================================================
CREATE TABLE ai_models (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name                VARCHAR(100) NOT NULL,
    format              VARCHAR(10)  NOT NULL,
    sha256              VARCHAR(64)  NULL,
    file_object_key     VARCHAR(500) NULL,
    size_bytes          BIGINT       NULL,
    class_names         JSONB        NOT NULL DEFAULT '[]'::jsonb,
    imgsz               INTEGER      NOT NULL,
    task                VARCHAR(30)  NOT NULL,
    ultralytics_version VARCHAR(30)  NULL,
    status              VARCHAR(20)  NOT NULL,
    reject_reason       TEXT         NULL,
    uploaded_by         UUID         NULL REFERENCES users (id) ON DELETE SET NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_ai_models_format CHECK (format IN ('pt', 'onnx')),
    CONSTRAINT chk_ai_models_status CHECK (status IN ('BUILT_IN', 'UPLOADED', 'CONVERTING', 'VALIDATED', 'REJECTED', 'RETIRED')),
    CONSTRAINT chk_ai_models_imgsz CHECK (imgsz > 0)
);

INSERT INTO ai_models (name, format, class_names, imgsz, task, status)
VALUES ('yolo26n', 'pt', '["person"]'::jsonb, 640, 'detect', 'BUILT_IN');
