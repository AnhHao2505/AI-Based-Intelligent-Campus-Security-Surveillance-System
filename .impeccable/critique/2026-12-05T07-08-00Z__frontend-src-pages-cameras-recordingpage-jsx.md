---
target: frontend/src/pages/cameras/RecordingPage.jsx
total_score: 17
max_score: 40
na_heuristics: 
p0_count: 1
p1_count: 3
target_identity: "file:C:\\Projects\\AI-Based-Intelligent-Campus-Security-Surveillance-System\\frontend\\src\\pages\\cameras\\RecordingPage.jsx"
target_fingerprint: "sha256:0604af9d23e3ba90086052f6a4aa3b8d005fb074ce3b52ea2ab7191a9e735ec5"
target_path: "C:\\Projects\\AI-Based-Intelligent-Campus-Security-Surveillance-System\\frontend\\src\\pages\\cameras\\RecordingPage.jsx"
timestamp: 2026-12-05T07-08-00Z
slug: frontend-src-pages-cameras-recordingpage-jsx
---
Method: dual-agent (A: Design Critique Reviewer · B: UI Detector Scanner)

## Design Health Score

| # | Heuristic | Score | Key Issue |
|---|-----------|-------|-----------|
| 1 | Visibility of System Status | 2 | Tìm kiếm chưa debounce gây gọi API & chớp loading mỗi phím gõ; 5 stat cards trộn số liệu đã lọc và chưa lọc. |
| 2 | Match Between System & Real World | 2 | Thiếu badge mức độ sự cố (`CRITICAL`/`HIGH`), chuỗi `building (floor)` dễ hiện `()` hoặc `null` khi thiếu dữ liệu. |
| 3 | User Control and Freedom | 2 | Modal xem video không hỗ trợ phím `Esc`, thiếu nút chuyển clip Trước/Sau, mất bộ lọc khi tải lại trang. |
| 4 | Consistency and Standards | 1 | Dùng `#00a3ff` cứng & `--brand-primary` không tồn tại thay cho token FPT Orange/Blue trong `DESIGN.md`; bo góc lộn xộn (`2px`–`8px`); Table thiếu cột Phân loại. |
| 5 | Error Prevention | 2 | Không kiểm tra `fromDate > toDate`; `cameraOptions` suy ra từ kết quả lọc nên khi ra 0 video thì dropdown Camera mất sạch lựa chọn. |
| 6 | Recognition Rather Than Recall | 2 | Nút chuyển Grid/Table, Tải xuống trên Card và Play/Download ở Table là icon-only thiếu `aria-label`; Table thiếu cột Phân loại sự cố. |
| 7 | Flexibility and Efficiency of Use | 1 | Thiếu phím tắt (`Esc`, `←/→`, `Space`), không có lọc nhanh 1-click ("Bằng chứng sự cố"), không có chọn tốc độ phát (`1x/2x/4x`) hay tải hàng loạt. |
| 8 | Aesthetic and Minimalist Design | 2 | Khi rỗng (ảnh 1) 5 thẻ số `0` và khung empty state viền đứt kéo dài gây trống trải; 3 màu nhấn chọi nhau (Cam `#f37021`, Cyan `#00a3ff`, Teal `#0d9488`); nền chấm bi đậm (`0.56` alpha). |
| 9 | Error Recovery | 2 | Khi 0 kết quả do đang lọc vẫn hiện nút "Tải lại danh sách" thay vì "Đặt lại bộ lọc"; lỗi phát video thiếu nút thử xin lại stream-token. |
| 10 | Help and Documentation | 1 | `PageHeader` thiếu `description`; không có gợi ý giải thích sự khác nhau giữa "Video định kỳ" và "Bằng chứng sự cố" hoặc trạng thái "Đang ghi hình". |
| **Total** | | **17/40** | **Poor (12–19/40)** |

## Design Specificity Verdict

