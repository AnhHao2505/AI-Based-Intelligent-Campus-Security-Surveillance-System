import { getAccessToken } from "./authService";
import { buildRoiUpdatePayload } from "../utils/roiUtils";
import { DETECTION_SETTINGS_EVENT } from "../utils/detectionStatus";

const API_BASE_URL =
	import.meta.env.VITE_API_BASE_URL || "http://localhost:8080";

function getHeaders() {
	const token = getAccessToken();
	return {
		"Content-Type": "application/json",
		...(token ? { Authorization: `Bearer ${token}` } : {}),
	};
}

async function request(url, options = {}) {
	const res = await fetch(`${API_BASE_URL}${url}`, {
		...options,
		headers: {
			...getHeaders(),
			...options.headers,
		},
	});

	if (!res.ok) {
		const error = await res
			.json()
			.catch(() => ({ message: "Yêu cầu thất bại" }));
		throw new Error(error.message || `Lỗi HTTP ${res.status}`);
	}

	if (res.status === 204) return null;
	const json = await res.json();
	if (
		json &&
		typeof json === "object" &&
		"httpCode" in json &&
		"message" in json
	) {
		if (json.data !== undefined && json.data !== null) {
			if (typeof json.data === "object" && !Array.isArray(json.data)) {
				json.data._message = json.message;
				json.data._httpCode = json.httpCode;
			}
			return json.data;
		}
		return { message: json.message, httpCode: json.httpCode, success: true };
	}
	return json;
}

export function fetchCameras({
	page = 0,
	size = 10,
	sort = "cameraCode,asc",
	search = "",
	status = "",
	operationalStatus = "",
}) {
	const params = new URLSearchParams({
		page: page.toString(),
		size: size.toString(),
	});
	if (sort) params.append("sort", sort);
	if (search) params.append("search", search);
	if (status) params.append("status", status);
	if (operationalStatus) params.append("operationalStatus", operationalStatus);

	return request(`/api/cameras?${params.toString()}`);
}

export function fetchCameraDetail(id) {
	return request(`/api/cameras/${id}`);
}

export function fetchNextCameraCode() {
	return request("/api/cameras/next-code");
}

export function createCamera(data) {
	return request("/api/cameras", {
		method: "POST",
		body: JSON.stringify(data),
	});
}

export function updateCamera(id, data) {
	return request(`/api/cameras/${id}`, {
		method: "PUT",
		body: JSON.stringify(data),
	});
}

export function decommissionCamera(id) {
	return request(`/api/cameras/${id}/decommission`, {
		method: "PATCH",
	});
}

export function reactivateCamera(id) {
	return request(`/api/cameras/${id}/reactivate`, {
		method: "PATCH",
	});
}

export function deleteCamera(id) {
	return request(`/api/cameras/${id}`, {
		method: "DELETE",
	});
}

export function upsertStreamConfig(id, data) {
	return request(`/api/cameras/${id}/stream-config`, {
		method: "PUT",
		body: JSON.stringify(data),
	});
}

export function fetchAllSimpleCameras() {
	return request("/api/cameras/all-simple");
}

export function startStream(cameraId) {
	return request(`/api/cameras/${cameraId}/stream/start`, { method: "POST" });
}

export function stopStream(cameraId) {
	return request(`/api/cameras/${cameraId}/stream/stop`, { method: "POST" });
}

/**
 * Yêu cầu bật/tắt On-Demand Cloud Stream Relay cho camera qua MQTT Control Plane.
 */
export function toggleCloudRelay(cameraCode, active = true) {
	const params = new URLSearchParams({
		cameraCode: cameraCode || "",
		active: String(Boolean(active)),
	});
	return request(`/api/cameras/stream/cloud-relay?${params.toString()}`, {
		method: "POST",
	});
}

export function connectStream(cameraId) {
	return request(`/api/cameras/${cameraId}/connect`, { method: "POST" });
}

export function testConnection(cameraId, data) {
	return request(`/api/cameras/${cameraId}/test-connection`, {
		method: "POST",
		body: data ? JSON.stringify(data) : undefined,
	});
}

export function updateRoiGeometry(cameraId, roiGeometry, snapshotMeta) {
	return request(`/api/cameras/${cameraId}/roi`, {
		method: "PUT",
		body: JSON.stringify(buildRoiUpdatePayload(roiGeometry, snapshotMeta)),
	});
}

export function updateCameraMapLocation(
	cameraId,
	{ longitude, latitude, building = null, floorOrder = null },
) {
	return request(`/api/cameras/${cameraId}/map-location`, {
		method: "PATCH",
		body: JSON.stringify({
			longitude,
			latitude,
			building,
			floorOrder,
		}),
	});
}

export function clearCameraMapLocation(cameraId) {
	return request(`/api/cameras/${cameraId}/map-location`, {
		method: "DELETE",
	});
}

