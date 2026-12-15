# Thiết kế: Xoá module Nghi ngờ, nâng Tailgating thành Sự cố (kèm nhãn AI), bỏ xoá cứng Sự cố (tối ưu đóng mềm) và vá lỗi FACE_SPOOF

**Ngày:** 2026-12-15  
**Trạng thái:** Chờ người dùng duyệt (Chưa triển khai code)  
**Thay thế đặc tả:** [2026-12-14-tailgating-wake-shadow-tracking-design.md](2026-12-14-tailgating-wake-shadow-tracking-design.md) (giữ lại phần thuật toán Co-Moving Wake & Shadow Tracking trong `TailgatingDetector`, bỏ luồng `surveillance_suspicions` và luồng xoá cứng `V187`).

---

## 1. Bối cảnh & Mục tiêu (Intent, Goals, Non-Goals, Anti-Goals)

### 1.1. Bối cảnh
Sau khi triển khai bản nháp tách module `Nghi ngờ` (`surveillance_suspicions`) và xoá cứng sự cố tạm (`V187`), thực tế sử dụng cho thấy 4 vấn đề:
1. **Xoá cứng `security_incidents` làm mất dấu vết đối soát**: khi AI bắn `IDENTITY_UPDATE` (`AUTHORIZED` hoặc `UNAUTHORIZED` gộp thẻ), `SecurityIncidentService` chạy `DELETE` trực tiếp khỏi DB (`deleteTemporaryIncidentWithDependencies`), không phù hợp cho kiểm toán vận hành. Tuy nhiên, nếu giữ lại cách cũ một cách thô sơ thì dữ liệu `RESOLVED_DISMISSED` dễ làm nhiễu số liệu Dashboard/Báo cáo và dùng câu query lọc chuỗi thủ công dễ gãy (`LOWER(resolution_notes) NOT LIKE 'đã gộp vào sự cố%'`).
2. **Module `Nghi ngờ` tạo thừa luồng vận hành**: việc duy trì bảng riêng `surveillance_suspicions`, tab/panel riêng ở Guard, scheduler hết hạn/tự nâng sự cố làm phức tạp hệ thống trong khi nghiệp vụ thực chất chỉ cần **bắn thẳng `TAILGATING` thành một loại sự cố an ninh thực thụ** khi thuật toán AI đã đủ ổn định.
3. **Video AI và ảnh bằng chứng thiếu nhãn trực quan cho `TAILGATING`**: trên luồng video trực tiếp, người bám đuôi chưa có khung/nhãn cảnh báo riêng (`BAM DUOI`), và ảnh snapshot tailgating hiện mới vẽ `cv2.rectangle` đơn giản không có badge trạng thái.
4. **Lỗi im lặng của `FACE_SPOOF`**: khi kẻ gian cầm ảnh giả đứng từ xa, AI bắn `UNKNOWN_PERSON`; khi bước lại gần, `MiniFASNet` phát hiện `SPOOF` và vẽ chữ đỏ `SPOOF` lên video, nhưng AI Engine không gửi sự cố `FACE_SPOOF` về Backend.

### 1.2. Goals
- **G1 — Đóng mềm tối ưu thay cho xoá cứng**: Bỏ hoàn toàn thao tác `DELETE FROM security_incidents` trong luồng `IDENTITY_UPDATE`; lưu sự cố tạm/bị thay thế với trạng thái `RESOLVED_DISMISSED` kèm cột có chỉ mục `ai_superseded` và `merged_into_incident_id`, loại bỏ lọc chuỗi `NOT LIKE 'đã gộp vào sự cố%'`, không làm sai lệch KPI Dashboard / Báo cáo / danh sách live của Guard.
- **G2 — Bỏ module Nghi ngờ, nâng `TAILGATING` thành sự cố an ninh thực thụ**: Gỡ bỏ toàn bộ bảng, API, WebSocket và UI của `surveillance_suspicions`; đưa sự kiện `TAILGATING` đi qua pipeline sự cố chuẩn (`alerts` -> `AlertGate` -> ghi hình sự cố -> MinIO evidence -> MQTT -> `SecurityIncidentService.ingestIncident` -> Guard/Admin/Mobile), vẫn giữ nguyên lõi **Co-Moving Wake & Shadow Tracking** trong `TailgatingDetector`.
- **G3 — Vẽ nhãn AI trên Video AI & Snapshot**: Hiển thị bounding box và badge OSD rõ ràng cho `TAILGATING` trên luồng Video AI trực tiếp và ảnh bằng chứng của sự cố.
- **G4 — Vá triệt để lỗi `FACE_SPOOF`**: Đảm bảo chuyển tiếp `UNKNOWN_PERSON` (đứng xa) -> `FACE_SPOOF` (lại gần) bắn được sự cố `FACE_SPOOF` về Backend đúng một lần, không bị kẹt 30s track cooldown hay rẽ nhánh `RoiPass C4`, đồng thời tránh đẻ 2 thẻ trùng nhau cho bảo vệ.

### 1.3. Non-Goals & Anti-Goals
- **Non-Goal**: Không viết lại thuật toán `Co-Moving Wake & Shadow Tracking` (`TRAILING`, `SWALLOWED`, `PEEL_OFF`, `_SwallowCredit`, burst 5s, cooldown 30s) vừa hoàn thiện ở [tailgating_detector.py](../../../ai-service/src/core/tailgating_detector.py).
- **Non-Goal**: Không thay đổi luồng xác thực vào/ra (`AUTHORIZED_PERSON`) hoặc cơ chế đối soát `CameraAccessLog` hiện tại ngoài phạm vi liên quan đến `IDENTITY_UPDATE` và `TAILGATING`.
- **Anti-Goal**: Không cho phép xoá cứng sự cố khi AI gộp/đóng muộn; không giữ lại lọc dựa trên tiền tố chuỗi tiếng Việt trong `resolution_notes`; không để lộ thông báo `SPOOF` chỉ trên OSD mà mất sự cố ở Backend.

---

## 2. Phương án kiến trúc & Quyết định thiết kế

