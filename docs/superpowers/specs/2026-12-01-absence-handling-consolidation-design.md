# Thiết kế gộp luồng Xử Lý Vắng Mặt vào Lịch Trực Tuần

**Ngày:** 2026-12-01  
**Phạm vi:** Thay đổi nhỏ (chỉ cập nhật frontend, giữ nguyên API backend hiện có)

## Mục tiêu & Lý do
- Giảm số lượng tab ở trang **Quản Lý Đội Bảo Vệ** (`GuardTeamManagementPage`) xuống còn **3 tab chính** (`Lịch Trực Tuần`, `Đội Bảo Vệ`, `Yêu Cầu Đổi / Nghỉ Ca`) vì **Xử Lý Vắng Mặt** là nghiệp vụ bổ trợ, không ngang hàng về tần suất sử dụng với lịch trực, quản lý đội hay duyệt yêu cầu.
- Vẫn bảo toàn đầy đủ nghiệp vụ xác nhận có mặt (`confirmPresence`), lọc ca vắng theo ngày/đội/tòa, và tra cứu lịch sử **Đã điều chỉnh** (`getAttendanceAdjustments`).

## Không làm (Non-goals) & Nguyên tắc
- Không sửa API backend hay thêm trạng thái ca mới.
- Không để việc chỉnh trạng thái ca `ABSENT -> CHECKED_IN` đi vòng qua modal sửa ca chung (vốn thiếu lý do chuẩn, ghi chú xác minh tối thiểu 10 ký tự và checkbox xác nhận).

## Các hướng đã cân nhắc (Approaches)
1. **Hướng 1 — Nút `Vắng mặt` mở Drawer/Modal từ `Lịch Trực Tuần` + nút xác nhận trực tiếp trên thẻ ca `ABSENT` *(Đã chọn)***:
   - *Ưu điểm:* Rút thanh tab chính còn 3 tab gọn gàng; tái sử dụng toàn bộ `AbsenceAdjustmentTab` (bộ lọc, countdown thời gian ca còn lại, cảnh báo khóa nút, lịch sử đã điều chỉnh); thêm lối tắt bấm xác nhận ngay trên ô ca đỏ ở lưới tuần.
   - *Đánh đổi:* Cần thêm 1 thao tác click nút `Vắng mặt` để mở Drawer khi muốn rà cả danh sách hoặc xem lịch sử.
2. **Hướng 2 — Gom `Yêu Cầu Đổi / Nghỉ Ca` + `Xử Lý Vắng Mặt` thành 1 tab `Yêu Cầu & Vắng Mặt`**:
   - *Ưu điểm:* Gom toàn bộ ngoại lệ nhân sự vào một chỗ.
   - *Đánh đổi:* Làm thay đổi tên/cấu trúc tab `Yêu Cầu Đổi / Nghỉ Ca` quen thuộc và vẫn tách rời khỏi lưới lịch trực.
3. **Hướng 3 — Lọc `Đang vắng` trực tiếp trên lưới `Lịch Trực Tuần` + nút xem lịch sử riêng**:
   - *Ưu điểm:* Ít giao diện nhất.
   - *Đánh đổi:* Ô lưới tuần nhỏ, không hiển thị sẵn thời gian còn lại hay lý do không thể điều chỉnh như dạng thẻ danh sách hiện có.

## Thiết kế chi tiết (Hướng 1)
1. **Thanh tab chính ([GuardTeamManagementPage.jsx](file:///d:/DoAnSE/AI-Based-Intelligent-Campus-Security-Surveillance-System/frontend/src/pages/guardTeams/GuardTeamManagementPage.jsx))**:
   - Xóa tab `ABSENCES` (`Xử Lý Vắng Mặt`), giữ 3 tab: `SCHEDULE`, `TEAMS`, `REQUESTS`.
2. **Nút `Vắng mặt` & Drawer tổng hợp trên tab `Lịch Trực Tuần`**:
   - Đặt nút phụ `Vắng mặt` kèm badge đếm `{absenceActionableCount}` (khi `> 0`) trên thanh hành động của tab `Lịch Trực Tuần` (cạnh `Xuất Excel` / `Gán Lịch Trực`).
   - Nhấn nút mở **Drawer bên phải** (trên mobile hiển thị modal đầy khung) chứa `AbsenceAdjustmentTab` với đủ 2 chế độ: *Đang vắng mặt* và *Đã điều chỉnh*.
   - Khi xác nhận có mặt thành công trong Drawer, đồng thời gọi `refreshAbsenceCount()` và `fetchData()` để lưới lịch tuần cập nhật ngay trạng thái `Đang nhận ca`.
3. **Xác nhận trực tiếp từ thẻ ca `ABSENT` trên lưới tuần**:
   - Tách hộp thoại xác nhận có mặt từ [AbsenceAdjustmentTab.jsx](file:///d:/DoAnSE/AI-Based-Intelligent-Campus-Security-Surveillance-System/frontend/src/components/guard/AbsenceAdjustmentTab.jsx) thành component dùng chung (`ConfirmPresenceModal`).
   - Trên thẻ ca có `status === 'ABSENT'` trong lưới `Lịch Trực Tuần`, nếu ca chưa kết thúc, hiển thị nút hành động nhanh `Xác nhận có mặt` để mở thẳng `ConfirmPresenceModal` (với thông tin bảo vệ/ca được ánh xạ từ thẻ ca) thay vì mở form sửa ca chung.

## Phần việc kỹ thuật dự kiến
- Tách `ConfirmPresenceModal` + helper định dạng chung ra khỏi `AbsenceAdjustmentTab.jsx` (hoặc export tái sử dụng).
- Cập nhật `GuardTeamManagementPage.jsx` để bỏ tab `ABSENCES`, thêm nút + Drawer cho `AbsenceAdjustmentTab`, và gắn nút `Xác nhận có mặt` trên thẻ ca `ABSENT` chưa kết thúc.
- Kiểm tra build và lint (`oxlint` / `vite build`).
