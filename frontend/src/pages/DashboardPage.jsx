import { useEffect, useId, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useQueries, useQuery } from "@tanstack/react-query";
import { format, formatDistanceToNow, parseISO } from "date-fns";
import { vi } from "date-fns/locale";
import {
	Camera,
	AlertTriangle,
	Calendar,
	Users,
	History,
	ArrowRight,
	Siren,
	ShieldCheck,
	ChartColumnStacked,
	MapPinned,
	Film,
	UserCheck,
	DoorOpen,
} from "lucide-react";
import {
	Bar,
	BarChart,
	CartesianGrid,
	Cell,
	Legend,
	Pie,
	PieChart,
	ResponsiveContainer,
	Tooltip,
	XAxis,
	YAxis,
} from "recharts";
import { useAuth } from "../context/AuthContext";
import { ROLES } from "../constants/roles";
import { apiGet } from "../api/apiClient";
import { getAreas } from "../services/areaService";
import { getAuditLogs } from "../services/accessControlService";
import { searchAccessHistory } from "../services/accessHistoryService";
import { fetchDiskRecordings } from "../services/recordingService";
import { getGuardsForChat } from "../services/guardChatService";
import { guardScheduleApi } from "../api/guardScheduleApi";
import {
	DEFAULT_SECURITY_STATS_RANGE,
	SECURITY_STATS_RANGES,
	getAllActiveCameras,
	getAllDecommissionedCameras,
	getSecurityStats,
} from "../services/dashboardService";
import {
	ACCESS_RESULT_META,
	CANONICAL_ACCESS_RESULTS,
	placeholderUserCodeLabel,
} from "../utils/accessHistoryHelpers";
import {
	INCIDENT_EVENT_LABELS,
	INCIDENT_SEVERITY_META,
	INCIDENT_STATUS_META,
	SOC_CLEARED_STORAGE_KEY,
	SOC_CLEARED_UPDATED_EVENT,
	addDaysToIsoDate,
	clearSocStoredSets,
	filterOutClearedIncidents,
	isIncidentPendingStatus,
	isShiftOnDutyNow,
	readSocClearedBefore,
	readSocStoredSet,
	summarizeGuardRoster,
	summarizeIncidents,
	summarizeRecordings,
	vnDateTimeParts,
	writeSocClearedBefore,
} from "../utils/dashboardHelpers";
import { formatDateTime, formatRange } from "../utils/formatDateTime";
import { TARGET_TYPE_LABELS, getActionLabel, renderSystemActor } from "../utils/auditLabels";
import { EmptyState, ErrorState, LoadingState, PageHeader, StatusTabs } from "../components/ui";
import InfoHint from "../components/common/InfoHint";
import { DASHBOARD_HINTS } from "../constants/dashboardHints";
import "../styles/DashboardPage.css";

const RECENT_ACTIVITY_SIZE = 5;
const STATS_RANGE_PARAM = "statsRange";
const SECURITY_RANGE_TABS = [
	{ key: "TODAY", label: "Hôm nay" },
	{ key: "LAST_7_DAYS", label: "7 ngày" },
	{ key: "LAST_30_DAYS", label: "30 ngày" },
];

const INCIDENT_STATUS_DONUT = [
	{ code: "NEW", label: "Chờ xử lý", color: "#ef4444" },
	{ code: "CLAIMED", label: "Đang xử lý", color: "#f37021" },
	{ code: "RESOLVED_VERIFIED", label: "Đã xác minh", color: "#0db14b" },
	{ code: "RESOLVED_DISMISSED", label: "Báo động giả", color: "#64748b" },
];

const ACCESS_RESULT_FILL = {
	AUTHORIZED_PERSON: "var(--theme-success)",
	UNAUTHORIZED_PERSON: "var(--theme-danger)",
	UNKNOWN_PERSON: "var(--theme-text-muted)",
	PERSON_INTRUSION: "var(--theme-danger-text)",
	SUSPICIOUS_MOVING_OBJECT: "var(--theme-warning)",
};

const ACCESS_RESULT_CODES = CANONICAL_ACCESS_RESULTS;
const byAccessResultOrder = (item) => ACCESS_RESULT_CODES.indexOf(item?.dataKey);
const percentFormat = new Intl.NumberFormat("vi-VN", { style: "percent", maximumFractionDigits: 1 });
const numberFormat = new Intl.NumberFormat("vi-VN");
const totalOf = (page) => (typeof page?.totalElements === "number" ? page.totalElements : null);

function KpiRing({ percent, color }) {
	const clamped = Math.max(0, Math.min(100, Math.round(percent ?? 0)));
	const r = 21;
	const c = 2 * Math.PI * r;
	const offset = c - (clamped / 100) * c;
	return (
		<div className="kpi-ring" aria-label={`${clamped}%`}>
			<svg className="kpi-ring__svg" width="54" height="54" viewBox="0 0 54 54">
				<circle className="kpi-ring__track" cx="27" cy="27" r={r} />
				<circle
					className="kpi-ring__fill"
					cx="27"
					cy="27"
					r={r}
					stroke={color}
					strokeDasharray={c}
					strokeDashoffset={offset}
				/>
			</svg>
			<span className="kpi-ring__text">{clamped}%</span>
		</div>
	);
}

function DashboardPanel({ icon: Icon, title, subtitle, hint, action, className, children }) {
	return (
		<section className={className ? `dash-card ${className}` : "dash-card"}>
			<header className="dash-card__header">
				<div className="dash-card__title-wrap">
					<span className="dash-card__icon-box" aria-hidden="true">
						<Icon size={17} />
					</span>
					<div>
						<h2 className="dash-card__title">
							{title}
							{hint && <InfoHint text={hint} label={`Giải thích: ${title}`} className="dash-card__hint" />}
						</h2>
						{subtitle && <p className="dash-card__subtitle">{subtitle}</p>}
					</div>
				</div>
				{action}
			</header>
			{children}
		</section>
	);
}

