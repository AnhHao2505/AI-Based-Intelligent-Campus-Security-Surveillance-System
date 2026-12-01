import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useQueries, useQuery } from "@tanstack/react-query";
import { format, formatDistanceToNow, parseISO } from "date-fns";
import { vi } from "date-fns/locale";
import {
	MapPin,
	Camera,
	AlertTriangle,
	Calendar,
	Users,
	Layers,
	History,
	ArrowRight,
	Siren,
	ShieldCheck,
	ChartColumnStacked,
	MapPinned,
	FileText,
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
import {
	DEFAULT_SECURITY_STATS_RANGE,
	SECURITY_STATS_RANGES,
	getSecurityStats,
} from "../services/dashboardService";
import { AREA_LEVEL_OPTIONS } from "../utils/areaHelpers";
import {
	ACCESS_RESULT_META,
	CANONICAL_ACCESS_RESULTS,
	placeholderUserCodeLabel,
} from "../utils/accessHistoryHelpers";
import {
	INCIDENT_EVENT_LABELS,
	INCIDENT_SEVERITY_META,
	INCIDENT_STATUS_META,
	OPERATIONAL_STATUS_META,
	SOC_CLEARED_STORAGE_KEY,
	SOC_CLEARED_UPDATED_EVENT,
	clearSocStoredSets,
	filterOutClearedIncidents,
	isIncidentPendingStatus,
	readSocClearedBefore,
	readSocStoredSet,
	summarizeGuardRoster,
	summarizeIncidents,
	summarizeRecordings,
	writeSocClearedBefore,
} from "../utils/dashboardHelpers";
import { formatDateTime, formatRange } from "../utils/formatDateTime";
import { TARGET_TYPE_LABELS, getActionLabel, renderSystemActor } from "../utils/auditLabels";
import { Button, EmptyState, ErrorState, LoadingState, PageHeader, StatusTabs } from "../components/ui";
import ReportFilterModal from "../components/report/ReportFilterModal";
import ReportPreviewModal from "../components/report/ReportPreviewModal";
import "../styles/DashboardPage.css";

const DASHBOARD_DESCRIPTIONS = {
	[ROLES.ADMIN]: "Giám sát tình trạng camera, sự cố an ninh, lượt ra vào và hoạt động toàn khuôn viên",
	[ROLES.FACILITY_MANAGER]: "Theo dõi khu vực, thiết bị camera, ca trực bảo vệ và thống kê an ninh",
	[ROLES.GUARD]: "Tình trạng camera, sự cố cần xử lý và nhân sự trong ca trực",
};
const DEFAULT_DASHBOARD_DESCRIPTION = "Số liệu an ninh trong phạm vi vai trò của bạn";

const AREA_TYPE_BAR_CLASS = {
	PUBLIC: "area-type-bar__fill--public",
	CONFIDENTIAL: "area-type-bar__fill--confidential",
	HIGHLY_CONFIDENTIAL: "area-type-bar__fill--highly-confidential",
};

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

function DashboardPanel({ icon: Icon, title, subtitle, action, children }) {
	return (
		<section className="dash-card">
			<header className="dash-card__header">
				<div className="dash-card__title-wrap">
					<span className="dash-card__icon-box" aria-hidden="true">
						<Icon size={17} />
					</span>
					<div>
						<h2 className="dash-card__title">{title}</h2>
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
								const name = a.areaName ?? a.cameraName ?? "Không xác định";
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

function CameraHealthMatrixPanel({ query, manageLink, manageLabel }) {
	const cameras = query.data?.content ?? [];
	const total = totalOf(query.data) ?? cameras.length;

	const grouped = useMemo(() => {
		const map = new Map();
		for (const cam of cameras) {
			const groupName = cam.areaName || cam.building || "Chưa gán khu vực";
			if (!map.has(groupName)) map.set(groupName, []);
			map.get(groupName).push(cam);
		}
		return Array.from(map.entries());
	}, [cameras]);

	const tileClass = (status) => {
		if (["ONLINE", "LIVE", "CONNECTED"].includes(status)) return "camera-tile--online";
		if (status === "MAINTENANCE") return "camera-tile--maintenance";
		return "camera-tile--offline";
	};

	let body;
	if (query.isLoading) {
		body = <LoadingState size="sm" text="Đang tải ma trận camera..." />;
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
				<div className="camera-matrix-legend">
					<span className="camera-matrix-legend__item">
						<span className="camera-matrix-legend__dot camera-tile--online" />
						Trực tuyến
					</span>
					<span className="camera-matrix-legend__item">
						<span className="camera-matrix-legend__dot camera-tile--offline" />
						Ngoại tuyến
					</span>
					<span className="camera-matrix-legend__item">
						<span className="camera-matrix-legend__dot camera-tile--maintenance" />
						Bảo trì
					</span>
				</div>
				<div className="camera-matrix-groups">
					{grouped.slice(0, 6).map(([groupName, cams]) => {
						const onlineInGroup = cams.filter((c) =>
							["ONLINE", "LIVE", "CONNECTED"].includes(c?.operationalStatus),
						).length;
						return (
							<div key={groupName} className="camera-matrix-group">
								<div className="camera-matrix-group__header">
									<span>{groupName}</span>
									<span className="camera-matrix-group__count">
										{onlineInGroup}/{cams.length}
									</span>
								</div>
								<div className="camera-matrix-tiles">
									{cams.map((cam, idx) => {
										const op = OPERATIONAL_STATUS_META[cam.operationalStatus]?.label || cam.operationalStatus;
										return (
											<span
												key={cam.id || cam.cameraCode || idx}
												className={`camera-tile ${tileClass(cam.operationalStatus)}`}
												title={`${cam.cameraCode || "CAM"} ${cam.name ? `· ${cam.name}` : ""} (${op})`}
											>
												{(cam.cameraCode || `${idx + 1}`).replace(/[^0-9]/g, "").slice(-2) || idx + 1}
											</span>
										);
									})}
								</div>
							</div>
						);
					})}
				</div>
			</>
		);
	}

	return (
		<DashboardPanel
			icon={Camera}
			title="Tình trạng Camera theo khu"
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

function AreaTypePanel({ queries }) {
	const loading = queries.some((q) => q.isLoading);
	const failed = queries.find((q) => q.isError);
	const rows = AREA_LEVEL_OPTIONS.map((level, i) => ({
		code: level.code,
		name: level.name,
		count: totalOf(queries[i].data) ?? 0,
	}));
	const total = rows.reduce((sum, r) => sum + r.count, 0);

	let body;
	if (loading) {
		body = <LoadingState size="sm" text="Đang tải khu vực..." />;
	} else if (failed) {
		body = (
			<ErrorState
				size="sm"
				title="Không tải được khu vực theo loại"
				message={failed.error?.message}
				onRetry={() => queries.forEach((q) => q.refetch())}
				retrying={queries.some((q) => q.isFetching)}
			/>
		);
	} else if (total === 0) {
		body = <EmptyState size="sm" icon={MapPin} title="Chưa có khu vực đang hoạt động" />;
	} else {
		body = (
			<ul className="area-type-bars" aria-label="Số khu vực đang hoạt động theo loại">
				{rows.map((r) => {
					const pct = Math.round((r.count / total) * 100);
					return (
						<li key={r.code} className="area-type-bar">
							<div className="area-type-bar__meta">
								<span className="area-type-bar__name">{r.name}</span>
								<span className="area-type-bar__value">
									{r.count} <span className="area-type-bar__pct">· {pct}%</span>
								</span>
							</div>
							<div className="area-type-bar__track" aria-hidden="true">
								<div
									className={`area-type-bar__fill ${AREA_TYPE_BAR_CLASS[r.code] ?? ""}`}
									style={{ width: `${(r.count / total) * 100}%` }}
								/>
							</div>
						</li>
					);
				})}
			</ul>
		);
	}

	return (
		<DashboardPanel
			icon={Layers}
			title="Phân cấp khu vực"
			subtitle={total > 0 ? `${total} khu vực đang hoạt động` : "Khu vực đang hoạt động"}
			action={
				<Link to="/admin/areas" className="dash-card__link">
					Quản lý khu vực
					<ArrowRight size={14} aria-hidden="true" />
				</Link>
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
					const locationLabel = [inc.areaName, inc.building, inc.cameraName || inc.cameraCode]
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
					const loc = [rec.cameraName || rec.cameraId, rec.areaName || rec.building].filter(Boolean).join(" · ");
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
			title="Nhật ký & Vận hành gần đây"
			subtitle="Chuyển tab để xem nhanh 5 mục mới nhất"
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
	const [isReportFilterOpen, setIsReportFilterOpen] = useState(false);
	const [isReportPreviewOpen, setIsReportPreviewOpen] = useState(false);
	const [reportData, setReportData] = useState(null);
	const [searchParams, setSearchParams] = useSearchParams();
	const { user } = useAuth();
	const role = user?.role;

	const isAreaAuthorized = [ROLES.ADMIN, ROLES.FACILITY_MANAGER].includes(role);
	const canCountCameras = [ROLES.ADMIN, ROLES.FACILITY_MANAGER, ROLES.GUARD].includes(role);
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
	const areaTypeQueries = useQueries({
		queries: AREA_LEVEL_OPTIONS.map((level) => ({
			queryKey: ["dashboard", "area-count", level.code],
			queryFn: () => getAreas({ areaLevel: level.code, page: 0, size: 1 }),
			enabled: isAreaAuthorized,
		})),
	});
	const cameraQuery = useQuery({
		queryKey: ["dashboard", "active-camera-count"],
		queryFn: () => apiGet("/api/cameras?status=ACTIVE&page=0&size=24"),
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
	const guardSummary = summarizeGuardRoster(guardRosterQuery.data);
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
			visible: canCountCameras,
			label: "Camera trực tuyến",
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
			value: guardRosterQuery.isLoading ? "…" : `${guardSummary.onDutyCount}/${guardSummary.totalGuards}`,
			subtext: `Trên tổng số ${guardSummary.totalGuards} nhân sự bảo vệ`,
			visual: <KpiRing percent={guardCoveragePct} color="#034ea2" />,
		},
		{
			id: "accounts",
			visible: canCountAccounts && !canSeeGuardRoster,
			label: "Tài khoản & Khu vực",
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
	const subtitleRange = stats ? formatRange(stats.from, stats.to) : "";

	return (
		<div className="dashboard-page">
			<div className="dashboard-container">
				<PageHeader
					title="Tổng quan An ninh"
					description={DASHBOARD_DESCRIPTIONS[role] ?? DEFAULT_DASHBOARD_DESCRIPTION}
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
							{role === ROLES.ADMIN && (
								<Button
									variant="primary"
									onClick={() => setIsReportFilterOpen(true)}
									className="inline-flex items-center gap-1.5 shadow-sm text-xs py-1.5 px-3"
								>
									<FileText size={15} />
									<span>Xuất báo cáo</span>
								</Button>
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
								<span className="kpi-card__label">{card.label}</span>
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

				{/* Tầng 3: Ma trận Camera theo khu + Sự cố mới nhất / Phân cấp khu */}
				<div className="dashboard-grid-equal">
					{canCountCameras && (
						<CameraHealthMatrixPanel
							query={cameraQuery}
							manageLink={cameraManageLink}
							manageLabel={cameraManageLabel}
						/>
					)}
					{canCountIncidents ? (
						<RecentIncidentsPanel
							query={allIncidentsQuery}
							summary={incidentSummary}
							canOpenGuardCenter={role === ROLES.GUARD}
							hasCleared={
								role === ROLES.GUARD &&
								(clearedIncidentIds.size > 0 || clearedResolvedBeforeMs !== null)
							}
							onClearResolved={() => writeSocClearedBefore(Date.now(), user?.id ?? null)}
							onRestoreCleared={() => clearSocStoredSets(user?.id ?? null)}
						/>
					) : (
						isAreaAuthorized && <AreaTypePanel queries={areaTypeQueries} />
					)}
				</div>

				{/* Tầng 4: Nhật ký & Vận hành gộp theo Tab gọn */}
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

				<ReportFilterModal
					isOpen={isReportFilterOpen}
					onClose={() => setIsReportFilterOpen(false)}
					onReportGenerated={(data) => {
						setReportData(data);
						setIsReportPreviewOpen(true);
					}}
				/>

				<ReportPreviewModal
					isOpen={isReportPreviewOpen}
					onClose={() => setIsReportPreviewOpen(false)}
					reportData={reportData}
				/>
			</div>
		</div>
	);
}
