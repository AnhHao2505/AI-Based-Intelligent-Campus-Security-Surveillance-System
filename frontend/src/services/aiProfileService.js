import { apiDelete, apiFetch, apiGet, apiPost } from '../api/apiClient';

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
 * G4 P2+P3: đổi model thì gửi thêm modelId + classPolicies [{class_name, action}].
 * @param {{baseVersionNo: number, params: Object, password: string, reason: string, modelId?: string, classPolicies?: Array}} body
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

// ------------------------------------------------------------------ G4 P2+P3: model AI (chỉ ADMIN)

/**
 * Danh sách model AI (mới nhất trước), kèm trạng thái, số version dùng, kết quả kiểm tra gần nhất.
 * @returns {Promise<Array<Object>>} AiModelDetailResponse[]
 */
export async function listAiModels({ signal } = {}) {
  return apiGet('/api/ai-profile/models', { signal });
}

/**
 * Tải model (.onnx / .pt) lên (multipart: file, name, note). Lỗi: VALIDATION_ERROR {file|name|note},
 * AI_MODEL_DUPLICATE {existingModelId, existingModelName}, AI_MODEL_STORAGE_ERROR.
 * @param {{file: File, name?: string, note?: string}} input
 * @returns {Promise<{model: Object, rpcDispatched: boolean, targetEdgeId: string|null, _message?: string}>}
 */
export async function uploadAiModel({ file, name, note, onProgress }) {
  const formData = new FormData();
  formData.append('file', file);
  if (name && name.trim()) formData.append('name', name.trim());
  if (note && note.trim()) formData.append('note', note.trim());
  // apiClient gắn Bearer và xử lý phản hồi; XHR cung cấp tiến trình gửi multipart.
  const transport = (url, { method, headers, body }) => new Promise((resolve, reject) => {
    const request = new XMLHttpRequest();
    request.open(method, url);
    Object.entries(headers).forEach(([key, value]) => request.setRequestHeader(key, value));
    request.upload.onprogress = (event) => {
      if (event.lengthComputable) onProgress?.(Math.round(100 * event.loaded / event.total));
    };
    request.onload = () => resolve({
      status: request.status,
      ok: request.status >= 200 && request.status < 300,
      json: async () => JSON.parse(request.responseText),
    });
    request.onerror = request.onabort = request.ontimeout = () => reject(new Error('Không gửi được file model.'));
    request.send(body);
  });
  return apiFetch('/api/ai-profile/models', { method: 'POST', body: formData, transport });
}

/**
 * Xoá model (không xoá được model dựng sẵn / đang được version dùng: AI_MODEL_IN_USE).
 * @param {string} id
 * @returns {Promise<Object>} AiModelDetailResponse sau khi xoá (RETIRED)
 */
export async function deleteAiModel(id) {
  return apiDelete(`/api/ai-profile/models/${encodeURIComponent(id)}`);
}

/**
 * Gửi lại lệnh chuyển đổi / kiểm tra model cho thiết bị biên. Lỗi: AI_MODEL_BUSY, AI_MODEL_NO_EDGE_ONLINE,
 * AI_MODEL_ALREADY_CONVERTED {convertedModelId}, AI_MODEL_BUILT_IN, AI_MODEL_RETIRED.
 * @param {string} id
 * @returns {Promise<{model: Object, rpcDispatched: boolean, targetEdgeId: string|null}>}
 */
export async function revalidateAiModel(id) {
  return apiPost(`/api/ai-profile/models/${encodeURIComponent(id)}/revalidate`);
}

export default {
  getActiveAiProfile,
  listAiProfileVersions,
  getAiProfileVersion,
  createAiProfileVersion,
  rollbackAiProfileVersion,
  getAiProfileRuntimeStatus,
  republishAiProfile,
  listAiModels,
  uploadAiModel,
  deleteAiModel,
  revalidateAiModel,
};
