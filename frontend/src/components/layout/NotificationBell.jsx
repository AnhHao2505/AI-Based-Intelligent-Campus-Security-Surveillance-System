import { useState, useEffect, useRef, useCallback } from "react";
import { useNavigate } from "react-router-dom";
import { Bell, BellOff, CheckCheck, Loader2 } from "lucide-react";
import { notificationService } from "../../services/notificationService";
import { formatDateTime } from "../../utils/formatDateTime";
import { navigateForNotification } from "../../utils/notificationNavigation";
import "../../styles/NotificationBell.css";

export default function NotificationBell({
	placement = "header",
	unreadCount = 0,
	userRole = "",
	isOpen = false,
	onOpenChange,
}) {
	const navigate = useNavigate();
	const wrapRef = useRef(null);

	const [filter, setFilter] = useState("unread"); // "unread" | "all"
	const [notifications, setNotifications] = useState([]);
	const [loading, setLoading] = useState(false);
	const [markingAll, setMarkingAll] = useState(false);
	const [errorMsg, setErrorMsg] = useState(null);

	const loadNotifications = useCallback(async () => {
		setLoading(true);
		setErrorMsg(null);
		try {
			const res = await notificationService.getMyNotifications({ page: 0, size: 20 });
			setNotifications(res?.content || []);
		} catch (err) {
			setErrorMsg(err?.message || "Không tải được thông báo.");
		} finally {
			setLoading(false);
		}
	}, []);

	useEffect(() => {
		if (isOpen) {
			loadNotifications();
		}
	}, [isOpen, loadNotifications]);

	useEffect(() => {
		if (!isOpen) return undefined;
		const handleOutsideClick = (e) => {
			if (wrapRef.current && !wrapRef.current.contains(e.target)) {
				onOpenChange?.(false);
			}
		};
		const handleKeyDown = (e) => {
			if (e.key === "Escape") {
				onOpenChange?.(false);
			}
		};
		document.addEventListener("mousedown", handleOutsideClick);
		document.addEventListener("keydown", handleKeyDown);
		return () => {
			document.removeEventListener("mousedown", handleOutsideClick);
			document.removeEventListener("keydown", handleKeyDown);
		};
	}, [isOpen, onOpenChange]);

	const handleToggle = (e) => {
		e.stopPropagation();
		onOpenChange?.(!isOpen);
	};

	const handleMarkAllAsRead = async () => {
		setMarkingAll(true);
		setErrorMsg(null);
		try {
			await notificationService.markAllAsRead();
			setNotifications((prev) => prev.map((item) => ({ ...item, isRead: true })));
			window.dispatchEvent(new CustomEvent("notification-updated"));
		} catch (err) {
			setErrorMsg(err?.message || "Không đánh dấu được tất cả là đã đọc.");
		} finally {
			setMarkingAll(false);
		}
	};

	const handleItemClick = async (notif) => {
		if (!notif.isRead) {
			setNotifications((prev) =>
				prev.map((item) => (item.id === notif.id ? { ...item, isRead: true } : item)),
			);
			try {
				await notificationService.markAsRead(notif.id);
				window.dispatchEvent(new CustomEvent("notification-updated"));
			} catch {
				// Silent fallback
			}
		}

		const result = navigateForNotification(notif, userRole, navigate);
		if (result?.infoMessage) {
			setErrorMsg(result.infoMessage);
			return;
		}
		onOpenChange?.(false);
	};

	const displayedList =
		filter === "unread"
			? notifications.filter((item) => !item.isRead)
			: notifications;

	return (
		<div className="notif-bell-wrap" ref={wrapRef}>
			<button
				type="button"
				className={`notif-bell-btn notif-bell-btn--${placement} ${isOpen ? "notif-bell-btn--active" : ""}`}
				onClick={handleToggle}
				aria-label="Thông báo"
				aria-expanded={isOpen}
				title="Thông báo"
			>
				<Bell size={15} />
				{unreadCount > 0 && (
					<span className="notif-bell-badge">
						{unreadCount > 9 ? "9+" : unreadCount}
					</span>
				)}
			</button>

			{isOpen && (
				<div
					className={`notif-popover notif-popover--${placement}`}
					role="dialog"
					aria-label="Hộp thư thông báo"
				>
					<div className="notif-popover__head">
						<span className="notif-popover__title">Thông báo</span>
						<button
							type="button"
							className="notif-popover__mark-all"
							onClick={handleMarkAllAsRead}
							disabled={markingAll || unreadCount === 0}
						>
							<CheckCheck size={13} />
							<span>{markingAll ? "Đang xử lý..." : "Đọc tất cả"}</span>
						</button>
					</div>

					<div className="notif-popover__tabs" role="tablist">
						<button
							type="button"
							role="tab"
							aria-selected={filter === "unread"}
							className={`notif-popover__tab ${filter === "unread" ? "notif-popover__tab--active" : ""}`}
							onClick={() => setFilter("unread")}
						>
							Chưa đọc ({unreadCount})
						</button>
						<button
							type="button"
							role="tab"
							aria-selected={filter === "all"}
							className={`notif-popover__tab ${filter === "all" ? "notif-popover__tab--active" : ""}`}
							onClick={() => setFilter("all")}
						>
							Tất cả
						</button>
					</div>

					{errorMsg && <div className="notif-popover__error">{errorMsg}</div>}

					<div className="notif-popover__list">
						{loading ? (
							<div className="notif-popover__empty">
								<Loader2 size={18} className="animate-spin" />
								<span>Đang tải thông báo...</span>
							</div>
						) : displayedList.length === 0 ? (
							<div className="notif-popover__empty">
								<BellOff size={20} />
								<span>
									{filter === "unread"
										? "Không có thông báo chưa đọc"
										: "Chưa có thông báo nào"}
								</span>
							</div>
						) : (
							displayedList.map((notif) => (
								<button
									key={notif.id}
									type="button"
									className={`notif-popover__item ${!notif.isRead ? "notif-popover__item--unread" : ""}`}
									onClick={() => handleItemClick(notif)}
								>
									<span
										className={`notif-popover__dot ${notif.isRead ? "notif-popover__dot--read" : ""}`}
									/>
									<div className="notif-popover__item-body">
										<span className="notif-popover__item-title">{notif.title}</span>
										<span className="notif-popover__item-msg">{notif.message}</span>
										<span className="notif-popover__item-time">
											{formatDateTime(notif.createdAt)}
										</span>
									</div>
								</button>
							))
						)}
					</div>

					<div className="notif-popover__footer">
						<button
							type="button"
							className="notif-popover__view-all"
							onClick={() => {
								onOpenChange?.(false);
								navigate("/notifications");
							}}
						>
							Xem tất cả thông báo
						</button>
					</div>
				</div>
			)}
		</div>
	);
}