function AccessResultsPanel({ days, rangeLabel, subtitleRange }) {
	const rows = days.map((d) => ({
		date: d.date,
		label: format(parseISO(d.date), "dd/MM"),
		...d.counts,
	}));
	const total = days.reduce(
		(sum, d) => sum + ACCESS_RESULT_CODES.reduce((s, code) => s + (d.counts?.[code] ?? 0), 0),
		0,
	);

	return (
		<DashboardPanel
			icon={ChartColumnStacked}
			hint={DASHBOARD_HINTS.panel.accessTrend}
			title={`Xu hướng ra vào & cảnh báo (${rangeLabel})`}
			subtitle={
				total > 0
					? `${numberFormat.format(total)} lượt nhận diện · ${subtitleRange}`
					: subtitleRange || "Chia theo kết quả kiểm soát"
			}
		>
			{total === 0 ? (
				<EmptyState size="sm" icon={ChartColumnStacked} title="Không có lượt ra vào nào trong khoảng này" />
			) : (
				<div className="dash-stats__chart">
					<ResponsiveContainer width="100%" height="100%">
						<BarChart data={rows} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
							<CartesianGrid vertical={false} stroke="var(--theme-border)" />
							<XAxis
								dataKey="label"
								tick={{ fill: "var(--theme-text-muted)", fontSize: 12 }}
								tickLine={false}
								axisLine={{ stroke: "var(--theme-border)" }}
							/>
							<YAxis
								allowDecimals={false}
								tick={{ fill: "var(--theme-text-muted)", fontSize: 12 }}
								tickLine={false}
								axisLine={false}
							/>
							<Tooltip
								cursor={{ fill: "var(--theme-bg-surface-elevated)" }}
								contentStyle={{
									background: "var(--theme-bg-surface)",
									border: "1px solid var(--theme-border)",
									borderRadius: 8,
									color: "var(--theme-text-primary)",
									fontSize: 12,
								}}
								labelStyle={{ color: "var(--theme-text-primary)", fontWeight: 600 }}
								itemSorter={byAccessResultOrder}
								labelFormatter={(_, payload) =>
									payload?.[0]?.payload?.date
										? format(parseISO(payload[0].payload.date), "dd/MM/yyyy")
										: ""
								}
							/>
							<Legend
								wrapperStyle={{ fontSize: 12, color: "var(--theme-text-secondary)" }}
								itemSorter={byAccessResultOrder}
							/>
							{ACCESS_RESULT_CODES.map((code) => (
								<Bar
									key={code}
									dataKey={code}
									name={ACCESS_RESULT_META[code].label}
									stackId="access"
									fill={ACCESS_RESULT_FILL[code]}
									maxBarSize={36}
								/>
							))}
						</BarChart>
					</ResponsiveContainer>
				</div>
			)}
		</DashboardPanel>
	);
}

function IncidentBreakdownAndRiskPanel({ stats, isLoading, isError, error, onRetry, isFetching }) {
	const byStatus = stats?.incidentsByStatus ?? {};
	const areas = stats?.topAreas ?? [];
	const rate = stats?.dismissedRate;
	const resolvedCount = stats?.resolvedCount ?? 0;

	const donutRows = INCIDENT_STATUS_DONUT.map((item) => ({
		...item,
		value: byStatus[item.code] ?? 0,
	}));
	const totalIncidents = donutRows.reduce((s, r) => s + r.value, 0);
	const maxAreaCount = areas.reduce((m, a) => Math.max(m, a.count), 0);

	let body;
	if (isLoading) {
		body = <LoadingState size="sm" text="Đang tải phân bổ sự cố..." />;
	} else if (isError) {
		body = (
			<ErrorState
				size="sm"
				title="Không tải được thống kê sự cố"
				message={error?.message}
				onRetry={onRetry}
				retrying={isFetching}
			/>
		);
	} else {
		body = (
			<>
				{totalIncidents === 0 ? (
					<EmptyState size="sm" icon={ShieldCheck} title="Chưa có sự cố trong khoảng này" />
				) : (
					<div className="incident-donut-wrap">
						<div className="incident-donut-box">
							<ResponsiveContainer width="100%" height="100%">
								<PieChart>
									<Pie
										data={donutRows.filter((d) => d.value > 0)}
										dataKey="value"
										nameKey="label"
										innerRadius={44}
										outerRadius={66}
										paddingAngle={2}
										stroke="none"
									>
										{donutRows
											.filter((d) => d.value > 0)
											.map((entry) => (
												<Cell key={entry.code} fill={entry.color} />
											))}
									</Pie>
									<Tooltip
										contentStyle={{
											background: "var(--theme-bg-surface)",
											border: "1px solid var(--theme-border)",
											borderRadius: 8,
											fontSize: 12,
										}}
									/>
								</PieChart>
							</ResponsiveContainer>
							<div className="incident-donut-center">
								<span className="incident-donut-center__val">{totalIncidents}</span>
								<span className="incident-donut-center__lbl">sự cố</span>
							</div>
						</div>
						<ul className="incident-donut-legend">
							{donutRows.map((d) => (
								<li key={d.code} className="incident-donut-legend__item">
									<span className="incident-donut-legend__left">
										<span className="incident-donut-legend__dot" style={{ background: d.color }} />
										<span>{d.label}</span>
									</span>
									<span className="incident-donut-legend__val">{d.value}</span>
								</li>
							))}
						</ul>
					</div>
				)}

				<div className="dash-divider" />

				<div>
					<h3 className="dash-subblock-title">Top khu vực rủi ro</h3>
					{areas.length === 0 ? (
						<p className="dash-card__subtitle">Không có khu vực phát sinh sự cố</p>
					) : (
						<ol className="area-type-bars" aria-label="Số sự cố theo khu vực">
							{areas.slice(0, 4).map((a) => {
								const name = a.areaName ?? "Không xác định";
								return (
									<li key={a.areaId ?? name} className="area-type-bar">
										<div className="area-type-bar__meta">
											<span className="area-type-bar__name">{name}</span>
											<span className="area-type-bar__value">{a.count}</span>
										</div>
										<div className="area-type-bar__track" aria-hidden="true">
											<div
												className="area-type-bar__fill area-type-bar__fill--incident"
												style={{ width: `${maxAreaCount > 0 ? (a.count / maxAreaCount) * 100 : 0}%` }}
											/>
										</div>
									</li>
								);
							})}
						</ol>
					)}
				</div>
			</>
		);
	}

	return (
		<DashboardPanel
			icon={MapPinned}
			hint={DASHBOARD_HINTS.panel.incidentBreakdown}
			title="Phân bổ sự cố & Khu vực rủi ro"
			subtitle={
				typeof rate === "number"
					? `Tỉ lệ bác bỏ: ${percentFormat.format(rate)} (${resolvedCount} đã kết luận)`
					: "Theo dõi trạng thái và điểm nóng"
			}
		>
			{body}
		</DashboardPanel>
	);
}

