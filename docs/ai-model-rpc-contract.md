# Hợp đồng Backend ↔ Edge: model AI (G4 P2+P3)

Backend là chuẩn: edge (ai-service) và FE làm theo tài liệu này. Nguồn trong code:
`AiModelService`, `InternalAiModelController`, `AiProfileService.modelPayloadOf`, `EdgeMqttControlService`,
migration `V182__ai_model_upload.sql`.

## 1. Tổng quan luồng

| Bước | Ai | Việc |
|---|---|---|
| 1 | ADMIN | `POST /api/ai-profile/models` tải `.onnx` hoặc `.pt`. File lưu MinIO bucket riêng tư `ai-models`, khoá `<sha256>.<ext>` |
| 2 | Backend | Chọn 1 edge ONLINE (heartbeat ≤ 90 s, mới nhất trước), gửi `CONVERT_MODEL` (.pt) hoặc `VALIDATE_MODEL` (.onnx) lên `campus/edge/rpc/request`, có `target_edge_id` |
| 3 | Edge đích | Tải file qua link ký tạm, xử lý, trả lời trên `campus/edge/rpc/reply/{correlationId}` |
| 4 | Backend | Ghi kết quả. .pt chuyển xong → tạo dòng .onnx mới rồi gửi `VALIDATE_MODEL` cho dòng đó (ưu tiên cùng edge) |
| 5 | ADMIN | Tạo AI Profile version với `modelId` (model VALIDATED hoặc BUILT_IN) |
| 6 | Backend | Gửi `campus/edge/config/system` (retained) có khối `model` |
| 7 | Edge | Đổi model nếu sha256 khác model đang chạy, báo lại trong heartbeat |

Không có edge ONLINE, hoặc backend chưa kết nối MQTT: model giữ `UPLOADED`, không gửi lệnh. ADMIN bấm kiểm tra lại
(`POST /api/ai-profile/models/{id}/revalidate`) khi có edge.

## 2. Trạng thái model (`ai_models.status`)

| Trạng thái | Nghĩa |
|---|---|
| `BUILT_IN` | Model dựng sẵn trên edge (yolo26n), không có file trên MinIO, không xoá |
| `UPLOADED` | Đã lưu file, chưa gửi lệnh (chưa có edge ONLINE) |
| `CONVERTING` | Đang chờ edge chuyển `.pt` sang `.onnx` |
| `CONVERTED` | File `.pt` đã chuyển xong. Bản chạy được là dòng `.onnx` có `source_model_id` trỏ về (`convertedModelId` trong API) |
| `VALIDATING` | Đang chờ edge kiểm tra `.onnx` |
| `VALIDATED` | Kiểm tra đạt, chọn được cho version |
| `REJECTED` | Chuyển đổi / kiểm tra lỗi, sai BR-AIM-07, hoặc edge không phản hồi (`rejectReason`) |
| `RETIRED` | Đã xoá, file MinIO đã gỡ |

Kết quả lần kiểm gần nhất (mọi lần, kể cả lần đầu và quá hạn) nằm ở `lastCheckStatus` (`PASSED` / `FAILED`),
`lastCheckMessage`, `lastCheckEdgeId`, `lastCheckAt`.

**Model mà version ACTIVE đang dùng không bao giờ bị đổi status bởi kết quả kiểm tra.** Luật áp ở hai lúc:
- Lúc gửi lệnh: kiểm lại model version ACTIVE đang dùng thì backend vẫn gửi `VALIDATE_MODEL`, nhưng status giữ
  `VALIDATED` (không sang `VALIDATING`).
- Lúc NHẬN kết quả kiểm tra (reply MQTT, reply lỗi, quá hạn): backend xét lại trong cùng transaction giành kết quả (dòng
  model đang bị khoá). Nếu lúc đó model là model của version ACTIVE (ví dụ ADMIN rollback sang version dùng model này
  trong lúc chờ edge), backend chỉ ghi `lastCheck*`, kể cả khi `FAILED`. Status / metadata / `rejectReason` giữ nguyên;
  riêng `VALIDATING` trả về `VALIDATED`.

Rollback chỉ bị chặn khi model của version đích là `REJECTED` / `RETIRED` (400 `AI_MODEL_NOT_USABLE`); `VALIDATING` không
chặn. Edge không cần phân biệt các trường hợp này: lệnh và reply y hệt.

## 3. Khung bản tin RPC

### 3.1. Request — topic `campus/edge/rpc/request` (QoS 1, không retained)