**LLM Assessment:** `RecordingPage.jsx` hiện hành xử như một thư viện tệp MP4 chung chung thay vì một màn hình điều tra/xác minh của Trung tâm Giám sát An ninh FPTU (Operate Mode trong `PRODUCT.md`). Dù `recordingService.js` có khai báo `SECURITY_SEVERITY_LEVELS`, trang chưa phân biệt mức độ nghiêm trọng sự cố, chưa liên kết tới sự cố/bản đồ, và dùng bảng màu cyan `#00a3ff` tách rời khỏi hệ thống màu FPT Orange (`#f37021`) / Corporate Blue (`#034ea2`) trong `DESIGN.md`.

**Deterministic Scan (`impeccable detect --json`):**
- `frontend/src/pages/cameras/RecordingPage.jsx`, `RecordingPage.css`, `AppLayout.jsx`, `PageHeader.jsx`, `Pagination.jsx`: **0 findings** (exit code `0`, đã xác minh không có rule/file nào trong ignore list).
- Quét rộng `frontend/src/styles/` phát hiện 2 cảnh báo ở các file không liên quan (`GuardSurveillancePage.css:2087` `overused-font` và `RoiEditorModal.css:262` `codex-grid-background`).
- **Lưu ý giới hạn công cụ & trình duyệt:** Quét URL `http://localhost:5173/recordings` bị `<ProtectedRoute>` chuyển hướng về `/login` (gây 1 cảnh báo `radial-spotlight-glow` trên `div.login-bg__mesh` của trang Login — false positive cho `RecordingPage`). Không có phiên trình duyệt đã đăng nhập nên kiểm tra trực quan dựa trên ảnh chụp thực tế `media_1796454198299_8a31bd66.jpg`.

## Overall Impression

Bố cục cơ bản sạch và dễ hiểu (Stat → Filter → Grid/Table), có luồng xin `stream-token` ngắn hạn và đo thời lượng video thực tế tốt. Tuy nhiên giao diện hiện bị **mất bản sắc hệ thống thiết kế FPTU SOC** (lẫn 3 màu nhấn Cam–Cyan–Teal), **thiếu hoàn toàn điều hướng bàn phím/accessibility** trên trình phát video và bảng, và **trải nghiệm lọc/trạng thái rỗng** dễ gây bối rối cho bảo vệ trực ca.

## What's Working

1. **Cơ chế cấp `stream-token` khi phát/tải (`recordingService.js` L84–114):** Xử lý gọn việc thẻ `<video>` không gửi header `Authorization`, đồng thời mở popup đồng bộ lúc click để tránh trình duyệt chặn tải xuống.
2. **Đo thời lượng thực tế từ metadata video (`RecordingPage.jsx` L947–959):** Lắng nghe `onLoadedMetadata` để hiển thị chính xác thời lượng clip kể cả video đang ghi dở.
3. **Thumbnail fallback có xác thực (`RecordingPage.jsx` L35–81):** Dùng `useAuthorizedImage` và fallback nền kỹ thuật phân biệt `ShieldAlert` / `Film` khi ảnh xem trước chưa sẵn sàng.

## Priority Issues

### 1. [P0] Lỗi tương phản màu WCAG & Xung đột hệ màu thiết kế (`#00a3ff` vs FPT Orange `#f37021`)
- **What:** `RecordingPage.css` và `RecordingPage.jsx` gắn cứng `#00a3ff` (và biến không tồn tại `--brand-primary` ở L241) cho nút Grid active, mã camera, focus ring, nút Play; trong khi Top Nav dùng `#f37021` (FPT Orange) và nút nổi `GuardChatWidget` góc dưới phải dùng `#0d9488` (Teal).
- **Why it matters:** Chữ trắng trên nền `#00a3ff` (nút Grid active) và chữ `#00a3ff` trên nền trắng (`CAM-001` ở bảng) chỉ đạt tương phản **~2.76:1**, không đạt chuẩn WCAG AA (≥ 4.5:1), đồng thời làm mất tính thống nhất của toàn hệ thống.
- **Fix:** Thay toàn bộ `#00a3ff` / `--brand-primary` bằng token chuẩn trong `theme.css` (`--theme-primary`, `--brand-text`, `--theme-info`, `--focus-ring`); đồng bộ nút `GuardChatWidget.css` từ `#0d9488` về `--theme-info` hoặc `--theme-primary`.
- **Suggested command:** `$impeccable colorize`