const CAMERA_ONLINE_STATUSES = ["ONLINE", "LIVE", "CONNECTED"];

/** 3 trạng thái ô camera, cùng định nghĩa với ghim camera trên bản đồ (BR-173): online / offline / decommissioned. */
const CAMERA_BADGE_STATES = {
	online: { label: "Trực tuyến" },
	offline: { label: "Ngoại tuyến" },
	decommissioned: { label: "Ngừng sử dụng" },
};

function getCameraBadgeState(cam) {
	if (cam?.status === "DECOMMISSIONED") return "decommissioned";
	return CAMERA_ONLINE_STATUSES.includes(cam?.operationalStatus) ? "online" : "offline";
}

/** Phần số của mã camera, bỏ số 0 đứng đầu nhưng giữ tối thiểu 2 chữ số: CAM-0004 -> "04", CAM-0104 -> "104". */
function cameraBadgeNumber(cameraCode) {
	const digits = /(\d+)\s*$/.exec(cameraCode ?? "")?.[1];
	if (!digits) return "--";
	return String(parseInt(digits, 10)).padStart(2, "0");
}

/** Một ô camera. Tooltip dùng lại kiểu của InfoHint (hover hoặc focus bàn phím) thay vì tạo kiểu mới. */
function CameraBadge({ cam }) {
	const tooltipId = useId();
	const state = getCameraBadgeState(cam);
	const code = cam.cameraCode || cam.name || "CAM";
	const text = `${code} · ${CAMERA_BADGE_STATES[state].label}`;
	// Ô sát mép phải của danh sách: neo tooltip bên phải để không bị cắt.
	const placeTooltip = (event) => {
		const item = event.currentTarget;
		const tip = item.querySelector(".camera-badge__tip");
		const list = item.closest(".camera-area-list");
		if (!tip || !list) return;
		item.classList.toggle(
			"camera-badge-item--flip",
			item.getBoundingClientRect().left + tip.offsetWidth > list.getBoundingClientRect().right,
		);
	};
	return (
		<li className="info-hint camera-badge-item" onMouseEnter={placeTooltip} onFocus={placeTooltip}>
			<span
				className={`camera-badge camera-badge--${state}`}
				tabIndex={0}
				role="img"
				aria-label={text}
				aria-describedby={tooltipId}
			>
				{cameraBadgeNumber(cam.cameraCode)}
			</span>
			<span role="tooltip" id={tooltipId} className="info-hint__tip camera-badge__tip">
				{text}
			</span>
		</li>
	);
}

function CameraAreaPanel({ query, decommissionedQuery, manageLink, manageLabel, manageFooterLabel }) {
	const cameras = useMemo(() => query.data?.content ?? [], [query.data?.content]);
	const decommissioned = useMemo(
		() => decommissionedQuery?.data?.content ?? [],
		[decommissionedQuery?.data?.content],
	);
	// Số ở tiêu đề chỉ tính camera ACTIVE; camera ngừng sử dụng chỉ để vẽ ô xám.
	const total = totalOf(query.data) ?? cameras.length;

	// Thứ tự dòng: khu vực -> hành lang (theo tòa) -> camera chưa gán khu vực (gom theo tòa).
	// Camera CORRIDOR không gán khu vực nên không có areaName; tên tòa lấy từ `building` của API danh sách camera.
	const grouped = useMemo(() => {
		const tiers = { area: new Map(), corridor: new Map(), building: new Map() };
		for (const cam of [...cameras, ...decommissioned]) {
			let tier;
			let groupName;
			if (cam.areaName) {
				tier = "area";
				groupName = cam.areaName;
			} else if (cam.cameraType === "CORRIDOR") {
				tier = "corridor";
				groupName = cam.building ? `Hành lang · ${cam.building}` : "Hành lang";
			} else {
				tier = "building";
				groupName = cam.building || "Chưa gán khu vực";
			}
			if (!tiers[tier].has(groupName)) tiers[tier].set(groupName, []);
			tiers[tier].get(groupName).push(cam);
		}
		const rows = [...tiers.area.entries(), ...tiers.corridor.entries(), ...tiers.building.entries()];
		for (const [, list] of rows) {
			list.sort((a, b) => (a.cameraCode ?? "").localeCompare(b.cameraCode ?? "", "vi", { numeric: true }));
		}
		return rows;
	}, [cameras, decommissioned]);

	// Đếm trên đúng tập camera đang vẽ ô (đang hoạt động + ngừng sử dụng), không gọi thêm API.
	const stateCounts = useMemo(() => {
		const counts = { online: 0, offline: 0, decommissioned: 0 };
		for (const cam of [...cameras, ...decommissioned]) counts[getCameraBadgeState(cam)] += 1;
		return counts;
	}, [cameras, decommissioned]);

	let body;
	if (query.isLoading) {
		body = <LoadingState size="sm" text="Đang tải camera..." />;
	} else if (query.isError) {
		body = (
			<ErrorState
				size="sm"
				title="Không tải được camera"
				message={query.error?.message}
				onRetry={() => query.refetch()}
				retrying={query.isFetching}
			/>
		);
	} else if (cameras.length === 0) {
		body = <EmptyState size="sm" icon={Camera} title="Chưa có camera đang bật" />;
	} else {
		body = (
			<>
				<ul className="camera-summary" aria-label="Số camera theo trạng thái">
					{Object.entries(CAMERA_BADGE_STATES).map(([state, { label }]) => (
						<li key={state} className={`camera-summary__item camera-badge--${state}`}>
							<span>{label}</span>
							<strong>{stateCounts[state]}</strong>
						</li>
					))}
				</ul>
				<div className="camera-area-box">
				<ul
					className={grouped.length > 5 ? "camera-area-list camera-area-list--scroll" : "camera-area-list"}
					aria-label="Camera theo khu vực"
				>
					{grouped.map(([groupName, cams]) => {
						// Mẫu số chỉ gồm camera ACTIVE: camera ngừng sử dụng chỉ hiện ô xám.
						const activeInGroup = cams.filter((c) => c?.status !== "DECOMMISSIONED");
						const onlineInGroup = activeInGroup.filter((c) =>
							CAMERA_ONLINE_STATUSES.includes(c?.operationalStatus),
						).length;
						return (
							<li key={groupName} className="camera-area-row">
								<span className="camera-area-row__name" title={groupName}>
									{groupName}
								</span>
								<span className="camera-area-row__count" title="Trực tuyến / tổng camera đang hoạt động">
									{onlineInGroup}/{activeInGroup.length}
								</span>
								<ul className="camera-area-row__badges" aria-label={`Camera khu ${groupName}`}>
									{cams.map((cam) => (
										<CameraBadge key={cam.id ?? cam.cameraCode} cam={cam} />
									))}
								</ul>
							</li>
						);
					})}
				</ul>
				</div>
				{manageLink && (
					<Link to={manageLink} className="camera-area-footer">
						{manageFooterLabel}
						<ArrowRight size={13} aria-hidden="true" />
					</Link>
				)}
			</>
		);
	}

	return (
		<DashboardPanel
			icon={Camera}
			className="camera-area-card"
			hint={DASHBOARD_HINTS.panel.cameraAreas}
			title="Camera khu vực"
			subtitle={`${total} camera đang bật trong cấu hình`}
			action={
				manageLink ? (
					<Link to={manageLink} className="dash-card__link">
						{manageLabel}
						<ArrowRight size={14} aria-hidden="true" />
					</Link>
				) : undefined
			}
		>
			{body}
		</DashboardPanel>
	);
}