| Thành phần | Phương án loại bỏ | Phương án được chọn | Lý do |
| :--- | :--- | :--- | :--- |
| **Lưu vết sự cố tạm / gộp** | Xoá cứng bằng SQL như `V187`, hoặc lọc chuỗi `NOT LIKE 'đã gộp vào sự cố%'` | **Cột cấu trúc `ai_superseded` (boolean) + `merged_into_incident_id` (UUID FK)** có index; đóng `RESOLVED_DISMISSED` | Giữ nguyên dấu vết kiểm toán trong DB; truy vấn Dashboard/Report/Tra cứu sạch, nhanh qua index, hết phụ thuộc chuỗi text tiếng Việt |
| **Phân hệ Tailgating** | Bảng `surveillance_suspicions` + `SuspicionPanel` + `TAILGATING_SUSPECTED` / `TAILGATING_RESOLVED` | **Xoá hẳn module Nghi ngờ**, nâng `TAILGATING` thành `event_type` sự cố chuẩn | Đơn giản hoá vận hành cho Guard; tận dụng trọn vẹn ghi hình sự cố, phân công ca trực, escalation, lịch sử & báo cáo có sẵn |
| **Đồng bộ khi `TAILGATING` hoá ra là người hợp lệ** | Kênh control riêng `TAILGATING_RESOLVED` | **Dùng chung `IDENTITY_UPDATE` (`roi_session_id = tailgating.event_id`)** | Thống nhất một cơ chế đóng mềm duy nhất cho cả `UNKNOWN_PERSON` và `TAILGATING` |
| **Nâng cấp `UNKNOWN_PERSON` -> `FACE_SPOOF`** | Để 2 thẻ `UNKNOWN_PERSON` + `FACE_SPOOF` song song, hoặc chỉ sửa cooldown mà vẫn rớt ở `RoiPass` | **Bắn `FACE_SPOOF` có miễn cooldown + thông qua `C4` guard, kèm tự đóng mềm thẻ `UNKNOWN_PERSON` cùng phiên** | Bảo vệ nhận ngay cảnh báo nghiêm trọng `FACE_SPOOF` mà không bị 2 thẻ trùng cho cùng 1 đối tượng |

---

## 3. Thiết kế chi tiết từng phần

### Phần 1: Bỏ xoá cứng Sự cố — Đóng mềm tối ưu (`security_incidents`)

#### 1.1. Database Schema (`V194` Migration)
Thêm 2 cột vào `security_incidents`:
```sql
ALTER TABLE security_incidents
    ADD COLUMN IF NOT EXISTS ai_superseded BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS merged_into_incident_id UUID NULL REFERENCES security_incidents (id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS upgrade_event_id VARCHAR(64) NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_security_incidents_upgrade_event_id
    ON security_incidents (upgrade_event_id)
    WHERE upgrade_event_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_security_incidents_ai_superseded_detected
    ON security_incidents (ai_superseded, detected_at DESC);

-- Đồng bộ dữ liệu lịch sử nếu còn dòng gộp cũ chưa bị xoá
UPDATE security_incidents
SET ai_superseded = TRUE
WHERE ai_superseded = FALSE
  AND LOWER(COALESCE(resolution_notes, '')) LIKE 'đã gộp vào sự cố%';
```

#### 1.2. Entity & Repository (`backend`)
- [SecurityIncident.java](../../../backend/src/main/java/com/fa26se040/icss/entity/SecurityIncident.java): thêm `aiSuperseded` (`boolean`, default `false`) và `mergedIntoIncidentId` (`UUID`, nullable).
- [SecurityIncidentRepository.java](../../../backend/src/main/java/com/fa26se040/icss/repository/SecurityIncidentRepository.java) & [SecurityStatsQueryRepository.java](../../../backend/src/main/java/com/fa26se040/icss/repository/SecurityStatsQueryRepository.java):
  - Thay toàn bộ điều kiện `AND (i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%')` bằng **`AND i.aiSuperseded = FALSE`**.
  - Các hàm bị ảnh hưởng: `findAllIncidents`, `findIncidentsByBuilding`, `findIncidentsByStatus`, `findIncidentsByBuildingAndStatus`, `findIncidentsInPeriod`, `SecurityStatsQueryRepository.countByStatus`, `SecurityStatsQueryRepository.countByArea`.
  - Trong [SecurityIncidentService.java](../../../backend/src/main/java/com/fa26se040/icss/service/SecurityIncidentService.java) `searchIncidents`: thêm tham số tuỳ chọn `Boolean includeSuperseded` (mặc định `false`); khi `!Boolean.TRUE.equals(includeSuperseded)`, lọc `cb.isFalse(root.get("aiSuperseded"))`. Cho phép `ADMIN` / `FACILITY_MANAGER` bật bộ lọc kiểm tra các bản ghi bị AI thay thế nếu cần đối soát.
  - `findActiveIncidents` giữ nguyên lọc `i.status IN ('NEW', 'CLAIMED')` (vì bản ghi đóng mềm đã ở `RESOLVED_DISMISSED`, không bao giờ quay lại màn live của Guard sau khi F5).

#### 1.3. Luồng `IDENTITY_UPDATE` trong [SecurityIncidentService.java](../../../backend/src/main/java/com/fa26se040/icss/service/SecurityIncidentService.java)
- **Xoá `deleteTemporaryIncidentWithDependencies`** (hoặc giữ private unused -> bỏ hẳn để tránh gọi nhầm; giữ các hàm `delete` trên repository chỉ nếu còn test khác dùng — kiểm tra trước khi xoá).
- **`applyAuthorizedIdentity` (khi thẻ đang `NEW`)**:
  1. Cập nhật `status = RESOLVED_DISMISSED`, `outcome = DISMISSED`, `resolutionCategory = FALSE_ALARM`, `resolvedAt = now`, `resolvedBy = null`, **`aiSuperseded = true`**, `resolutionNotes` ghi `"Tự đóng: AI xác minh danh tính muộn, <who> có quyền ra vào."`.
  2. Gọi `incidentRepository.saveAndFlush(incident)` (thay vì xoá).
  3. Vẫn gọi `cancelPendingOffersForClosedIncident`, `reconcileLateAuthorizedAccessLog`, `triggerIncidentRecordingStop`.
  4. Payload WebSocket `/topic/incidents/updates`: gửi **`status = "RESOLVED_DISMISSED"`**, `aiSuperseded = true`, `autoResolved = true`, **KHÔNG gửi `status = "DELETED"` hay `deleted = true`**.
- **`applyUnauthorizedIdentity` (khi thẻ tạm `NEW` gộp vào `primary`)**:
  1. Cập nhật `primary` qua `mergeIntoOpenIncident`.
  2. Đóng mềm thẻ tạm (`incident`): `status = RESOLVED_DISMISSED`, `outcome = DISMISSED`, `resolutionCategory = FALSE_ALARM`, **`aiSuperseded = true`**, **`mergedIntoIncidentId = primary.getId()`**, `resolvedAt = now`, `resolutionNotes = "Đã gộp vào sự cố #" + primary.getId() + " (" + who + ")."`.
  3. Gọi `incidentRepository.saveAndFlush(incident)`.
  4. Vẫn xử lý `cancelPendingOffersForClosedIncident`, `deleteAccessLogByIncidentId(tempId)` (tránh 2 dòng log ra/vào trùng nhau cho cùng 1 người trong bảng Access Log), và `triggerIncidentRecordingStop`.
  5. Payload WebSocket `/topic/incidents/updates`: gửi `status = "RESOLVED_DISMISSED"`, `aiSuperseded = true`, `mergedIntoIncidentId = primary.getId()`, `autoResolved = true`.

