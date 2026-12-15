# Kế hoạch triển khai: Bỏ module Nghi ngờ (`TAILGATING` -> Sự cố thực thụ), Nhãn Video AI tiếng Anh, Đóng mềm tối ưu (thẻ xám khi Authorized) & Vá lỗi `FACE_SPOOF`

**Đặc tả gốc:** [2026-12-15-tailgating-incident-soft-close-and-spoof-fix-design.md](file:///c:/Projects/AI-Based-Intelligent-Campus-Security-Surveillance-System/docs/superpowers/specs/2026-12-15-tailgating-incident-soft-close-and-spoof-fix-design.md)  
**Trạng thái:** Sẵn sàng triển khai theo từng giai đoạn, tuân thủ Verification Gate (`pytest`, `.\mvnw.cmd test` JDK 21, `npm run lint / typecheck / test / build`).

---

## Tổng quan kiến trúc luồng mới

```
[AI Edge]
  ├── Track mới / đang VERIFY -> phát hiện TAILGATING (TRAILING / SWALLOWED / PEEL_OFF)
  │     └── Bắn thẳng event_type="TAILGATING" + roi_session_id=event_id (qua AlertGate.tailgating)
  │         + Vẽ OSD cam `#id TAILGATE` + đường nối tới người đi trước + Snapshot có OSD
  │         + Khoá trùng C4/C5 chưa rõ danh tính (cả ban ngày & ban đêm) cho đến khi lộ mặt/vi phạm nặng hơn
  │         ├── Sau đó nhận ra AUTHORIZED -> gửi IDENTITY_UPDATE (AUTHORIZED, roi_session_id=event_id)
  │         │     └── Backend đóng mềm (RESOLVED_DISMISSED, ai_superseded=true), thẻ Guard chuyển XÁM đến khi F5
  │         └── Sau đó lộ UNAUTHORIZED / INTRUSION (khớp mặt) / FACE_SPOOF / DISGUISED
  │               └── Miễn cooldown 1 lần, gắn supersedes_session_id=tailgating.event_id
  │                   └── Backend nâng cấp TẠI CHỖ (giữ nguyên video recording & xử lý log sạch, không đẻ 2 thẻ)
  └── FACE_SPOOF: Đứng xa (mặt <64px -> UNKNOWN_PERSON C4) -> bước lại gần (>=64px -> SPOOF)
        ├── MiniFASNet chạy cả khi match=None (enforce mode, trong ROI) + sync liveness lên track
        ├── Mở chốt C4 + fallback trong FrameAnalysisEngine + miễn cooldown track cho _can_upgrade_to_spoof
        └── Gắn supersedes_session_id -> Backend nâng cấp thẻ UNKNOWN_PERSON tại chỗ sang FACE_SPOOF
```

---

## Giai đoạn 1: Database & Backend — Đóng mềm tối ưu, bỏ `Suspicion*`, hỗ trợ `TAILGATING` & `supersedesSessionId`

### Task 1.1: Migration `V194` & cập nhật Entity / Config / Enum
- **Tạo mới:** `backend/src/main/resources/db/migration/V194__tailgating_incident_and_drop_suspicions.sql` (nối tiếp `V193` đã commit):
  1. `ALTER TABLE security_incidents ADD COLUMN IF NOT EXISTS ai_superseded BOOLEAN NOT NULL DEFAULT FALSE`, `merged_into_incident_id UUID NULL REFERENCES security_incidents(id) ON DELETE SET NULL`, `upgrade_event_id VARCHAR(64) NULL`.
  2. Index `uq_security_incidents_upgrade_event_id` (unique partial index `WHERE upgrade_event_id IS NOT NULL`) và `idx_security_incidents_ai_superseded_detected (ai_superseded, detected_at DESC)`.
  3. Backfill dữ liệu lịch sử nếu có dòng `LOWER(COALESCE(resolution_notes, '')) LIKE 'đã gộp vào sự cố%'` đặt `ai_superseded = TRUE`.
  4. `DROP TABLE IF EXISTS surveillance_suspicions;`
  5. `DELETE FROM system_configurations WHERE config_key IN ('SUSPICION_TTL_MINUTES', 'SUSPICION_DEDUP_SECONDS');` (giữ nguyên `AI_TAILGATING_*` và `camera_detection_settings.tailgating_alert_enabled`). Cập nhật mô tả/tooltip của `AI_TAILGATING_*` sang "Sự cố bám đuôi (TAILGATING)".
  6. **KHÔNG** xoá `audit_event_types.SURVEILLANCE_SUSPICION` (bảo toàn FK `V55`).
  7. `INSERT INTO incident_severity_rules` cho `TAILGATING`: `('PUBLIC','ANY','MEDIUM')`, `('CONFIDENTIAL','ANY','HIGH')`, `('HIGHLY_CONFIDENTIAL','ANY','CRITICAL')` (`ON CONFLICT DO NOTHING`).
- **Sửa files:**
  - `backend/src/main/java/com/fa26se040/icss/entity/SecurityIncident.java`: thêm `aiSuperseded` (`boolean = false`), `mergedIntoIncidentId` (`UUID`), `upgradeEventId` (`String`).
  - `backend/src/main/java/com/fa26se040/icss/dto/incident/IncidentEventDto.java`: thêm `@JsonProperty("supersedes_session_id") private String supersedesSessionId;` và field metadata tuỳ chọn nếu cần (giữ backward-compatible).
  - `backend/src/main/java/com/fa26se040/icss/enums/AccessResult.java`: thêm `TAILGATING("Bám đuôi / đi kèm trái phép", "#f97316")` và đưa vào `AccessResult.CANONICAL`.
  - `backend/src/main/java/com/fa26se040/icss/enums/AuditTargetType.java`: thêm `@Deprecated` + comment giữ lại `SURVEILLANCE_SUSPICION` cho lịch sử audit (giống `DUTY_POST_TYPE`).
  - `backend/src/main/java/com/fa26se040/icss/enums/ConfigKey.java` & `backend/src/main/java/com/fa26se040/icss/service/SystemConfigService.java`: xoá `SUSPICION_TTL_MINUTES`, `SUSPICION_DEDUP_SECONDS` và validator liên quan; cập nhật test `SystemConfigServiceTest.java`.

### Task 1.2: Query tối ưu bằng `aiSuperseded = false` (Repository, Dashboard, Report)
- **Sửa `SecurityIncidentRepository.java` & `SecurityStatsQueryRepository.java`:**
  - Thay tất cả `(i.resolutionNotes IS NULL OR LOWER(i.resolutionNotes) NOT LIKE 'đã gộp vào sự cố%')` bằng `i.aiSuperseded = false`.
  - Thêm lookup helper phục vụ idempotent & `supersedesSessionId`: `findByUpgradeEventId(String upgradeEventId)` và tái dùng `findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc`.
- **Sửa `SecurityIncidentService.searchIncidents` & `SecurityIncidentController`:**
  - Thêm `@RequestParam(required = false, defaultValue = "false") Boolean includeSuperseded` (controller -> service); trong JPA `Specification`, khi `!Boolean.TRUE.equals(includeSuperseded)`, thêm `cb.isFalse(root.get("aiSuperseded"))`. Bỏ predicate `notLike(..., "đã gộp vào sự cố%")`.
- **Sửa `CameraAccessLogService.java` & `CameraAccessLogRepository.java`:**
  - Trong `classifyResult`: ngay sau nhánh `0. FACE_SPOOF`, thêm kiểm tra `reason.contains("bám đuôi") || reason.contains("tailgating")` -> `AccessResult.TAILGATING` (và thêm nhánh `DISGUISED_PERSON` nếu cần).
  - Trong `findUnknownLogsAt`: mở rộng lọc `'TAILGATING'` cùng `'UNKNOWN_PERSON'`, `'PERSON_INTRUSION'`.
  - Thêm hàm **`reconcileSupersededAccessLog(UUID incidentId, AccessResult targetResult, String details)`** cập nhật trực tiếp bản ghi `CameraAccessLog` (`findBySourceReferenceId(incidentId)`) sang `AccessResult.FACE_SPOOF` / `DISGUISED_PERSON` (không đi qua debounce 30s) và phát WebSocket `/topic/cameras/{code}/access-logs`.
- **Sửa `SecurityReportService.java` & `SecurityReportPdfService.java`:**
  - Theo đúng tiền lệ `FACE_SPOOF`: trong `SecurityReportService` cộng `tailgating = counts.getOrDefault(AccessResult.TAILGATING, 0L)` vào `dayTotal`; giữ nguyên chữ ký `DailyAccessTrendDto`. Kiểm tra nhãn hiển thị `TAILGATING` trong `SecurityReportService` & `SecurityReportPdfService`.

### Task 1.3: Chuyển `IDENTITY_UPDATE` từ xoá cứng sang Đóng mềm + Xử lý `TAILGATING` & `supersedesSessionId`
- **Sửa `SecurityIncidentService.java`:**
  1. `normalizeEventType`: thêm `case "TAILGATING", "TAILGATING_SUSPECTED" -> "TAILGATING";`.
  2. `applyAuthorizedIdentity` (khi `status == NEW`):
     - Bỏ lời gọi `deleteTemporaryIncidentWithDependencies`.
     - Đặt `status = RESOLVED_DISMISSED`, `outcome = DISMISSED`, `resolutionCategory = FALSE_ALARM`, `aiSuperseded = true`, `resolvedBy = null`, `resolvedAt = now`, `resolutionNotes = "Tự đóng: AI xác minh danh tính muộn, " + who + " có quyền ra vào."` rồi `saveAndFlush`.
     - Vẫn chạy `cancelPendingOffersForClosedIncident`, `reconcileLateAuthorizedAccessLog`, `triggerIncidentRecordingStop`.
     - Payload WebSocket: đặt `status = "RESOLVED_DISMISSED"`, `aiSuperseded = true`, `autoResolved = true`, giữ `resolutionNotes` (KHÔNG đặt `deleted = true` hay `status = "DELETED"`).
  3. `applyUnauthorizedIdentity` (khi `status == NEW` gộp vào `primary`):
     - Bỏ lời gọi `deleteTemporaryIncidentWithDependencies`.
     - Đặt `status = RESOLVED_DISMISSED`, `outcome = DISMISSED`, `resolutionCategory = FALSE_ALARM`, `aiSuperseded = true`, `mergedIntoIncidentId = primary.getId()`, `resolvedAt = now`, `resolutionNotes = "Đã gộp vào sự cố #" + primary.getId() + " (" + who + ")."` rồi `saveAndFlush`.
     - Vẫn chạy `cancelPendingOffersForClosedIncident`, `deleteAccessLogByIncidentId`, `triggerIncidentRecordingStop`.
     - Payload WebSocket: đặt `status = "RESOLVED_DISMISSED"`, `aiSuperseded = true`, `mergedIntoIncidentId = primary.getId()`, `autoResolved = true` (KHÔNG đặt `status = "DELETED"`).
  4. `ingestIncident`:
     - Idempotent check cho cả `eventId` và `upgradeEventId`.
     - Miễn lọc `isPublicArea` cho `normalizedEventType.equals("TAILGATING")` và cho mọi tin đến mang `supersedesSessionId` khớp sự cố đang mở.
     - Không gán `front_identity_code` vào `subjectUserCode` của `TAILGATING`.
     - Khi `supersedesSessionId != null`: tìm `prior` theo `(supersedesSessionId, camCode)` chưa đóng:
       - Nếu `prior.status == NEW` và `UNAUTHORIZED_PERSON`/`PERSON_INTRUSION` trùng một thẻ mở khác `#1` trong cửa sổ dedup -> gộp vào `#1` và đóng mềm `prior` (`mergedIntoIncidentId = #1.getId()`).
       - Ngược lại (`prior` là `NEW` hoặc `CLAIMED`): **nâng cấp trực tiếp tại chỗ trên `prior`** (`upgradeEventId = M.eventId`, giữ nguyên `prior.eventId` & giữ nguyên video recording, cập nhật `aiSessionId` nếu `M` mở session mới, nâng `eventType`/`severity`/`imageUrl`/`resolutionNotes`/`subject*` trừ `FACE_SPOOF`, giữ nguyên `claimedBy` nếu đang `CLAIMED`, đối soát log qua `reconcileLateUnauthorizedAccessLog` cho `UNAUTHORIZED_PERSON`/`PERSON_INTRUSION` hoặc `reconcileSupersededAccessLog` cho `FACE_SPOOF`/`DISGUISED_PERSON`), đẩy WebSocket `identityUpdate = true`.
     - Đồng bộ `CameraAccessLogService.recordAccessLog` cho `TAILGATING` với prefix `[TAILGATING]`.
     - Kiểm tra `IncidentEscalationJob.java` để đảm bảo `TAILGATING` được mô tả đúng nếu cần leo thang.

### Task 1.4: Xoá hoàn toàn module `Suspicion*` ở Backend
- **Xoá files:**
  - `SurveillanceSuspicion.java`, `SurveillanceSuspicionRepository.java`, `SuspicionService.java`, `SuspicionController.java`, `SuspicionExpiryScheduler.java`, `SuspicionEventDto.java`, `SuspicionResolveEventDto.java`, `SuspicionAuditSnapshot.java`.
  - `SuspicionServiceTest.java`, `SuspicionIntegrationTest.java`.
- **Sửa files:**
  - `SecurityAlertMqttRouter.java`: gỡ `SuspicionService`, chuyển mọi thông điệp thẳng sang `SecurityIncidentService.ingestIncident` (bỏ `routeSuspicion` & `TAILGATING_RESOLVED`).
  - `RoleRestrictedEndpoints.java` & `WebSocketAuthChannelInterceptor.java`: gỡ `/api/v1/suspicions/**` và `/topic/suspicions`.

---

## Giai đoạn 2: AI Service — `TAILGATING` Sự cố, Nhãn OSD Tiếng Anh & Vá lỗi `FACE_SPOOF`

### Task 2.1: Cập nhật `TrackedPerson`, `TailgatingDetector`, `AlertGate`
- **Sửa `ai-service/src/core/entity.py`:**
  - Thêm vào `TrackedPerson`: `alert_spoof_sent: bool = False`, `tailgating_active: bool = False`, `tailgating_trigger: Optional[str] = None`, `tailgating_front_track_id: Optional[int] = None`, `tailgating_alert_sent: bool = False`, `tailgating_session_id: Optional[str] = None`.
  - Thêm `supersedes_session_id: Optional[str] = None` vào `SecurityAlertEvent` (được serialize JSON gửi sang MQTT khi khác `None`). Cập nhật `ai-service/src/mqtt/client.py` (kiểm tra serialization của `SecurityAlertEvent`) nếu cần.
- **Sửa `ai-service/src/core/alert_gate.py`:** map `"TAILGATING"` (giữ tương thích `"TAILGATING_SUSPECTED"`) vào công tắc `self.tailgating`.
- **Sửa `ai-service/src/core/tailgating_detector.py`:**
  - Thêm cấu hình giữ nhãn OSD tối thiểu (`AI_TAILGATING_OSD_HOLD_SECONDS = 5.0`s trong `config.py`).
  - Cung cấp phương thức `active_osd_states(current_time)` trả về `{track_id: (trigger, front_track_id)}` cho các track đang bám đuôi hoặc còn trong cửa sổ giữ OSD 5s sau khi bắn cảnh báo.
  - Cung cấp phương thức `active_alert_sessions()` (gồm cả track con `PEEL_OFF` được nối từ credit `SWALLOWED` đã bắn cảnh báo) để `VideoPipeline` đồng bộ `tailgating_alert_sent` & `tailgating_session_id` lên `TrackedPerson` trước khi chạy `analysis_engine.process_frame`.
  - Bỏ qua không phát `TAILGATING` nếu `TailgatingDetector.update` thấy track đã chốt cảnh báo vi phạm trước (`alert_unknown_sent` hoặc trạng thái `UNKNOWN`/`UNAUTHORIZED`/`INTRUSION`/`SPOOF`).

### Task 2.2: Vá triệt để lỗi `FACE_SPOOF` & Nâng cấp trong `FrameAnalysisEngine`
- **Sửa `ai-service/src/core/frame_analysis_engine.py`:**
  1. Thêm helper `@staticmethod def _can_upgrade_to_spoof(person: TrackedPerson) -> bool` -> `bool(getattr(person, "liveness_flagged", False) and not getattr(person, "alert_spoof_sent", False))`.
  2. Trong `_process_visible_roi_pass` (L1070-1096): khi `roi_pass.conclusion == "C4"` (đứng xa báo `UNKNOWN_PERSON` trước đó) và `_can_upgrade_to_spoof(person)` là `True` (vào gần bị gắn cờ `SPOOF`) -> mở đường rơi xuống phát `FACE_SPOOF` ngay lập tức (không `return True` nuốt mất).
  3. Trong nhánh fallback (L2307): bổ sung `spoof_upgrade = self._can_upgrade_to_spoof(person)` vào điều kiện `if track_cooldown_ok or disguised_upgrade or spoof_upgrade:`.
  4. Trong `_emit_identityless_alert` (L825-909):
     - Tính `bypass_tailgating_cooldown = bool(getattr(person, "tailgating_alert_sent", False))` (dùng khi phát `FACE_SPOOF` / `DISGUISED_PERSON`) và `bypass_spoof_cooldown = self._can_upgrade_to_spoof(person)`.
     - Nếu `bypass_spoof_cooldown`: **miễn cả `track_last_unknown_alert_time` và `_apply_zone_unknown_cooldown_if_matched`**.
     - Khi phát `FACE_SPOOF`: đặt `person.alert_spoof_sent = True`; nếu trước đó `person` đang có `unknown_verdict_session_id` (tức đã có thẻ `UNKNOWN_PERSON`) hoặc `tailgating_session_id`, gắn **`supersedes_session_id`** lên `SecurityAlertEvent` mới.
  5. Chống trùng `TAILGATING` vs `C4`/`C5`:
     - Khi `getattr(person, "tailgating_alert_sent", False)` là `True`: chặn phát mới `C4` (`UNKNOWN_PERSON` ban ngày / `PERSON_INTRUSION` chưa khớp mặt ban đêm), chặn `C5` trong `_sweep_roi_passes`, và chặn ghi `ENTRY "UNKNOWN"` thừa.
     - Khi track có `tailgating_alert_sent == True` và nhận diện ra `UNAUTHORIZED_PERSON` / `PERSON_INTRUSION` (trong đường `RoiPass` hoặc fallback): miễn 1 lần `track_last_unauthorized_alert_time` & `user_last_unauthorized_alert_time` để sự cố định danh phát ra ngay và được `_reconcile_tailgating_resolutions` gắn `supersedes_session_id`.

### Task 2.3: Hợp nhất pipeline `VideoPipeline` + Nhãn Video AI tiếng Anh ngắn gọn (`FrameVisualizer`)
- **Sửa `ai-service/src/pipeline/video_pipeline.py`:**
  1. Bỏ `"UNKNOWN_PERSON"` khỏi `_SUPERSEDING_INCIDENT_TYPES` (giữ `UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`, `FACE_SPOOF`, `DISGUISED_PERSON`).
  2. Trong `_apply_face_job` / `_precompute_liveness`: khi `face_liveness_mode == "enforce"` và `can_run_arcface` là `True` mà `match is None` (ảnh giả loá hoặc ảnh người ngoài DB), nếu `in_roi` và `min(face_w, face_h) >= FACE_LIVENESS_MODEL_MIN_FACE_PX`, vẫn gọi `MiniFASNet` kiểm tra liveness và cập nhật `ctx.liveness` -> tạo đường phát `FACE_SPOOF` cả cho ảnh người lạ.
  3. Trước `analysis_engine.process_frame`: đồng bộ trạng thái `active_alert_sessions()` từ `TailgatingDetector` lên `analysis_engine.active_tracks`.
  4. `_detect_tailgating` phát `event_type="TAILGATING"`, `roi_session_id=suspicion.event_id`, gộp chung vào danh sách `alerts` (xử lý cả nhánh motion-gated lẫn nhánh chính) -> đi qua `_gate_alerts`, `_update_incident_recording`, và render snapshot có nhãn OSD đầy đủ (thay `cv2.rectangle` thô).
  5. Bỏ `TAILGATING_RESOLVED` / `_dispatch_tailgating_resolutions`: trong `_reconcile_tailgating_resolutions`, `REASON_AUTHORIZED_LATE` phát `IDENTITY_UPDATE` (`AUTHORIZED`, `roi_session_id=res.target_event_id`), còn `REASON_SUPERSEDED` gắn `supersedes_session_id=res.target_event_id` lên alert nghiêm trọng hơn vừa phát trong frame đó.
- **Sửa `ai-service/src/utils/visualizer.py`:**
  - Cập nhật `FrameVisualizer.draw_tracked_persons`:
    - Nhãn tiếng Anh ngắn gọn: `UNKNOWN`, `UNAUTH`, `INTRUSION`, `ANIMAL`, `DISGUISED`, `VERIFY`, `CLOSER`, `AUTH`, `SPOOF`.
    - Hỗ trợ `p.tailgating_active`: khung cam `(0, 140, 255)` + badge **`#id TAILGATE`** (hoặc nối `[TAILGATE]` khi đi kèm nhãn đỏ khác) + đường nối nét đứt mảnh màu cam từ tâm người bám đuôi tới tâm `p.tailgating_front_track_id` nếu còn trong khung hình.
    - Cập nhật `_paint_layer_priority` cho trạng thái tailgating (`priority = 3`) để không bị hộp xanh/xám đè khuất.
  - Cập nhật `draw_motion_boxes`: default `label="SUSPICIOUS_OBJECT"`; `draw_fast_pass_markers`: default `label="LOST TRACK"`.

---

## Giai đoạn 3: Frontend & Mobile — Bỏ Nghi ngờ, Giữ thẻ xám khi Authorized, Hiển thị `TAILGATING`

### Task 3.1: Dọn bỏ Nghi ngờ & cập nhật Guard Live Card (Thẻ xám cho `AUTHORIZED`)
- **Xoá files:**
  - `frontend/src/components/suspicions/SuspicionPanel.jsx`
  - `frontend/src/hooks/usePendingSuspicions.js`
- **Sửa `frontend/src/pages/guard/GuardSurveillancePage.jsx`:**
  - Gỡ import, hook `usePendingSuspicions` và component `<SuspicionPanel />`.
  - Trong `EVENT_TYPE_META`: thêm `TAILGATING` (`weight: 2`, `label: "Bám đuôi trái phép"`, `badgeClass: "severity-high"`, `color: "#f97316"`, `icon: ShieldAlert`).
  - Trong handler `/topic/incidents/updates` (L1220-1297):
    - **Chỉ lọc xoá thẻ khỏi `activeAlerts` (và modal)** khi `update.mergedIntoIncidentId || update.deleted || update.status === "DELETED"`.
    - Khi nhận `AUTHORIZED` (`status: "RESOLVED_DISMISSED"`, `aiSuperseded: true`, KHÔNG có `mergedIntoIncidentId`): **giữ thẻ lại trên `activeAlerts` (tự chuyển thành thẻ xám `.soc-incident-card.resolved`)**, cập nhật `status`, `resolutionNotes`, `outcome`, `autoResolved` và hiển thị toast thông báo ngắn từ `update.identityNotice` (khi F5 trang, thẻ biến mất tự nhiên vì `getActiveIncidents()` chỉ nạp `NEW`/`CLAIMED`).
- **Sửa `frontend/src/components/layout/Sidebar.jsx` & `frontend/src/App.jsx`:** gỡ mục điều hướng & route `/suspicions` (nếu có).
- **Sửa `frontend/src/utils/auditLabels.js`:** giữ nhãn lịch sử `SURVEILLANCE_SUSPICION: "Nghi ngờ người ẩn nấp sau người khác (lịch sử)"` để không vỡ trang Audit Log cũ.

### Task 3.2: Bổ sung `TAILGATING` & Bộ lọc `includeSuperseded` toàn Frontend + Mobile
- **Sửa `frontend/src/api/incidentApi.js` & `frontend/src/pages/incidents/IncidentHistoryPage.jsx`:**
  - Thêm `TAILGATING` vào `INCIDENT_TYPE_OPTIONS`; thêm checkbox `"Hiện sự cố AI đã tự đóng/gộp"` truyền `includeSuperseded` vào API search; xử lý WebSocket cập nhật trạng thái `RESOLVED_DISMISSED` gọn gàng.
- **Sửa `frontend/src/components/camera/CameraDetectionTab.jsx`, `frontend/src/utils/detectionStatus.js`, `frontend/src/utils/__tests__/detectionStatus.test.js`:**
  - Giữ công tắc `tailgatingAlertEnabled`, đổi nhãn hiển thị sang **"Bám đuôi trái phép (TAILGATING)"**.
- **Sửa nhãn/màu `TAILGATING` đồng bộ tại:** `frontend/src/pages/DashboardPage.jsx`, `frontend/src/pages/system/IncidentPolicyPage.jsx`, `frontend/src/utils/accessHistoryHelpers.js`, `frontend/src/utils/dashboardHelpers.js` (+ `__tests__/dashboardHelpers.test.js`).
- **Sửa `mobile/lib/features/incident/models/incident_model.dart`:** thêm `case 'TAILGATING':` vào `eventTypeDisplay` (`'Bám đuôi trái phép'`) và `severityWeight`.

---

## Giai đoạn 4: Kiểm thử & Verification Gate

1. **AI Service (`pytest`):**
   - Chạy bộ test hiện có: `pytest tests/test_tailgating_detector.py tests/test_alert_gate.py tests/test_g1_roi_pass_conclusion.py tests/test_phase1_logic_fixes.py`
   - Viết & chạy unit tests mới cho:
     - Đứng xa `UNKNOWN_PERSON` (`C4`) -> bước gần thành `FACE_SPOOF` phát ngay không bị kẹt 30s cooldown, mang `supersedes_session_id` + chạy MiniFASNet cả khi `match=None`.
     - `TAILGATING` bắn `event_type="TAILGATING"`, chặn `C4`/`C5` chưa rõ danh tính (cả ban ngày lẫn ban đêm), `IDENTITY_UPDATE` `AUTHORIZED`, nâng cấp `UNAUTHORIZED_PERSON`/`FACE_SPOOF` mang `supersedes_session_id` (gồm track `PEEL_OFF`), và kiểm tra nhãn OSD tiếng Anh (`UNKNOWN`, `UNAUTH`, `ANIMAL`, `DISGUISED`, `VERIFY`, `SUSPICIOUS_OBJECT`, `TAILGATE`) không lỗi ký tự.
2. **Backend (`$env:JAVA_HOME = <JDK 21>; .\mvnw.cmd test`):**
   - Cập nhật/bổ sung test trong `SecurityIncidentServiceTest` (đóng mềm thay vì xoá cứng khi `IDENTITY_UPDATE`, thẻ tạm lưu `ai_superseded=true` + `merged_into_incident_id`, nâng cấp tại chỗ `supersedesSessionId` cho cả `NEW` và `CLAIMED` giữ nguyên `event_id` + đối soát đúng `CameraAccessLog`, miễn `isPublicArea` cho `TAILGATING` & `supersedesSessionId`), `SystemConfigServiceTest`, `CameraAccessLogServiceTest`, `RoleRestrictedEndpointsAuthorizationTest`, `WebSocketAuthChannelInterceptorTest`, `SecurityDashboardIntegrationTest` / unit tests.
3. **Frontend (`npm run lint`, `npm run typecheck`, `npm test`, `npm run build`):**
   - Xác minh không còn lỗi import/type sau khi xoá `SuspicionPanel`/`usePendingSuspicions`, kiểm tra `GuardSurveillancePage` giữ thẻ xám `.resolved` cho `AUTHORIZED` (`!mergedIntoIncidentId`) và chỉ xoá thẻ khi có `mergedIntoIncidentId`.
4. **Cập nhật `.agents/change/[date].text` & đối chiếu `git diff` theo Verification Gate trước khi bàn giao.**