function RecentIncidentsPanel({
	query,
	summary,
	canOpenGuardCenter,
	hasCleared = false,
	onClearResolved,
	onRestoreCleared,
}) {
	const visibleRows = summary.recent.slice(0, 4);
	const hasVisibleResolved = summary.recent.some((inc) => !isIncidentPendingStatus(inc?.status));

	let body;
	if (query.isLoading) {
		body = <LoadingState size="sm" text="Đang tải sự cố..." />;
	} else if (query.isError) {
		body = (
			<ErrorState
				size="sm"
				title="Không tải được sự cố gần đây"
				message={query.error?.message}
				onRetry={() => query.refetch()}
				retrying={query.isFetching}
			/>
		);
	} else if (visibleRows.length === 0) {
		body = <EmptyState size="sm" icon={AlertTriangle} title="Chưa có sự cố an ninh nào" />;
	} else {
		body = (
			<ul className="activity-list">
				{visibleRows.map((inc) => {
					const sev = INCIDENT_SEVERITY_META[inc.severity] || { label: inc.severity || "—", tone: "neutral" };
					const st = INCIDENT_STATUS_META[inc.status] || { label: inc.status || "—", tone: "neutral" };
					const locationLabel = [inc.areaName, inc.building, inc.cameraCode]
						.filter(Boolean)
						.join(" · ");
					return (
						<li key={inc.id} className="activity-item">
							<div className="activity-item__main">
								<span className="activity-item__action">
									{INCIDENT_EVENT_LABELS[inc.eventType] || inc.eventType}
								</span>
								<span className="activity-item__object">{locationLabel || "Chưa rõ vị trí"}</span>
								<div className="dash-row-tags">
									<span className={`dash-pill dash-pill--${sev.tone}`}>{sev.label}</span>
									<span className={`dash-pill dash-pill--${st.tone}`}>{st.label}</span>
								</div>
							</div>
							<div className="activity-item__meta">
								<span className="activity-item__actor">
									{inc.resolvedByName || inc.claimedByName || "Chưa tiếp nhận"}
								</span>
								{inc.detectedAt && (
									<time className="activity-item__time" dateTime={inc.detectedAt} title={formatDateTime(inc.detectedAt)}>
										{formatDistanceToNow(new Date(inc.detectedAt), { addSuffix: true, locale: vi })}
									</time>
								)}
							</div>
						</li>
					);
				})}
			</ul>
		);
	}

	return (
		<DashboardPanel
			icon={Siren}
			hint={DASHBOARD_HINTS.panel.recentIncidents}
			title="Sự cố mới nhất"
			subtitle={
				summary.total > 0
					? `${summary.pendingCount} đang mở · ${summary.criticalCount} nghiêm trọng`
					: "Theo dõi cảnh báo mới nhất"
			}
			action={
				canOpenGuardCenter ? (
					<div className="dash-card__actions">
						{hasVisibleResolved && onClearResolved && (
							<button type="button" className="dash-card__action-btn" onClick={onClearResolved}>
								Dọn dẹp
							</button>
						)}
						{hasCleared && onRestoreCleared && (
							<button type="button" className="dash-card__action-btn" onClick={onRestoreCleared}>
								Khôi phục
							</button>
						)}
						<Link to="/guard" className="dash-card__link">
							Mở trung tâm
							<ArrowRight size={14} aria-hidden="true" />
						</Link>
					</div>
				) : undefined
			}
		>
			{body}
		</DashboardPanel>
	);
}

function auditActor(log) {
	return log.actorType === "SYSTEM" ? renderSystemActor(log.actorSource) : log.changedByName || "—";
}

function auditObject(log) {
	const type = TARGET_TYPE_LABELS[log.targetType] || log.targetType;
	const name = log.areaName || log.subjectUserName;
	return name ? `${type} · ${name}` : type;
}