#### 1.4. Hiển thị Live trên Guard & Frontend ([GuardSurveillancePage.jsx](../../../frontend/src/pages/guard/GuardSurveillancePage.jsx), [IncidentHistoryPage.jsx](../../../frontend/src/pages/incidents/IncidentHistoryPage.jsx))
- Trong `GuardSurveillancePage.jsx` lắng nghe `/topic/incidents/updates`:
  - **Chỉ gỡ thẻ khỏi `activeAlerts` live** khi nhận được `update.mergedIntoIncidentId || update.deleted || update.status === "DELETED"` (trường hợp thẻ tạm bị gộp vào một sự cố khác đã tồn tại, tránh 2 thẻ trùng nhau).
  - Với trường hợp **AI xác minh muộn là người hợp lệ (`AUTHORIZED`: `status === "RESOLVED_DISMISSED"`, `aiSuperseded === true`, không có `mergedIntoIncidentId`)**: **giữ nguyên thẻ trên danh sách live `Tất cả` của Guard, chuyển trạng thái sang `.resolved` (tô màu xám)** kèm dòng ghi chú `"Tự đóng: AI xác minh danh tính muộn, ... có quyền ra vào."` và thông báo toast ngắn (tự biến mất sau F5 vì `getActiveIncidents()` chỉ tải `NEW`/`CLAIMED`).
- Trong `IncidentHistoryPage.jsx`:
  - Thêm xử lý khi nhận WebSocket `status === "RESOLVED_DISMISSED"` (cập nhật badge trạng thái nếu đang bật xem bản ghi `aiSuperseded`, hoặc gỡ nếu đang ở chế độ mặc định ẩn bản ghi `aiSuperseded`).
  - Có checkbox/toggle nhỏ `"Hiện bản ghi AI đã tự đóng/gộp"` trên bộ lọc `Tra cứu sự cố` (truyền `includeSuperseded=true` khi bật).

---

### Phần 2: Bỏ hẳn module `Nghi ngờ` & Nâng `TAILGATING` thành sự cố an ninh thực thụ

#### 2.1. AI Service (`ai-service`)
- [tailgating_detector.py](../../../ai-service/src/core/tailgating_detector.py):
  - **Giữ nguyên** logic **Co-Moving Wake & Shadow Tracking** (`TRIGGER_TRAILING`, `TRIGGER_SWALLOWED`, `TRIGGER_PEEL_OFF`, `_SwallowCredit`, burst 5s, cooldown 30s, `reconcile_resolutions`).
  - Bổ sung state phục vụ vẽ OSD (xem Phần 3).
- [video_pipeline.py](../../../ai-service/src/pipeline/video_pipeline.py):
- `_build_tailgating_alert`: đổi `event_type = "TAILGATING"` (thay `"TAILGATING_SUSPECTED"`), `details = f"[TAILGATING] {reason}"`, đặt **`roi_session_id = suspicion.event_id`** để Backend tra cứu lại đúng sự cố nếu sau đó AI nhận diện muộn được khuôn mặt.
  - **Quan hệ `TAILGATING` vs `UNKNOWN_PERSON` (`C4`/`C5`) theo thứ tự thời gian (chốt dứt điểm)**:
    - Trong `_SUPERSEDING_INCIDENT_TYPES` (`video_pipeline.py`), **loại bỏ `"UNKNOWN_PERSON"`** (chỉ giữ `UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`, `FACE_SPOOF`, `DISGUISED_PERSON`). Không bao giờ để cảnh báo chung chung `UNKNOWN_PERSON` tự đóng thay thế cho `TAILGATING`.
    - **Thứ tự thuận (`TAILGATING` bắn trước) & đồng bộ track `PEEL_OFF`**:
      - Trước khi gọi `analysis_engine.process_frame(...)`, `VideoPipeline` đồng bộ tập các track đang mang phiên `TAILGATING` đã bắn và chưa đóng từ `TailgatingDetector` (`tailgating_alert_sent = True`, **kể cả track con mới xuất hiện ở mẫu `PEEL_OFF` được liên kết với credit `SWALLOWED` đã bắn trước đó**). Không đặt `person.unknown_verdict_session_id` cho sự kiện `TAILGATING` để tách bạch hẳn hai luồng.
      - Trong `FrameAnalysisEngine`, khi `tailgating_alert_sent == True`: **bỏ qua toàn bộ cảnh báo chưa rõ danh tính `C4`/`C5` (kể cả `UNKNOWN_PERSON` ban ngày lẫn `PERSON_INTRUSION` chưa khớp mặt ban đêm) và không ghi thêm lượt `ENTRY "UNKNOWN"` trùng lặp** (vì `ingestIncident` của `TAILGATING` đã đồng bộ sang `CameraAccessLog` với `AccessResult.TAILGATING`).
      - Khi track đó lộ mặt nhận diện thành **`AUTHORIZED`**: `TailgatingDetector.reconcile_resolutions` phát `IDENTITY_UPDATE` (`AUTHORIZED`, `roi_session_id = target_event_id`) để Backend tự đóng mềm thẻ `TAILGATING`.
      - Khi track đó lộ vi phạm nghiêm trọng hơn (**`UNAUTHORIZED_PERSON`**, **`PERSON_INTRUSION` khớp mặt**, **`FACE_SPOOF`**, **`DISGUISED_PERSON`**): `FrameAnalysisEngine` **miễn 1 lần cooldown 30s (`track_last_unauthorized_alert_time` / `user_last_unauthorized_alert_time` / `track_last_unknown_alert_time`)** cho track đang mang `tailgating_alert_sent == True` (và đặt cờ đã nâng cấp) để cảnh báo mới thoát ra ngay, đồng thời `_reconcile_tailgating_resolutions` gắn `supersedes_session_id = target_event_id` lên cảnh báo mới này (dùng thống nhất một đường nâng cấp qua `supersedes_session_id`, không đi qua `IDENTITY_UPDATE` `UNAUTHORIZED`).
    - **Thứ tự ngược (`C4`/`C5` đã bắn trước, sau đó người đó mới áp sát người hợp lệ)**: nếu track đã có cảnh báo vi phạm đang mở (`alert_unknown_sent == True` hoặc đã ở trạng thái `UNKNOWN` / `UNAUTHORIZED` / `INTRUSION` / `SPOOF`), `TailgatingDetector` **không phát thêm thẻ `TAILGATING` thứ hai** cho track đó (bảo vệ đã nhận cảnh báo cho đối tượng này rồi), tránh phát sinh thẻ trùng và đảo chiều sở hữu phiên.
  - **Nhóm nhiều người bám đuôi (`AI_TAILGATING_GROUP_BURST_SECONDS` = 5s)**: Giữ quy tắc 1 track bám đuôi = 1 sự cố `TAILGATING` (`1-to-1` qua `ai_session_id = event_id`), để khi người A lộ mặt có quyền (`IDENTITY_UPDATE` đóng riêng thẻ A) mà người B là người lạ thì thẻ B vẫn giữ nguyên không bị ảnh hưởng.
  - Gộp kết quả `_detect_tailgating` vào danh sách **`alerts` chính** trong `process_frame` (xem cả nhánh motion-gated lẫn nhánh thường) thay vì tách riêng `suspicion_alerts` + `annotated_frame=None`:
    - Đi qua `_gate_alerts(alerts, current_time)` (công tắc `tailgating_alert_enabled` theo từng camera vẫn có hiệu lực thông qua `AlertGate.tailgating`).
    - Đi qua `_update_incident_recording(alerts, ...)` -> kích hoạt ghi hình video sự cố như mọi sự cố thực thụ khác.
    - Render bằng chứng đầy đủ nhãn OSD (`_snapshot_for_alert` dùng khung có nhãn AI, xem Phần 3) và gửi MQTT qua `_dispatch_alerts`.
  - **Thay `TAILGATING_RESOLVED` bằng `IDENTITY_UPDATE` và `supersedes_session_id`**:
    - Bỏ `_dispatch_tailgating_resolutions` và `event_type = "TAILGATING_RESOLVED"`.
    - Trong `_reconcile_tailgating_resolutions`:
      - Nếu track bị cảnh báo `TAILGATING` sau đó xác minh là **`AUTHORIZED`** (`REASON_AUTHORIZED_LATE`): AI tạo `SecurityAlertEvent(event_type="IDENTITY_UPDATE", roi_session_id=res.target_event_id, identity_outcome="AUTHORIZED", user_code=res.user_code, user_name=res.user_name, ...)` đưa vào `alerts` để Backend tự đóng mềm sự cố `TAILGATING` theo Phần 1!
      - Nếu track đó bắn sự cố định danh/nghiêm trọng hơn (`UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`, `FACE_SPOOF`, `DISGUISED_PERSON`):
        - Nếu xảy ra trên **cùng 1 frame** (`cancelled_same_frame`): huỷ alert `TAILGATING` chưa gửi, chỉ gửi sự cố nghiêm trọng hơn.
        - Nếu sự cố `TAILGATING` **đã gửi từ frame trước** (`REASON_SUPERSEDED`): gắn `supersedes_session_id = res.target_event_id` lên `SecurityAlertEvent` mới để Backend nâng cấp trực tiếp sự cố cũ tại chỗ (hoặc gộp nếu đã có thẻ mở khác cùng danh tính).
