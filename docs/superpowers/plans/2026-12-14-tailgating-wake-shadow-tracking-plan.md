# Kế Hoạch Triển Khai: Co-Moving Wake & Shadow Tracking (`TAILGATING_SUSPECTED` & `TAILGATING_RESOLVED`)

**Đặc tả gốc:** [2026-12-14-tailgating-wake-shadow-tracking-design.md](file:///c:/Projects/AI-Based-Intelligent-Campus-Security-Surveillance-System/docs/superpowers/specs/2026-12-14-tailgating-wake-shadow-tracking-design.md)  
**Mục tiêu:** Thay thế thuật toán `OCCLUSION` tĩnh + `SUDDEN_APPEARANCE` bằng mô hình theo dõi vùng bóng quỹ đạo (`TRAILING`, `SWALLOWED`, `PEEL_OFF`), đồng bộ cụm dẫn đường có quyền, bổ sung cửa sổ gom đoàn `5.0s`, và thêm luồng `TAILGATING_RESOLVED` tự xoá cứng thẻ `PENDING` khi đối tượng xác minh mặt muộn là `AUTHORIZED` hoặc đã phát Sự cố đỏ.

---

## Tổng quan Các Gói Công Việc (Milestones)

| Gói | Thành phần | Tệp chạm tới | Kiểm chứng |
| :--- | :--- | :--- | :--- |
| **M1** | `ai-service` Core Detector & Config | `config.py`, `runtime_config.py`, `entity.py`, `alert_gate.py`, `tailgating_detector.py` | `pytest tests/test_tailgating_detector.py` |
| **M2** | `ai-service` Engine + Pipeline Reconciliation | `frame_analysis_engine.py`, `video_pipeline.py`, `test_g4_model_upload_edge.py`, `test_tailgating_detector.py` | `pytest` (toàn bộ suite liên quan) |
| **M3** | `backend` Migration, MQTT Router & SuspicionService | `V193__tailgating_wake_triggers.sql`, `SuspicionTrigger.java`, `SurveillanceSuspicion.java`, `SuspicionResolveEventDto.java`, `SurveillanceSuspicionRepository.java`, `SuspicionService.java`, `SecurityAlertMqttRouter.java`, `SuspicionIntegrationTest.java` | `.\mvnw.cmd test -Dtest=SuspicionIntegrationTest,...` |
| **M4** | `frontend` Nhãn & Real-time Delete Sync | `suspicionHelpers.js`, `usePendingSuspicions.js`, `suspicionHelpers.test.js` | `npm run test`, `npm run lint`, `npm run build` |
| **M5** | Nhật ký thay đổi & Verification Gate tổng | `.agents/change/2026-12-14.text`, chạy lại toàn bộ kiểm tra cuối | Full Gate PASS |

---

## Chi tiết Từng Bước Triển Khai

### M1. `ai-service` — Cấu hình, Entity & Thuật toán `TailgatingDetector`

1. **Cập nhật `ai-service/src/config.py`**:
   - Hạ `AI_TAILGATING_OCCLUSION_RATIO` mặc định từ `0.5` xuống `0.25`.
   - Thêm các tham số kỹ thuật nội bộ (có thể override qua `.env`, mặc định trong code):
     - `AI_TAILGATING_MOTION_WINDOW_SECONDS: float = 1.2`
     - `AI_TAILGATING_MIN_MOVE_RATIO: float = 0.20`
     - `AI_TAILGATING_MIN_COSINE: float = 0.60`
     - `AI_TAILGATING_TRAILING_RADIUS_RATIO: float = 0.95`
     - `AI_TAILGATING_TRAILING_BEHIND_RATIO: float = 0.15`
     - `AI_TAILGATING_CLUSTER_LINK_RADIUS_RATIO: float = 0.90`
     - `AI_TAILGATING_PEEL_OFF_RADIUS_RATIO: float = 0.65`
     - `AI_TAILGATING_LEAD_EXIT_GRACE_SECONDS: float = 1.5`
     - `AI_TAILGATING_SWALLOW_WINDOW_SECONDS: float = 1.5`
     - `AI_TAILGATING_SWALLOW_CREDIT_SECONDS: float = 5.0`
     - `AI_TAILGATING_GROUP_BURST_SECONDS: float = 5.0`
   - Loại bỏ các tham số chỉ phục vụ `SUDDEN_APPEARANCE` (`AI_TAILGATING_EDGE_MARGIN_RATIO`, `AI_TAILGATING_BUFFER_MAX_IMAGES`, `AI_TAILGATING_BUFFER_TTL_SECONDS`) hoặc giữ alias tương thích nếu có test/module khác đọc (kiểm tra bằng `git grep` trước khi xoá; hiện chỉ có `tailgating_detector.py`, `runtime_config.py`, `test_tailgating_detector.py`).
   - Đặt `AI_TAILGATING_BUFFER_MAX_IMAGES = 8` dùng làm trần bộ đệm `best_frame_crop` của `_TrackMotionState`.

2. **Cập nhật `ai-service/src/pipeline/runtime_config.py`**:
   - Gỡ `tailgating_edge_margin_ratio` khỏi `RUNTIME_CONFIG_MAP` (do đã bỏ `SUDDEN_APPEARANCE`), giữ `tailgating_cooldown_seconds` và các khoá tailgating đang có test tham chiếu (`tailgating_occlusion_ratio`, `tailgating_min_frames`, `tailgating_gap_tolerance_seconds`, v.v.).

3. **Cập nhật `ai-service/src/core/entity.py` & `ai-service/src/core/alert_gate.py`**:
   - Trong `SecurityAlertEvent`:
     - Cập nhật comment `event_type` hỗ trợ thêm `TAILGATING_RESOLVED`.
     - Thêm `target_event_id: Optional[str] = None` và `resolution_reason: Optional[str] = None`.
     - Đưa `"target_event_id"` và `"resolution_reason"` vào vòng lặp `to_dict()`.
   - Trong `alert_gate.py`:
     - Bổ sung hằng số `TAILGATING_RESOLVED = "TAILGATING_RESOLVED"`.
     - Đảm bảo `AlertGate.resolve()` cho phép `TAILGATING_RESOLVED` đi qua trực tiếp (giống `IDENTITY_UPDATE`, `AUTHORIZED_PERSON`), không bị chặn ngay cả khi công tắc `tailgating` vừa được tắt giữa chừng sau khi thẻ `PENDING` đã sinh.

4. **Viết lại `ai-service/src/core/tailgating_detector.py`**:
   - Định nghĩa constants: `TRIGGER_TRAILING = "TRAILING"`, `TRIGGER_SWALLOWED = "SWALLOWED"`, `TRIGGER_PEEL_OFF = "PEEL_OFF"`.
   - Cập nhật `TailgatingSuspicion`: thêm `event_id: str` (tự sinh UUID4 để dùng ngay làm khoá đối soát `TAILGATING_RESOLVED`), giữ `trigger`, `track_ids`, `suspect_track_id`, `suspect_bbox`, `started_at`, `duration_seconds`, `snapshot`, `crop`, `front_identity_code`, `occlusion_ratio`, `appear_point`.
   - Thêm dataclass `TailgatingResolution`: `target_event_id`, `reason` (`AUTHORIZED_LATE` | `SUPERSEDED_BY_INCIDENT`), `track_id`, `user_code`, `resolved_at`.
   - **Bước 1 — Lọc đầu vào & Cập nhật `_TrackMotionState`**:
     - Chỉ xử lý `tid, bbox` có `getattr(bbox, "object_type", "person") == "person"` và nếu `tid in persons` thì `getattr(persons[tid], "object_type", "person") == "person"`.
     - Lưu chuỗi mẫu chuyển động `(timestamp, bottom_center, bbox, in_roi)` trong cửa sổ trượt `AI_TAILGATING_MOTION_WINDOW_SECONDS`.
     - Giữ buffer ngắn tối đa 2 frame (`<= 0.6s`, tối đa 6 mục) cho detection `tid < 0` để nối `first_bbox` lúc mới `PEEL_OFF`.
     - Cung cấp helper `remap_track_id(old_tid: int, new_tid: int)` để `FrameAnalysisEngine` / `VideoPipeline` chuyển tiếp toàn bộ state chuyển động, `_PendingSuspicionLink`, `_SwallowCredit` và trạng thái đã báo khi ByteTrack đổi ID.
   - **Bước 2 — Tính vận tốc & Cụm dẫn đường có quyền (`_build_lead_cluster`)**:
     - `Seeds`: track có `has_own_face(person)` (`matched_code` & `not is_inherited_identity`) & `security_display_state == "AUTHORIZED"` & `is_moving(tid)` & (`in_roi` hoặc vừa rời ROI `<= 1.5s`).
     - Bắc cầu BFS từ `Seeds` sang track `M` đang di chuyển cùng hướng ($\cos \ge 0.60$) và sát cạnh (`occlusion >= 0.25` hoặc khoảng chân `<= 0.90 * avg_h`), gán `seed_identity_code` và vector $\hat{v}$.
   - **Bước 3 — Kiểm tra 3 mẫu phát hiện**:
     - `TRAILING`: thoả nhánh góc cao (bám đuôi trong vùng nón ngược hướng di chuyển, cùng hướng $\cos \ge 0.60$, khoảng chân $\le 0.95 \cdot \overline{H}$, chiếu ngược $\ge 0.15 \cdot \overline{H}$) **hoặc** nhánh góc thấp (`front.y2 > back.y2`, `is_front_back_pair`, `occlusion_ratio >= 0.25`, không ngược chiều $\cos \ge 0.45$), duy trì đủ `min_frames` & `min_duration` (cho phép hở `gap_tolerance`).
     - `SWALLOWED`: ứng viên đã đi sát sau thành viên cụm `L` $\ge 2$ frame (đã lưu `best_frame_crop` rõ nhất của `B`), nay mất dấu `> gap_tolerance` và `<= 1.5s` trong khi `L` vẫn hiện diện, đang đi trong ROI, và vị trí cuối của `B` nằm trong vùng bóng của `L` (không sát mép khung/mép ROI) $\rightarrow$ phát `SWALLOWED` bằng `best_frame_crop` và cấp `_SwallowCredit` (`5.0s`) lên `L`.
     - `PEEL_OFF`: bỏ qua 3 frame đầu sau khởi tạo/reset (`_frame_index >= 3`). Track mới sinh trong ROI (loại `double_box_glitch` và `reappear` độc lập) tách trực tiếp từ `L` đang đi trong cụm (`intersection_ratio >= 0.25` hoặc khoảng chân `<= 0.65 * avg_h`). Nếu `L` có `_SwallowCredit` còn hạn thì tiêu thụ credit nối `event_id` cũ sang `tid` mới (không phát trùng); ngược lại đếm đủ `min_frames` & `min_duration` khi vẫn `not has_own_face(B)` $\rightarrow$ phát `PEEL_OFF`.
   - **Bước 4 — Cửa sổ gom đoàn & Cooldown**:
     - Cửa sổ gom đoàn `5.0s` kể từ `burst_started_at`: mọi track mới phát trong `5.0s` được phép gửi để Backend `merge()` vào cùng 1 thẻ `PENDING`; sau `5.0s` khoá tới `burst_started_at + AI_TAILGATING_COOLDOWN_SECONDS`.
     - Mỗi khi phát `TailgatingSuspicion`, ghi `_PendingSuspicionLink(event_id, track_id, camera_burst_id, created_at)`.
   - **Bước 5 — Đối soát thu hồi (`reconcile_resolutions`)**:
     - Nhận `persons` và `superseded_track_ids: Set[int]` (những `track_id` vừa có Sự cố đỏ hợp lệ được phát đi qua `_gate_alerts` ở frame hiện tại).
     - Với mỗi link đang mở:
       - Nếu `tid in superseded_track_ids` $\rightarrow$ phát `TailgatingResolution(reason="SUPERSEDED_BY_INCIDENT")`, xoá link.
       - Ngược lại nếu `person = persons.get(tid)` thoả `has_own_face(person)` và (`security_display_state == "AUTHORIZED"` hoặc `(face_info.access_checked and face_info.is_authorized)`) $\rightarrow$ phát `TailgatingResolution(reason="AUTHORIZED_LATE")`, xoá link.
     - Nếu toàn bộ link thuộc `burst_started_at` hiện tại đã bị thu hồi $\rightarrow$ reset cooldown của đợt đó để camera không bị mù `30s`.

---

### M2. `ai-service` — Tích hợp `FrameAnalysisEngine` & `VideoPipeline`

1. **Cập nhật `ai-service/src/core/frame_analysis_engine.py`**:
   - Ghi nhận các cặp thay thế/gộp track `(old_tid, new_tid)` phát sinh trong frame (cả ở nhánh `find_matching_parent_track` lúc track mới sinh lẫn nhánh `_transfer_roi_pass` trong `_sweep_roi_passes`) vào một danh sách `self.last_merged_tracks: List[Tuple[int, int]]` (reset đầu mỗi `process_frame`).
2. **Cập nhật `ai-service/src/pipeline/video_pipeline.py`**:
   - Sau `self.analysis_engine.process_frame(...)`: chuyển tiếp `last_merged_tracks` sang `self.tailgating_detector.remap_track_id(old_tid, new_tid)`.
   - Trong `_build_tailgating_alert`: gán `event_id=suspicion.event_id` từ `TailgatingSuspicion` (thay vì sinh random tách rời), cập nhật `reason` tiếng Việt theo `TRAILING` / `SWALLOWED` / `PEEL_OFF`.
   - Sau bước `alerts = self._gate_alerts(alerts, current_time)` và `suspicion_alerts = self._gate_alerts(suspicion_alerts, current_time)`:
     - Thu thập `superseded_tids = {a.track_id for a in alerts if a.track_id >= 0 and a.event_type in ("UNKNOWN_PERSON", "UNAUTHORIZED_PERSON", "PERSON_INTRUSION", "FACE_SPOOF", "DISGUISED_PERSON")}`.
     - Gọi `resolutions = self.tailgating_detector.reconcile_resolutions(self.analysis_engine.active_tracks, superseded_tids, current_time)`.
     - Phát mỗi resolution thành `SecurityAlertEvent(event_type="TAILGATING_RESOLVED", target_event_id=..., resolution_reason=..., user_code=..., track_id=...)` thông qua `_dispatch_tailgating_resolutions(resolutions)` — gửi thẳng qua `io_executor` $\rightarrow$ `mqtt_client.send_alert` (tuyệt đối không upload ảnh lên MinIO).
   - Cập nhật `_cleanup_track_state` / `_reset_state_on_daytime_sleep` đảm bảo đồng bộ sạch khi reset pipeline.
3. **Cập nhật tests `ai-service/tests/test_tailgating_detector.py` & kiểm tra `test_g4_model_upload_edge.py`**:
   - Viết bộ unit test đầy đủ cho Phương án 2:
     - `TRAILING` góc camera cao (bám vùng bóng cùng chiều không cần đè box 50%) & góc thấp (đè box động $\ge 25\%$).
     - Chống báo giả: đứng yên nói chuyện, đi ngược chiều cắt ngang, box kép detector (`is_double_box_glitch`), track `object_type == "animal"`.
     - Trà trộn sau nhóm (`Transitive Group Bridging`: `A_auth -> B_verifying -> C_unknown`).
     - `SWALLOWED` (nấp kín biến mất sau lưng người dẫn đường đang đi $\rightarrow$ chụp lại ảnh tốt nhất trước khi nấp) + `_SwallowCredit` nối sang `PEEL_OFF` không bắn kép.
     - `PEEL_OFF` tách từ sau lưng 1 người hoặc nhóm người đang đi (và không báo khi tự bước vào từ ngoài hay frame khởi động).
     - `Burst 5s` + `Cooldown 30s` + tự mở khoá cooldown khi thu hồi hết.
     - `TAILGATING_RESOLVED` cho `AUTHORIZED_LATE` và `SUPERSEDED_BY_INCIDENT` (kể cả khi công tắc người lạ tắt -> không supersede), và qua `remap_track_id`.

---

### M3. `backend` — Migration DB, MQTT Router, Service & Integration Tests

1. **Migration Flyway `backend/src/main/resources/db/migration/V193__tailgating_wake_triggers.sql`**:
   - Mở rộng `chk_surveillance_suspicions_trigger` để nhận `('TRAILING', 'SWALLOWED', 'PEEL_OFF', 'OCCLUSION', 'SUDDEN_APPEARANCE')`.
2. **Enum & Entity**:
   - `SuspicionTrigger.java`: thêm `TRAILING`, `SWALLOWED`, `PEEL_OFF`; giữ `OCCLUSION`, `SUDDEN_APPEARANCE` với `@Deprecated` phục vụ bản ghi lịch sử.
   - `SurveillanceSuspicion.java`: bỏ `updatable = false` ở cột `trigger` để hỗ trợ promote `trigger` khi phần tử đầu trong thẻ gộp bị gỡ.
3. **DTO mới `backend/src/main/java/com/fa26se040/icss/dto/suspicion/SuspicionResolveEventDto.java`**:
   - Ánh xạ `event_id`, `camera_code`, `event_type` (`TAILGATING_RESOLVED`), `target_event_id`, `resolution_reason`, `user_code`, `detected_at`.
4. **Repository `SurveillanceSuspicionRepository.java`**:
   - Thêm `findByEventOrMergedEventForUpdate(@Param("eventId") String eventId, @Param("probe") String probe)` dùng native query `SELECT * FROM surveillance_suspicions WHERE event_id = :eventId OR evidence @> CAST(:probe AS jsonb) FOR UPDATE` (hoặc JPQL/native tương đương đang dùng ở `existsEvent`) để khoá dòng an toàn khi xử lý đồng thời với `escalate`/`dismiss`/`autoEscalate`.
5. **Service `SuspicionService.java`**:
   - Trong `ingest()`: khi `merge()` thành công, gọi thêm `pushAfterCommit(toResponse(target))` để UI cập nhật kịp thời khi có nhiều người trong cùng thẻ gộp.
   - Bổ sung `resolveByAi(SuspicionResolveEventDto event)`:
     - Validate `target_event_id` không rỗng, dài `<= 64` ký tự (nếu sai ném `IllegalArgumentException` cho router ghi dead-letter).
     - Tra `findByEventOrMergedEventForUpdate`; nếu không có hoặc `status != SuspicionStatus.PENDING` $\rightarrow$ return `false` (idempotent).
     - Lọc bỏ event có `event_id == target_event_id` khỏi `evidence.events`:
       - **Rỗng**: `suspicionRepository.delete(suspicion); suspicionRepository.flush();` và gửi map xoá `{ id, cameraId, cameraCode, status: "DELETED", deleted: true, resolutionReason }` qua `/topic/suspicions` trong `afterCommit`.
       - **Còn event khác**: cập nhật `evidence`, promote `trigger`/`snapshotPath`/`cropPath` nếu event đầu bị gỡ, `saveAndFlush`, và `pushAfterCommit(toResponse(suspicion))`.
6. **Router `SecurityAlertMqttRouter.java`**:
   - Nhận thêm `"TAILGATING_RESOLVED"` $\rightarrow$ gọi `suspicionService.resolveByAi(...)` với cùng cơ chế xử lý transient failure & dead-letter như `TAILGATING_SUSPECTED`.
7. **Tests `SuspicionIntegrationTest.java`**:
   - Thêm các test case:
     - `V193` migration chấp nhận `TRAILING`, `SWALLOWED`, `PEEL_OFF`.
     - `TAILGATING_RESOLVED` xoá cứng thẻ `PENDING` đơn lẻ & đẩy WebSocket `status = DELETED`.
     - `TAILGATING_RESOLVED` với thẻ gộp 2 sự kiện: gỡ đúng sự kiện mục tiêu và giữ thẻ `PENDING` (cập nhật `trigger`/`snapshot` nếu gỡ phần tử đầu), tới khi gỡ nốt sự kiện cuối mới xoá hẳn thẻ.
     - Idempotent khi thẻ đã `ESCALATED` / `DISMISSED` hoặc `target_event_id` không tồn tại.
     - `target_event_id` rỗng / sai định dạng đi vào `incident_dead_letters`.

---

### M4. `frontend` — Nhãn Trigger, Real-time Delete Sync & Tests

1. **Cập nhật `frontend/src/utils/suspicionHelpers.js`**:
   - Mở rộng `SUSPICION_TRIGGER_LABELS`:
     - `TRAILING`: `"Đi bám sát sau người có quyền"`
     - `SWALLOWED`: `"Nấp kín sau lưng người có quyền"`
     - `PEEL_OFF`: `"Tách ra từ sau người có quyền"`
     - Giữ `OCCLUSION`, `SUDDEN_APPEARANCE` cho dữ liệu lịch sử cũ.
2. **Cập nhật `frontend/src/hooks/usePendingSuspicions.js`**:
   - Nếu `updated?.deleted === true || updated?.status === "DELETED"`: xoá `updated.id` khỏi `knownIdsRef.current` (tránh rò rỉ bộ nhớ Set nếu chạy dài) và gọi `apply(updated)` để loại khỏi `list` ngay lập tức (không phát âm báo).
3. **Bổ sung test `frontend/src/utils/__tests__/suspicionHelpers.test.js`**:
   - Kiểm tra đủ 5 nhãn `SUSPICION_TRIGGER_LABELS` và kiểm tra `applyPendingUpdate` xoá thẻ khi nhận `{ id, status: "DELETED", deleted: true }`.

---

### M5. Verification Gate & Ghi nhận Thay đổi

1. Chạy `pytest` trên `ai-service` (ưu tiên kiểm tra `test_tailgating_detector.py`, `test_alert_gate.py`, `test_g4_model_upload_edge.py`, `test_runtime_alert_policy.py` và toàn suite `ai-service/tests`).
2. Chạy `.\mvnw.cmd test` trên `backend` với `JAVA_HOME` trỏ JDK 21 (xác nhận cả `SuspicionIntegrationTest`, `SystemConfigServiceTest`, `AiProfileIntegrationTest`).
3. Chạy `npm test`, `npm run lint`, `npm run build` trên `frontend`.
4. Đối chiếu `git diff` với [2026-12-14-tailgating-wake-shadow-tracking-design.md](file:///c:/Projects/AI-Based-Intelligent-Campus-Security-Surveillance-System/docs/superpowers/specs/2026-12-14-tailgating-wake-shadow-tracking-design.md) và cập nhật `.agents/change/2026-12-14.text`.
