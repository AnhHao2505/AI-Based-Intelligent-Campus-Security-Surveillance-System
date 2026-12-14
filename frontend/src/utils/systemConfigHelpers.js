/**
 * Tiện ích xử lý giá trị, hiển thị và tìm kiếm cho Cấu hình hệ thống & Cấu hình vận hành mô hình.
 */

/** Thứ tự hiển thị 8 tab trên màn Cấu hình hệ thống (không gồm nhóm AI_MODEL). */
export const CONFIG_GROUP_ORDER = [
	"AI_CONFIG",
	"CAMERA_RECORDING",
	"INCIDENT",
	"GUARD",
	"ACCESS_AND_EVENT",
	"GUEST",
	"NOTIFICATION",
	"ACCOUNT",
];

/** EV-N8: một dòng kết quả "khu · tên: giờ cũ → mới / đã huỷ / đã tắt". */
export function describeNightAdjustment(a, formatDateTimeFn) {
	const head = `${a.areaName}${a.title ? ` · ${a.title}` : ""}: ${a.startAt ? formatDateTimeFn(a.startAt) : "?"} → ${formatDateTimeFn(a.oldEndAt)}`;
	if (a.outcome === "TRIMMED") {
		return `${head} — giờ kết thúc mới ${formatDateTimeFn(a.newEndAt)}`;
	}
	if (a.outcome === "CANCELLED") return `${head} — đã huỷ lịch`;
	return `${head} — đã tắt sự kiện đang mở`;
}

/** Tách chuỗi CSV cấu hình thành mảng mã đã trim, bỏ rỗng. */
export function parseCsvValues(raw) {
	return String(raw || "")
		.split(",")
		.map((item) => item.trim())
		.filter(Boolean);
}

/** Chuẩn hoá chuỗi CSV theo đúng thứ tự danh sách options do Backend cung cấp. */
export function normalizeCsvForOptions(raw, options) {
	if (!Array.isArray(options) || options.length === 0) {
		return String(raw ?? "");
	}
	const selected = new Set(parseCsvValues(raw));
	return options
		.map((opt) => opt.value)
		.filter((val) => selected.has(val))
		.join(",");
}

/** Hiển thị giá trị dạng nhãn tiếng Việt (dựa theo options từ Backend) ở modal xác nhận & bảng lịch sử. */
export function formatConfigDisplayValue(raw, options) {
	if (!Array.isArray(options) || options.length === 0) {
		return raw;
	}
	const tokens = parseCsvValues(raw);
	if (tokens.length === 0) return "(trống)";
	const labelMap = new Map(options.map((opt) => [opt.value, opt.label]));
	return tokens.map((token) => labelMap.get(token) || token).join(", ");
}

/** Chuẩn hoá chuỗi tìm kiếm: chữ thường, bỏ dấu tiếng Việt. */
export function normalizeSearchText(value) {
	return String(value || "")
		.toLowerCase()
		.replace(/đ/g, "d")
		.normalize("NFD")
		.replace(/[\u0300-\u036f]/g, "");
}

/** Kiểm tra một tham số cấu hình có khớp từ khoá tìm kiếm không. */
export function matchesConfigSearch(cfg, normalizedQuery) {
	if (!normalizedQuery) return true;
	const optionLabels = Array.isArray(cfg.options)
		? cfg.options.map((opt) => `${opt.label || ""} ${opt.value || ""}`).join(" ")
		: "";
	const haystack = normalizeSearchText(
		`${cfg.configKey || ""} ${cfg.description || ""} ${cfg.tooltip || ""} ${optionLabels}`,
	);
	return haystack.includes(normalizedQuery);
}