Mọi edge cùng nhận. Edge **chỉ xử lý khi `payload.target_edge_id` bằng edge_id của mình** (MQTT_CLIENT_ID). Lệnh của
edge khác thì bỏ qua và **không trả lời**.

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `correlationId` | string (UUID) | có | Dùng làm hậu tố topic reply |
| `action` | string | có | `CONVERT_MODEL` hoặc `VALIDATE_MODEL` (chữ hoa) |
| `cameraCode` | null | — | Luôn null với lệnh model |
| `timestamp` | number (epoch ms) | có | |
| `payload` | object | có | Xem §4, §5 |

### 3.2. Reply — topic `campus/edge/rpc/reply/{correlationId}`

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `correlationId` | string | có | Trùng request |
| `success` | boolean | có | |
| `errorCode` | string | khi `success=false` | Xem §7 |
| `errorMessage` | string | khi `success=false` | Backend lưu nguyên văn vào `rejectReason` / `lastCheckMessage` |
| `latencyMs` | number | không | |
| `data` | object | có | **Luôn có `data.edge_id`**, kể cả khi lỗi |

Backend bỏ qua (không ghi gì) khi gặp một trong các trường hợp sau:
- `correlationId` không phải lệnh đang chờ: reply trùng, reply muộn sau khi đã quá hạn, hoặc lệnh đã bị huỷ do xoá model.
- `data.edge_id` thiếu, rỗng hoặc khác edge được gửi lệnh (kể cả `ERR_RPC_UNKNOWN_ACTION` từ edge bản cũ).

Reply đầu tiên hợp lệ thắng; reply sau cùng `correlationId` bị bỏ qua.

### 3.3. Thời gian chờ

`payload.timeout_s` = `AI_MODEL_CONVERT_TIMEOUT_SECONDS` (mặc định 300, khoảng 60–1800). Quá thời gian tính từ lúc
gửi mà chưa có kết quả thì:
- model đang `CONVERTING` / `VALIDATING` → `REJECTED`, lý do "Edge … không phản hồi sau N s";
- model lúc đó là model của version ACTIVE (kiểm lại model đang dùng, hoặc rollback trong lúc chờ) → status giữ
  nguyên (`VALIDATING` trả về `VALIDATED`), chỉ `lastCheckStatus = FAILED`.

Edge nên tự bỏ việc khi quá `timeout_s`.

## 4. `CONVERT_MODEL` (.pt → .onnx)

### 4.1. Payload

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `target_edge_id` | string | có | |
| `model_id` | string (UUID) | có | Id dòng `.pt` |
| `sha256` | string (64 hex, thường) | có | sha256 của file `.pt`; edge phải kiểm sau khi tải |
| `timeout_s` | integer | có | |
| `source_object_key` | string | có | `<sha256>.pt` (thông tin; edge tải qua download-url, không truy cập MinIO trực tiếp) |
| `source_format` | string | có | Luôn `pt` |
| `output_object_key` | string | có | `converted/<model_id>/<correlationId>.onnx` |

```json
{
  "correlationId": "5f0c2b8e-6a3d-4c1e-9a0b-1d2e3f4a5b6c",
  "action": "CONVERT_MODEL",
  "cameraCode": null,
  "timestamp": 1765420000000,
  "payload": {
    "target_edge_id": "edge-01",
    "model_id": "0b6f3c5e-2a41-4d8e-9a77-3e2f1c0d9b88",
    "sha256": "9f2c…(64 hex)",
    "timeout_s": 300,
    "source_object_key": "9f2c….pt",
    "source_format": "pt",
    "output_object_key": "converted/0b6f3c5e-2a41-4d8e-9a77-3e2f1c0d9b88/5f0c2b8e-6a3d-4c1e-9a0b-1d2e3f4a5b6c.onnx"
  }
}
```

### 4.2. Edge làm

1. `GET /api/internal/ai-models/{model_id}/download-url` → tải file `.pt`, kiểm sha256 bằng `payload.sha256`.
2. Export sang ONNX.
3. `POST /api/internal/ai-models/{model_id}/converted-upload-url?correlation_id={correlationId}` → `PUT` nguyên bytes file
   `.onnx` lên `url` (link hết hạn sau `timeout_s`). `object_key` trả về trùng `output_object_key`.
4. Trả lời qua MQTT (edge hiện chỉ trả lời qua MQTT; API dự phòng §6.3 chưa hiện thực ở edge).

