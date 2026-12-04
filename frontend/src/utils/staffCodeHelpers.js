import { ROLES } from "../constants/roles.js";

export const STAFF_CODE_PREFIX_BY_ROLE = {
	[ROLES.FACILITY_MANAGER]: "FM",
	[ROLES.GUARD]: "SO",
};

/**
 * Trả về tiền tố cố định của mã cán bộ theo quyền hạn ("FM" hoặc "SO").
 */
export function getStaffCodePrefix(role) {
	return STAFF_CODE_PREFIX_BY_ROLE[role] || "SO";
}

/**
 * Chỉ giữ lại tối đa 3 chữ số cho phần đuôi mã cán bộ.
 */
export function sanitizeStaffCodeSuffix(rawValue) {
	return String(rawValue ?? "")
		.replace(/\D/g, "")
		.slice(0, 3);
}

/**
 * Kiểm tra phần 3 chữ số phía sau của mã cán bộ (001–999 hoặc 000–999 đủ 3 chữ số).
 */
export function validateStaffCodeSuffix(rawValue) {
	const suffix = String(rawValue ?? "").trim();
	if (!suffix) {
		return "Mã cán bộ là bắt buộc";
	}
	if (!/^\d{3}$/.test(suffix)) {
		return "Vui lòng nhập đủ 3 chữ số phía sau (ví dụ: 001)";
	}
	return null;
}

/**
 * Ghép tiền tố cố định và 3 chữ số thành mã cán bộ viết liền (ví dụ: FM001, SO001).
 */
export function buildStaffUserCode(role, rawSuffix) {
	return `${getStaffCodePrefix(role)}${sanitizeStaffCodeSuffix(rawSuffix)}`;
}