### 2. [P1] Thiếu hỗ trợ bàn phím & Screen Reader trên Modal, Thumbnail và nút Icon-only
- **What:** Modal phát video (`RecordingPage.jsx` L871–993) thiếu `role="dialog"`, `aria-modal="true"` và không đóng được bằng phím `Esc`; vùng thumbnail (`div.recording-card__media`, `RecordingTableThumbnail`) là `<div onClick>` không focus/Enter được; các nút View Toggle, Download ở Card và Play/Download ở Table thiếu `aria-label`.
- **Why it matters:** Người dùng bàn phím/trình đọc màn hình không mở được video và bị kẹt trong modal; bảo vệ trực ca mất tốc độ thao tác khi không thể bấm `Esc` thoát nhanh.
- **Fix:** Thêm listener phím `Escape` + `role="dialog"` cho modal; chuyển khung thumbnail sang `<button type="button">` hoặc thêm `role="button" tabIndex={0}` + `onKeyDown`; bổ sung `aria-label` và `aria-pressed` cho các nút điều khiển.
- **Suggested command:** `$impeccable harden`

### 3. [P1] Tìm kiếm không debounce, mất danh sách Camera khi lọc ra 0 video & Empty State chưa phân biệt ngữ cảnh
- **What:** `loadRecordings` gọi API mỗi phím gõ ở ô tìm kiếm; `cameraOptions` (L229–243) tạo từ mảng kết quả nên khi ra `0` video (như ảnh 1) dropdown Camera trống trơn; Empty State luôn hiện nút `"Tải lại danh sách"` kể cả khi nguyên nhân là do bộ lọc đang bật.
- **Why it matters:** Gây chớp màn hình loading liên tục khi gõ mã camera và khiến người dùng mất lựa chọn camera để đổi bộ lọc.
- **Fix:** Thêm debounce `300ms` (hoặc lọc keyword phía client kết hợp `fromDate`/`toDate` backend); giữ danh sách camera độc lập từ lần tải không lọc hoặc API camera; khi `hasActiveFilters` thì hiển thị nút chính `"Đặt lại bộ lọc"` ở Empty State.
- **Suggested command:** `$impeccable harden`

### 4. [P1] Table View có nguy cơ cắt tràn ngang, thiếu cột Phân loại và lệch căn chỉnh Filter/Header
- **What:** `.recording-table-container` (`RecordingPage.css` L503) đặt `overflow: hidden` khiến bảng 8 cột dễ bị cắt cột Thao tác ở màn hình nhỏ; bảng thiếu hẳn cột **Phân loại** (`Bằng chứng sự cố` vs `Video định kỳ`); `PageHeader` không dùng prop `actions` và nút `Đặt lại` dùng `marginTop: "20px"` lệch 2px so với ô input `40px`.
- **Why it matters:** Bảo vệ mở dạng bảng để rà soát nhanh sẽ không phân biệt được video sự cố và có thể bị mất nút thao tác khi chia đôi màn hình.
- **Fix:** Thêm cột `Phân loại` vào Table View, đổi `overflow: hidden` thành `overflow-x: auto`, dùng `.tabular-nums` cho cột thời gian/thời lượng/dung lượng; đưa nút làm mới vào `PageHeader actions` và căn nút `Đặt lại` bằng `align-self: flex-end`.
- **Suggested command:** `$impeccable layout`

