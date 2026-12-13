/**
 * Cài đặt phát hiện của camera: danh sách loại cảnh báo, khung giờ áp dụng và cách tóm tắt trạng thái.
 * Dùng chung cho tab "Cài đặt phát hiện" và thẻ "Trạng thái phát hiện AI" để hai nơi không lệch nhau.
 *
 * Phân biệt hai việc:
 * - Hoạt động: AI có chạy không (Chạy AI + khung Ban ngày / Ban đêm).
 * - Cảnh báo: AI thấy rồi thì phát loại cảnh báo nào (các công tắc bên dưới).
 */

export const PERIOD_DAY = "day";
export const PERIOD_NIGHT = "night";
const PERIOD_LABELS = { [PERIOD_DAY]: "Ban ngày", [PERIOD_NIGHT]: "Ban đêm" };

/**
 * Loại cảnh báo có công tắc theo camera. periods = khung giờ mà công tắc có tác dụng.
 * Ban đêm, người lạ và người không có quyền đều gộp thành "Đột nhập ngoài giờ"; người che mặt cũng vậy.
 */
export const DETECTION_ALERTS = [
	{
		key: "unknownAlertEnabled",
		label: "Cảnh báo người lạ",
		code: "UNKNOWN_PERSON",
		periods: [PERIOD_DAY],
		hint: "Người không khớp khuôn mặt nào trong hệ thống đi vào vùng giám sát.",
	},
	{
		key: "unauthorizedAlertEnabled",
		label: "Cảnh báo không có quyền",
		code: "UNAUTHORIZED_PERSON",
		periods: [PERIOD_DAY],
		hint: "Người đã nhận diện được nhưng không có quyền vào khu vực này.",
	},
	{
		key: "intrusionAlertEnabled",
		label: "Đột nhập ngoài giờ",
		code: "PERSON_INTRUSION",
		periods: [PERIOD_NIGHT],
		hint: "Ban đêm, người lạ hoặc người không được miễn giờ giới nghiêm xuất hiện trong vùng giám sát.",
	},
	{
		key: "suspiciousMotionEnabled",
		label: "Chuyển động lạ",
		code: "SUSPICIOUS_MOVING_OBJECT",
		periods: [PERIOD_DAY, PERIOD_NIGHT],
		hint: "Có chuyển động trong vùng giám sát mà không thấy người (ngụy trang, vật thể lạ).",
	},
	{
		key: "tailgatingAlertEnabled",
		label: "Nghi ngờ người nấp",
		code: "TAILGATING_SUSPECTED",
		periods: [PERIOD_DAY, PERIOD_NIGHT],
		hint: "Chỉ bật ở camera mà mọi người đi qua đều phải nhận diện mặt.",
	},
	{
		key: "animalAlertEnabled",
		label: "Động vật xâm nhập",
		code: "ANIMAL_INTRUSION",
		periods: [PERIOD_DAY, PERIOD_NIGHT],
		hint: "Chó, mèo, chim... đi vào vùng giám sát.",
	},
	{
		key: "disguisedAlertEnabled",
		label: "Người hoá trang / che mặt",
		code: "DISGUISED_PERSON",
		periods: [PERIOD_DAY, PERIOD_NIGHT],
		hint: "Người ở gần camera nhưng không thấy mặt, hoặc mặc đồ thú. Tắt thì người che mặt được xét như người lạ. Ban đêm, người che mặt tính là Đột nhập ngoài giờ.",
	},
];

/** "Ban ngày" / "Ban đêm" / "Cả ngày lẫn đêm" */
export function alertPeriodsText(periods) {
	if (periods.length > 1) return "Cả ngày lẫn đêm";
	return PERIOD_LABELS[periods[0]] || "";
}

/**
 * Lý do một công tắc đang không có tác dụng dù được bật (null = có tác dụng).
 * settings: { aiEnabled, dayEnabled, nightEnabled }
 */
export function alertInactiveReason(alert, settings) {
	if (!settings) return null;
	if (settings.aiEnabled === false) return "Đang tắt Chạy AI";
	const periodOn = alert.periods.some((p) => (p === PERIOD_DAY ? settings.dayEnabled : settings.nightEnabled));
	if (periodOn) return null;
	return `Chỉ hiệu lực khi bật ${alert.periods.map((p) => PERIOD_LABELS[p]).join(" hoặc ")}`;
}

function scheduleText(settings) {
	if (settings.dayEnabled && settings.nightEnabled) return "Ban ngày + Ban đêm";
	if (settings.dayEnabled) return "Chỉ ban ngày";
	if (settings.nightEnabled) return "Chỉ ban đêm";
	return "Chưa bật khung giờ";
}

/**
 * Tóm tắt trạng thái phát hiện AI theo CÀI ĐẶT ĐÃ LƯU của camera (không suy đoán theo giờ hiện tại).
 * state: "on" (Chạy AI bật) | "off" (tắt Chạy AI).
 */
export function summarizeDetection(settings) {
	if (!settings) return null;
	const enabled = DETECTION_ALERTS.filter((a) => settings[a.key]).length;
	const alertText = `${enabled}/${DETECTION_ALERTS.length} cảnh báo`;
	if (settings.aiEnabled === false) {
		return { state: "off", headline: "Đã tắt Chạy AI", detail: "Chỉ xem trực tiếp và ghi hình, không phân tích", alertText };
	}
	return { state: "on", headline: "Chạy AI đang bật", detail: `${scheduleText(settings)} · ${alertText}`, alertText };
}