### 4.3. Reply thành công — `data`

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `edge_id` | string | có | |
| `object_key` | string | có | Phải khớp chính xác `output_object_key` dành cho `correlationId` này |
| `sha256` | string (64 hex) | có | sha256 của file `.onnx` đã PUT |
| `size_bytes` | integer | không | Có thì phải khớp kích thước trên MinIO |

```json
{
  "correlationId": "5f0c2b8e-6a3d-4c1e-9a0b-1d2e3f4a5b6c",
  "success": true,
  "latencyMs": 41250,
  "data": {
    "edge_id": "edge-01",
    "object_key": "converted/0b6f3c5e-2a41-4d8e-9a77-3e2f1c0d9b88/5f0c2b8e-6a3d-4c1e-9a0b-1d2e3f4a5b6c.onnx",
    "sha256": "4ad1…(64 hex)",
    "size_bytes": 10483712
  }
}
```

Backend kiểm `object_key`, định dạng sha256, file có trên MinIO và sha256 không trùng model khác. Kích thước thật trên
MinIO phải nằm trong giới hạn `AI_MODEL_MAX_UPLOAD_MB` và phải khớp `size_bytes` nếu edge có gửi trường đó. Đạt:
- dòng `.pt` → `CONVERTED`;
- tạo dòng `.onnx` (`source_model_id` = dòng `.pt`) rồi gửi `VALIDATE_MODEL` cho dòng mới, ưu tiên cùng edge.

Không đạt: dòng `.pt` → `REJECTED`.

### 4.4. Reply lỗi

```json
{
  "correlationId": "5f0c2b8e-6a3d-4c1e-9a0b-1d2e3f4a5b6c",
  "success": false,
  "errorCode": "ERR_MODEL_CONVERT",
  "errorMessage": "ultralytics export onnx lỗi: Unsupported operator …",
  "data": { "edge_id": "edge-01" }
}
```

## 5. `VALIDATE_MODEL` (.onnx)

### 5.1. Payload

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `target_edge_id` | string | có | |
| `model_id` | string (UUID) | có | |
| `sha256` | string (64 hex) | có | Edge kiểm sau khi tải |
| `timeout_s` | integer | có | |
| `object_key` | string | có | `<sha256>.onnx`, hoặc `converted/…onnx` với bản chuyển đổi |
| `format` | string | có | `onnx` |
| `required_task` | string | có | Luôn `detect` (BR-AIM-07) |
| `required_class` | string | có | Luôn `person` (BR-AIM-07) |

```json
{
  "correlationId": "a1b2c3d4-0000-4000-8000-000000000001",
  "action": "VALIDATE_MODEL",
  "cameraCode": null,
  "timestamp": 1765420050000,
  "payload": {
    "target_edge_id": "edge-01",
    "model_id": "7c1d2e3f-1111-4222-8333-944455566677",
    "sha256": "4ad1…(64 hex)",
    "timeout_s": 300,
    "object_key": "4ad1….onnx",
    "format": "onnx",
    "required_task": "detect",
    "required_class": "person"
  }
}
```

### 5.2. Edge làm

1. `GET /api/internal/ai-models/{model_id}/download-url` → tải file, kiểm sha256.
2. Nạp model, đọc task, tên lớp và kích thước ảnh vào. Nếu `imgsz` không vuông, edge từ chối model và trả `ERR_MODEL_LOAD`.
3. Nếu nạp thành công, edge chạy thử 1 khung để đo thời gian rồi gửi số liệu để backend kết luận đạt hay không.

### 5.3. Reply thành công — `data`

| Trường | Kiểu | Bắt buộc | Ghi chú |
|---|---|---|---|
| `edge_id` | string | có | |
| `task` | string | có | Phải là `detect` |
| `class_names` | array string, hoặc object `{"0": "person", …}` | có | Object được sắp theo chỉ số. Phải có `person` (không phân biệt hoa thường) |
| `imgsz` | integer, hoặc array `[w, h]` | có | Số nguyên dương. Mảng phải đúng 2 phần tử và `w = h` (ảnh vuông); backend lưu số nguyên |
| `infer_ms` | number ≥ 0 | không | ms chạy 1 khung |
| `ultralytics_version` | string | không | Dài hơn 30 ký tự bị cắt |
| `sha256` | string | không (nên có) | Có mà khác file đã lưu → REJECTED |