### 5. [P2] Tải nhận thức cao (5/8 mục Cognitive Load Fail) & Modal phát video chưa tối ưu cho SOC
- **What:** Hàng trên cùng có 5 stat cards bằng nhau (tất cả `0` khi rỗng), thanh filter mở rộng tới 9 ô khi chọn tuỳ chỉnh ngày giờ; modal phát video nhỏ (`max-width: 680px`), thiếu chọn tốc độ (`1x/2x/4x`), chuyển clip Trước/Sau (`←/→`) và nút thử kết nối lại luồng khi lỗi.
- **Why it matters:** Trong ca trực phòng điều khiển, bảo vệ cần nhận diện ngay lập tức bằng chứng sự cố và soi rõ chi tiết video trên khung hình lớn mà không phải đóng/mở nhiều lần.
- **Fix:** Rút gọn cụm thống kê thành 3–4 chỉ số trọng tâm (hoặc thanh telemetry gọn), thêm pill lọc nhanh 1-click (`Tất cả` | `Bằng chứng sự cố` | `Đang ghi hình`), mở rộng modal lên `~900px` kèm điều khiển clip Trước/Sau và tốc độ phát.
- **Suggested command:** `$impeccable distill`

## Persona Red Flags

- **Alex (Bảo vệ trực ca chuyên nghiệp):** Không bấm `Esc` đóng modal được, không có `←/→` chuyển clip liên tiếp, tìm kiếm gõ từng chữ bị chớp reload liên tục, thiếu nút lọc nhanh 1-click cho `Bằng chứng sự cố`.
- **Sam (Người dùng bàn phím / thị lực kém):** Tương phản `#00a3ff` dưới chuẩn WCAG AA (~2.76:1), không Tab vào thumbnail để mở video được, các nút icon-only trong bảng thiếu `aria-label`, modal thiếu `role="dialog"`.
- **Jordan (Bảo vệ mới nhận ca):** Màn hình 5 thẻ số `0` + hộp viền đứt trống rộng trong ảnh 1 gây hoang mang không biết do chưa có dữ liệu hay do bộ lọc; thông báo lỗi phát video nhắc `"Windows Media Player"` thiếu nút thử lại luồng.

## Minor Observations

1. **Nền chấm bi (`index.css` L78) & gradient hai góc trên:** Ở Light Mode chấm bi (`rgba(100,116,139,0.56)`) và hai mảng gradient góc trên khá gắt so với tinh thần *Operational Calm* trong `DESIGN.md`.
2. **Nút nổi `GuardChatWidget` (`GuardChatWidget.css`):** Màu Teal `#0d9488` lệch bảng màu thương hiệu và đặt cố định ở góc dưới phải dễ che nút phân trang `Pagination` khi trang có nhiều video.
3. **Bo góc thiếu nhất quán (`RecordingPage.css`):** Trộn `2px, 3px, 4px, 5px, 6px, 7px, 8px` trên cùng một trang thay vì dùng scale `6px / 8px / 12px` trong `DESIGN.md`.
4. **Edge case hiển thị `null/undefined`:** Chuỗi `{recording.building} ({recording.floor})` dễ hiện `()` nếu dữ liệu khu vực thiếu tầng/toà.
5. **Chênh lệch tài liệu `DESIGN.md`:** `DESIGN.md` mô tả Fixed Sidebar 260px bên trái trong khi thực tế UI dùng Floating Drop-Down Headbar ở cạnh trên.

## Questions to Consider

1. Nếu bảo vệ cần kiểm chứng ngay video sau khi có cảnh báo xâm nhập (3-Second SLA), có nên đưa một thanh lọc nhanh **"Bằng chứng sự cố"** + cột **Mức độ nghiêm trọng / Sự cố liên quan** lên làm trọng tâm thay vì chia 5 thẻ thống kê bằng nhau không?
2. Có nên thu gọn 5 thẻ thống kê hiện tại thành 1 thanh telemetry 3 chỉ số gọn để nhường không gian cho danh sách video trồi lên ngay trong màn hình đầu tiên không?
3. Với cụm UI vỏ ngoài nhìn thấy trong ảnh chụp (`GuardChatWidget` màu Teal `#0d9488`, chấm bi nền `index.css`), bạn có muốn đồng bộ màu luôn trong đợt chỉnh sửa `RecordingPage` không?
