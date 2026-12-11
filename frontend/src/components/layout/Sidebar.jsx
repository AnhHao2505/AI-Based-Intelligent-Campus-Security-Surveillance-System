import { useState, useEffect, useRef, useCallback, useMemo } from "react";
import { NavLink, useLocation } from "react-router-dom";
import {
	LayoutDashboard,
	MapPin,
	ShieldAlert,
	KeyRound,
	ClipboardCheck,
	Users,
	Sun,
	Moon,
	LogOut,
	History,
	ChevronDown,
	Pin,
	PinOff,
	CalendarClock,
	CalendarDays,
	Sliders,
	ShieldCheck,
	Tag,
	UserPlus,
	Camera,
	Film,
	FileText,
	UserRound,
	UserSearch,
} from "lucide-react";
import { ROLES, ROLE_SHORT_LABELS } from "../../constants/roles";
import { useTheme } from "../../context/ThemeContext";
import { notificationService } from "../../services/notificationService";
import { guestVisitService } from "../../services/guestVisitService";
import {
	applyTabOrder,
	buildHeadbarStorageKey,
	readStoredTabOrder,
	swapTabKeys,
	writeStoredTabOrder,
} from "../../utils/headbarOrder";
import FptBrandLogo from "../common/FptBrandLogo";
import NotificationBell from "./NotificationBell";
import "../../styles/Sidebar.css";

const HOLD_DELAY_MS = 220;
const HOLD_MOVE_CANCEL_PX = 10;

