/**
 * Đánh dấu một thông báo là đã đọc trong mảng state hiện có.
 */
export function markNotificationItemRead(items, id) {
	return items.map((item) =>
		item.id === id && !item.isRead ? { ...item, isRead: true } : item,
	);
}

/**
 * Khôi phục trạng thái chưa đọc nếu API markAsRead thất bại.
 */
export function revertNotificationItemRead(items, id) {
	return items.map((item) =>
		item.id === id && item.isRead ? { ...item, isRead: false } : item,
	);
}

/**
 * Đánh dấu một thông báo là đã đọc (optimistic + chống gọi trùng khi hover/click lặp lại).
 */
export async function markNotificationReadOnce(
	notif,
	{
		setNotifications,
		inFlightIdsRef,
		service,
		eventTarget = typeof window !== "undefined" ? window : null,
	},
) {
	if (!notif?.id || notif.isRead || !service?.markAsRead) return false;
	const inFlight = inFlightIdsRef?.current;
	if (inFlight?.has(notif.id)) return false;

	inFlight?.add(notif.id);
	setNotifications((prev) => markNotificationItemRead(prev, notif.id));

	try {
		await service.markAsRead(notif.id);
		if (eventTarget && typeof CustomEvent === "function") {
			eventTarget.dispatchEvent(new CustomEvent("notification-updated"));
		}
		return true;
	} catch {
		setNotifications((prev) => revertNotificationItemRead(prev, notif.id));
		return false;
	} finally {
		inFlight?.delete(notif.id);
	}
}
