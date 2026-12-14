/**
 * Quy tắc lý do của ba thao tác AI Profile: lưu version, đổi model, rollback (thay cho bước nhập mật khẩu). Cùng quy tắc ký tự với backend
 * (validation/ReasonCharacters.java); backend là nơi quyết định, đây chỉ để khoá nút và báo lỗi sớm.
 * Độ dài KHÔNG viết cứng: lấy từ useReasonLimits() (REASON_MIN_LENGTH / REASON_MAX_LENGTH).
 */

/** Giữ khớp ReasonCharacters.MESSAGE ở backend. */
export const REASON_CHARACTERS_MESSAGE =
	"Lý do chỉ được dùng chữ cái, chữ số, dấu cách và các dấu . , ; : ! ? ( ) - _ / ' \" % + #; không được xuống dòng, không được có < > \\ và phải có ít nhất một chữ cái hoặc chữ số";

const ALLOWED = /^[\p{L}\p{M}\p{Nd} .,;:!?()\-_/'"%+#]*$/u;
const LETTER_OR_DIGIT = /[\p{L}\p{Nd}]/u;

/**
 * Kiểm ký tự trên chuỗi gốc (không trim trước, để "\n" ở cuối không bị trim che mất).
 * @param {string} reason
 * @returns {boolean}
 */
export function hasValidReasonCharacters(reason) {
	if (typeof reason !== "string" || reason.length === 0) return false;
	return ALLOWED.test(reason) && LETTER_OR_DIGIT.test(reason);
}

/**
 * Lỗi của ô lý do khi đổi model; null = hợp lệ.
 * Thứ tự: trống -> chưa báo lỗi (nút vẫn khoá); sai ký tự; sai độ dài (chỉ khi đã đọc được giới hạn từ backend).
 * @param {string} reason
 * @param {{ min: number, max: number, loaded: boolean }} limits kết quả useReasonLimits()
 * @param {string} [subject] chủ ngữ câu lỗi độ dài, khớp backend: "Lý do thay đổi" (lưu / đổi model), "Lý do khôi phục" (rollback)
 * @returns {string|null}
 */
export function switchReasonError(reason, limits, subject = "Lý do thay đổi") {
	const raw = reason || "";
	if (raw.trim().length === 0) return null;
	if (!hasValidReasonCharacters(raw)) return REASON_CHARACTERS_MESSAGE;
	if (limits?.loaded) {
		const length = raw.trim().length;
		if (length < limits.min || length > limits.max) {
			return `${subject} phải có từ ${limits.min} đến ${limits.max} ký tự (hiện có ${length}).`;
		}
	}
	return null;
}

/**
 * Nút xác nhận (lưu version, đổi model, rollback) chỉ mở khi lý do không trống và không có lỗi.
 * @param {string} reason
 * @param {{ min: number, max: number, loaded: boolean }} limits
 * @returns {boolean}
 */
export function isSwitchReasonValid(reason, limits) {
	return (reason || "").trim().length > 0 && switchReasonError(reason, limits) === null;
}
