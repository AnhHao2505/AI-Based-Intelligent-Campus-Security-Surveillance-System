# Thiết Kế Chi Tiết: Camera Code-Only, Zero-Toast (Cụm Khuôn Viên/Camera) & Dual-State Bell Morph Pill

**Ngày:** 2026-12-04  
**Phạm vi:** Cụm **Quản lý khuôn viên / Camera** + **Hệ thống Chuông & Thông báo** (Backend + Web Frontend + Script seed test thủ công).  
**Ngoài phạm vi đợt này:** Các luồng Toast ở module khác ngoài cụm Khuôn viên/Camera và Thông báo (Quản lý tài khoản, Yêu cầu truy cập, Lượt khách, Báo cáo PDF, Hồ sơ cá nhân vẫn giữ `sonner` hiện tại; chưa xóa package `sonner` khỏi `package.json`).

---

## 1. Mục tiêu & Nguyên tắc Thiết kế

### Mục tiêu (Goals)
1. **Định danh Camera bằng `cameraCode` trên toàn UI**: Bỏ hoàn toàn ô nhập và hiển thị bắt buộc "Tên camera" (`name`) trên giao diện tạo/sửa/xem camera; lấy `cameraCode` (ví dụ `CAM-019`) kèm ngữ cảnh khu vực/tầng (`KT Điện · Tòa Epsilon · Tầng 1` hoặc `Hành lang · Tòa Epsilon · Tầng 2`) làm định danh duy nhất mà vẫn giữ tương thích 100% với DB, Mobile Flutter, AI-Service, MediaMTX và Audit Log.
2. **Zero-Toast tuyệt đối trong cụm Khuôn viên/Camera & Thông báo**: Triệt tiêu hoàn toàn hiện tượng bắn 2 thông báo chồng chéo (như lỗi cổng 554 vừa nằm inline bên phải vừa bắn toast góc trái dưới, hay bấm Lưu vừa hiện toast xanh vừa giữ khung đỏ cũ). Mọi phản hồi hành động đều hiển thị đúng chỗ người dùng đang thao tác.
3. **Dual-State Bell Morph Pill + Bell Popover**: Đưa `"Thông báo"` ra khỏi thanh menu ngang, thay bằng nút Chuông thích ứng ở cả 2 trạng thái Headbar (Mở/Ghim ở góc phải Header; Thu gọn ở cạnh nút `Menu` giữa trên cùng), đóng vai trò vừa là hộp thư nhanh (Popover) vừa là kênh báo động real-time STOMP không xếp chồng (Phương án A).
4. **Chống spam DB & Sẵn sàng dữ liệu Test**: Gộp trùng thông báo `CAMERA_OFFLINE` chưa đọc theo từng camera và cung cấp script SQL nạp dữ liệu test trực tiếp vào PostgreSQL (Tòa Epsilon + tài khoản `admin@fpt.edu.vn`).

### Phi mục tiêu & Chống mục tiêu (Non-goals & Anti-goals)
- **Non-goals**: Không xóa cột `cameras.name` trong schema DB hay gỡ field `name`/`cameraName` khỏi API response (tránh gãy Mobile App và các màn hình ngoài phạm vi); không sửa các trang `AccessRequestPage`, `GuestVisitPage`, `ManageAccountPage`, `SecurityReportPage`, `ProfilePage`.
- **Anti-goals**: Không dùng `toast.*` ở bất kỳ file nào trong cụm Area/Camera/Notification; không để banner lỗi cũ treo dai dẳng sau khi người dùng đã sửa input hoặc bấm Lưu; không làm mất nút Chuông khi Headbar thu gọn; không cho Bell Popover che khuất form cấu hình khi đang mở ở trạng thái thu gọn.

---

## 2. Các Phương án Đã Cân nhắc & Quyết định Chốt (Approaches)

