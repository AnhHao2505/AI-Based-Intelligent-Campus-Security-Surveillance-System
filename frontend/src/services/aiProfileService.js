import { apiGet, apiPost } from '../api/apiClient';

/**
 * Service AI Profile có version (G4 P1) — /api/ai-profile.
 * ADMIN và FACILITY_MANAGER đọc; chỉ ADMIN tạo version / rollback / gửi lại cấu hình.
 * Lỗi nghiệp vụ: Error có .status, .code (AI_PROFILE_VERSION_CONFLICT, AI_PROFILE_PASSWORD_INVALID,
 * AI_PROFILE_NO_CHANGE, VALIDATION_ERROR...) và .data (body lỗi; map theo ô nằm ở .data.data), xem aiProfileHelpers.mapAiProfileError.
 */

/**
 * Version đang ACTIVE kèm model và danh sách tham số (giá trị + khoảng hợp lệ + nhãn + tooltip + editable).
 * @returns {Promise<Object>} AiProfileVersionResponse
 */
export async function getActiveAiProfile() {
  return apiGet('/api/ai-profile/active');
}

/**
 * Lịch sử version, mới nhất trước.
 * @param {{page?: number, size?: number}} params
 * @returns {Promise<Object>} Page<AiProfileVersionSummaryResponse>
 */
export async function listAiProfileVersions({ page = 0, size = 10 } = {}) {
  const query = new URLSearchParams({ page: String(page), size: String(size) });
  return apiGet(`/api/ai-profile/versions?${query.toString()}`);
}

/**
 * Chi tiết một version kèm khác biệt với version liền trước.
 * @param {number} versionNo
 * @returns {Promise<{version: Object, previousVersionNo: number|null, diff: Array}>}
 */
export async function getAiProfileVersion(versionNo) {
  return apiGet(`/api/ai-profile/versions/${encodeURIComponent(versionNo)}`);
}

/**
 * Lưu thành version mới (ADMIN). Chỉ gửi các tham số muốn đổi; baseVersionNo là version người sửa đang xem.
 * @param {{baseVersionNo: number, params: Object, password: string, reason: string}} body
 * @returns {Promise<Object>} AiProfileVersionResponse của version vừa tạo
 */
export async function createAiProfileVersion(body) {
  return apiPost('/api/ai-profile/versions', body);
}

/**
 * Khôi phục tham số của một version cũ thành version mới (ADMIN).
 * @param {number} versionNo version cần khôi phục
 * @param {{baseVersionNo: number, password: string, reason: string}} body
 * @returns {Promise<Object>} AiProfileVersionResponse của version mới
 */
export async function rollbackAiProfileVersion(versionNo, body) {
  return apiPost(`/api/ai-profile/versions/${encodeURIComponent(versionNo)}/rollback`, body);
}

/**
 * Trạng thái áp dụng version ACTIVE trên từng camera đang hoạt động.
 * @returns {Promise<Object>} AiProfileRuntimeStatusResponse
 */
export async function getAiProfileRuntimeStatus() {
  return apiGet('/api/ai-profile/runtime-status');
}

/**
 * Gửi lại cấu hình AI Profile cho thiết bị biên (ADMIN).
 * @returns {Promise<{versionNo: number, published: boolean}>}
 */
export async function republishAiProfile() {
  return apiPost('/api/ai-profile/republish');
}

export default {
  getActiveAiProfile,
  listAiProfileVersions,
  getAiProfileVersion,
  createAiProfileVersion,
  rollbackAiProfileVersion,
  getAiProfileRuntimeStatus,
  republishAiProfile,
};