```json
{
  "correlationId": "a1b2c3d4-0000-4000-8000-000000000001",
  "success": true,
  "latencyMs": 5300,
  "data": {
    "edge_id": "edge-01",
    "task": "detect",
    "class_names": ["person", "car", "dog"],
    "imgsz": [640, 640],
    "infer_ms": 12.5,
    "ultralytics_version": "8.3.40",
    "sha256": "4ad1…(64 hex)"
  }
}
```

Backend kết luận `VALIDATED` hay `REJECTED`. Lý do REJECTED:
- `task` khác `detect`, hoặc thiếu;
- `class_names` không có `person`, hoặc thiếu;
- `imgsz` thiếu, sai kiểu, hoặc `[w, h]` không vuông;
- `sha256` khác file đã lưu.

Model lúc nhận kết quả là model của version ACTIVE: chỉ ghi `lastCheck*` (§2).

### 5.4. Reply lỗi

```json
{
  "correlationId": "a1b2c3d4-0000-4000-8000-000000000001",
  "success": false,
  "errorCode": "ERR_MODEL_LOAD",
  "errorMessage": "onnxruntime không mở được file",
  "data": { "edge_id": "edge-01" }
}
```

## 6. API nội bộ cho edge

Mọi API dưới `/api/internal/**` cần header `X-Service-Key`, không dùng JWT. Thiếu hoặc sai khoá → 401.

Response bọc `ApiResponse`: `{ timestamp, httpCode, message, data, status }`. Lỗi:
`{ timestamp, httpCode, message, errorCode, code, status }`.

### 6.1. `GET /api/internal/ai-models/{id}/download-url`

Link ký tạm GET, hạn 300 s.

```json
{ "httpCode": 200, "message": "Lấy link tải model thành công",
  "data": { "model_id": "7c1d…", "object_key": "4ad1….onnx", "sha256": "4ad1…", "format": "onnx",
            "url": "http://minio:9000/ai-models/4ad1….onnx?X-Amz-…", "expires_in_seconds": 300 } }
```

| Lỗi | Khi nào |
|---|---|
| 404 `AI_MODEL_NO_FILE` | Model `BUILT_IN` (edge dùng file có sẵn) hoặc `RETIRED` |
| 404 | Không có model với id này |
| 503 `AI_MODEL_STORAGE_ERROR` | MinIO lỗi |

### 6.2. `POST /api/internal/ai-models/{id}/converted-upload-url?correlation_id=…`

Link ký tạm PUT cho bản `.onnx`, hạn `AI_MODEL_CONVERT_TIMEOUT_SECONDS`. Chỉ khi model đang `CONVERTING` với đúng
`correlation_id`. Bucket đã bật SSE-S3 mặc định: edge `PUT` nguyên bytes, không cần header mã hoá.

```json
{ "httpCode": 200, "data": { "model_id": "0b6f…", "object_key": "converted/0b6f…/5f0c….onnx", "sha256": null,
  "format": "onnx", "url": "http://minio:9000/ai-models/converted/…?X-Amz-…", "expires_in_seconds": 300 } }
```

| Lỗi | Khi nào |
|---|---|
| 409 `AI_MODEL_RPC_MISMATCH` | Model không còn `CONVERTING` hoặc `correlation_id` sai (đã quá hạn, đã có kết quả) |
| 503 `AI_MODEL_STORAGE_ERROR` | MinIO lỗi |

### 6.3. `POST /api/internal/ai-models/{id}/converted`

**[CHƯA HIỆN THỰC ở edge]: edge chỉ trả lời qua MQTT.** Endpoint backend giữ nguyên (đã có code và test).

Đường dự phòng thay cho reply MQTT của `CONVERT_MODEL`. Body (snake_case; camelCase cũng nhận):

```json
{ "correlation_id": "5f0c2b8e-…", "success": true, "error_code": null, "error_message": null,
  "data": { "edge_id": "edge-01", "object_key": "converted/0b6f…/5f0c….onnx", "sha256": "4ad1…", "size_bytes": 10483712 } }
```

Backend trả 200 `{ "data": { "accepted": true } }` khi endpoint giành được quyền ghi kết quả, kể cả khi kết quả làm model
chuyển sang `REJECTED`. Khi reply MQTT hoặc job quá hạn xử lý cùng correlation ID, thứ tự quyết định phản hồi:

- Nếu kết quả đã được ghi trước khi endpoint đọc model, endpoint trả 409 `AI_MODEL_RPC_MISMATCH`.
- Nếu endpoint đọc thấy model đang `CONVERTING` với đúng `correlation_id`, nhưng luồng kia giành quyền ghi trước, endpoint
  trả 200 `{ "data": { "accepted": false } }`.