### 2.1. Loại bỏ "Tên camera"
- **Phương án 1 (Bị loại):** Xóa cứng cột `cameras.name` qua Flyway migration và gỡ khỏi toàn bộ DTO Backend + Mobile Dart + AI-Service. *Lý do loại:* Chi phí sửa 28+ file và rủi ro gãy tương thích Mobile / Audit Log quá lớn so với mục tiêu tinh gọn UI.
- **Phương án 2 (Đã chọn):** Bỏ nhập `Tên camera` trên UI và dùng `cameraCode` làm định danh hiển thị chính; Backend nới `name` thành tùy chọn trên `CreateCameraRequest` / `UpdateCameraRequest` và tự gán ngầm `name` mặc định nếu client bỏ trống.

### 2.2. Kênh báo động Real-time STOMP thay thế Toast (`AppLayout.jsx`)
- **Phương án A — Bell Morph Pill *(Đã chọn)*:** Nút Chuông hiện diện ở cả 2 trạng thái Headbar; khi có sự kiện khẩn (`CAMERA_OFFLINE`, `CRITICAL`, `ESCALATION`), chính viên thuốc Chuông giãn ngang tại chỗ trong 6 giây hiện 1 dòng tóm tắt + nút `Xem` rồi tự thu gọn lại thành badge số. *Lý do chọn:* Gọn, không xếp chồng, không che sidebar/form, không mất tín hiệu khẩn khi Headbar thu gọn.
- **Phương án B — Top Telemetry Strip *(Bị loại)*:** Dùng dải đơn dòng cố định ngay dưới nút `Menu`. *Lý do loại:* Chiếm chiều cao bản đồ và vướng thao tác phần trên bản đồ nếu chưa bấm đóng.
- **Phương án C — Pure Silent Bell *(Bị loại)*:** Chỉ tăng số badge không tự giãn. *Lý do loại:* Dễ bỏ lỡ sự cố khẩn `CRITICAL` hoặc camera rớt mạng đột ngột.

---

## 3. Thiết Kế Chi Tiết Theo Thành Phần

### 3.1. Camera Code-Only (Backend + Frontend)

#### Backend (Backward-Compatible)
1. **`CreateCameraRequest.java` & `UpdateCameraRequest.java`**:
   - Gỡ annotation `@NotBlank` khỏi field `name` (giữ `@Size(max = 100)`).
2. **`CameraService.java`**:
   - Thêm helper `resolveEffectiveCameraName(String rawName, CameraType type, Area area, String building, Integer floorOrder, String cameraCode)`:
     - Nếu `rawName != null && !rawName.isBlank()` $\rightarrow$ dùng `rawName.trim()` (giữ tương thích cho test/API caller cũ vẫn truyền `name`).
     - Nếu `rawName` rỗng/null $\rightarrow$ fallback theo `cameraCode` (nếu là `CORRIDOR` thì ưu tiên `cameraCode` làm định danh chính, hoặc giữ chuẩn `cameraCode` đồng nhất trên toàn bảng `cameras`). Cụ thể: gán `name = cameraCode` cho mọi loại camera khi client không truyền `name`, vì `AccessDecisionService`, `SecurityIncidentService`, `CameraHealthAlertService` đều đọc `area.getName()` trước với camera phòng, và với `CORRIDOR` sẽ kết hợp `cameraCode` + `building`/`floor`.
   - Cập nhật `createCamera` và `updateCamera`: không ném NPE khi `request.getName()` là `null`; với `updateCamera`, nếu `request.getName()` là `null` hoặc rỗng thì giữ nguyên `camera.getName()` hiện có (hoặc fallback `camera.getCameraCode()` nếu đang trống) thay vì ghi đè rỗng.
   - Bổ sung kiểm tra `AccessDecisionService.evaluateCorridorCameraEntry`, `SecurityIncidentService`, `CameraHealthAlertService`: khi `camera.getName()` bằng `cameraCode` thì `CameraHealthAlertService` (vốn đã có check `camCode.equalsIgnoreCase(camName)`) tự hiển thị gọn `"Camera CAM-019 tại Hành lang (Tòa Epsilon · Tầng 2)"` không bị lặp `CAM-019 (CAM-019)`.

