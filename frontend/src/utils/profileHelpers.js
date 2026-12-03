/**
 * Hàm thuần cho trang Hồ sơ cá nhân.
 *
 * Ngày thêm vào luôn theo múi giờ Asia/Ho_Chi_Minh (CR-05), không theo múi giờ trình duyệt như formatDate trong
 * formatDateTime.js (hàm đó đang dùng ở nhiều trang khác nên không đổi ở đây).
 */

const EMPTY = "—";
const PROFILE_TIME_ZONE = "Asia/Ho_Chi_Minh";

const dateParts = new Intl.DateTimeFormat("en-GB", {
	timeZone: PROFILE_TIME_ZONE,
	day: "2-digit",
	month: "2-digit",
	year: "numeric",
});

/**
 * dd/mm/yyyy theo giờ Việt Nam. Đầu vào: chuỗi ISO (có offset), Date hoặc số ms.
 * Rỗng / không hợp lệ -> "—" (không ném lỗi).
 *
 *   formatProfileCreatedDate("2026-12-03T17:30:00Z")      -> "04/12/2026"  (00:30 ngày 04/12 giờ VN)
 *   formatProfileCreatedDate("2026-12-04T00:30:00+07:00") -> "04/12/2026"
 *   formatProfileCreatedDate(null) / ("abc")              -> "—"
 */
export function formatProfileCreatedDate(value) {
	if (value === null || value === undefined || value === "") return EMPTY;
	const d = value instanceof Date ? value : new Date(value);
	if (Number.isNaN(d.getTime())) return EMPTY;
	const parts = Object.fromEntries(dateParts.formatToParts(d).map((p) => [p.type, p.value]));
	return `${parts.day}/${parts.month}/${parts.year}`;
}
