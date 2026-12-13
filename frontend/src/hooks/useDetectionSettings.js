import { useEffect, useState } from "react";
import { fetchDetectionSettings } from "../services/cameraService";
import { DETECTION_SETTINGS_EVENT } from "../utils/detectionStatus";

/** Tự làm mới: bắt thay đổi của người khác và chuyển khung giờ ngày / đêm khi màn hình đang mở. */
const REFRESH_MS = 30_000;

/**
 * Cài đặt phát hiện của một camera, luôn bám theo thực tế:
 * - cập nhật ngay khi ADMIN lưu ở tab "Cài đặt phát hiện" (sự kiện DETECTION_SETTINGS_EVENT),
 * - tải lại khi quay lại tab trình duyệt / cửa sổ và mỗi REFRESH_MS giây khi đang hiển thị,
 * - `now` đổi theo để thẻ tóm tắt tự chuyển "ban ngày" <-> "ban đêm".
 * Lỗi tải lại giữ nguyên số liệu đã có, chỉ báo `error` khi chưa có gì để hiện.
 */
export default function useDetectionSettings(cameraId) {
	const [settings, setSettings] = useState(null);
	const [error, setError] = useState(false);
	const [now, setNow] = useState(() => new Date());

	useEffect(() => {
		setSettings(null);
		setError(false);
		if (!cameraId) return undefined;

		let cancelled = false;
		const load = () => {
			fetchDetectionSettings(cameraId)
				.then((data) => {
					if (cancelled) return;
					setSettings(data || null);
					setError(false);
				})
				.catch(() => {
					if (!cancelled) setError(true);
				});
		};
		const refresh = () => {
			if (document.visibilityState !== "visible") return;
			setNow(new Date());
			load();
		};
		const onSaved = (event) => {
			const saved = event.detail;
			if (saved && String(saved.cameraId) === String(cameraId)) {
				setSettings(saved);
				setError(false);
				setNow(new Date());
			}
		};

		load();
		const timer = setInterval(refresh, REFRESH_MS);
		document.addEventListener("visibilitychange", refresh);
		window.addEventListener("focus", refresh);
		window.addEventListener(DETECTION_SETTINGS_EVENT, onSaved);
		return () => {
			cancelled = true;
			clearInterval(timer);
			document.removeEventListener("visibilitychange", refresh);
			window.removeEventListener("focus", refresh);
			window.removeEventListener(DETECTION_SETTINGS_EVENT, onSaved);
		};
	}, [cameraId]);

	return { settings, error, now };
}