#### Frontend
1. **Bỏ trường nhập `Tên camera` khi tạo & sửa**:
   - `CampusMapView.jsx` (Drawer `Thêm camera mới`): Xóa mục `2. Tên camera *`, đánh số lại các bước (`1. Loại vị trí đặt camera & Chế độ AI *`, `2. Khu vực & Vị trí ghim trên bản đồ 2D *` hoặc `2-3` cho Hành lang), bỏ dòng `"Nhập tên camera"` khỏi `cam-create-checklist` và bỏ check `!createCamForm.name.trim()` khỏi `isCreateCamIncomplete` và `handleCreateCameraSubmit`. Payload `createCamera` không gửi `name` (hoặc bỏ field `name`).
   - `CameraCreateModal.jsx`: Xóa ô nhập `Tên camera *` và logic `name` khỏi `formData`; không gửi `name` trong payload `createCamera`.
   - `CameraGeneralTab.jsx`:
     - **Read Mode**: Đổi nhãn `"Tên camera"` thành `"Mã camera"`, hiển thị nổi bật `camera.cameraCode` (monospaced badge/primary value), không render `camera.name`.
     - **Edit Mode**: Xóa input `Tên camera *`; vẫn cho phép đổi `Loại vị trí đặt camera & Chế độ AI`, `Khu vực` và `Vị trí ghim trên bản đồ 2D`.
   - `CameraInspectorDrawer.jsx`: `handleGeneralSubmit` không cần normalize/gửi `name` mới (hoặc giữ `camera?.name || camera?.cameraCode`), hiển thị `camera.cameraCode` ở tiêu đề drawer.
2. **Hiển thị `cameraCode` làm nhãn chính trên toàn cụm Camera/Khu vực/Giám sát**:
   - `CameraWorkspaceSidebar.jsx`: Dòng chính mỗi item hiển thị `cam.cameraCode` (font mono đậm), dòng phụ hiển thị vị trí (`KT Điện · Tòa Epsilon · Tầng 1` hoặc `Hành lang · Tòa Epsilon · Tầng 2`). `aria-label` dùng `Xem camera ${cam.cameraCode}`.
   - `CampusMapView.jsx` & `cameraMapGeometry.js`: Pin badge / label trên bản đồ 2D dùng `cameraCode` (`"text-field": ["get", "cameraCode"]`), tooltip `title` dùng `${cameraCode} · ${areaName || 'Hành lang'}`.
   - `CameraDetailPage.jsx`, `CameraListPage.jsx`, `CameraSurveillanceTab.jsx`, `WebRtcPlayer.jsx`, `RecordingPage.jsx`, `DashboardPage.jsx`, `GuardSurveillancePage.jsx`, `cameraGridHelpers.js`: Ưu tiên `cameraCode` làm định danh hiển thị chính (kèm `areaName`/tòa/tầng khi cần ngữ cảnh), không còn phụ thuộc `cam.name`.

---

### 3.2. Zero-Toast trong Cụm Khuôn Viên / Camera

Thay thế toàn bộ `toast.*` trong phạm vi sau bằng phản hồi tại chỗ:

