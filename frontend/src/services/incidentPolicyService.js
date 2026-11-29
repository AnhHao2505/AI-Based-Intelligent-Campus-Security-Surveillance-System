import { apiGet, apiPut } from "../api/apiClient";

/**
 * Lấy luật mức độ sự cố (chỉ ADMIN)
 * GET /api/incident-severity-rules
 */
export async function getSeverityRules() {
	return apiGet("/api/incident-severity-rules");
}

/**
 * Sửa mức độ của một luật (chỉ ADMIN). data = { severity, version }
 * PUT /api/incident-severity-rules/{id}
 */
export async function updateSeverityRule(id, data) {
	return apiPut(`/api/incident-severity-rules/${id}`, data);
}

/**
 * Lấy chính sách phân phối sự cố theo mức (chỉ ADMIN)
 * GET /api/incident-dispatch-policies
 */
export async function getDispatchPolicies() {
	return apiGet("/api/incident-dispatch-policies");
}

/**
 * Sửa chính sách của một mức (chỉ ADMIN).
 * data = { step1Size, step1TimeoutSeconds, escalateFmMinutes, notifyFmImmediately, version }
 * PUT /api/incident-dispatch-policies/{severity}
 */
export async function updateDispatchPolicy(severity, data) {
	return apiPut(`/api/incident-dispatch-policies/${severity}`, data);
}