- Nếu `data.edge_id` thiếu, rỗng hoặc khác edge được giao, endpoint cũng trả 200 với `accepted: false` và giữ lệnh đang chờ.

| Lỗi | Khi nào |
|---|---|
| 400 `VALIDATION_ERROR` | Thiếu `correlation_id` |
| 409 `AI_MODEL_RPC_MISMATCH` | Model không còn `CONVERTING` hoặc `correlation_id` sai |

## 7. Mã lỗi edge gửi trong reply

Backend không phân nhánh theo `errorCode`, chỉ lưu `errorMessage (errorCode)` vào `rejectReason` / `lastCheckMessage`.
Reply thiếu `data.edge_id` hoặc sai edge đích bị bỏ qua theo §3.2. Mã gợi ý để log thống nhất:

| `errorCode` | Khi nào |
|---|---|
| `ERR_MODEL_DOWNLOAD` | Không lấy được link / không tải được file |
| `ERR_MODEL_SHA_MISMATCH` | sha256 file tải về khác `payload.sha256` |
| `ERR_MODEL_LOAD` | Không nạp được model hoặc `imgsz` không vuông |
| `ERR_MODEL_CONVERT` | Export ONNX lỗi |
| `ERR_MODEL_UPLOAD` | Không lấy được link PUT / PUT lỗi |
| `ERR_MODEL_TIMEOUT` | Edge tự dừng vì quá `timeout_s` |
| `ERR_MODEL_BAD_REQUEST` | Payload lệnh thiếu / sai trường (vd. thiếu `model_id`, `sha256` không phải 64 hex, `object_key` rỗng) |
| `ERR_RPC_UNKNOWN_ACTION` | Edge không hỗ trợ lệnh (bản cũ) |

Mã ngoài bảng này (mã lạ) backend xử lý y như mã trong bảng: model `REJECTED` (hoặc chỉ `lastCheckStatus = FAILED` với
model version ACTIVE đang dùng), lưu `errorMessage (errorCode)` vào lý do, không lỗi.

## 8. Khối `model` trong `campus/edge/config/system`

`campus/edge/config/system` (retained, QoS 1) có thêm khoá `model` khi có version ACTIVE. Không có version ACTIVE thì
không có khoá `model`: edge giữ model đang chạy.

| Trường | Kiểu | Ghi chú |
|---|---|---|
| `id` | string (UUID) | Id model của version ACTIVE |
| `name` | string | |
| `sha256` | string hoặc null | null chỉ với model dựng sẵn chưa được heartbeat điền sha256 |
| `format` | string | `onnx` (model tải lên / chuyển đổi), `pt` (dựng sẵn) |
| `built_in` | boolean | true: dùng file có sẵn trên edge, **không** gọi download-url (sẽ 404) |
| `imgsz` | integer | Kích thước ảnh vào của version (theo model) |
| `class_policies` | array `{class_name, action}` | Xem dưới |

`class_policies[].action` (backend chỉ kiểm giá trị; cách xử lý cụ thể ở edge là phần việc của edge):

| Giá trị | Áp cho | Nghĩa dự kiến |
|---|---|---|
| `EVALUATE_ACCESS` | chỉ `person` (bắt buộc có) | Luồng kiểm quyền vào khu như hiện tại |
| `IGNORE` | lớp khác | Bỏ qua phát hiện |
| `LOG_ONLY` | lớp khác | Chỉ ghi nhận, không cảnh báo |
| `ALERT` | lớp khác | Phát cảnh báo |

Backend chỉ nhận lớp có trong `class_names` của model, không trùng lớp. **Lớp của model không có trong
`class_policies` thì edge xử lý như `IGNORE`** (bỏ qua phát hiện của lớp đó).

Model tải lên:

```json
"model": {
  "id": "7c1d2e3f-1111-4222-8333-944455566677",
  "name": "custom-yolo",
  "sha256": "4ad1…(64 hex)",
  "format": "onnx",
  "built_in": false,
  "imgsz": 320,
  "class_policies": [
    { "class_name": "person", "action": "EVALUATE_ACCESS" },
    { "class_name": "car", "action": "ALERT" },
    { "class_name": "dog", "action": "IGNORE" }
  ]
}
```

Model dựng sẵn:

