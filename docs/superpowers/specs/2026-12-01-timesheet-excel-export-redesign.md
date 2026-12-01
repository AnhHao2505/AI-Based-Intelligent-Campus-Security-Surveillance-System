# Thiết kế cập nhật file Excel Chấm Công Ca Trực

**Ngày:** 2026-12-01  
**Phạm vi:** Thay đổi nhỏ (backend `GuardShiftExportService`, unit test `GuardShiftExportServiceTest`, và mô tả trong modal `ExportTimesheetModal`)

## Mục tiêu & Lý do
- Khôi phục thông tin chi tiết theo loại ca trên Sheet 1 (`Tổng Hợp Ca Trực`) để Quản lý CSVC nắm được cơ cấu ca Sáng/Chiều/Đêm, Trực thay, Tăng cường, Nghỉ phép và Vắng mặt theo từng nhân sự.
- Loại bỏ hoàn toàn các cột/tham số quy đổi tiền (`Tổng Công Quy Đổi`, `Lương Dự Tính (VNĐ)`) và phần chữ ký cuối bảng (`Người Lập Bảng`, `Đội Trưởng Bảo Vệ`, `Trưởng Phòng QLVH / Kế Toán`) do file xuất chỉ dùng cho đối soát công ca.
- Làm gọn Sheet 2 (`Chi Tiết Ca Trực`) bằng cách gộp thứ vào cột ngày trực (`T2 28/09/2026`), giữ nguyên cột `Tòa Nhà` (không khôi phục cột Khu Vực).

## Không làm (Non-goals) & Ràng buộc
- Không thay đổi API endpoint, tên tham số (`year`, `month`, `teamId`) hay cấu trúc database.
- Không đếm các ca tương lai (`SCHEDULED`) hoặc đã hủy (`CANCELLED`) vào tổng ca đã trực.

## Hướng triển khai (Approaches)
- **Hướng được chọn — Giữ 2 sheet chuẩn, dùng công thức Excel `SUM` cho các cột Tổng và dòng `TỔNG CỘNG`:**
  - *Lý do chọn:* Phù hợp cấu trúc Apache POI + `FormulaEvaluator` sẵn có; số liệu tự động cập nhật nếu Quản lý CSVC chỉnh sửa trực tiếp trên Excel sau khi xuất.
  - *Phương án đã loại:* (1) Ghi số tĩnh cho các cột tổng → mất tính tự động nhảy số khi sửa tay trong Excel; (2) Tách riêng Ca Thường và Ca Tăng Cường thành nhiều sheet → gây phân tán khi đối soát một bảo vệ.

## Thiết kế chi tiết

### 1. Sheet 1: `Tổng Hợp Ca Trực` (15 cột)
Thứ tự cột (chỉ số `0..14`):
`STT | Mã NV | Họ và Tên | Email | Đội Bảo Vệ | Ca Sáng | Ca Chiều | Ca Đêm | Trực Thay | Tổng Ca Thường | Tổng Ca Tăng Cường | Tổng Ca Trực | Nghỉ Phép | Vắng Mặt | Ghi Chú`

- **Quy tắc tính cho từng bảo vệ (`guards` đang active theo bộ lọc `teamId`):**
  - Chỉ tính các ca có trạng thái `COMPLETED` hoặc `CHECKED_IN` vào nhóm ca làm việc, phân loại duy nhất vào 1 cột theo thứ tự ưu tiên để tránh cộng trùng:
    1. `isOvertime == true` hoặc `notes` chứa `"⚡"` → **`Tổng Ca Tăng Cường`**
    2. `notes` chứa `"Trực thay do "` hoặc `"Trực thay"` → **`Trực Thay`**
    3. Còn lại chia theo `shiftType` → **`Ca Sáng`** / **`Ca Chiều`** / **`Ca Đêm`**
  - **`Tổng Ca Thường`**: công thức Excel `SUM(F<row>:I<row>)` (cộng `Ca Sáng`, `Ca Chiều`, `Ca Đêm`, `Trực Thay`).
  - **`Tổng Ca Trực`**: công thức Excel `=J<row>+K<row>` (`Tổng Ca Thường + Tổng Ca Tăng Cường`).
  - **`Nghỉ Phép`**: đếm số đơn `LEAVE_REQUEST` có trạng thái `APPROVED` trong tháng từ `GuardShiftRequestRepository` theo `requester.id`.
  - **`Vắng Mặt`**: đếm số ca có trạng thái `ABSENT` trong tháng.
  - **`Ghi Chú`**: tự động tóm tắt trạng thái bổ trợ nếu có (ví dụ: `"1 ca đang trực; 2 ca đã lên lịch"` đối với các ca `CHECKED_IN` / `SCHEDULED` giúp giải thích chênh lệch khi xuất giữa tháng; để trống nếu không có).
- **Dòng `TỔNG CỘNG:`** ở cuối bảng: dùng `SUM(...)` cho tất cả các cột số (`F` đến `N`: `Ca Sáng`..`Vắng Mặt`).
- **Xóa bỏ:** Bảng tham số tính lương, cột giờ/công/lương và toàn bộ vùng ký tên cuối sheet.

### 2. Sheet 2: `Chi Tiết Ca Trực` (13 cột)
Thứ tự cột (`0..12`):
`STT | Ngày Trực | Mã NV | Họ và Tên | Đội Bảo Vệ | Loại Ca | Giờ Kế Hoạch | Tòa Nhà | Giờ Check-in | Giờ Check-out | Trạng Thái | Tăng Cường? | Ghi Chú`
- Gộp `Thứ` vào `Ngày Trực` theo định dạng `T2 dd/MM/yyyy`..`T7 dd/MM/yyyy`, riêng Chủ Nhật là `CN dd/MM/yyyy`.
- Giữ cột `Tòa Nhà` (đã thay thế `Khu Vực`), không thêm cột Khu Vực.

### 3. Frontend & Kiểm thử
- Cập nhật mô tả Sheet 1 trong [ExportTimesheetModal.jsx](file:///d:/DoAnSE/AI-Based-Intelligent-Campus-Security-Surveillance-System/frontend/src/components/guard/ExportTimesheetModal.jsx) cho khớp bảng cột mới.
- Cập nhật [GuardShiftExportServiceTest.java](file:///d:/DoAnSE/AI-Based-Intelligent-Campus-Security-Surveillance-System/backend/src/test/java/com/fa26se040/icss/service/GuardShiftExportServiceTest.java) kiểm tra đủ 15 cột Sheet 1, công thức `Tổng Ca Thường` / `Tổng Ca Tăng Cường` / `Tổng Ca Trực` / `TỔNG CỘNG`, không còn tiền/chữ ký, và định dạng `T2 dd/MM/yyyy` + cột `Tòa Nhà` ở Sheet 2.