| File & Vị trí hiện tại | Cơ chế thay thế (0 Toast) |
| :--- | :--- |
| **`CameraStreamTab.jsx` + `CameraInspectorDrawer.jsx` + `CameraDetailPage.jsx`** | **1. Unified Inline Status Strip (`streamFeedback`)**: Gom kết quả của `Thử kết nối`, lỗi `Kết nối Stream`, cảnh báo degraded (`aiWorkerRunning === false`), và lỗi `Lưu cấu hình` vào **1 hộp trạng thái duy nhất** phía trên 3 nút.<br>**2. Auto-clear**: Gõ sửa bất kỳ field nào (`host`, `port`, `username`, `credentialRef`, `mainStreamPath`), đổi camera, hoặc bấm nút (`Lưu` / `Kết nối Stream` / `Thử kết nối`) $\rightarrow$ xóa ngay `streamFeedback` cũ trước khi gọi API.<br>**3. Auto-dismiss**: Thông báo `success` tự tắt sau **4000ms**; `error`/`warning` giữ cho tới khi người dùng sửa form, đóng nút `×`, hoặc thao tác lại.<br>**4. Micro-state Button**: Nút `Lưu` chuyển `Đang lưu...` $\rightarrow$ `✓ Đã lưu` (2400ms). Nút `Kết nối Stream` / `Ngắt Stream` khi thành công sẽ cập nhật trực tiếp badge header `● ONLINE` / `● OFFLINE` và đổi nhãn nút đối xứng (`Ngắt Stream` ↔ `Kết nối Stream`), không bắn toast. |
| **`CameraGeneralTab.jsx` + `CameraInspectorDrawer.jsx` + `CameraDetailPage.jsx`** | Thêm `generalFeedback` inline strip phía trên nút `Hủy` / `Lưu thông tin` để báo lỗi API. Thành công $\rightarrow$ thoát Edit Mode về Read Mode (nếu cần báo ngắn trên Read Mode, hiện chip `✓ Đã cập nhật` trong 2.4s tại header Read Mode). Decommission / Reactivate lỗi hiện inline banner ngay trong Confirmation Modal hoặc đầu Drawer; thành công đóng modal và badge trạng thái đổi ngay `ACTIVE` ↔ `INACTIVE`. |
| **`AreaListPage.jsx` + `CampusMapView.jsx`** | **1. Bỏ hoàn toàn 4 toast nháp** (`handleAreaPickedForCamera`, draft pin success ở `handleCameraLocationPicked` và `handleCommitCameraLocation`, `restoreArea` info).<br>**2. Map Floating Pill (`mapPillFeedback`)**: Các lỗi kéo/đặt ghim sai tòa/tầng (`onCameraPlacementRejected`, `updateCameraMapLocation` catch) hiển thị ngay trên thanh Map Floating Pill đáy bản đồ (chuyển trạng thái đỏ 4.5s rồi trả lại chỉ dẫn mặc định). Thành công di chuyển ghim hiện nhanh `✓ Đã lưu vị trí ghim` trên chính pill này trong 2.4s.<br>**3. Sidebar Inline Alert + Highlight**: Lỗi thao tác ở danh sách trái (tắt/xóa/kích hoạt lại camera) hiện banner nhỏ có nút `×` ngay đầu `CameraWorkspaceSidebar` / `AreaListView`. Tạo mới camera/khu vực thành công đóng drawer tạo và highlight dòng mới trong 2.4s (đồng thời mở Inspector cho camera vừa tạo). |
| **`AreaAssignedPersonnelModal.jsx`** | Xóa toàn bộ 5 `toast.*` calls (`Chưa chọn người dùng`, gán thành công/lỗi, thu hồi thành công/lỗi). Dùng `modalFeedback` inline strip ngay trong modal (lỗi validation/API hiện trên form đang mở; thành công hiện strip xanh 3s hoặc micro-state button). |
| **`NotificationsPage.jsx`** | Xóa `toast.error` khi `markAllAsRead` lỗi và `toast.info` nhánh `ADMIN` legacy; thay bằng inline alert banner ngay dưới `PageHeader`. |

---

### 3.3. Dual-State Bell Morph Pill & Bell Popover + Backend Coalescing

#### Kiến trúc UI (`Sidebar.jsx`, `AppLayout.jsx`, `NotificationBell.jsx`, `NotificationBell.css`)
1. **Rút `"Thông báo"` khỏi dãy menu tab**:
   - Trong `Sidebar.jsx`, xóa item `{ to: "/notifications", label: "Thông báo", ... }` khỏi `navItems` cho mọi role. Giữ nguyên route `/notifications` trong `App.jsx` để nút `Xem tất cả` dẫn tới trang lịch sử đầy đủ.
   - Xóa badge số đỏ khỏi `.headbar-peek` (`Menu`).