```json
"model": {
  "id": "adcbf554-3862-4399-8679-c6158fe996aa",
  "name": "yolo26n",
  "sha256": null,
  "format": "pt",
  "built_in": true,
  "imgsz": 640,
  "class_policies": [ { "class_name": "person", "action": "EVALUATE_ACCESS" } ]
}
```

Edge làm khi nhận:
1. `built_in = false` và `sha256` khác model đang chạy: gọi download-url với `model.id`, tải, kiểm sha256, nạp model
   mới (chưa dùng). Lỗi thì giữ model cũ và báo `apply_error`.
2. Thay model theo §8.1, rồi áp `imgsz` và `class_policies` cùng lúc với model mới.
3. Heartbeat `campus/edge/status/{edge_id}` báo `ai_profile_version` và
   `model { name, sha256, format, ultralytics_version }` đang chạy.

Camera chỉ `APPLIED` khi đúng version **và** sha256 model khớp model của version ACTIVE. Nếu một bên chưa có sha256 thì
chỉ so version. Quá thời hạn PENDING mà chưa APPLIED → `FAILED`. Thời hạn PENDING:
- version ACTIVE có model (sha256) khác version trước nó (`based_on_version_no`, gồm cả rollback):
  `AI_PROFILE_APPLY_TIMEOUT_SECONDS` + `AI_MODEL_SWAP_MAX_WAIT_SECONDS`;
- version chỉ đổi tham số: `AI_PROFILE_APPLY_TIMEOUT_SECONDS`.

### 8.1. Thời điểm thay model trên edge

Payload `campus/edge/config/system` có khoá cấp ngoài `model_swap_max_wait_seconds` (integer, 0–1800, mặc định 120; từ
`AI_MODEL_SWAP_MAX_WAIT_SECONDS`). Đổi model giữa chừng có thể làm mất track đang theo dõi, nên edge chỉ thay model khi
an toàn:

| Tình huống của camera | Edge làm |
|---|---|
| Khung YOLO gần nhất không có phát hiện nào có hành động khác `IGNORE` (theo `class_policies` của version đang chạy) | Thay model ngay |
| Camera đang ngủ (không xử lý khung) | Thay ngay |
| Chờ quá `model_swap_max_wait_seconds` mà vẫn chưa có khung như trên | Ép thay ngay |
| `model_swap_max_wait_seconds = 0` | Thay ngay, không chờ |

Model đã nạp xong ở bước 1 thì giữ sẵn, chỉ đổi con trỏ model lúc thay. Heartbeat chỉ báo `model.sha256` mới sau khi đã
thay thật.

## 9. Mã lỗi API cho FE (`/api/ai-profile/models`, `/api/ai-profile/versions`)

| HTTP | `errorCode` | `data` | Khi nào |
|---|---|---|---|
| 400 | `VALIDATION_ERROR` | `{ file }`, `{ name }`, `{ note }` | Sai đuôi, quá `AI_MODEL_MAX_UPLOAD_MB`, tên > 100 hoặc ghi chú > 500 ký tự |
| 400 | `VALIDATION_ERROR` | `{ "classPolicies.<lớp>" }`, `{ "classPolicies[i]" }` | Chính sách lớp sai |
| 409 | `AI_MODEL_DUPLICATE` | `{ existingModelId, existingModelName }` | Trùng sha256 với model chưa xoá |
| 409 | `AI_MODEL_IN_USE` | — | Xoá model còn version trỏ tới |
| 400 | `AI_MODEL_BUILT_IN` | — | Xoá / kiểm lại model dựng sẵn |
| 400 | `AI_MODEL_RETIRED` | `{ modelId }` khi tạo version | Model đã xoá |
| 409 | `AI_MODEL_BUSY` | — | Kiểm lại khi đang chờ edge |
| 409 | `AI_MODEL_ALREADY_CONVERTED` | `{ convertedModelId }` | Kiểm lại file `.pt` đã có bản `.onnx` |
| 503 | `AI_MODEL_NO_EDGE_ONLINE` | — | Kiểm lại khi không có edge ONLINE |
| 503 | `AI_MODEL_STORAGE_ERROR` | — | MinIO lỗi |
| 400 | `AI_MODEL_NOT_USABLE` | `{ modelId }` | Tạo version với model chưa VALIDATED / không đạt BR-AIM-07; rollback về version có model REJECTED / RETIRED |
| 413 | `PAYLOAD_TOO_LARGE` | — | Vượt giới hạn multipart (500MB) |