export default function Sidebar({ user, onLogout, onLayoutChange }) {
	const { theme, toggleTheme } = useTheme();
	const { pathname } = useLocation();

	const [unreadCount, setUnreadCount] = useState(0);
	const [bellOpen, setBellOpen] = useState(false);
	const [isOpen, setIsOpen] = useState(false);
	const [isPinned, setIsPinned] = useState(false);
	const [isTwoRow, setIsTwoRow] = useState(false);
	const [heldKey, setHeldKey] = useState(null);
	const [dropTargetKey, setDropTargetKey] = useState(null);
	const closeTimerRef = useRef(null);
	const headbarRef = useRef(null);
	const navRef = useRef(null);
	const holdTimerRef = useRef(null);
	const pointerStartRef = useRef(null);
	const heldKeyRef = useRef(null);
	const bellOpenRef = useRef(false);
	bellOpenRef.current = bellOpen;
	const dropTargetKeyRef = useRef(null);
	const suppressClickRef = useRef(false);

	const clearCloseTimer = useCallback(() => {
		if (closeTimerRef.current) {
			clearTimeout(closeTimerRef.current);
			closeTimerRef.current = null;
		}
	}, []);

	const openHeadbar = useCallback(() => {
		clearCloseTimer();
		setIsOpen(true);
	}, [clearCloseTimer]);

	const scheduleClose = useCallback(() => {
		if (isPinned || heldKeyRef.current || bellOpenRef.current) return;
		clearCloseTimer();
		closeTimerRef.current = setTimeout(() => {
			setIsOpen(false);
			closeTimerRef.current = null;
		}, 240);
	}, [isPinned, clearCloseTimer]);

	useEffect(() => {
		return () => clearCloseTimer();
	}, [clearCloseTimer]);

	// Close on touch/narrow navigation when unpinned
	useEffect(() => {
		if (!isPinned && window.matchMedia?.("(hover: none)")?.matches) {
			setIsOpen(false);
		}
	}, [pathname, isPinned]);

	useEffect(() => {
		let isMounted = true;

		const fetchUnread = async () => {
			try {
				if (!user) return;
				const res = await notificationService.getUnreadCount();
				if (isMounted) {
					setUnreadCount(res?.count ?? 0);
				}
			} catch {
				// Silent poll error
			}
		};

		fetchUnread();
		const intervalId = setInterval(fetchUnread, 60000);

		const handleUpdate = () => fetchUnread();
		window.addEventListener("notification-updated", handleUpdate);

		return () => {
			isMounted = false;
			clearInterval(intervalId);
			window.removeEventListener("notification-updated", handleUpdate);
		};
	}, [user]);

	const getInitials = (name) => {
		if (!name) return "U";
		return name
			.split(" ")
			.map((n) => n[0])
			.slice(0, 2)
			.join("")
			.toUpperCase();
	};

	const userRole = user?.role || user?.role_type || "";
	const isAdmin = userRole === ROLES.ADMIN;
	const isFacilityManager = userRole === ROLES.FACILITY_MANAGER;
	const isNormalUser = userRole === ROLES.NORMAL_USER;
	const isGuard =
		userRole === ROLES.GUARD ||
		userRole === "GUARD" ||
		userRole === "INTERNAL_GUARD" ||
		userRole === "OUTSOURCED_GUARD";

	// BR-GV-01: người dùng thường chỉ thấy "Khách của tôi" khi đủ cấp mời khách (GUEST_HOST_MIN_LEVEL), hỏi /eligibility
	const [canHostGuests, setCanHostGuests] = useState(false);
	useEffect(() => {
		if (!isNormalUser) return undefined;
		let active = true;
		guestVisitService
			.getEligibility()
			.then((data) => {
				if (active) setCanHostGuests(data?.canHost === true);
			})
			.catch(() => {
				if (active) setCanHostGuests(false);
			});
		return () => {
			active = false;
		};
	}, [isNormalUser, user]);

	const navItems = useMemo(() => {
		if (isNormalUser) {
			return [
				{ to: "/access-requests", label: "Yêu cầu truy cập", Icon: KeyRound },
				{
					to: "/access-history",
					label: "Lịch sử vào khu vực của tôi",
					Icon: History,
				},
				...(canHostGuests
					? [{ to: "/guest-visits", label: "Khách của tôi", Icon: UserPlus }]
					: []),
			];
		}

		const items = [
			{ to: "/dashboard", label: "Tổng quan", Icon: LayoutDashboard },
		];

		if (isGuard) {
			items.push(
				{ to: "/guard", label: "Trung tâm Giám sát", Icon: ShieldAlert },
				{ to: "/suspicions", label: "Nghi ngờ người nấp", Icon: UserSearch },
				{ to: "/recordings", label: "Kho lưu trữ ghi hình", Icon: Film },
				{ to: "/admin/reports", label: "Báo cáo an ninh", Icon: FileText },
			);
		}

		if (isFacilityManager) {
			items.push(
				{
					to: "/admin/access-requests",
					label: "Phê duyệt yêu cầu",
					Icon: ClipboardCheck,
				},
				{ to: "/admin/areas", label: "Khuôn viên", Icon: MapPin },
				{
					to: "/admin/access-history",
					label: "Lịch sử vào khu vực và sự cố",
					Icon: History,
				},
				{ to: "/suspicions", label: "Nghi ngờ người nấp", Icon: UserSearch },
				{
					to: "/admin/guard-teams",
					label: "Quản lý Đội bảo vệ",
					Icon: CalendarClock,
				},
				{
					to: "/fm/access-levels",
					label: "Cấp truy cập người dùng",
					Icon: ShieldCheck,
				},
				{ to: "/admin/events", label: "Quản lý sự kiện", Icon: CalendarDays },
				{ to: "/guest-visits", label: "Khách của tôi", Icon: UserPlus },
				{ to: "/admin/reports", label: "Báo cáo an ninh", Icon: FileText },
				{ to: "/admin/audit-logs", label: "Nhật ký kiểm toán", Icon: History },
			);
		}

		if (isAdmin) {
			items.push(
				{ to: "/admin/areas", label: "Quản lý khuôn viên", Icon: MapPin },
				{ to: "/admin/accounts", label: "Quản lý tài khoản", Icon: Users },
				{
					to: "/admin/access-history",
					label: "Lịch sử vào khu vực và sự cố",
					Icon: History,
				},
				{ to: "/suspicions", label: "Nghi ngờ người nấp", Icon: UserSearch },
				{ to: "/recordings", label: "Kho lưu trữ ghi hình", Icon: Film },
				{ to: "/admin/reports", label: "Báo cáo an ninh", Icon: FileText },
				{ to: "/admin/events", label: "Quản lý sự kiện", Icon: CalendarDays },
				{ to: "/admin/guest-photos", label: "Ảnh khách", Icon: Camera },
				{
					to: "/admin/system-configurations",
					label: "Cấu hình hệ thống",
					Icon: Sliders,
				},
				{ to: "/admin/reason-catalogs", label: "Danh mục lý do", Icon: Tag },
				{ to: "/admin/audit-logs", label: "Nhật ký kiểm toán", Icon: History },
			);
		}

		return items;
	}, [isNormalUser, isGuard, isAdmin, isFacilityManager, canHostGuests]);

	const storageKey = buildHeadbarStorageKey(user?.id, userRole);
	const [orderState, setOrderState] = useState(() => ({
		key: storageKey,
		order: readStoredTabOrder(storageKey),
	}));

	const orderedNavItems = useMemo(() => {
		const activeOrder =
			orderState.key === storageKey
				? orderState.order
				: readStoredTabOrder(storageKey);
		return applyTabOrder(navItems, activeOrder);
	}, [navItems, orderState, storageKey]);

	const orderedNavItemsRef = useRef(orderedNavItems);
	orderedNavItemsRef.current = orderedNavItems;
	const storageKeyRef = useRef(storageKey);
	storageKeyRef.current = storageKey;
	const pointerCleanupRef = useRef(null);

	useEffect(() => {
		return () => {
			if (holdTimerRef.current) {
				clearTimeout(holdTimerRef.current);
				holdTimerRef.current = null;
			}
			pointerCleanupRef.current?.();
		};
	}, []);

	const handleTabPointerDown = useCallback(
		(event, tabKey) => {
			if (event.pointerType === "mouse" && event.button !== 0) return;

			if (holdTimerRef.current) {
				clearTimeout(holdTimerRef.current);
				holdTimerRef.current = null;
			}
			pointerCleanupRef.current?.();

			pointerStartRef.current = {
				key: tabKey,
				x: event.clientX,
				y: event.clientY,
			};
			suppressClickRef.current = false;

			const findHoveredTabKey = (clientX, clientY) => {
				const nodes = navRef.current?.querySelectorAll("[data-tab-key]") || [];
				for (const node of nodes) {
					const rect = node.getBoundingClientRect();
					if (
						clientX >= rect.left &&
						clientX <= rect.right &&
						clientY >= rect.top &&
						clientY <= rect.bottom
					) {
						return node.getAttribute("data-tab-key");
					}
				}
				return null;
			};

			const handlePointerMove = (moveEvent) => {
				if (!heldKeyRef.current) {
					const start = pointerStartRef.current;
					if (start && holdTimerRef.current) {
						const dx = moveEvent.clientX - start.x;
						const dy = moveEvent.clientY - start.y;
						if (Math.hypot(dx, dy) > HOLD_MOVE_CANCEL_PX) {
							clearTimeout(holdTimerRef.current);
							holdTimerRef.current = null;
						}
					}
					return;
				}

				const hovered = findHoveredTabKey(moveEvent.clientX, moveEvent.clientY);
				const nextTarget =
					hovered && hovered !== heldKeyRef.current ? hovered : null;
				if (dropTargetKeyRef.current !== nextTarget) {
					dropTargetKeyRef.current = nextTarget;
					setDropTargetKey(nextTarget);
				}
			};

			const finishInteraction = (endEvent) => {
				if (holdTimerRef.current) {
					clearTimeout(holdTimerRef.current);
					holdTimerRef.current = null;
				}
				pointerCleanupRef.current?.();
				pointerStartRef.current = null;

				const source = heldKeyRef.current;
				const target = dropTargetKeyRef.current;
				if (!source) return;

				heldKeyRef.current = null;
				dropTargetKeyRef.current = null;
				setHeldKey(null);
				setDropTargetKey(null);

				if (endEvent.type === "pointerup" && target && target !== source) {
					const currentKeys = orderedNavItemsRef.current.map((item) => item.to);
					const nextOrder = swapTabKeys(currentKeys, source, target);
					const activeStorageKey = storageKeyRef.current;
					writeStoredTabOrder(activeStorageKey, nextOrder);
					setOrderState({ key: activeStorageKey, order: nextOrder });
				}

				// Reset click suppression on next tick if pointerup happened outside the source link
				setTimeout(() => {
					suppressClickRef.current = false;
				}, 0);
			};

			window.addEventListener("pointermove", handlePointerMove);
			window.addEventListener("pointerup", finishInteraction);
			window.addEventListener("pointercancel", finishInteraction);
			pointerCleanupRef.current = () => {
				window.removeEventListener("pointermove", handlePointerMove);
				window.removeEventListener("pointerup", finishInteraction);
				window.removeEventListener("pointercancel", finishInteraction);
				pointerCleanupRef.current = null;
			};

			holdTimerRef.current = setTimeout(() => {
				holdTimerRef.current = null;
				heldKeyRef.current = tabKey;
				dropTargetKeyRef.current = null;
				suppressClickRef.current = true;
				setHeldKey(tabKey);
				setDropTargetKey(null);
				openHeadbar();
			}, HOLD_DELAY_MS);
		},
		[openHeadbar],
	);

	const visible = isOpen || isPinned || Boolean(heldKey);

	// Sync headbar height with AppLayout so content pushes down cleanly when dropped
	useEffect(() => {
		if (!onLayoutChange) return undefined;
		const el = headbarRef.current;
		const notify = () => {
			onLayoutChange(visible, el?.offsetHeight || 0);
		};
		notify();

		if (!el || typeof ResizeObserver === "undefined") return undefined;
		const observer = new ResizeObserver(notify);
		observer.observe(el);
		return () => observer.disconnect();
	}, [visible, onLayoutChange, userRole]);

	// Measure whether all tabs fit comfortably on 1 row; otherwise use balanced 2-row grid
	useEffect(() => {
		const nav = navRef.current;
		if (!nav) return undefined;

		const updateLayout = () => {
			const links = Array.from(nav.querySelectorAll(".headbar__link"));
			if (orderedNavItems.length <= 4) {
				setIsTwoRow(false);
			} else {
				const totalLinksWidth = links.reduce(
					(sum, link) => sum + link.scrollWidth,
					0,
				);
				const minSpacing = Math.max(0, orderedNavItems.length - 1) * 10;
				const needsTwoRows =
					nav.clientWidth > 0 && totalLinksWidth + minSpacing > nav.clientWidth;
				setIsTwoRow(needsTwoRows);
			}

			requestAnimationFrame(() => {
				const items = Array.from(nav.children);
				items.forEach((item, idx) => {
					const next = items[idx + 1];
					const isRowEnd = Boolean(next && next.offsetTop > item.offsetTop + 4);
					if (isRowEnd) {
						item.setAttribute("data-row-end", "true");
					} else {
						item.removeAttribute("data-row-end");
					}
				});
			});
		};

		updateLayout();
		if (typeof ResizeObserver === "undefined") return undefined;
		const observer = new ResizeObserver(updateLayout);
		observer.observe(nav);
		return () => observer.disconnect();
	}, [orderedNavItems, visible, unreadCount]);

	const gridCols = Math.max(1, Math.ceil(orderedNavItems.length / 2));

	const linkClass = ({ isActive }) =>
		`headbar__link ${isActive ? "headbar__link--active" : ""}`;

	return (
		<>
			{/* Invisible full-width top edge hover sensor */}
			<div
				className="headbar-hotspot"
				onMouseEnter={openHeadbar}
				aria-hidden="true"
			/>

			{/* Centered sleek peek cluster + Bell when headbar is tucked away */}
			<div
				className={`headbar-peek-cluster ${visible ? "headbar-peek-cluster--hidden" : ""}`}
			>
				<button
					type="button"
					className="headbar-peek"
					onMouseEnter={openHeadbar}
					onClick={openHeadbar}
					aria-label="Mở thanh điều hướng"
					title="Di chuột lên để mở thanh điều hướng"
				>
					<span className="headbar-peek__bar" />
					<ChevronDown
						size={13}
						className="headbar-peek__icon"
					/>
					<span className="headbar-peek__label">Menu</span>
				</button>
				{!visible && (
					<NotificationBell
						placement="peek"
						unreadCount={unreadCount}
						userRole={userRole}
						isOpen={bellOpen}
						onOpenChange={setBellOpen}
					/>
				)}
			</div>

			{/* Floating Drop-Down Headbar */}
			<header
				ref={headbarRef}
				className={`headbar ${visible ? "headbar--open" : ""}`}
				onMouseEnter={openHeadbar}
				onMouseLeave={scheduleClose}
				onFocus={openHeadbar}
				onBlur={(e) => {
					if (!e.currentTarget.contains(e.relatedTarget)) {
						scheduleClose();
					}
				}}
			>
				<div className="headbar__inner">
					{/* Row 1: Brand & Quick Controls */}
					<div className="headbar__top">
						<NavLink
							to={isNormalUser ? "/access-requests" : "/dashboard"}
							className="headbar__brand"
						>
							<div className="headbar__logo">
								<FptBrandLogo
									variant="symbol"
									height={18}
								/>
							</div>
							<div className="headbar__brand-text">
								<span className="headbar__title">FPTU SecureVision</span>
								<span className="headbar__subtitle">Campus Security</span>
							</div>
						</NavLink>

						<div className="headbar__controls">
							{visible && (
								<NotificationBell
									placement="header"
									unreadCount={unreadCount}
									userRole={userRole}
									isOpen={bellOpen}
									onOpenChange={setBellOpen}
								/>
							)}

							<button
								type="button"
								className={`headbar__icon-btn ${isPinned ? "headbar__icon-btn--active" : ""}`}
								onClick={() => {
									setIsPinned((prev) => !prev);
									setIsOpen(true);
								}}
								title={
									isPinned
										? "Tự động ẩn khi rời chuột"
										: "Ghim thanh điều hướng"
								}
								aria-label={
									isPinned
										? "Bỏ ghim thanh điều hướng"
										: "Ghim thanh điều hướng"
								}
							>
								{isPinned ? <PinOff size={15} /> : <Pin size={15} />}
							</button>

							<button
								type="button"
								className="headbar__theme-toggle"
								onClick={toggleTheme}
								title={
									theme === "light"
										? "Chuyển sang giao diện tối"
										: "Chuyển sang giao diện sáng"
								}
								aria-label={
									theme === "light"
										? "Chuyển sang giao diện tối"
										: "Chuyển sang giao diện sáng"
								}
							>
								{theme === "light" ? (
									<>
										<Moon size={15} />
										<span>Tối</span>
									</>
								) : (
									<>
										<Sun size={15} />
										<span>Sáng</span>
									</>
								)}
							</button>

							<div className="headbar__user">
								<div className="headbar__avatar">
									{getInitials(user?.fullName)}
								</div>
								<div className="headbar__user-info">
									<span
										className="headbar__username"
										title={user?.fullName || undefined}
									>
										{user?.fullName || "Người dùng"}
									</span>
									<span className="headbar__userrole">
										{ROLE_SHORT_LABELS[userRole] || "Người dùng"}
									</span>
								</div>
								<NavLink
									to="/profile"
									className={({ isActive }) =>
										`headbar__profile-btn ${isActive ? "headbar__profile-btn--active" : ""}`
									}
									title="Hồ sơ cá nhân"
									aria-label="Hồ sơ cá nhân"
								>
									<UserRound size={15} />
								</NavLink>
								<button
									type="button"
									className="headbar__logout-btn"
									onClick={onLogout}
									title="Đăng xuất"
									aria-label="Đăng xuất"
								>
									<LogOut size={15} />
								</button>
							</div>
						</div>
					</div>

					{/* Row 2: Evenly Spaced Horizontal Navigation Tabs with Thin Dividers */}
					<nav
						ref={navRef}
						className={`headbar__nav ${isTwoRow ? "headbar__nav--grid" : ""} ${heldKey ? "headbar__nav--reordering" : ""}`}
						style={isTwoRow ? { "--headbar-cols": gridCols } : undefined}
						aria-label="Điều hướng chính"
					>
						{orderedNavItems.map(({ to, label, Icon }) => {
							const isHeld = heldKey === to;
							const isDropTarget = dropTargetKey === to;
							return (
								<div
									key={to}
									data-tab-key={to}
									className={`headbar__item ${isHeld ? "headbar__item--held" : ""} ${isDropTarget ? "headbar__item--drop-target" : ""}`}
									onPointerDown={(e) => handleTabPointerDown(e, to)}
									title="Nhấn giữ để đổi vị trí tab"
								>
									<NavLink
										to={to}
										className={linkClass}
										draggable={false}
										onDragStart={(e) => e.preventDefault()}
										onClick={(e) => {
											if (suppressClickRef.current) {
												e.preventDefault();
												e.stopPropagation();
												suppressClickRef.current = false;
											}
										}}
									>
										<Icon size={14} />
										<span>{label}</span>
									</NavLink>
								</div>
							);
						})}
					</nav>
				</div>
			</header>
		</>
	);
}