- [alert_gate.py](../../../ai-service/src/core/alert_gate.py): cập nhật map từ `"TAILGATING_SUSPECTED"` -> `"TAILGATING"` (hỗ trợ cả `"TAILGATING_SUSPECTED"` nếu bản cũ chưa nâng cấp).

#### 2.2. Database Migration (`backend`)
Xây dựng migration chính thức **`V194__tailgating_incident_and_drop_suspicions.sql`** (nối tiếp `V193__tailgating_wake_triggers.sql` đã commit):
1. Xoá module Nghi ngờ (giữ toàn vẹn lịch sử `audit_logs` theo tiền lệ `V155`/`DUTY_POST_TYPE`):
   ```sql
   DROP TABLE IF EXISTS surveillance_suspicions;
   DELETE FROM system_configurations WHERE config_key IN ('SUSPICION_TTL_MINUTES', 'SUSPICION_DEDUP_SECONDS');
   ```
   *(Quan trọng: **KHÔNG** xoá dòng `SURVEILLANCE_SUSPICION` trong `audit_event_types` vì `V55` đặt `fk_audit_logs_event_type ON DELETE RESTRICT` và `trg_audit_logs_append_only` cấm xoá `audit_logs`. Giữ `AuditTargetType.SURVEILLANCE_SUSPICION` gắn `@Deprecated` ở Java và giữ nhãn lịch sử trong `auditLabels.js` — y hệt cách `V155` giữ `DUTY_POST_TYPE`.)*
   *(Đồng thời giữ nguyên các khóa `AI_TAILGATING_*` trong `system_configurations` và cột `camera_detection_settings.tailgating_alert_enabled` với `DEFAULT false`.)*
2. Thêm luật mức độ nghiêm trọng cho `TAILGATING` trong `incident_severity_rules`:
   ```sql
   INSERT INTO incident_severity_rules (event_type, area_level_code, time_window, severity) VALUES
       ('TAILGATING', 'PUBLIC',              'ANY', 'MEDIUM'),
       ('TAILGATING', 'CONFIDENTIAL',        'ANY', 'HIGH'),
       ('TAILGATING', 'HIGHLY_CONFIDENTIAL', 'ANY', 'CRITICAL')
   ON CONFLICT (event_type, area_level_code, time_window) DO NOTHING;
   ```
3. Gộp phần `ALTER TABLE security_incidents ADD COLUMN ai_superseded / merged_into_incident_id / upgrade_event_id` ở Phần 1.1 vào cùng migration `V194`.