2. **Dual-State Positioning (1 nguồn state duy nhất)**:
   - Tạo component `NotificationBell.jsx` (CSS đặt tập trung tại `frontend/src/styles/NotificationBell.css` theo rule dự án) nhận props `placement` (`"header"` khi `visible === true` hoặc `"peek"` khi `visible === false`) và dùng chung state `unreadCount`, `notifications`, `isPopoverOpen`, `activeMorphAlert`.
   - **Trạng thái `visible === true` (Headbar mở hoặc ghim)**: Render trong `.headbar__controls` bên trái nút `Pin`. Popover neo góc phải (`right: 0; top: calc(100% + 8px)`).
   - **Trạng thái `visible === false` (Headbar thu gọn)**: Render trong một container nổi cố định ở giữa mép trên (`.headbar-peek-group`) đặt cạnh `.headbar-peek` (`[— ⌄ Menu] [🔔 N]`). Popover neo căn giữa dưới cụm (`left: 50%; transform: translateX(-50%); top: calc(100% + 8px)`), có `max-width: calc(100vw - 24px)`.
   - Khi hover/mở Headbar hoặc bấm ra ngoài / nhấn `Escape`: Popover tự điều chỉnh hoặc đóng sạch sẽ.
3. **Cơ chế Bell Morph Pill (Thay thế 3 STOMP Toast trong `AppLayout.jsx`)**:
   - `AppLayout.jsx` không gọi `toast.error` / `toast.success` cho `ESCALATION_TOPIC`, `CRITICAL_NOTICE_TOPIC`, `CAMERA_STATUS_TOPIC`. Thay vào đó phát sự kiện `window.dispatchEvent(new CustomEvent('live-security-alert', { detail }))` kèm `notification-updated` và `camera-health-alert`.
   - Khi `NotificationBell` nhận `live-security-alert`:
     - Nếu là `CAMERA_OFFLINE`, `CRITICAL`, hoặc `ESCALATED`: bật trạng thái **Morph Pill** trong **6000ms** — viên thuốc Chuông giãn mượt hiển thị chấm màu mức độ + nhãn ngắn (`CAM-019 mất kết nối` / `Sự cố nghiêm trọng · KT Điện`) + nút `Xem` (click mở thẳng đích hoặc Popover) + nút `×` đóng sớm.
     - Nếu có nhiều cảnh báo đến liên tiếp trong 6 giây: tin mới hơn thay thế trực tiếp nội dung Morph Pill (không xếp hàng chờ hay chồng nhiều hộp), tất cả tin đều được lưu vào danh sách chuông.
     - Nếu nhận `CAMERA_ONLINE` của đúng camera đang hiển thị offline trên Morph Pill: tự thu lại ngay (hoặc hiện xanh `CAM-019 đã trực tuyến` 3s rồi thu).
   - Responsive: trên màn hình hẹp (`<= 768px`), phần text morph giới hạn `max-width: 180px` + `text-overflow: ellipsis` để không đụng lề hay che sidebar.
4. **Bell Popover & Điều hướng chia sẻ (`notificationNavigation.js`)**:
   - Popover tải tối đa 20 thông báo mới nhất khi mở (`notificationService.getMyNotifications({ page: 0, size: 20 })`), có 2 tab lọc client-side `Chưa đọc (N)` | `Tất cả`, nút `Đọc tất cả`, danh sách item (icon theo `type`, chấm xanh/đỏ chưa đọc, tiêu đề, mô tả, thời gian tương đối/giờ), và footer `Xem toàn bộ thông báo` (`/notifications`).
   - Tách logic `resolveNotificationRoute(notif, userRole)` và metadata icon ra `frontend/src/utils/notificationNavigation.js` để dùng chung giữa `NotificationBell.jsx` và `NotificationsPage.jsx` (tránh lặp code).
   - Cập nhật `NotificationsPage.jsx`: thêm tab `Chưa đọc` / `Tất cả` đồng bộ trải nghiệm với Popover.

