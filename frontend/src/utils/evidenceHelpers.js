/**
 * Chuẩn hoá URL ảnh bằng chứng (MinIO HTTP URL, bucket/objectKey hoặc /api/media/...).
 */
export function formatEvidenceImageUrl(rawUrl) {
	if (!rawUrl) return "";
	const url = String(rawUrl).trim();
	if (url.startsWith("/api/media/")) return url;
	const minioMatch = url.match(/^https?:\/\/[^/]+(?::\d+)?\/([^/]+)\/(.+)$/);
	if (minioMatch) {
		const bucket = minioMatch[1];
		const path = minioMatch[2];
		return `/api/media/${bucket}/${path}`;
	}
	if (
		url.startsWith("security-evidence/") ||
		url.startsWith("face-profiles/")
	) {
		return `/api/media/${url}`;
	}
	return url;
}

/**
 * Chuyển timestamp (ms) sang chuỗi ngày địa phương YYYY-MM-DD để lọc kho ghi hình.
 */
export function toLocalYyyyMmDd(ms) {
	if (!Number.isFinite(ms)) return "";
	const d = new Date(ms);
	const year = d.getFullYear();
	const month = String(d.getMonth() + 1).padStart(2, "0");
	const day = String(d.getDate()).padStart(2, "0");
	return `${year}-${month}-${day}`;
}

/**
 * Định dạng nhãn Camera cho modal bằng chứng sự cố, tránh lặp mã camera (vd: CAM-0001 (CAM-0001) hoặc Camera-0001 (CAM-0001)).
 */
export function formatIncidentCameraDisplay(cameraName, cameraCode) {
	const name = String(cameraName || "").trim();
	const code = String(cameraCode || "").trim();
	if (!code) return name || "—";
	if (!name) return code;

	const upperName = name.toUpperCase();
	const upperCode = code.toUpperCase();
	if (
		upperName === upperCode ||
		upperName === "CAMERA GIÁM SÁT" ||
		upperName === "KHU VỰC CAMERA"
	) {
		return code;
	}

	const normName = upperName.replace(/^CAMERA[-_\s]*/, "").replace(/^CAM[-_\s]*/, "");
	const normCode = upperCode.replace(/^CAM[-_\s]*/, "");
	if (normName && normName === normCode) {
		return code;
	}

	if (upperName.includes(upperCode)) {
		return name;
	}

	return `${name} (${code})`;
}

/**
 * Tìm bản ghi video MP4 khớp thời điểm sự cố (ưu tiên đoạn phủ đúng detectedAt và loại SECURITY_EVENT).
 */
export function findMatchingRecording(recordings, detectedAtMs) {
	if (!Array.isArray(recordings) || recordings.length === 0) return null;
	if (!Number.isFinite(detectedAtMs)) return recordings[0];

	const covering = recordings.filter((rec) => {
		const start = rec?.startTime ? Date.parse(rec.startTime) : NaN;
		const end = rec?.endTime ? Date.parse(rec.endTime) : NaN;
		if (!Number.isFinite(start)) return false;
		const effectiveEnd = Number.isFinite(end) ? end : start + 60_000;
		return detectedAtMs >= start - 5_000 && detectedAtMs <= effectiveEnd + 5_000;
	});
	if (covering.length > 0) {
		return (
			covering.find((r) => r.eventType === "SECURITY_EVENT") || covering[0]
		);
	}

	let best = null;
	let bestDiff = Infinity;
	for (const rec of recordings) {
		const start = rec?.startTime ? Date.parse(rec.startTime) : NaN;
		if (!Number.isFinite(start)) continue;
		const diff = Math.abs(start - detectedAtMs);
		if (diff < bestDiff) {
			bestDiff = diff;
			best = rec;
		}
	}
	return bestDiff <= 30 * 60 * 1000 ? best : null;
}