#### 2.3. Backend (`backend`)
- **Xoá sạch mã nguồn Nghi ngờ**:
  - Xoá Entity/Repo/Service/Controller/Scheduler/DTO/Test: `SurveillanceSuspicion.java`, `SurveillanceSuspicionRepository.java`, `SuspicionService.java`, `SuspicionController.java`, `SuspicionExpiryScheduler.java`, `SuspicionEventDto.java`, `SuspicionResolveEventDto.java`, `SuspicionServiceTest.java`, `SuspicionIntegrationTest.java`.
  - [SecurityAlertMqttRouter.java](../../../backend/src/main/java/com/fa26se040/icss/consumer/SecurityAlertMqttRouter.java): bỏ dependency `SuspicionService` và nhánh `TAILGATING_SUSPECTED` / `TAILGATING_RESOLVED`; mọi sự cố (bao gồm `TAILGATING`) đi thẳng vào luồng incident chuẩn (`ingestIncident`).
  - [RoleRestrictedEndpoints.java](../../../backend/src/main/java/com/fa26se040/icss/config/RoleRestrictedEndpoints.java) & [WebSocketAuthChannelInterceptor.java](../../../backend/src/main/java/com/fa26se040/icss/config/WebSocketAuthChannelInterceptor.java): xoá rule `/api/v1/suspicions/**` và `/topic/suspicions`.
  - [SystemConfigService.java](../../../backend/src/main/java/com/fa26se040/icss/service/SystemConfigService.java) & [ConfigKey.java](../../../backend/src/main/java/com/fa26se040/icss/enums/ConfigKey.java): bỏ `SUSPICION_TTL_MINUTES`, `SUSPICION_DEDUP_SECONDS`; giữ và cập nhật mô tả `AI_TAILGATING_*` bỏ chữ "Nghi ngờ người nấp", đổi sang "Sự cố bám đuôi (`TAILGATING`)".
- **Hỗ trợ `TAILGATING` trong luồng Sự cố, Nhật ký ra vào & Báo cáo**:
  - [AccessResult.java](../../../backend/src/main/java/com/fa26se040/icss/enums/AccessResult.java): thêm `TAILGATING("Bám đuôi / đi kèm trái phép", "#f97316")` và đưa vào `AccessResult.CANONICAL`.
  - [CameraAccessLogService.java](../../../backend/src/main/java/com/fa26se040/icss/service/CameraAccessLogService.java) & [CameraAccessLogRepository.java](../../../backend/src/main/java/com/fa26se040/icss/repository/CameraAccessLogRepository.java):
    - Trong `classifyResult` (ngay sau bước `0. FACE_SPOOF`, trước `1. UNKNOWN_PERSON`): thêm `if (reason.contains("bám đuôi") || reason.contains("tailgating")) return AccessResult.TAILGATING;`.
    - Trong `findUnknownLogsAt` (dùng khi `reconcileLateAuthorizedAccessLog` / `reconcileLateUnauthorizedAccessLog` đối soát): bao gồm thêm `'TAILGATING'` bên cạnh `'UNKNOWN_PERSON'`, `'PERSON_INTRUSION'` (và ưu tiên tra theo `sourceReferenceId` có sẵn).
  - [SecurityReportService.java](../../../backend/src/main/java/com/fa26se040/icss/service/SecurityReportService.java): theo đúng cách làm hiện tại của `FACE_SPOOF`, cộng `tailgating = counts.getOrDefault(AccessResult.TAILGATING, 0L)` vào `dayTotal` và thống kê qua `AccessResult.CANONICAL` (`accessResultCounts`, Dashboard `accessResultsByDay`); **giữ nguyên chữ ký `DailyAccessTrendDto` và các cột bảng `ReportDocumentView.jsx`** (không phá vỡ contract API báo cáo).
  - [SecurityIncidentService.java](../../../backend/src/main/java/com/fa26se040/icss/service/SecurityIncidentService.java):
    - `normalizeEventType`: thêm `case "TAILGATING", "TAILGATING_SUSPECTED" -> "TAILGATING";`.
    - `ingestIncident`:
      - **`TAILGATING` được điều khiển bằng công tắc `camera_detection_settings.tailgating_alert_enabled` (mặc định `false`)**, **KHÔNG** bị rơi vào bộ lọc `if (isPublicArea && ...)` vốn bỏ qua 24/7 ở Backend (để nếu quản trị viên chủ động bật cho một cửa sảnh hoặc hành lang đặc biệt thì cả ban ngày lẫn ngoài giờ đều hoạt động). Đồng thời, nếu tin đến mang `supersedes_session_id` khớp một sự cố đang mở (vd: `TAILGATING` ở camera `PUBLIC`/`CORRIDOR` vừa nhận diện ra `UNAUTHORIZED_PERSON`), **miễn lọc `isPublicArea`** cho lượt nâng cấp đó để sự cố không bị rớt danh tính.
      - Đồng bộ sang `CameraAccessLogService.recordAccessLog` với prefix `[TAILGATING] ...` (`userCode = "UNKNOWN"`, `fullName = "Bám đuôi trái phép"`, `allowed = false`).
      - Bổ sung default `resolutionNotes` cho `case "TAILGATING" -> "Phát hiện hành vi bám đuôi / đi kèm sau người có quyền tại " + locationName + ".";`.
      - Lưu ý: không gán `front_identity_code` vào `subject_user_code` của sự cố `TAILGATING` (vì người phía trước là người có quyền, không phải nghi phạm).
      - **Xử lý `supersedesSessionId` theo cơ chế Nâng cấp tại chỗ (thống nhất với `applyUnauthorizedIdentity` — bảo toàn Video Recording & Access Log)**:
        - Bổ sung `supersedesSessionId` vào `IncidentEventDto` (`@JsonProperty("supersedes_session_id")`).
        - Vì Edge AI chỉ duy trì **1 `IncidentRecorder` đang chạy theo `prior.event_id`** trên mỗi camera và `CameraAccessLogService` có debounce 30s theo `(cameraCode:userCode:DENIED)`, mọi nâng cấp từ `prior` (`UNKNOWN_PERSON` hoặc `TAILGATING` chưa đóng) lên sự cố cụ thể hơn `M` (`FACE_SPOOF`, `DISGUISED_PERSON`, `UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`) đều đi theo luồng **nâng cấp trực tiếp trên `prior`** (giống `UNKNOWN_PERSON -> UNAUTHORIZED_PERSON` hiện có), xử lý trước bước `if (isPublicArea ...)`:
          1. **Idempotent**: kiểm tra trước nếu đã có bản ghi mang `event_id = M.eventId` hoặc `upgrade_event_id = M.eventId` -> trả về luôn không xử lý lặp.
          2. Tìm `prior` theo `(supersedesSessionId, cameraCode)`. Nếu `prior` đã `RESOLVED_*` -> bỏ qua `supersedesSessionId` và ingest `M` như sự cố mới bình thường.
          3. Nếu `prior` là `NEW` và `M` định danh được `subjectUserCode` (`UNAUTHORIZED_PERSON` / `PERSON_INTRUSION`), đồng thời DB đang có **một sự cố mở khác (`#1`)** cho đúng `(camera, eventType, subjectUserCode)` trong `INCIDENT_DEDUP_WINDOW_MINUTES` -> dùng lại logic gộp thẻ của `applyUnauthorizedIdentity`: gộp vào `#1`, **đóng mềm `prior`** (`RESOLVED_DISMISSED`, `ai_superseded = true`, `merged_into_incident_id = #1.getId()`), huỷ offer chưa nhận, xoá `CameraAccessLog` tạm của `prior`, dừng recording của `prior`, đẩy WebSocket `RESOLVED_DISMISSED` (`mergedIntoIncidentId = #1`).
          4. Ngược lại (tất cả trường hợp nâng cấp 1-đối-1 trên `NEW` hoặc `CLAIMED`): **KHÔNG tạo dòng `security_incidents` mới, KHÔNG ngắt `IncidentRecorder` đang quay theo `prior.event_id`**:
             - Lưu `prior.upgradeEventId = M.eventId` (giữ nguyên `prior.eventId` gốc).
             - Nếu `M.roiSessionId` khác rỗng (vd: `FACE_SPOOF`, `DISGUISED_PERSON`), cập nhật `prior.aiSessionId = truncate(M.roiSessionId, 64)` để các `IDENTITY_UPDATE` sau vẫn tìm đúng `prior`.
             - Cập nhật `prior.eventType = normalizedEventType`, nâng `prior.severity` (nếu cao hơn), cập nhật `imageUrl`, ghi nối `resolutionNotes`, cập nhật `subjectUserCode`/`subjectFullName` (trừ `FACE_SPOOF`). Giữ nguyên `claimedBy` nếu `prior` đang `CLAIMED`.
             - Đối soát `CameraAccessLog` theo đúng bản chất 2 nhóm sự cố nâng cấp (tránh đếm trùng ở Dashboard/Báo cáo):
               - Nếu `M` là `UNAUTHORIZED_PERSON` hoặc `PERSON_INTRUSION` (AI đã gọi `/check-camera-entry` ghi 1 dòng log định danh trước khi bắn sự cố): gọi **`reconcileLateUnauthorizedAccessLog`** hiện có để xoá bản ghi log `UNKNOWN_PERSON`/`TAILGATING` tạm của `prior` khi đã có log vi phạm trong cửa sổ thời gian (hoặc cập nhật nếu chưa có).
               - Nếu `M` là `FACE_SPOOF` hoặc `DISGUISED_PERSON` (không đi qua `/check-camera-entry` cho danh tính mới): **cập nhật trực tiếp bản ghi `camera_access_logs` gắn với `prior.getId()` (`sourceReferenceId`) sang `AccessResult.FACE_SPOOF` hoặc `AccessResult.DISGUISED_PERSON`**, bỏ qua debounce 30s.
             - Đẩy WebSocket `/topic/incidents/updates` (`identityUpdate = true`, `eventType`, `severity`, `resolutionNotes`, `imageUrl`, `identityNotice`) để Guard đang mở màn hình (hoặc đang giữ `CLAIMED`) thấy thẻ đổi nhãn/mức độ ngay lập tức.