function TabbedOperationsDrawer({
	canSeeAudit,
	canSeeAccessHistory,
	canSeeRecordings,
	canSeeGuardRoster,
	canManageTeams,
	auditQuery,
	accessHistoryQuery,
	recordingsQuery,
	recordingSummary,
	guardRosterQuery,
	guardSummary,
}) {
	const tabs = [
		canSeeAudit && { key: "audit", label: "Hoạt động quản trị" },
		canSeeAccessHistory && { key: "access", label: "Nhật ký ra vào" },
		canSeeRecordings && { key: "recordings", label: "Video ghi hình" },
		canSeeGuardRoster && { key: "guards", label: "Nhân sự trực ca" },
	].filter(Boolean);

	const [activeTab, setActiveTab] = useState(tabs[0]?.key ?? "audit");
	const currentTab = tabs.some((t) => t.key === activeTab) ? activeTab : tabs[0]?.key;

	if (tabs.length === 0) return null;

	const linkMap = {
		audit: { to: "/admin/audit-logs", label: "Xem nhật ký", icon: History },
		access: { to: "/admin/access-history", label: "Xem toàn bộ", icon: DoorOpen },
		recordings: { to: "/recordings", label: "Mở kho video", icon: Film },
		guards: canManageTeams ? { to: "/admin/guard-teams", label: "Quản lý đội", icon: UserCheck } : null,
	};
	const currentLink = linkMap[currentTab];

	let body = null;
	if (currentTab === "audit") {
		const logs = (auditQuery.data?.content ?? []).slice(0, RECENT_ACTIVITY_SIZE);
		body = auditQuery.isLoading ? (
			<LoadingState size="sm" text="Đang tải hoạt động..." />
		) : auditQuery.isError ? (
			<ErrorState size="sm" title="Không tải được hoạt động" onRetry={() => auditQuery.refetch()} />
		) : logs.length === 0 ? (
			<EmptyState size="sm" icon={History} title="Chưa có hoạt động quản trị" />
		) : (
			<ul className="activity-list">
				{logs.map((log) => (
					<li key={log.id} className="activity-item">
						<div className="activity-item__main">
							<span className="activity-item__action">{getActionLabel(log.targetType, log.action)}</span>
							<span className="activity-item__object">{auditObject(log)}</span>
						</div>
						<div className="activity-item__meta">
							<span className="activity-item__actor">{auditActor(log)}</span>
							<time className="activity-item__time" dateTime={log.changedAt}>
								{formatDistanceToNow(new Date(log.changedAt), { addSuffix: true, locale: vi })}
							</time>
						</div>
					</li>
				))}
			</ul>
		);
	} else if (currentTab === "access") {
		const items = (accessHistoryQuery.data?.content ?? []).slice(0, RECENT_ACTIVITY_SIZE);
		body = accessHistoryQuery.isLoading ? (
			<LoadingState size="sm" text="Đang tải nhật ký ra vào..." />
		) : accessHistoryQuery.isError ? (
			<ErrorState size="sm" title="Không tải được nhật ký" onRetry={() => accessHistoryQuery.refetch()} />
		) : items.length === 0 ? (
			<EmptyState size="sm" icon={DoorOpen} title="Chưa có lượt ra vào nào" />
		) : (
			<ul className="activity-list">
				{items.map((item) => {
					const meta = ACCESS_RESULT_META[item.accessResult] || { label: item.accessResult || "—", badge: "neutral" };
					const person = item.fullName || placeholderUserCodeLabel(item.userCode) || item.userCode || "Không xác định";
					const loc = [item.areaName, item.cameraCode].filter(Boolean).join(" · ");
					return (
						<li key={item.id} className="activity-item">
							<div className="activity-item__main">
								<span className="activity-item__action">{person}</span>
								<span className="activity-item__object">{loc || "—"}</span>
							</div>
							<div className="activity-item__meta">
								<span className={`dash-pill dash-pill--${meta.badge}`}>{meta.label}</span>
								{item.loggedAt && (
									<time className="activity-item__time" dateTime={item.loggedAt}>
										{formatDistanceToNow(new Date(item.loggedAt), { addSuffix: true, locale: vi })}
									</time>
								)}
							</div>
						</li>
					);
				})}
			</ul>
		);
	} else if (currentTab === "recordings") {
		const recs = recordingSummary.recent.slice(0, RECENT_ACTIVITY_SIZE);
		body = recordingsQuery.isLoading ? (
			<LoadingState size="sm" text="Đang tải bản ghi video..." />
		) : recordingsQuery.isError ? (
			<ErrorState size="sm" title="Không tải được kho ghi hình" onRetry={() => recordingsQuery.refetch()} />
		) : recs.length === 0 ? (
			<EmptyState size="sm" icon={Film} title="Chưa có video ghi hình" />
		) : (
			<ul className="activity-list">
				{recs.map((rec) => {
					const loc = [rec.cameraId, rec.areaName || rec.building].filter(Boolean).join(" · ");
					const isSec = rec.eventType && rec.eventType !== "NORMAL_RECORDING";
					return (
						<li key={rec.id || rec.filename} className="activity-item">
							<div className="activity-item__main">
								<span className="activity-item__action">
									{rec.eventTypeName || INCIDENT_EVENT_LABELS[rec.eventType] || rec.eventType || rec.filename}
								</span>
								<span className="activity-item__object">{loc || rec.filename}</span>
							</div>
							<div className="activity-item__meta">
								<span className={`dash-pill dash-pill--${isSec ? "danger" : "neutral"}`}>
									{isSec ? "Sự kiện" : "Định kỳ"}
								</span>
								<span className="activity-item__time">
									{[rec.duration, rec.fileSize].filter(Boolean).join(" · ") || "—"}
								</span>
							</div>
						</li>
					);
				})}
			</ul>
		);
	} else if (currentTab === "guards") {
		const guards = guardSummary.guards.slice(0, RECENT_ACTIVITY_SIZE);
		body = guardRosterQuery.isLoading ? (
			<LoadingState size="sm" text="Đang tải nhân sự bảo vệ..." />
		) : guardRosterQuery.isError ? (
			<ErrorState size="sm" title="Không tải được nhân sự" onRetry={() => guardRosterQuery.refetch()} />
		) : guards.length === 0 ? (
			<EmptyState size="sm" icon={UserCheck} title="Chưa có nhân sự bảo vệ" />
		) : (
			<ul className="activity-list">
				{guards.map((g) => (
					<li key={g.id} className="activity-item">
						<div className="activity-item__main">
							<span className="activity-item__action">{g.fullName}</span>
							<span className="activity-item__object">
								{[g.userCode, g.shiftName, g.buildingName].filter(Boolean).join(" · ") || g.email || "—"}
							</span>
						</div>
						<div className="activity-item__meta">
							<span className={`dash-pill dash-pill--${g.onDuty ? "success" : "neutral"}`}>
								{g.onDuty ? "Đang trong ca" : "Ngoài ca"}
							</span>
						</div>
					</li>
				))}
			</ul>
		);
	}

	return (
		<DashboardPanel
			icon={currentLink?.icon ?? History}
			hint={DASHBOARD_HINTS.panel.operations}
			title="Nhật ký & Vận hành gần đây"
			subtitle="Chuyển tab để xem nhanh 5 mục gần đây"
			action={
				<div className="dash-card__actions">
					<StatusTabs items={tabs} value={currentTab} onChange={setActiveTab} ariaLabel="Danh mục vận hành" />
					{currentLink?.to && (
						<Link to={currentLink.to} className="dash-card__link">
							{currentLink.label}
							<ArrowRight size={14} aria-hidden="true" />
						</Link>
					)}
				</div>
			}
		>
			{body}
		</DashboardPanel>
	);
}

