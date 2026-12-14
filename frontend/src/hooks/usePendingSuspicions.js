import { useCallback, useEffect, useRef, useState } from "react";
import { fetchSuspicions, SUSPICIONS_TOPIC } from "../services/suspicionService";
import { useStompSubscription } from "./useStompSubscription";
import { playSuspicionAlert } from "../utils/alertSound";
import { applyPendingUpdate, remainingMs } from "../utils/suspicionHelpers";

const PAGE_SIZE = 50;

/**
 * Danh sách nghi ngờ đang chờ xử lý, cập nhật qua /topic/suspicions (chỉ GUARD được subscribe).
 * @param {boolean} soundEnabled - có phát âm báo khi có nghi ngờ mới không
 */
export default function usePendingSuspicions(soundEnabled) {
	const [list, setList] = useState([]);
	const [error, setError] = useState("");
	const [now, setNow] = useState(() => Date.now());
	const knownIdsRef = useRef(new Set());
	const lastOverdueReloadRef = useRef(0);

	const reload = useCallback(
		() =>
			fetchSuspicions({ status: "PENDING", size: PAGE_SIZE })
				.then((page) => {
					const content = page?.content || [];
					content.forEach((s) => knownIdsRef.current.add(s.id));
					setList(content);
					setNow(Date.now());
					setError("");
				})
				.catch((e) => setError(e.message || "Không tải được danh sách nghi ngờ")),
		[],
	);

	useEffect(() => {
		reload();
		// Tin phát trong lúc mất kết nối đã mất -> tải lại
		window.addEventListener("icss-ws-reconnected", reload);
		return () => window.removeEventListener("icss-ws-reconnected", reload);
	}, [reload]);

	const apply = useCallback((updated) => {
		if (!updated?.id) return;
		setList((prev) => applyPendingUpdate(prev, updated));
		setNow(Date.now());
	}, []);

	useStompSubscription(SUSPICIONS_TOPIC, (updated) => {
		if (!updated?.id) return;
		if (updated.deleted === true || updated.status === "DELETED") {
			knownIdsRef.current.delete(updated.id);
			apply(updated);
			return;
		}
		const isNew = !knownIdsRef.current.has(updated.id);
		knownIdsRef.current.add(updated.id);
		apply(updated);
		if (isNew && updated.status === "PENDING" && soundEnabled) {
			playSuspicionAlert(updated.id).catch(() => {});
		}
	});

	// Đếm ngược thời gian còn lại; chỉ chạy khi có việc đang chờ
	useEffect(() => {
		if (list.length === 0) return undefined;
		const timer = setInterval(() => setNow(Date.now()), 1000);
		return () => clearInterval(timer);
	}, [list.length]);

	// Khi có bản ghi chạm 0:00, đồng bộ lại nếu job backend vừa tự nâng thành sự cố
	useEffect(() => {
		const hasOverdue = list.some((s) => remainingMs(s, now) === 0);
		if (!hasOverdue) return;
		if (now - lastOverdueReloadRef.current >= 5000) {
			lastOverdueReloadRef.current = now;
			reload();
		}
	}, [list, now, reload]);

	return { items: list, now, error, reload, apply };
}