#### 2.4. Frontend (`frontend`) & Mobile (`mobile`)
- **Frontend**:
  - Xoá [SuspicionPanel.jsx](../../../frontend/src/components/suspicions/SuspicionPanel.jsx), [usePendingSuspicions.js](../../../frontend/src/hooks/usePendingSuspicions.js), nút điều hướng & route `/suspicions` trong [Sidebar.jsx](../../../frontend/src/components/layout/Sidebar.jsx) và [App.jsx](../../../frontend/src/App.jsx), cùng toàn bộ props/state `suspicions` trong [GuardSurveillancePage.jsx](../../../frontend/src/pages/guard/GuardSurveillancePage.jsx).
  - Thêm `TAILGATING` (`label: "Bám đuôi trái phép"`, màu `#f97316`, icon `Users` hoặc `ShieldAlert`, `weight: 2`) vào `EVENT_TYPE_META` của `GuardSurveillancePage.jsx`, `INCIDENT_TYPE_OPTIONS` của [IncidentHistoryPage.jsx](../../../frontend/src/pages/incidents/IncidentHistoryPage.jsx), modal bằng chứng & dashboard/report helpers.
  - [CameraDetectionTab.jsx](../../../frontend/src/components/camera/CameraDetectionTab.jsx) & [detectionStatus.js](../../../frontend/src/utils/detectionStatus.js): giữ công tắc `tailgatingAlertEnabled`, đổi nhãn hiển thị từ "Nghi ngờ người nấp sau người có quyền" thành **"Bám đuôi trái phép (TAILGATING)"**.
- **Mobile**:
  - [incident_model.dart](../../../mobile/lib/features/incident/models/incident_model.dart): bổ sung `case 'TAILGATING':` vào `eventTypeDisplay` (`'Bám đuôi trái phép'`) và `severityWeight` (`weight = 2` hoặc dùng `severity` từ Backend).

---

### Phần 3: Vẽ nhãn AI trên Video AI (`FrameVisualizer`) & Snapshot sự cố

#### 3.1. Truyền trạng thái Tailgating lên `TrackedPerson`
Trong [entity.py](../../../ai-service/src/core/entity.py), thêm vào `TrackedPerson`:
```python
tailgating_active: bool = False
tailgating_trigger: Optional[str] = None      # TRAILING | SWALLOWED | PEEL_OFF
tailgating_front_track_id: Optional[int] = None
```
Trong `TailgatingDetector` (`ai-service/src/core/tailgating_detector.py`), mỗi lần gọi `update(...)` xong, cung cấp thông tin các track đang nghi/vừa bắn cảnh báo `TAILGATING` (gồm cả `trigger` và `front_track_id`, giữ sáng tối thiểu `AI_TAILGATING_OSD_HOLD_SECONDS` = `5.0s` sau khi phát cảnh báo để người giám sát kịp nhìn thấy nhãn dù sự kiện `SWALLOWED` kéo dài ngắn). `VideoPipeline.process_frame` đồng bộ các thuộc tính này lên `active_persons` trước bước `_render_overlay(...)`.

