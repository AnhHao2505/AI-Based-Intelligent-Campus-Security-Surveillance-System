export const SUSPICION_TRIGGER_LABELS = {
	TRAILING: "Đi bám sát sau người có quyền",
	SWALLOWED: "Nấp kín sau lưng người có quyền",
	PEEL_OFF: "Tách ra từ sau người có quyền",
	OCCLUSION: "Đứng khuất sau người có quyền",
	SUDDEN_APPEARANCE: "Xuất hiện đột ngột giữa vùng giám sát",
};

export const SUSPICION_STATUS_LABELS = {
	PENDING: "Chờ xử lý",
	ESCALATED: "Đã nâng thành sự cố",
	DISMISSED: "Đã bỏ qua",
};

export function remainingMs(suspicion, now) {
	const expiresAt = Date.parse(suspicion?.expiresAt);
	return Number.isNaN(expiresAt) ? 0 : Math.max(0, expiresAt - now);
}

/** 9:05 — thời gian còn lại trước khi nghi ngờ tự nâng thành sự cố. */
export function formatRemaining(ms) {
	const total = Math.floor(ms / 1000);
	const minutes = Math.floor(total / 60);
	const seconds = String(total % 60).padStart(2, "0");
	return `${minutes}:${seconds}`;
}

/** Ghép một cập nhật từ WebSocket vào danh sách đang chờ (mới nhất đứng đầu). */
export function applyPendingUpdate(list, updated) {
	const rest = list.filter((item) => item.id !== updated.id);
	if (updated.status !== "PENDING") return rest;
	return [updated, ...rest].sort(
		(a, b) => Date.parse(b.detectedAt) - Date.parse(a.detectedAt),
	);
}
