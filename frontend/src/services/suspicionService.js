import { apiGet, apiPost } from "../api/apiClient";

export const SUSPICIONS_TOPIC = "/topic/suspicions";

/**
 * V180: nghi ngờ người nấp sau người có quyền.
 * @param {{ status?: string, cameraId?: string, page?: number, size?: number }} params
 * @returns {Promise<{content: Array, totalElements: number, totalPages: number}>}
 */
export function fetchSuspicions({ status, cameraId, page = 0, size = 20 } = {}) {
	const query = new URLSearchParams({ page: String(page), size: String(size) });
	if (status) query.set("status", status);
	if (cameraId) query.set("cameraId", cameraId);
	return apiGet(`/api/suspicions?${query.toString()}`);
}

export function escalateSuspicion(id) {
	return apiPost(`/api/suspicions/${encodeURIComponent(id)}/escalate`);
}

export function dismissSuspicion(id, reason) {
	return apiPost(`/api/suspicions/${encodeURIComponent(id)}/dismiss`, { reason });
}