#### 3.2. Render nhãn tiếng Anh ngắn gọn & đường nối trên Video AI ([visualizer.py](../../../ai-service/src/utils/visualizer.py))
Chuẩn hoá toàn bộ nhãn OSD trên `FrameVisualizer` sang **tiếng Anh ngắn gọn** theo yêu cầu:
- `UNKNOWN` -> `#<id> UNKNOWN` (thay `NGUOI LA`)
- `UNAUTHORIZED` -> `#<id> <name> UNAUTH` hoặc `#<id> UNAUTH` (thay `KHONG QUYEN`)
- `INTRUSION` -> `#<id> <name> INTRUSION` hoặc `#<id> INTRUSION` (thay `DOT NHAP`)
- `ANIMAL` -> `#<id> ANIMAL` (thay `ANIMAL_INTRUSION`)
- `DISGUISED` -> `#<id> DISGUISED` (thay `DISGUISED_PERSON`)
- `VERIFYING` -> `#<id> VERIFY` (thay `XAC THUC...`; khi `liveness_pending_since` đổi sang `#<id> CLOSER` thay `LAI GAN`)
- `AUTHORIZED` -> `#<id> <name>` hoặc `#<id> AUTH` (thay `HOP LE`)
- `SPOOF` -> `#<id> SPOOF`
- `TAILGATE` (khi `getattr(p, "tailgating_active", False)` là `True`):
  - Nếu trạng thái nền chưa nghiêm trọng hơn (`NEUTRAL`, `VERIFYING`, `UNKNOWN`): đổi `box_color` sang cam đậm `(0, 140, 255)` (BGR), viền `box_thickness + 1`, nhãn **`#<id> TAILGATE`**.
  - Nếu đã có trạng thái vi phạm khác (`UNAUTHORIZED`, `INTRUSION`, `SPOOF`): giữ màu đỏ gốc, nối thêm `[TAILGATE]` sau nhãn.
  - Nếu `p.tailgating_front_track_id` vẫn nằm trong `deduped_persons`: vẽ một **đường nối nét đứt mảnh màu cam** giữa tâm hộp người bám đuôi và tâm hộp người có quyền đi phía trước để quan sát trực quan ai đang trà trộn sau ai.
- `draw_motion_boxes`: nhãn mặc định **`SUSPICIOUS_OBJECT`** (thay `CHUYEN DONG LA`).
- `draw_fast_pass_markers`: nhãn mặc định **`LOST TRACK`** (thay `Mất dấu trước khi xác thực xong`).

#### 3.3. Snapshot bằng chứng sự cố `TAILGATING`
Trong [video_pipeline.py](../../../ai-service/src/pipeline/video_pipeline.py):
- Bỏ việc ghi đè `cv2.rectangle(snapshot, ...)` trần trụi trong `_build_tailgating_alert`.
- Thay bằng gắn `evidence_frame` + `evidence_bbox` (hoặc vẽ qua `FrameVisualizer.draw_all_rois` + `FrameVisualizer.draw_tracked_persons(..., only_in_roi=False)` trên `suspicion.snapshot` với `security_display_state="TAILGATING"`, `tailgating_active=True`, `tailgating_trigger=suspicion.trigger`) để ảnh bằng chứng gửi về Backend có đầy đủ vùng ROI + khung cam + nhãn `TAILGATE` giống các sự cố khác.

---

### Phần 4: Vá lỗi `FACE_SPOOF` (đứng xa báo `UNKNOWN_PERSON`, lại gần hiện `SPOOF` nhưng không bắn sự cố)