/**
 * Lấy token xác thực ngắn hạn để mở luồng video live-annotated từ AI Service.
 */
export function getAnnotatedStreamToken(cameraCode, { signal } = {}) {
	return request(
		`/api/cameras/${encodeURIComponent(cameraCode)}/annotated-stream-token`,
		{
			method: "POST",
			signal,
		},
	);
}

/**
 * Lấy danh sách các đoạn DVR liên tục hiện có trên MediaMTX cho camera.
 */
export function fetchDvrSegments(cameraCode, { startMs, endMs } = {}) {
	const params = new URLSearchParams();
	if (startMs != null) params.set("startMs", String(Math.floor(startMs)));
	if (endMs != null) params.set("endMs", String(Math.floor(endMs)));
	const qs = params.toString();
	return request(
		`/api/cameras/${encodeURIComponent(cameraCode)}/dvr/segments${qs ? `?${qs}` : ""}`,
	);
}

/**
 * Tạo URL streaming fMP4 DVR từ MediaMTX Playback qua Backend proxy kèm HMAC stream token.
 */
export function buildDvrStreamUrl(cameraCode, { startMs, durationSec = 1800, path, token }) {
	const params = new URLSearchParams({
		startMs: String(Math.floor(startMs)),
		duration: String(durationSec),
		token: String(token || ""),
	});
	if (path) {
		params.set("path", path);
	}
	return `${API_BASE_URL}/api/cameras/${encodeURIComponent(cameraCode)}/dvr/stream?${params.toString()}`;
}

/**
 * Fallback đọc danh sách đoạn DVR trực tiếp từ MediaMTX Playback Server (:9996/list)
 * khi Backend chạy trên Cloud (Railway) không thể kết nối ngược về MediaMTX local.
 */
export async function fetchDirectDvrSegments(playbackBaseUrl, streamPath, token) {
	const base = String(playbackBaseUrl || "").trim().replace(/\/+$/, "");
	const cleanPath = String(streamPath || "").trim().replace(/^\/+|\/+$/g, "").toLowerCase();
	if (!base || !cleanPath || !token) {
		return { streamPath: cleanPath, segments: [] };
	}

	const tryPath = async (targetPath) => {
		const url = `${base}/list?path=${encodeURIComponent(targetPath)}&token=${encodeURIComponent(token)}`;
		const res = await fetch(url);
		if (!res.ok) return [];
		const rawList = await res.json();
		if (!Array.isArray(rawList)) return [];
		return rawList
			.map((item) => {
				const startMs = Date.parse(item?.start);
				const durSec = Number(item?.duration);
				if (!Number.isFinite(startMs) || !Number.isFinite(durSec) || durSec <= 0) {
					return null;
				}
				return {
					startMs,
					endMs: startMs + Math.round(durSec * 1000),
					durationSec: durSec,
				};
			})
			.filter(Boolean);
	};

	let segments = await tryPath(cleanPath);
	let resolvedPath = cleanPath;
	if (segments.length === 0 && !cleanPath.endsWith("_main")) {
		const mainPath = `${cleanPath}_main`;
		const mainSegments = await tryPath(mainPath);
		if (mainSegments.length > 0) {
			segments = mainSegments;
			resolvedPath = mainPath;
		}
	}
	return { streamPath: resolvedPath, segments };
}

/**
 * Tạo URL streaming fMP4 trực tiếp từ MediaMTX Playback Server (:9996/get) kèm token.
 */
export function buildDirectDvrStreamUrl(playbackBaseUrl, { path, startMs, durationSec = 1800, token }) {
	const base = String(playbackBaseUrl || "").trim().replace(/\/+$/, "");
	const params = new URLSearchParams({
		path: String(path || "").trim(),
		start: new Date(Math.floor(startMs)).toISOString(),
		duration: Number(durationSec).toFixed(3),
		format: "fmp4",
		token: String(token || ""),
	});
	return `${base}/get?${params.toString()}`;
}

/** V178: cài đặt phát hiện của camera (ADMIN / FACILITY_MANAGER xem). */
export function fetchDetectionSettings(cameraId) {
	return request(`/api/cameras/${cameraId}/detection-settings`);
}

/** V178: ADMIN lưu cài đặt phát hiện (gửi đủ mọi trường). */
export async function updateDetectionSettings(cameraId, data) {
	const saved = await request(`/api/cameras/${cameraId}/detection-settings`, {
		method: "PUT",
		body: JSON.stringify(data),
	});
	// Báo cho mọi nơi đang hiển thị cài đặt này (vd thẻ "Trạng thái phát hiện AI") cập nhật ngay, không chờ tải lại
	if (typeof window !== "undefined" && saved) {
		window.dispatchEvent(new CustomEvent(DETECTION_SETTINGS_EVENT, { detail: saved }));
	}
	return saved;
}
