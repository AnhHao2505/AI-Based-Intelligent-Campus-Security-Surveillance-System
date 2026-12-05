/**
 * Câu giải thích (tooltip "?") cho các thẻ KPI và khung của Dashboard.
 * Mỗi câu mô tả đúng cách số liệu được tính; khi đổi query/công thức ở DashboardPage hoặc backend
 * thì sửa câu tương ứng ở đây. Căn cứ code của từng câu: xem báo cáo PR dashboard-role (12/2026).
 */
export const DASHBOARD_HINTS = {
	kpi: {
		cameras:
			"Số camera đang bật có tín hiệu trực tuyến trên tổng số camera đang bật (tính trên mọi camera đang bật). “Cấu hình” là tổng số camera đang bật.",
		incidentsOpen:
			"Số sự cố đang ở trạng thái Chờ xử lý hoặc Đang xử lý, không giới hạn thời gian. Nhãn “Nghiêm trọng” và số “ghi nhận” tính trên toàn bộ sự cố, mọi trạng thái.",
		incidentsOpenGuard:
			"Số sự cố đang ở trạng thái Chờ xử lý hoặc Đang xử lý, không giới hạn thời gian; sự cố bạn đã ẩn bằng “Dọn dẹp” không được tính. Nhãn “Nghiêm trọng” và số “ghi nhận” tính trên toàn bộ sự cố còn hiển thị.",
		incidentsInRange:
			"Số sự cố có thời điểm phát hiện trong khoảng đang chọn, mọi trạng thái. “Chưa xong” là Chờ xử lý + Đang xử lý trong cùng khoảng.",
		accessVolume:
			"Số lượt nhận diện ghi vào nhật ký ra vào trong khoảng đang chọn, cộng đủ 5 kết quả kiểm soát. “% hợp lệ” = lượt Hợp lệ chia tổng lượt; “khu vực” là số khu vực chưa bị xoá.",
		recordings:
			"Số video đọc từ kho ghi hình trên ổ đĩa. “Sự kiện” là video gắn loại sự kiện an ninh, “định kỳ” là video ghi hình liên tục thông thường.",
		guardRoster:
			"Số bảo vệ đang có ca trực trong khung giờ hiện tại (ca chưa vào hoặc đã vào ca) trên tổng số bảo vệ đang hoạt động, không tính quản lý khu vực.",
		guardRosterGuard:
			"Số bảo vệ đang có ca trực trong khung giờ hiện tại (ca chưa vào hoặc đã vào ca) trên tổng số bảo vệ đang hoạt động, đã gồm cả bạn; không tính quản lý khu vực. Ca của bạn lấy từ lịch ca cá nhân.",
		accounts:
			"Tổng tài khoản đang hoạt động, chưa bị xoá: “người dùng” là tài khoản người dùng thường, “cán bộ” gồm quản trị, quản lý khu vực và bảo vệ. “khu” là số khu vực chưa bị xoá.",
	},
	panel: {
		accessTrend:
			"Mỗi cột là một ngày (giờ Việt Nam) trong khoảng đang chọn, chia theo 5 kết quả kiểm soát; mỗi lượt là một bản ghi trong nhật ký ra vào.",
		incidentBreakdown:
			"Sự cố có thời điểm phát hiện trong khoảng đang chọn, chia theo trạng thái; “Top khu vực rủi ro” là các khu có nhiều sự cố nhất cùng khoảng. Tỉ lệ bác bỏ = Báo động giả chia tổng sự cố đã kết luận (Đã xác minh + Báo động giả).",
		cameraAreas:
			"Mỗi ô là một camera. Các dòng xếp theo thứ tự: khu vực; hành lang (camera loại hành lang, mỗi tòa một dòng “Hành lang · tên tòa”); cuối cùng là camera chưa gán khu vực, gom theo tòa nhà. Xanh lá: trực tuyến; đỏ: ngoại tuyến (mất tín hiệu hoặc đã tắt luồng); xám: đã tắt (camera được tắt trong Quản lý camera). Số “trực tuyến/tổng” của từng khu và số ở tiêu đề chỉ tính camera đang hoạt động; camera đã tắt chỉ hiện ô xám, không tính vào tổng.",
		recentIncidents:
			"4 sự cố có thời điểm phát hiện mới nhất trong toàn bộ sự cố, mọi trạng thái; sự cố đã ẩn bằng “Dọn dẹp” không hiện. “Đang mở” là Chờ xử lý + Đang xử lý, “nghiêm trọng” là mức Nghiêm trọng.",
		operations:
			"Mỗi tab hiện 5 mục: Hoạt động quản trị và Nhật ký ra vào là 5 bản ghi mới nhất; Video ghi hình là 5 video có giờ bắt đầu mới nhất; Nhân sự trực ca là 5 bảo vệ đầu danh sách (không xếp theo thời gian).",
	},
};