#### 4.1. Nguyên nhân gốc rễ đã xác nhận trong code
1. **Đứng xa**: mặt `< FACE_LIVENESS_MODEL_MIN_FACE_PX` (`64px`) -> `MiniFASNet` trả `REASON_FACE_TOO_SMALL` -> hết thời gian chờ `access_grace_period + FACE_LIVENESS_PENDING_MAX_SECONDS` (`6s`), `RoiPass` chốt **`C4` (`UNKNOWN_PERSON`)**, gán `roi_pass.alerted = True`, `person.unknown_verdict_session_id = pass_id`, và `track_last_unknown_alert_time[track_id] = current_time`.
2. **Tiến lại gần**: `ArcFace` khớp mặt trên ảnh in -> `MiniFASNet` kết luận `SPOOF`, đặt `ctx.liveness["flagged"] = True`, `_sync_liveness_to_tracks()` đặt `person.liveness_flagged = True` nên `FrameVisualizer` vẽ chữ đỏ `#id SPOOF` lên Video AI. Nhưng alert không thể phát ra vì 3 chốt chặn:
   - **Chốt chặn 1 (`_process_visible_roi_pass` tại [frame_analysis_engine.py:1070-1096](../../../ai-service/src/core/frame_analysis_engine.py#L1070-L1096))**: Thấy `roi_pass.conclusion == "C4"`, chỉ cho nâng cấp `C4 -> DISGUISED_PERSON` (và viết rõ `and not person.liveness_flagged`), rồi **`return True`** — bỏ qua hoàn toàn người đã bị gắn cờ `SPOOF`.
   - **Chốt chặn 2 (`_emit_identityless_alert` tại [frame_analysis_engine.py:825-832](../../../ai-service/src/core/frame_analysis_engine.py#L825-L832))**: Đã miễn `_apply_zone_unknown_cooldown_if_matched` khi `person.liveness_flagged`, nhưng **quên miễn `track_last_unknown_alert_time` (L825-827)**, khiến track bị chặn im lặng trong suốt `unknown_alert_cooldown` (`30s`).
   - **Chốt chặn 3 (nhánh fallback [frame_analysis_engine.py:2307](../../../ai-service/src/core/frame_analysis_engine.py#L2307))**: Điều kiện `if track_cooldown_ok or disguised_upgrade:` cũng không tính trường hợp nâng cấp sang `FACE_SPOOF`.
3. **Điểm yếu bổ sung (ảnh giả của người ngoài hệ thống / ảnh lóa ở cự ly gần)**: Trong [video_pipeline.py:2570](../../../ai-service/src/pipeline/video_pipeline.py#L2570), `_liveness_spoof_blocks_match` chỉ chạy **khi `if match:`** (khớp danh tính trong DB). Nếu ảnh in bị chói sáng làm `ArcFace` rớt xuống `NO_MATCH` ở cự ly gần, hoặc kẻ gian dùng ảnh người lạ, `MiniFASNet` sẽ không chạy.

#### 4.2. Giải pháp sửa đổi cụ thể
1. **Thêm cờ chống bắn lặp trên `TrackedPerson` ([entity.py](../../../ai-service/src/core/entity.py))**:
   - Thêm `alert_spoof_sent: bool = False`.
   - Helper `@staticmethod def _can_upgrade_to_spoof(person: TrackedPerson) -> bool` trả `bool(getattr(person, "liveness_flagged", False) and not getattr(person, "alert_spoof_sent", False))`.
2. **Mở đường nâng cấp `C4 -> FACE_SPOOF` trong `FrameAnalysisEngine`**:
   - Trong `_process_visible_roi_pass` (`frame_analysis_engine.py` L1078-1096):
     - Kiểm tra trước: nếu `roi_pass.conclusion == "C4"`, `roi_pass.alerted`, `not roi_pass.identity_updated`, `person.is_in_roi`, `not (face and face.matched_code)` và `_can_upgrade_to_spoof(person)` -> **cho phép nâng cấp sang `FACE_SPOOF`** (return `False` hoặc phát trực tiếp như luồng `DISGUISED_PERSON`).
   - Trong nhánh fallback (L2307): thêm `spoof_upgrade = self._can_upgrade_to_spoof(person)` -> `if track_cooldown_ok or disguised_upgrade or spoof_upgrade:`.
   - Trong `_emit_identityless_alert` (L825-832):
     - Định nghĩa `bypass_spoof_cooldown = self._can_upgrade_to_spoof(person)` (người đang có cờ `liveness_flagged` và chưa từng bắn `FACE_SPOOF` cho phiên hiện tại).
     - Miễn kiểm tra `track_last_unknown_alert_time` và `_apply_zone_unknown_cooldown_if_matched` khi `bypass_spoof_cooldown` là `True`.
     - Khi phát `FACE_SPOOF` (`is_spoof == True`): đặt **`person.alert_spoof_sent = True`**.
   - **Không tạo 2 thẻ trùng cho Guard (nâng cấp tại chỗ thống nhất cả `NEW` và `CLAIMED`)**: Nếu trước đó track đã chốt một `unknown_verdict_session_id` (tức đã có thẻ `UNKNOWN_PERSON` hoặc `TAILGATING` trên Backend), gắn **`supersedes_session_id = prior_session_id`** vào `SecurityAlertEvent` của `FACE_SPOOF` trước khi `_start_unknown_verdict` tạo `session_id` mới -> Backend nâng cấp trực tiếp thẻ đang mở thành `FACE_SPOOF` theo quy tắc ở Mục 2.3 (giữ nguyên clip quay và nhật ký truy cập `FACE_SPOOF`, không bị đẻ 2 thẻ trùng)!
3. **Chấm liveness cho khuôn mặt đủ lớn ngay cả khi `ArcFace` chưa khớp (`match is None`) ở `enforce` mode**:
   - Trong `VideoPipeline._apply_face_job` / `_precompute_liveness`: khi `face_liveness_mode == "enforce"` và `can_run_arcface` là `True` nhưng `match is None` (ảnh giả của người ngoài hệ thống hoặc ảnh bị lóa làm giảm điểm cosine), nếu khuôn mặt **đủ kích thước model** (`min(face_w, face_h) >= FACE_LIVENESS_MODEL_MIN_FACE_PX`), vẫn cho chạy `MiniFASNet` (cập nhật `ctx.liveness` theo cùng quy tắc đếm `FACE_LIVENESS_SPOOF_FRAMES` liên tiếp). Nếu kết luận `SPOOF`, track lập tức vào luồng `FACE_SPOOF` thay vì chỉ rơi về `UNKNOWN_PERSON`. *(Lưu ý giữ kiểm tra `in_roi` để không lãng phí CPU cho người chỉ đi ngang ngoài vùng giám sát.)*

---

## 4. Những điểm để mở cho bước Lập kế hoạch & Triển khai (Left to Builder)
- Tên file migration chính xác kiểm tra lại thứ tự Flyway mới nhất trong `backend/src/main/resources/db/migration/` (hiện tại `V192` là bản đã commit cuối cùng, `V193__tailgating_wake_triggers.sql` là bản nháp chưa commit cần thay thế).
- Kiểm tra toàn bộ integration/unit tests của `SecurityDashboardServiceTest`, `SecurityStatsQueryRepository`, `AccessResult` tests, `CameraDetectionSettingsServiceTest`, `RoleRestrictedEndpointsAuthorizationTest`, `WebSocketAuthChannelInterceptorTest` khi bổ sung `AccessResult.TAILGATING` và gỡ bỏ `Suspicion*`.
- Tinh chỉnh khoảng giữ sáng OSD (`AI_TAILGATING_OSD_HOLD_SECONDS` mặc định 5s) và màu nét vẽ đường nối sao cho dễ đọc ở độ phân giải 720p/1080p.
- Kiểm tra mọi vị trí Frontend gọi API/WebSocket cũ của `/suspicions` hoặc kiểm tra `status === "DELETED"` để dọn sạch, không để console error hoặc dead code.

---

## 5. Kế hoạch kiểm chứng (Verification Plan)
Sau khi người dùng duyệt thiết kế và hoàn tất triển khai ở pha tiếp theo:
1. **AI Service (`pytest`)**: Chạy `test_tailgating_detector.py`, `test_alert_gate.py`, `test_g1_roi_pass_conclusion.py` và bổ sung test cho: (a) `UNKNOWN_PERSON` đứng xa (`C4`) -> bước lại gần thành `FACE_SPOOF` bắn ngay không bị kẹt 30s cooldown kèm `supersedes_session_id`; (b) `TAILGATING` bắn thẳng alert `event_type="TAILGATING"`, gắn cờ `tailgating_active` cho `FrameVisualizer`, và phát `IDENTITY_UPDATE` `AUTHORIZED` khi lộ mặt là người hợp lệ.
2. **Backend (`.\mvnw.cmd test` với JDK 21)**: Kiểm tra `SecurityIncidentServiceTest` (bảo toàn dòng DB khi `IDENTITY_UPDATE`, `aiSuperseded=true`, `mergedIntoIncidentId`, `supersedesSessionId`, ingest `TAILGATING`, loại `aiSuperseded` khỏi search mặc định / Dashboard / Report), `SystemConfigServiceTest`, `RoleRestrictedEndpointsAuthorizationTest`, `WebSocketAuthChannelInterceptorTest`.
3. **Frontend (`npm run lint`, `npm run typecheck`, `npm test`, `npm run build`)**: Xác nhận không còn tham chiếu lỗi tới `SuspicionPanel`/`usePendingSuspicions`, `GuardSurveillancePage` gỡ thẻ `aiSuperseded` qua WebSocket, `IncidentHistoryPage` hiển thị `TAILGATING` và bộ lọc `includeSuperseded`.
4. **Kiểm tra thủ công E2E**:
   - Đưa ảnh giả từ xa (hiện `UNKNOWN_PERSON`) rồi bước lại gần camera -> hiện `SPOOF` và thẻ sự cố trên Guard tự chuyển thành `FACE_SPOOF`, không bị 2 thẻ trùng; bảng `security_incidents` vẫn lưu vết thẻ `UNKNOWN_PERSON` với `ai_superseded = true`.
   - Test bám đuôi 2 người (`TRAILING` / `SWALLOWED` / `PEEL_OFF`) -> màn hình AI hiện khung cam + badge `BAM DUOI` + đường nối; màn hình Guard nhận sự cố `TAILGATING` kèm ảnh bằng chứng có khung AI.