#### Backend Coalescing (`CameraHealthAlertService.java`, `NotificationRepository.java`)
1. Thêm query vào `NotificationRepository.java`:
   - `Optional<Notification> findFirstByRecipientIdAndReferenceIdAndTypeAndIsReadFalseOrderByCreatedAtDesc(UUID recipientId, UUID referenceId, NotificationType type)` (hoặc batch find theo `referenceId` và `type` cho danh sách `recipientIds`).
2. Trong `CameraHealthAlertService.dispatchOfflineAlert`:
   - Trước khi insert `Notification` `CAMERA_OFFLINE`, kiểm tra các bản ghi chưa đọc hiện có của cùng `camera.getId()` với `type = CAMERA_OFFLINE`.
   - Với những user đã có bản ghi chưa đọc: cập nhật lại `message` (thời điểm mất kết nối mới nhất) và `createdAt = now` trên chính bản ghi đó rồi `saveAll`.
   - Chỉ tạo bản ghi mới cho những user chưa có thông báo `CAMERA_OFFLINE` chưa đọc của camera này.

---

### 3.4. Script Dữ liệu Test Thủ Công (`scripts/demo/seed-manual-test.sql`)

Tạo script idempotent (dùng UUID prefix cố định `f00000TT-...` để tách biệt hoàn toàn với `seed-demo.sql` `d00000TT-...` và không ảnh hưởng dữ liệu người dùng tự tạo):
1. **5 Camera mẫu gắn trực tiếp vào các phòng đã seed của `Tòa Epsilon`** (truy vấn động `area_id` theo tên khu vực ở Tòa Epsilon: `KT Điện`, `Phòng họp`, `Phòng thực hành 1`, và 2 camera `CORRIDOR` tại Tòa Epsilon Tầng 1 & Tầng 2) với tọa độ ghim nằm bên trong sàn Tòa Epsilon + `roi_geometry` mẫu 1 polygon hợp lệ.
2. **`TEST-CAM-01`** cấu hình sẵn `camera_stream_configurations` trỏ tới `192.168.0.100:554/stream` để người dùng mở tab `Stream` bấm `Thử kết nối` / `Kết nối Stream` / `Lưu` là tái hiện và kiểm thử được ngay luồng lỗi cổng 554 không trùng toast.
3. **10 Thông báo cho `admin@fpt.edu.vn`** (`7` chưa đọc, `3` đã đọc) gồm đủ `CAMERA_OFFLINE` (trỏ `referenceId` về `TEST-CAM-01` để test click nhảy thẳng vào inspector camera), `ACCOUNT_LOCKED`, `INCIDENT_ESCALATION_NO_FM`, `GUEST_PHOTO_REQUIRED`, `EVENT_MODE_SCHEDULE_FAILED`, `AREA_TYPE_CHANGED`; kèm vài thông báo mẫu cho `manager.binh@fpt.edu.vn` và `guard.an@fpt.edu.vn`.

---

## 4. Ràng buộc, Rủi ro & Kiểm chứng

- **Ràng buộc RBAC**: `FACILITY_MANAGER` không được mở `CameraInspectorDrawer` hay gọi `GET /api/cameras/{id}`; click thông báo `CAMERA_OFFLINE` vẫn điều hướng `/admin/areas` cho FM và `/admin/areas?tab=cameras&cameraId=...` cho ADMIN đúng như `BR-CAM-13`.
- **Ràng buộc CSS**: Mọi file CSS mới (`NotificationBell.css`) đặt trong `frontend/src/styles/`.
- **Chiến lược kiểm thử sau khi triển khai**:
  - Backend: Chạy `.\mvnw.cmd test` với JDK 21 (bổ sung unit test cho `CameraService` tạo/sửa camera không cần `name`, và `CameraHealthAlertService` coalescing `CAMERA_OFFLINE` chưa đọc).
  - Frontend: Chạy `npm run lint`, `npm run typecheck`, `npm run build` và unit test cho helper JS (`node --test ...`).
  - Browser & DB thực tế: Nạp `scripts/demo/seed-manual-test.sql` vào `sep_postgres`, kiểm tra luồng thực tế trên trình duyệt qua `browser` subagent.
