/**
 * Kiểm mật khẩu mới ở client theo chính sách backend trả về (GET /api/auth/password-policy).
 * Cùng quy tắc AuthService.validateNewPassword: đếm theo code point, chữ cái / chữ số Unicode.
 * Không viết cứng con số: chưa tải được chính sách thì không kiểm trước, để backend kiểm.
 */

/**
 * Gợi ý cho ô "Mật khẩu mới".
 * @param {{minLength: number, requireLetterAndDigit: boolean}|null} policy
 * @returns {string}
 */
export function passwordPolicyHint(policy) {
	return policy
		? `Tối thiểu ${policy.minLength} ký tự${policy.requireLetterAndDigit ? ", có chữ và số" : ""}`
		: "Nhập mật khẩu mới";
}

/**
 * Câu lỗi nếu mật khẩu chưa đạt chính sách, null nếu đạt hoặc chưa có chính sách.
 * @param {string} value
 * @param {{minLength: number, requireLetterAndDigit: boolean}|null} policy
 * @returns {string|null}
 */
export function passwordPolicyError(value, policy) {
	if (!policy) return null;
	const text = value || "";
	const length = Array.from(text).length;
	const missingLetterOrDigit = policy.requireLetterAndDigit && !(/\p{L}/u.test(text) && /\p{Nd}/u.test(text));
	if (length < policy.minLength || missingLetterOrDigit) {
		return `Mật khẩu mới phải có ít nhất ${policy.minLength} ký tự${policy.requireLetterAndDigit ? ", gồm cả chữ cái và chữ số" : ""}.`;
	}
	return null;
}