export default function DashboardPage() {
	const [searchParams, setSearchParams] = useSearchParams();
	const { user } = useAuth();
	const role = user?.role;

	const isAreaAuthorized = [ROLES.ADMIN, ROLES.FACILITY_MANAGER].includes(role);
	const canCountCameras = [ROLES.ADMIN, ROLES.GUARD].includes(role);
	const canCountIncidents = [ROLES.ADMIN, ROLES.GUARD].includes(role);
	const canSeeRecordings = [ROLES.ADMIN, ROLES.GUARD].includes(role);
	const canSeeAccessHistory = [ROLES.ADMIN, ROLES.FACILITY_MANAGER].includes(role);
	const canSeeGuardRoster = [ROLES.FACILITY_MANAGER, ROLES.GUARD].includes(role);
	const canCountAccounts = role === ROLES.ADMIN;
	const canSeeAudit = [ROLES.ADMIN, ROLES.FACILITY_MANAGER].includes(role);
	const canSeeSecurityStats = [ROLES.ADMIN, ROLES.FACILITY_MANAGER].includes(role);

	const rawRange = searchParams.get(STATS_RANGE_PARAM);
	const range = SECURITY_STATS_RANGES.includes(rawRange) ? rawRange : DEFAULT_SECURITY_STATS_RANGE;
	const rangeLabel = SECURITY_RANGE_TABS.find((t) => t.key === range)?.label ?? "Hôm nay";

	const changeRange = (next) => {
		setSearchParams(
			(prev) => {
				const params = new URLSearchParams(prev);
				params.set(STATS_RANGE_PARAM, next);
				return params;
			},
			{ replace: true },
		);
	};

	const statsQuery = useQuery({
		queryKey: ["dashboard", "security-stats", range],
		queryFn: () => getSecurityStats(range),
		enabled: canSeeSecurityStats,
	});
	const stats = statsQuery.data;

	const areaQuery = useQuery({
		queryKey: ["dashboard", "area-count"],
		queryFn: () => getAreas({ page: 0, size: 1 }),
		enabled: isAreaAuthorized,
	});
	const cameraQuery = useQuery({
		queryKey: ["dashboard", "active-cameras"],
		queryFn: getAllActiveCameras,
		enabled: canCountCameras,
	});
	// Chỉ để vẽ ô xám; lỗi tải thì khung vẫn hiện camera đang hoạt động, không chặn khung.
	const decommissionedCameraQuery = useQuery({
		queryKey: ["dashboard", "decommissioned-cameras"],
		queryFn: getAllDecommissionedCameras,
		enabled: canCountCameras,
	});
	const incidentQuery = useQuery({
		queryKey: ["dashboard", "active-incidents"],
		queryFn: () => apiGet("/api/incidents/active"),
		enabled: canCountIncidents,
	});
	const allIncidentsQuery = useQuery({
		queryKey: ["dashboard", "all-incidents"],
		queryFn: () => apiGet("/api/incidents"),
		enabled: canCountIncidents,
	});
	const recordingsQuery = useQuery({
		queryKey: ["dashboard", "recordings"],
		queryFn: () => fetchDiskRecordings(),
		enabled: canSeeRecordings,
	});
	const accessHistoryQuery = useQuery({
		queryKey: ["dashboard", "access-history"],
		queryFn: () => searchAccessHistory({ page: 0, size: RECENT_ACTIVITY_SIZE }),
		enabled: canSeeAccessHistory,
	});
	const guardRosterQuery = useQuery({
		queryKey: ["dashboard", "guard-roster"],
		queryFn: () => getGuardsForChat(),
		enabled: canSeeGuardRoster,
	});
	// GUARD: danh sách bảo vệ tự loại chính mình, nên lấy thêm ca của chính mình (API ca cá nhân có sẵn) để cộng vào
	const myShiftsQuery = useQuery({
		queryKey: ["dashboard", "my-shifts"],
		queryFn: () => {
			const today = vnDateTimeParts().date;
			return guardScheduleApi.getMyShifts({ startDate: addDaysToIsoDate(today, -1), endDate: today });
		},
		enabled: role === ROLES.GUARD,
	});
	const [normalAccountQuery, staffAccountQuery] = useQueries({
		queries: ["NORMAL", "SYSTEM"].map((accountType) => ({
			queryKey: ["dashboard", "active-accounts", accountType],
			queryFn: () => apiGet(`/api/users?accountType=${accountType}&isActive=true&page=0&size=1`),
			enabled: canCountAccounts,
		})),
	});
	const auditQuery = useQuery({
		queryKey: ["dashboard", "recent-audit"],
		queryFn: () => getAuditLogs({ page: 0, size: RECENT_ACTIVITY_SIZE }),
		enabled: canSeeAudit,
	});

	const [clearedVersion, setClearedVersion] = useState(0);
	useEffect(() => {
		const bump = () => setClearedVersion((v) => v + 1);
		window.addEventListener(SOC_CLEARED_UPDATED_EVENT, bump);
		window.addEventListener("storage", bump);
		return () => {
			window.removeEventListener(SOC_CLEARED_UPDATED_EVENT, bump);
			window.removeEventListener("storage", bump);
		};
	}, []);

	const clearedIncidentIds =
		role === ROLES.GUARD ? readSocStoredSet(SOC_CLEARED_STORAGE_KEY, user?.id ?? null) : new Set();
	const clearedResolvedBeforeMs = role === ROLES.GUARD ? readSocClearedBefore(user?.id ?? null) : null;
	void clearedVersion;

	const visibleActiveIncidents = filterOutClearedIncidents(
		incidentQuery.data,
		clearedIncidentIds,
		clearedResolvedBeforeMs,
	);
	const visibleAllIncidents = filterOutClearedIncidents(
		allIncidentsQuery.data,
		clearedIncidentIds,
		clearedResolvedBeforeMs,
	);

	const incidentSummary = summarizeIncidents(visibleAllIncidents, 8);
	const recordingSummary = summarizeRecordings(recordingsQuery.data, 6);
	const rosterSummary = summarizeGuardRoster(guardRosterQuery.data);
	const selfOnDuty =
		role === ROLES.GUARD &&
		Array.isArray(myShiftsQuery.data) &&
		myShiftsQuery.data.some((shift) => isShiftOnDutyNow(shift));
	const guardSummary =
		role === ROLES.GUARD
			? {
					...rosterSummary,
					totalGuards: rosterSummary.totalGuards + 1,
					onDutyCount: rosterSummary.onDutyCount + (selfOnDuty ? 1 : 0),
				}
			: rosterSummary;
	const cameraList = cameraQuery.data?.content ?? [];
	const onlineCameraCount = cameraList.filter((c) =>
		["ONLINE", "LIVE", "CONNECTED"].includes(c?.operationalStatus),
	).length;
	const cameraPct = cameraList.length > 0 ? (onlineCameraCount / cameraList.length) * 100 : 0;

	const normalCount = totalOf(normalAccountQuery.data?.users);
	const staffCount = totalOf(staffAccountQuery.data?.users);
	const accountCount = normalCount !== null && staffCount !== null ? normalCount + staffCount : null;
	const areaCount = totalOf(areaQuery.data);

	const totalAccessInRange = (stats?.accessResultsByDay ?? []).reduce(
		(sum, d) => sum + ACCESS_RESULT_CODES.reduce((s, code) => s + (d.counts?.[code] ?? 0), 0),
		0,
	);
	const authorizedInRange = (stats?.accessResultsByDay ?? []).reduce(
		(sum, d) => sum + (d.counts?.AUTHORIZED_PERSON ?? 0),
		0,
	);
	const activeIncidentsCount = Array.isArray(visibleActiveIncidents) ? visibleActiveIncidents.length : null;
	const guardCoveragePct =
		guardSummary.totalGuards > 0 ? (guardSummary.onDutyCount / guardSummary.totalGuards) * 100 : 0;

	const statsByStatus = stats?.incidentsByStatus ?? {};
	const statsIncidentTotal = INCIDENT_STATUS_DONUT.reduce(
		(sum, item) => sum + (statsByStatus[item.code] ?? 0),
		0,
	);
	const statsPendingCount = (statsByStatus.NEW ?? 0) + (statsByStatus.CLAIMED ?? 0);

	const kpiCards = [
		{
			id: "cameras",
			visible: role === ROLES.ADMIN,
			label: "Camera trực tuyến",
			hint: DASHBOARD_HINTS.kpi.cameras,
			value: cameraQuery.isLoading
				? "…"
				: cameraList.length > 0
					? `${onlineCameraCount}/${cameraList.length}`
					: totalOf(cameraQuery.data) ?? "—",
			subtext: `${cameraList.length - onlineCameraCount} ngoại tuyến · ${totalOf(cameraQuery.data) ?? cameraList.length} cấu hình`,
			visual: (
				<KpiRing
					percent={cameraPct}
					color={cameraPct >= 90 ? "#0db14b" : cameraPct >= 70 ? "#f59e0b" : "#ef4444"}
				/>
			),
		},
		{
			id: "incidents",
			visible: canCountIncidents,
			label: "Sự cố đang mở",
			hint: role === ROLES.GUARD ? DASHBOARD_HINTS.kpi.incidentsOpenGuard : DASHBOARD_HINTS.kpi.incidentsOpen,
			value: incidentQuery.isLoading ? "…" : activeIncidentsCount ?? "—",
			badge:
				incidentSummary.criticalCount > 0
					? { text: `${incidentSummary.criticalCount} Nghiêm trọng`, tone: "danger" }
					: { text: "Ổn định", tone: "success" },
			subtext: `Tổng ${incidentSummary.total} ghi nhận trong hệ thống`,
			visual: (
				<span
					className={`kpi-icon-badge ${
						(activeIncidentsCount ?? 0) > 0 ? "kpi-icon-badge--danger" : "kpi-icon-badge--success"
					}`}
				>
					<AlertTriangle size={20} />
				</span>
			),
		},
		{
			id: "stats-incidents",
			visible: !canCountIncidents && canSeeSecurityStats,
			label: `Sự cố (${rangeLabel.toLowerCase()})`,
			hint: DASHBOARD_HINTS.kpi.incidentsInRange,
			value: statsQuery.isLoading ? "…" : numberFormat.format(statsIncidentTotal),
			badge:
				statsPendingCount > 0
					? { text: `${statsPendingCount} Chưa xong`, tone: "danger" }
					: { text: "Ổn định", tone: "success" },
			subtext: `${statsByStatus.NEW ?? 0} chờ xử lý · ${statsByStatus.CLAIMED ?? 0} đang xử lý`,
			visual: (
				<span
					className={`kpi-icon-badge ${
						statsPendingCount > 0 ? "kpi-icon-badge--danger" : "kpi-icon-badge--success"
					}`}
				>
					<Siren size={20} />
				</span>
			),
		},
		{
			id: "access-volume",
			visible: canSeeSecurityStats,
			label: `Lượt ra vào (${rangeLabel.toLowerCase()})`,
			hint: DASHBOARD_HINTS.kpi.accessVolume,
			value: statsQuery.isLoading ? "…" : numberFormat.format(totalAccessInRange),
			subtext:
				totalAccessInRange > 0
					? `${Math.round((authorizedInRange / totalAccessInRange) * 100)}% hợp lệ · ${areaCount ?? "—"} khu vực`
					: `${areaCount ?? "—"} khu vực đang hoạt động`,
			visual: (
				<span className="kpi-icon-badge kpi-icon-badge--blue">
					<DoorOpen size={20} />
				</span>
			),
		},
		{
			id: "recordings-kpi",
			visible: !canSeeSecurityStats && canSeeRecordings,
			label: "Video ghi hình",
			hint: DASHBOARD_HINTS.kpi.recordings,
			value: recordingsQuery.isLoading ? "…" : recordingSummary.total,
			subtext: `${recordingSummary.securityCount} sự kiện · ${recordingSummary.normalCount} định kỳ`,
			visual: (
				<span className="kpi-icon-badge kpi-icon-badge--orange">
					<Film size={20} />
				</span>
			),
		},
		{
			id: "guard-roster",
			visible: canSeeGuardRoster,
			label: "Bảo vệ trực ca",
			hint: role === ROLES.GUARD ? DASHBOARD_HINTS.kpi.guardRosterGuard : DASHBOARD_HINTS.kpi.guardRoster,
			value: guardRosterQuery.isLoading || (role === ROLES.GUARD && myShiftsQuery.isLoading) ? "…" : `${guardSummary.onDutyCount}/${guardSummary.totalGuards}`,
			subtext: `Trên tổng số ${guardSummary.totalGuards} nhân sự bảo vệ`,
			visual: <KpiRing percent={guardCoveragePct} color="#034ea2" />,
		},
		{
			id: "accounts",
			visible: canCountAccounts && !canSeeGuardRoster,
			label: "Tài khoản & Khu vực",
			hint: DASHBOARD_HINTS.kpi.accounts,
			value: normalAccountQuery.isLoading || staffAccountQuery.isLoading ? "…" : accountCount ?? "—",
			subtext: `${normalCount ?? "—"} người dùng · ${staffCount ?? "—"} cán bộ · ${areaCount ?? "—"} khu`,
			visual: (
				<span className="kpi-icon-badge kpi-icon-badge--orange">
					<Users size={20} />
				</span>
			),
		},
	].filter((c) => c.visible);

	const currentDateStr = format(new Date(), "EEEE, dd/MM/yyyy", { locale: vi });
	const cameraManageLink = role === ROLES.GUARD ? "/guard" : isAreaAuthorized ? "/admin/areas" : null;
	const cameraManageLabel = role === ROLES.GUARD ? "Mở trung tâm" : "Quản lý camera";
	const cameraManageFooterLabel =
		role === ROLES.GUARD
			? "Xem toàn bộ camera ở Trung tâm Giám sát"
			: "Xem toàn bộ camera ở Quản lý camera";
	const subtitleRange = stats ? formatRange(stats.from, stats.to) : "";

	const operationsDrawer =
		role === ROLES.GUARD ? null : (
			<TabbedOperationsDrawer
				canSeeAudit={canSeeAudit}
				canSeeAccessHistory={canSeeAccessHistory}
				canSeeRecordings={canSeeRecordings}
				canSeeGuardRoster={canSeeGuardRoster}
				canManageTeams={role === ROLES.FACILITY_MANAGER}
				auditQuery={auditQuery}
				accessHistoryQuery={accessHistoryQuery}
				recordingsQuery={recordingsQuery}
				recordingSummary={recordingSummary}
				guardRosterQuery={guardRosterQuery}
				guardSummary={guardSummary}
			/>
		);

	return (
		<div className="dashboard-page">
			<div className="dashboard-container">
				<PageHeader
					title="Tổng quan An ninh"
					actions={
						<div className="dashboard-header-actions">
							{canSeeSecurityStats && (
								<StatusTabs
									items={SECURITY_RANGE_TABS}
									value={range}
									onChange={changeRange}
									ariaLabel="Khoảng thời gian thống kê"
								/>
							)}
							<div className="dashboard-date-badge">
								<Calendar size={14} />
								<span>{currentDateStr}</span>
							</div>
						</div>
					}
				/>

				{/* Tầng 1: 4 Thẻ KPI trực quan */}
				<section className="dashboard-kpis" aria-label="Chỉ số tổng quan">
					{kpiCards.map((card) => (
						<article key={card.id} className="kpi-card">
							<div className="kpi-card__content">
								<div className="kpi-card__label-row">
									<span className="kpi-card__label">{card.label}</span>
									<InfoHint text={card.hint} label={`Giải thích: ${card.label}`} />
								</div>
								<div className="kpi-card__value-row">
									<span className="kpi-card__value">{card.value}</span>
									{card.badge && (
										<span className={`dash-pill dash-pill--${card.badge.tone}`}>
											{card.badge.text}
										</span>
									)}
								</div>
								<span className="kpi-card__subtext">{card.subtext}</span>
							</div>
							<div className="kpi-card__visual">{card.visual}</div>
						</article>
					))}
				</section>

				{/* Tầng 2: Biểu đồ trực quan (Admin & FM) */}
				{canSeeSecurityStats && (
					<div className="dashboard-grid-analytics">
						<AccessResultsPanel
							days={stats?.accessResultsByDay ?? []}
							rangeLabel={rangeLabel}
							subtitleRange={subtitleRange}
						/>
						<IncidentBreakdownAndRiskPanel
							stats={stats}
							isLoading={statsQuery.isLoading}
							isError={statsQuery.isError}
							error={statsQuery.error}
							onRetry={() => statsQuery.refetch()}
							isFetching={statsQuery.isFetching}
						/>
					</div>
				)}

				{/* Tầng 3: Camera khu vực + (ADMIN: Nhật ký & Vận hành | GUARD: Sự cố mới nhất). FM không có tầng này */}
				{canCountCameras && (
					<div className="dashboard-grid-equal">
						<CameraAreaPanel
							query={cameraQuery}
							decommissionedQuery={decommissionedCameraQuery}
							manageLink={cameraManageLink}
							manageLabel={cameraManageLabel}
							manageFooterLabel={cameraManageFooterLabel}
						/>
						{role === ROLES.GUARD ? (
							<RecentIncidentsPanel
								query={allIncidentsQuery}
								summary={incidentSummary}
								canOpenGuardCenter
								hasCleared={clearedIncidentIds.size > 0 || clearedResolvedBeforeMs !== null}
								onClearResolved={() => writeSocClearedBefore(Date.now(), user?.id ?? null)}
								onRestoreCleared={() => clearSocStoredSets(user?.id ?? null)}
							/>
						) : (
							operationsDrawer
						)}
					</div>
				)}

				{/* Tầng 4 (chỉ FM): Nhật ký & Vận hành, vì FM không có khung Camera khu vực ở tầng 3 */}
				{!canCountCameras && operationsDrawer}
			</div>
		</div>
	);
}
