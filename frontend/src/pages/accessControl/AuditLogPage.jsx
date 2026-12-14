import React, { useState, useEffect, useCallback } from "react";
import { History, RotateCcw, Link, X, SlidersHorizontal, Shield, UserCheck, Calendar } from "lucide-react";
import { useAuth } from "../../context/AuthContext";
import { getAuditLogs } from "../../services/accessControlService";
import { getAreas } from "../../services/areaService";
import { ROLES, ROLE_LABELS } from "../../constants/roles";
import { getLevelConfig } from "../../utils/areaHelpers";
import { formatDate, formatTime, formatDateTime } from "../../utils/formatDateTime";
import { formatLocation } from "../../utils/formatLocation";
import {
	TARGET_TYPE_LABELS,
	getActionLabel,
	renderSystemActor,
} from "../../utils/auditLabels";
import {
	INCIDENT_EVENT_LABELS,
	INCIDENT_SEVERITY_META,
	INCIDENT_STATUS_META,
} from "../../utils/dashboardHelpers";
import Button from "../../components/ui/Button";
import PageHeader from "../../components/ui/PageHeader";
import { LoadingState, EmptyState, ErrorState, Select } from "../../components/ui";
import UserSearchCombobox from "../../components/user/UserSearchCombobox";
// UserAccessLevelPage.css: badge / ô người dùng / nội dung thay đổi / banner correlation (audit-*) dùng chung với trang cũ
import "../../styles/UserAccessLevelPage.css";
import "../../styles/AuditLogPage.css";

// Nhãn tiếng Việt cho tên trường trong snapshot audit (cột nội dung thay đổi, nhánh mặc định).
// Trường không có nhãn (id, version, ...) không hiện tên kỹ thuật.
const AUDIT_FIELD_LABELS = {
	status: "Trạng thái",
	name: "Tên",
	code: "Mã",
	label: "Tên",
	note: "Ghi chú",
	reason: "Lý do",
	reasonCode: "Lý do",
	reasonLabel: "Lý do",
	rejectionReason: "Lý do từ chối",
	actionType: "Loại thao tác",
	isOther: "Lý do khác",
	isActive: "Trạng thái hoạt động",
	accessLevel: "Cấp truy cập",
	areaAccessLevel: "Cấp truy cập khu vực",
	areaLevel: "Loại khu vực",
	explicitAuthorizationRequired: "Yêu cầu chỉ định đích danh",
	building: "Tòa nhà",
	floor: "Tầng",
	centerLatitude: "Tọa độ",
	centerLongitude: "Tọa độ",
	areaId: "Khu vực",
	areaIds: "Khu vực",
	requestType: "Hình thức",
	requesterId: "Người yêu cầu",
	validFrom: "Hiệu lực từ",
	validTo: "Hiệu lực đến",
	startTime: "Giờ bắt đầu",
	endTime: "Giờ kết thúc",
	startAt: "Giờ bắt đầu",
	endAt: "Giờ kết thúc",
	scheduleId: "Lịch sự kiện",
	title: "Tên sự kiện",
	sessionId: "Phiên sự kiện",
	openToMembers: "Mở cho thành viên",
	openUntil: "Mở đến",
	plannedEnd: "Dự kiến kết thúc",
	hostCode: "Người tiếp đón",
	guestCount: "Số khách",
	guestId: "Khách",
	visitId: "Lượt khách",
	biometricStatus: "Trạng thái sinh trắc",
	consentNoticeVersion: "Phiên bản thông báo đồng ý",
	photoDeletionScheduled: "Lịch xóa ảnh",
	anonymized: "Ẩn danh hóa",
	cameraCode: "Mã camera",
	cameraType: "Loại camera",
	operationalStatus: "Trạng thái kết nối",
	deleted: "Đã xóa",
	// V144: đội bảo vệ, điều động, ca trực, đơn đổi ca
	teamName: "Tên đội",
	description: "Mô tả",
	buildingName: "Tòa nhà",
	memberCount: "Số thành viên",
	memberIds: "Thành viên",
	shiftDate: "Ngày trực",
	shiftType: "Ca trực",
	dutyPostCode: "Vị trí trực",
	notes: "Ghi chú",
	isCrossBuilding: "Luân chuyển tòa nhà",
	crossBuildingReason: "Lý do luân chuyển",
	isOvertime: "Tăng cường / OT",
	fromTeamName: "Đội gốc",
	toTeamName: "Đội tăng cường",
	startDate: "Từ ngày",
	endDate: "Đến ngày",
	reviewNotes: "Ghi chú duyệt",
	affectedCount: "Số ca tạo",
	clearedCount: "Số ca đã xóa",
	// V149: sự cố an ninh
	eventType: "Loại sự cố",
	severity: "Mức độ",
	dispatchStage: "Giai đoạn điều phối",
	subjectUserCode: "Mã đối tượng",
	claimedByName: "Người tiếp nhận",
	claimedAt: "Thời điểm tiếp nhận",
	resolvedByName: "Người xử lý",
	resolvedAt: "Thời điểm đóng",
	outcome: "Kết quả xác minh",
	resolutionCategory: "Phân loại xử lý",
	resolutionNotes: "Ghi chú xử lý",
};

const isBlankValue = (v) => v === null || v === undefined;

// So sánh sâu; null và undefined (hoặc khoá vắng mặt) coi như bằng nhau
const isSameAuditValue = (a, b) => {
	if (isBlankValue(a) && isBlankValue(b)) return true;
	if (a === b) return true;
	if (typeof a !== "object" || typeof b !== "object" || a === null || b === null) return false;
	if (Array.isArray(a) !== Array.isArray(b)) return false;
	if (Array.isArray(a) && a.length !== b.length) return false;
	const keys = new Set([...Object.keys(a), ...Object.keys(b)]);
	return [...keys].every((k) => isSameAuditValue(a[k], b[k]));
};

// Khoá thực sự thay đổi: có cả cũ và mới -> khoá khác giá trị; chỉ mới (tạo) / chỉ cũ (xoá) -> khoá có giá trị
const changedSnapshotKeys = (oldSnap, newSnap) => {
	if (oldSnap && newSnap) {
		const keys = new Set([...Object.keys(oldSnap), ...Object.keys(newSnap)]);
		return [...keys].filter((k) => !isSameAuditValue(oldSnap[k], newSnap[k]));
	}
	const snap = newSnap || oldSnap || {};
	return Object.keys(snap).filter((k) => !isBlankValue(snap[k]));
};

const summarizeSnapshotFields = (oldSnap, newSnap) => {
	const keys = changedSnapshotKeys(oldSnap, newSnap);
	if (keys.length === 0) return "Không đổi trường nào";
	const labels = [...new Set(keys.map((key) => AUDIT_FIELD_LABELS[key]).filter(Boolean))];
	if (labels.length === 0) return "Xem chi tiết";
	return labels.length > 3 ? `${labels.slice(0, 3).join(", ")}, …` : labels.join(", ");
};

// Trạng thái tài khoản trong snapshot USER_ACCOUNT (giống tab Nhật ký của Quản lý tài khoản)
const accountStatusLabel = (v) =>
	v?.deleted ? "Đã xoá" : v?.isActive ? "Đang hoạt động" : "Đã vô hiệu hoá";

const MODULE_OPTIONS_ADMIN = [
	{ value: "", label: "Tất cả phân hệ" },
	{ value: "AREA", label: "Khu vực" },
	{ value: "ACCESS_CONTROL", label: "Phân quyền" },
	{ value: "ACCESS_REQUEST", label: "Yêu cầu truy cập" },
	{ value: "SYSTEM", label: "Hệ thống" },
	{ value: "GUEST", label: "Khách" },
	// Xem ảnh qua /api/media — chỉ ADMIN (audit_module_roles, V81_1)
	{ value: "SECURITY", label: "An ninh" },
	// Camera & stream lifecycle — chỉ ADMIN (audit_module_roles, V142)
	{ value: "CAMERA", label: "Camera" },
	// Đội bảo vệ, tăng cường, ca trực — ADMIN & FM (audit_module_roles, V144)
	{ value: "GUARD", label: "Đội & ca bảo vệ" },
	// Sự cố an ninh — ADMIN & FM (audit_module_roles, V149)
	{ value: "INCIDENT", label: "Sự cố an ninh" },
];

const MODULE_OPTIONS_FM = [
	{ value: "", label: "Tất cả phân hệ" },
	{ value: "AREA", label: "Khu vực" },
	{ value: "ACCESS_CONTROL", label: "Phân quyền" },
	{ value: "ACCESS_REQUEST", label: "Yêu cầu truy cập" },
	{ value: "GUARD", label: "Đội & ca bảo vệ" },
	{ value: "INCIDENT", label: "Sự cố an ninh" },
];

// Chỉ các giá trị có trong enum AuditTargetType của backend (giá trị khác -> API trả 400)
const TARGET_TYPE_OPTIONS = [
	{ value: "", label: "Tất cả loại đối tượng" },
	{ value: "USER_ACCESS_LEVEL", label: "Cấp truy cập người dùng" },
	{ value: "AREA_ACCESS_RULES", label: "Quy tắc truy cập khu vực" },
	{ value: "AREA_ASSIGNMENT", label: "Phân công nhân sự khu vực" },
	{ value: "LEVEL_PRESET", label: "Mặc định theo loại khu vực" },
	{ value: "AREA_EVENT_MODE", label: "Chế độ sự kiện" },
	{ value: "AREA_EVENT_SCHEDULE", label: "Lịch sự kiện" },
	{ value: "REASON_CATALOG", label: "Danh mục lý do" },
	{ value: "AREA", label: "Khu vực" },
	{ value: "ACCESS_REQUEST", label: "Yêu cầu truy cập" },
	{ value: "GUARD_TEAM", label: "Đội bảo vệ" },
	{ value: "GUARD_TEAM_DISPATCH", label: "Điều động tăng cường" },
	{ value: "GUARD_SHIFT", label: "Ca trực bảo vệ" },
	{ value: "GUARD_SHIFT_REQUEST", label: "Đơn đổi ca / nghỉ phép" },
	{ value: "SECURITY_INCIDENT", label: "Sự cố an ninh" },
];

// Đối tượng của phân hệ GUEST — chỉ ADMIN được đọc (audit_module_roles, V60)
const TARGET_TYPE_OPTIONS_GUEST = [
	{ value: "GUEST_VISIT", label: "Lượt khách" },
	{ value: "GUEST", label: "Khách" },
];

// Đối tượng của phân hệ SECURITY — chỉ ADMIN được đọc (V81, V81_1)
const TARGET_TYPE_OPTIONS_SECURITY = [
	{ value: "FACE_PROFILE", label: "Ảnh khuôn mặt" },
	{ value: "SECURITY_EVIDENCE", label: "Ảnh bằng chứng sự cố" },
	{ value: "INCIDENT_DEAD_LETTER", label: "Tin MQTT sự cố lỗi" },
];

// Đối tượng của phân hệ CAMERA — chỉ ADMIN được đọc (V142)
const TARGET_TYPE_OPTIONS_CAMERA = [
	{ value: "CAMERA", label: "Camera" },
];

// Màu badge "Loại sự kiện" theo bảng màu của thiết kế (category-badge--*)
const TARGET_TYPE_CATEGORY = {
	CAMERA: "warning",
	USER_ACCESS_LEVEL: "purple",
	AREA_ACCESS_RULES: "purple",
	AREA_ASSIGNMENT: "purple",
	LEVEL_PRESET: "purple",
	AREA: "success",
	AREA_GEOMETRY: "success",
	AREA_CAMERAS: "success",
	AREA_EVENT_MODE: "success",
	AREA_EVENT_SCHEDULE: "success",
	ACCESS_REQUEST: "warning",
	GUARD_TEAM: "purple",
	GUARD_TEAM_DISPATCH: "warning",
	GUARD_SHIFT: "success",
	GUARD_SHIFT_REQUEST: "warning",
	SECURITY_INCIDENT: "warning",
};

// Nhãn tiếng Việt cho các trường cài đặt phát hiện của camera (CameraDetectionSettingsAuditSnapshot)
const CAMERA_DETECTION_FIELDS = [
	{ key: "aiEnabled", label: "Chạy AI" },
	{ key: "dayEnabled", label: "Ban ngày" },
	{ key: "nightEnabled", label: "Ban đêm" },
	{ key: "unknownAlertEnabled", label: "Người lạ" },
	{ key: "unauthorizedAlertEnabled", label: "Người không có quyền" },
	{ key: "intrusionAlertEnabled", label: "Đột nhập ngoài giờ" },
	{ key: "suspiciousMotionEnabled", label: "Chuyển động lạ" },
	{ key: "tailgatingAlertEnabled", label: "Nghi ngờ ẩn nấp sau người khác" },
	{ key: "animalAlertEnabled", label: "Động vật" },
	{ key: "disguisedAlertEnabled", label: "Người hóa trang động vật" },
	{
		key: "livenessMode",
		label: "Chống giả mạo ảnh in",
		format: (v) => (v === "ENFORCE" ? "Bật" : v === "OFF" ? "Tắt" : v || "—"),
	},
];

// "yyyy-MM-dd" theo giờ máy, dùng cho ô ngày và nút "Hôm nay"
const todayInputValue = () => {
	const d = new Date();
	const pad = (n) => String(n).padStart(2, "0");
	return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
};

export default function AuditLogPage() {
	const { user: currentUser } = useAuth();
	const isAdmin = currentUser?.role === ROLES.ADMIN;

	const [logs, setLogs] = useState([]);
	const [loadingLogs, setLoadingLogs] = useState(false);
	const [loadError, setLoadError] = useState(null);
	const [currentPage, setCurrentPage] = useState(0);
	const [totalPages, setTotalPages] = useState(0);
	const [totalElements, setTotalElements] = useState(0);
	const [pageSize] = useState(20);

	// Filters
	const [filterModule, setFilterModule] = useState("");
	const [filterCorrelationId, setFilterCorrelationId] = useState("");
	const [filterTargetType, setFilterTargetType] = useState("");
	const [filterAreaId, setFilterAreaId] = useState("");
	const [filterSubjectUser, setFilterSubjectUser] = useState(null);
	const [filterChangedByUser, setFilterChangedByUser] = useState(null);
	const [filterFrom, setFilterFrom] = useState("");
	const [filterTo, setFilterTo] = useState("");

	const [areasList, setAreasList] = useState([]);

	useEffect(() => {
		const fetchAreas = async () => {
			try {
				const res = await getAreas({ size: 100 });
				setAreasList(res?.content || []);
			} catch (err) {
				console.error("Lỗi tải danh sách khu vực:", err);
			}
		};
		fetchAreas();
	}, []);

	const loadAuditLogs = useCallback(
		async (page = 0, overrideCorrelationId = undefined) => {
			setLoadingLogs(true);
			setLoadError(null);
			try {
				const corrId =
					overrideCorrelationId !== undefined
						? overrideCorrelationId
						: filterCorrelationId;
				const params = {
					page,
					size: pageSize,
				};
				if (filterModule) params.module = filterModule;
				if (corrId) params.correlationId = corrId;
				if (filterTargetType) params.targetType = filterTargetType;
				if (filterAreaId) params.areaId = filterAreaId;
				if (filterSubjectUser?.id) params.subjectUserId = filterSubjectUser.id;
				if (filterChangedByUser?.id) params.changedBy = filterChangedByUser.id;
				// Ngày lọc là ngày theo giờ Việt Nam (UTC+7), không phải UTC
				if (filterFrom) params.from = `${filterFrom}T00:00:00+07:00`;
				if (filterTo) params.to = `${filterTo}T23:59:59+07:00`;

				const res = await getAuditLogs(params);
				setLogs(res?.content || []);
				setTotalPages(res?.totalPages || 0);
				setTotalElements(res?.totalElements || 0);
				setCurrentPage(page);
			} catch (err) {
				console.error("Lỗi tải nhật ký thay đổi:", err);
				const httpStatus = err?.status ?? err?.response?.status;
				if (httpStatus === 403) {
					setLoadError("Bạn không có quyền xem nhật ký của phân hệ này");
				} else {
					setLoadError(err?.message || "Không thể tải nhật ký phân quyền");
				}
				setLogs([]);
			} finally {
				setLoadingLogs(false);
			}
		},
		[
			filterModule,
			filterCorrelationId,
			filterTargetType,
			filterAreaId,
			filterSubjectUser,
			filterChangedByUser,
			filterFrom,
			filterTo,
			pageSize,
		],
	);

	useEffect(() => {
		loadAuditLogs(0);
	}, [loadAuditLogs]);

	const handleClearCorrelationFilter = () => {
		setFilterCorrelationId("");
		loadAuditLogs(0, "");
	};

	const hasActiveFilters = Boolean(
		filterModule ||
		filterCorrelationId ||
		filterTargetType ||
		filterAreaId ||
		filterFrom ||
		filterTo ||
		filterSubjectUser ||
		filterChangedByUser,
	);

	const handleResetFilters = () => {
		setFilterModule("");
		setFilterCorrelationId("");
		setFilterTargetType("");
		setFilterAreaId("");
		setFilterFrom("");
		setFilterTo("");
		setFilterSubjectUser(null);
		setFilterChangedByUser(null);
	};

	// Nút "Tất cả / Hôm nay": chỉ đặt khoảng ngày (from / to) gửi lên API
	const today = todayInputValue();
	const isTodayRange = filterFrom === today && filterTo === today;
	const isAllRange = !filterFrom && !filterTo;
	const handleSelectAllTime = () => {
		setFilterFrom("");
		setFilterTo("");
	};
	const handleSelectToday = () => {
		setFilterFrom(today);
		setFilterTo(today);
	};

	const renderCategoryBadge = (targetType) => {
		const variant = TARGET_TYPE_CATEGORY[targetType] || "default";
		return (
			<span className={`category-badge category-badge--${variant}`}>
				{TARGET_TYPE_LABELS[targetType] || targetType}
			</span>
		);
	};

	const getAuditReasonText = (log) => {
		const { targetType, action, oldValue, newValue } = log;
		let label = null;
		if (targetType === "AREA_EVENT_SCHEDULE") {
			const snap = newValue || oldValue || {};
			label =
				action === "CANCEL"
					? snap.cancelReasonLabel || snap.reasonLabel
					: snap.reasonLabel;
		} else if (
			["ENABLE_EVENT_MODE", "DISABLE_EVENT_MODE", "EXTEND_EVENT_MODE"].includes(
				action,
			)
		) {
			label = newValue?.reasonLabel || oldValue?.reasonLabel;
		}
		if (label && log.reason && log.reason !== label)
			return `${label} – ${log.reason}`;
		return log.reason || label || null;
	};

	const renderAuditChange = (log) => {
		const { targetType, action, oldValue, newValue } = log;

		if (action === "EXPIRE_EVENT_MODE") {
			const plannedEnd = newValue?.plannedEnd || oldValue?.plannedEnd;
			return (
				<div className="audit-detail-rules">
					<div className="audit-detail-row">
						<span className="audit-row-label">Kết thúc dự kiến:</span>
						<strong className="audit-val--new">
							{plannedEnd ? formatDateTime(plannedEnd) : "—"}
						</strong>
					</div>
				</div>
			);
		}

		if (targetType === "AREA_EVENT_SCHEDULE") {
			const snap = newValue || oldValue || {};
			const formatRange = (v) =>
				v?.startAt || v?.endAt
					? `${v?.startAt ? formatDateTime(v.startAt) : "—"} → ${v?.endAt ? formatDateTime(v.endAt) : "—"}`
					: "—";
			const oldRange = formatRange(oldValue);
			const newRange = formatRange(newValue);
			const statusLabels = {
				SCHEDULED: "Đã lên lịch",
				STARTED: "Đã bắt đầu",
				COMPLETED: "Đã kết thúc",
				ENDED_EARLY: "Kết thúc sớm",
				CANCELLED: "Đã huỷ",
				FAILED: "Thất bại",
			};
			const oldStatus = oldValue?.status;
			const newStatus = newValue?.status;
			// V87: tên sự kiện (audit trước V87 không có khoá title)
			const oldTitle = oldValue?.title;
			const newTitle = newValue?.title;

			return (
				<div className="audit-detail-rules">
					{(oldTitle || newTitle) && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Tên sự kiện:</span>
							{oldTitle && newTitle && oldTitle !== newTitle ? (
								<>
									<span>{oldTitle}</span>
									<span className="audit-arrow">→</span>
									<strong className="audit-val--new">{newTitle}</strong>
								</>
							) : (
								<strong className="audit-val--new">{newTitle || oldTitle}</strong>
							)}
						</div>
					)}
					<div className="audit-detail-row">
						<span className="audit-row-label">Thời gian:</span>
						{oldValue && newValue && oldRange !== newRange ? (
							<>
								<span>{oldRange}</span>
								<span className="audit-arrow">→</span>
								<strong className="audit-val--new">{newRange}</strong>
							</>
						) : (
							<strong className="audit-val--new">
								{newValue ? newRange : oldRange}
							</strong>
						)}
					</div>
					{(oldStatus || newStatus) && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Trạng thái:</span>
							{oldStatus && newStatus && oldStatus !== newStatus ? (
								<>
									<span>{statusLabels[oldStatus] || oldStatus}</span>
									<span className="audit-arrow">→</span>
									<strong className="audit-val--new">
										{statusLabels[newStatus] || newStatus}
									</strong>
								</>
							) : (
								<strong className="audit-val--new">
									{statusLabels[newStatus || oldStatus] ||
										newStatus ||
										oldStatus}
								</strong>
							)}
						</div>
					)}
					{action === "FAIL" && snap.failReason && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Lý do lỗi:</span>
							<span className="audit-val--fail">{snap.failReason}</span>
						</div>
					)}
				</div>
			);
		}

		if (targetType === "USER_ACCESS_LEVEL") {
			const oldLvl = oldValue?.accessLevel;
			const newLvl = newValue?.accessLevel;
			return (
				<div className="audit-detail-rules">
					<div className="audit-detail-row">
						<span className="audit-row-label">Cấp độ:</span>
						{oldLvl !== undefined && newLvl !== undefined ? (
							<>
								<span>Cấp {oldLvl}</span>
								<span className="audit-arrow">→</span>
								<strong className="audit-val--new">Cấp {newLvl}</strong>
							</>
						) : (
							<strong className="audit-val--new">Cấp {newLvl ?? oldLvl}</strong>
						)}
					</div>
				</div>
			);
		}

		if (targetType === "AREA_ACCESS_RULES" || targetType === "LEVEL_PRESET") {
			const oldLvl = oldValue?.areaAccessLevel ?? oldValue?.accessLevel;
			const newLvl = newValue?.areaAccessLevel ?? newValue?.accessLevel;
			const oldExp = oldValue?.explicitAuthorizationRequired;
			const newExp = newValue?.explicitAuthorizationRequired;
			// V83: cờ chỉ định đã bỏ; chỉ bản ghi cũ còn trường này
			const hasExplicit = oldExp !== undefined || newExp !== undefined;
			// Bản ghi gộp loại V83 có areaLevel (tên loại cũ hiển thị "Bảo mật (cũ: ...)")
			const oldType = oldValue?.areaLevel;
			const newType = newValue?.areaLevel;

			return (
				<div className="audit-detail-rules">
					{(oldType || newType) && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Loại khu vực:</span>
							{oldType && newType && oldType !== newType ? (
								<>
									<span>{getLevelConfig(oldType).name}</span>
									<span className="audit-arrow">→</span>
									<strong className="audit-val--new">{getLevelConfig(newType).name}</strong>
								</>
							) : (
								<strong className="audit-val--new">{getLevelConfig(newType || oldType).name}</strong>
							)}
						</div>
					)}
					<div className="audit-detail-row">
						<span className="audit-row-label">Cấp truy cập:</span>
						{oldLvl !== undefined &&
							newLvl !== undefined &&
							oldLvl !== newLvl ? (
							<>
								<span>Cấp {oldLvl}</span>
								<span className="audit-arrow">→</span>
								<strong className="audit-val--new">Cấp {newLvl}</strong>
							</>
						) : (
							<strong className="audit-val--new">
								Cấp {newLvl ?? oldLvl ?? "—"}
							</strong>
						)}
					</div>
					{hasExplicit && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Yêu cầu chỉ định:</span>
							{oldExp !== undefined &&
								newExp !== undefined &&
								oldExp !== newExp ? (
								<>
									<span>{oldExp ? "Bật" : "Tắt"}</span>
									<span className="audit-arrow">→</span>
									<strong className="audit-val--new">
										{newExp ? "Bật" : "Tắt"}
									</strong>
								</>
							) : (
								<strong className="audit-val--new">
									{(newExp ?? oldExp) ? "Bật" : "Tắt"}
								</strong>
							)}
						</div>
					)}
				</div>
			);
		}

		if (targetType === "SECURITY_INCIDENT") {
			const oldInc = oldValue || {};
			const newInc = newValue || {};
			const snap = newValue || oldValue || {};
			const camCode = snap.cameraCode;
			const eventLabel = snap.eventType
				? INCIDENT_EVENT_LABELS[snap.eventType] || snap.eventType
				: null;
			const sevLabel = snap.severity
				? INCIDENT_SEVERITY_META[snap.severity]?.label || snap.severity
				: null;
			const incStatusLabel = (s) => INCIDENT_STATUS_META[s]?.label || s || "—";
			const stageLabel = (st) =>
				st === "STEP1" ? "Mời theo đợt" : st === "BROADCAST" ? "Phát toàn bộ" : st || "—";
			const outcomeLabel = (o) =>
				o === "VERIFIED" ? "Vi phạm thật" : o === "DISMISSED" ? "Báo động giả" : o || "—";

			return (
				<div className="audit-detail-rules">
					{(camCode || eventLabel || sevLabel) && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Sự cố:</span>
							<strong>
								{[camCode, eventLabel, sevLabel].filter(Boolean).join(" · ")}
							</strong>
						</div>
					)}
					{oldInc.status !== newInc.status && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Trạng thái:</span>
							<span>{incStatusLabel(oldInc.status)}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">
								{incStatusLabel(newInc.status)}
							</strong>
						</div>
					)}
					{oldInc.dispatchStage !== newInc.dispatchStage && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Điều phối:</span>
							<span>{stageLabel(oldInc.dispatchStage)}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">
								{stageLabel(newInc.dispatchStage)}
							</strong>
						</div>
					)}
					{newInc.outcome && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Kết quả:</span>
							<strong className="audit-val--new">
								{outcomeLabel(newInc.outcome)}
							</strong>
						</div>
					)}
				</div>
			);
		}

		if (targetType === "CAMERA") {
			const oldCam = oldValue || {};
			const newCam = newValue || {};
			const code = newCam.cameraCode || oldCam.cameraCode;
			const name = newCam.name || oldCam.name;
			const cameraStatusLabel = (s) =>
				s === "ACTIVE" ? "Đang bật" : s === "DECOMMISSIONED" ? "Đã tắt" : s || "—";
			const opStatusLabel = (s) =>
				s === "ONLINE" ? "Đang kết nối" : s === "OFFLINE" ? "Mất kết nối" : s || "—";
			const camTypeLabel = (t) =>
				t === "RESTRICTED_AREA"
					? "Phòng hạn chế (AI 24/7)"
					: t === "PUBLIC_AREA"
						? "Phòng công cộng (AI giờ giới nghiêm)"
						: t === "CORRIDOR"
							? "Hành lang (AI giờ giới nghiêm)"
							: t || "—";
			const formatBool = (v) => (v ? "Bật" : "Tắt");
			const detectionDiffs = CAMERA_DETECTION_FIELDS.filter((f) => {
				const hasOld = oldCam[f.key] !== undefined && oldCam[f.key] !== null;
				const hasNew = newCam[f.key] !== undefined && newCam[f.key] !== null;
				if (!hasOld && !hasNew) return false;
				if (hasOld && hasNew) return oldCam[f.key] !== newCam[f.key];
				return true;
			});

			return (
				<div className="audit-detail-rules">
					{(code || name) && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Camera:</span>
							<code className="audit-code-pill">{code || name}</code>
						</div>
					)}
					{oldCam.name && newCam.name && oldCam.name !== newCam.name && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Tên camera:</span>
							<span className="audit-diff-old">{oldCam.name}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">{newCam.name}</strong>
						</div>
					)}
					{oldCam.cameraType !== newCam.cameraType && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Chế độ AI:</span>
							<span className="audit-diff-old">{camTypeLabel(oldCam.cameraType)}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">{camTypeLabel(newCam.cameraType)}</strong>
						</div>
					)}
					{oldCam.status !== newCam.status && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Trạng thái:</span>
							<span className="audit-diff-old">{cameraStatusLabel(oldCam.status)}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">{cameraStatusLabel(newCam.status)}</strong>
						</div>
					)}
					{oldCam.operationalStatus !== newCam.operationalStatus && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Luồng stream:</span>
							<span className="audit-diff-old">{opStatusLabel(oldCam.operationalStatus)}</span>
							<span className="audit-arrow">→</span>
							<strong className="audit-val--new">
								{opStatusLabel(newCam.operationalStatus)}
							</strong>
						</div>
					)}
					{detectionDiffs.map((f) => {
						const fmt = f.format || formatBool;
						const hasOld = oldCam[f.key] !== undefined && oldCam[f.key] !== null;
						const hasNew = newCam[f.key] !== undefined && newCam[f.key] !== null;
						return (
							<div key={f.key} className="audit-detail-row">
								<span className="audit-row-label">{f.label}:</span>
								{hasOld && hasNew ? (
									<>
										<span className="audit-diff-old">{fmt(oldCam[f.key])}</span>
										<span className="audit-arrow">→</span>
										<strong className="audit-val--new">{fmt(newCam[f.key])}</strong>
									</>
								) : (
									<strong className="audit-val--new">
										{fmt(hasNew ? newCam[f.key] : oldCam[f.key])}
									</strong>
								)}
							</div>
						);
					})}
					{newCam.deleted && !oldCam.deleted && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Xóa mềm:</span>
							<strong className="audit-val--new">Đã xóa</strong>
						</div>
					)}
				</div>
			);
		}

		// USER_ACCOUNT: hiện như tab Nhật ký của Quản lý tài khoản. Snapshot không có e-mail / mật khẩu / token.
		if (targetType === "USER_ACCOUNT") {
			const newV = newValue || {};
			if (action === "CREATE") {
				return (
					<div className="audit-detail-rules">
						<div className="audit-detail-row">
							<span className="audit-row-label">Vai trò:</span>
							<strong className="audit-val--new">{ROLE_LABELS[newV.role] || newV.role || "—"}</strong>
						</div>
						<div className="audit-detail-row">
							<span className="audit-row-label">Cấp truy cập:</span>
							<strong className="audit-val--new">Cấp {newV.accessLevel ?? "—"}</strong>
						</div>
						<div className="audit-detail-row">
							<span className="audit-row-label">Có khuôn mặt:</span>
							<strong className="audit-val--new">{newV.hasFaceData ? "Có" : "Không"}</strong>
						</div>
					</div>
				);
			}
			return (
				<div className="audit-detail-rules">
					<div className="audit-detail-row">
						<span className="audit-row-label">Trạng thái:</span>
						<span>{accountStatusLabel(oldValue)}</span>
						<span className="audit-arrow">→</span>
						<strong className="audit-val--new">{accountStatusLabel(newValue)}</strong>
					</div>
					{newV.cancelledRequests != null && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Đơn bị huỷ:</span>
							<strong>{newV.cancelledRequests}</strong>
						</div>
					)}
					{newV.revokedAssignments != null && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Nhân sự chỉ định bị thu hồi:</span>
							<strong>{newV.revokedAssignments}</strong>
						</div>
					)}
					{newV.websocketSessionsToClose != null && (
						<div className="audit-detail-row">
							<span className="audit-row-label">Phiên kết nối bị đóng:</span>
							<strong>{newV.websocketSessionsToClose}</strong>
						</div>
					)}
				</div>
			);
		}

		// Default JSON fallback summary: chỉ liệt kê trường thực sự thay đổi
		const snap = newValue || oldValue;
		if (!snap) return null;
		const isObjectSnap = (v) => v == null || typeof v === "object";
		return (
			<div className="audit-detail-rules">
				<span className="audit-val--json-summary">
					{isObjectSnap(oldValue) && isObjectSnap(newValue)
						? summarizeSnapshotFields(oldValue, newValue)
						: String(snap)}
				</span>
			</div>
		);
	};

	const moduleOptions = isAdmin ? MODULE_OPTIONS_ADMIN : MODULE_OPTIONS_FM;
	const targetTypeOptions = isAdmin
		? [
				...TARGET_TYPE_OPTIONS,
				...TARGET_TYPE_OPTIONS_GUEST,
				...TARGET_TYPE_OPTIONS_SECURITY,
				...TARGET_TYPE_OPTIONS_CAMERA,
			]
		: TARGET_TYPE_OPTIONS;
	const activeFilterChips = [
		filterChangedByUser && {
			key: "actor",
			label: `Người thực hiện: ${filterChangedByUser.fullName}`,
			onClear: () => setFilterChangedByUser(null),
		},
		filterSubjectUser && {
			key: "subject",
			label: `Đối tượng: ${filterSubjectUser.fullName}`,
			onClear: () => setFilterSubjectUser(null),
		},
		filterModule && {
			key: "module",
			label: `Phân hệ: ${moduleOptions.find((m) => m.value === filterModule)?.label || filterModule}`,
			onClear: () => setFilterModule(""),
		},
		filterTargetType && {
			key: "targetType",
			label: `Loại: ${targetTypeOptions.find((t) => t.value === filterTargetType)?.label || filterTargetType}`,
			onClear: () => setFilterTargetType(""),
		},
		filterAreaId && {
			key: "area",
			label: `Khu vực: ${areasList.find((a) => String(a.id) === String(filterAreaId))?.name || "Đã chọn"}`,
			onClear: () => setFilterAreaId(""),
		},
		(filterFrom || filterTo) && {
			key: "dates",
			label: `Ngày: ${filterFrom || "…"} → ${filterTo || "…"}`,
			onClear: () => {
				setFilterFrom("");
				setFilterTo("");
			},
		},
	].filter(Boolean);

	return (
		<div className="audit-log-page">
			<PageHeader
				title="Nhật ký kiểm toán"
				description="Sổ cái truy vết mọi thay đổi phân quyền, cấu hình camera, quy tắc khu vực và tác vụ hệ thống."
				actions={
					<div className="audit-header-telemetry">
						<div className="audit-telemetry-pill">
							<span className="audit-telemetry-pill__dot" aria-hidden="true" />
							<span className="audit-telemetry-pill__label">Tổng bản ghi</span>
							<strong className="audit-telemetry-pill__value tabular-nums">
								{totalElements.toLocaleString("vi-VN")}
							</strong>
						</div>
						<button
							type="button"
							className="audit-refresh-btn"
							aria-label="Làm mới nhật ký"
							title="Làm mới nhật ký"
							onClick={() => loadAuditLogs(currentPage)}
							disabled={loadingLogs}
						>
							<RotateCcw
								size={15}
								className={loadingLogs ? "animate-spin" : ""}
							/>
							<span>Làm mới</span>
						</button>
					</div>
				}
			/>

			{filterCorrelationId && (
				<div className="audit-correlation-banner">
					<div className="audit-correlation-banner__content">
						<Link size={15} />
						<span>Đang lọc theo mã thao tác (Correlation ID):</span>
						<span className="audit-correlation-banner__id">
							{filterCorrelationId}
						</span>
					</div>
					<button
						type="button"
						className="audit-correlation-clear-btn"
						onClick={handleClearCorrelationFilter}
					>
						<X size={13} />
						<span>Xóa lọc</span>
					</button>
				</div>
			)}

			<div className="section-card">
				{/* Command Filter Dock */}
				<div className="audit-command-dock">
					<div className="audit-dock-head">
						<span className="audit-dock-head__title">
							<SlidersHorizontal size={14} />
							<span>Bộ lọc truy vết</span>
						</span>
						{hasActiveFilters && (
							<button
								type="button"
								className="audit-dock-reset-link"
								onClick={handleResetFilters}
							>
								<X size={13} />
								<span>Xoá tất cả ({activeFilterChips.length})</span>
							</button>
						)}
					</div>

					<div className="audit-user-filters">
						<div className="audit-user-filter">
							<span className="audit-user-filter__label">
								<UserCheck size={13} />
								<span>Người thực hiện</span>
							</span>
							<UserSearchCombobox
								selectedUser={filterChangedByUser}
								onSelect={(u) => setFilterChangedByUser(u)}
								onClear={() => setFilterChangedByUser(null)}
								placeholder="Tìm theo tên hoặc mã người thực hiện..."
								ariaLabel="Lọc theo người thực hiện"
							/>
						</div>
						<div className="audit-user-filter">
							<span className="audit-user-filter__label">
								<Shield size={13} />
								<span>Người bị tác động</span>
							</span>
							<UserSearchCombobox
								selectedUser={filterSubjectUser}
								onSelect={(u) => setFilterSubjectUser(u)}
								onClear={() => setFilterSubjectUser(null)}
								placeholder="Tìm theo tên hoặc mã người bị tác động..."
								ariaLabel="Lọc theo người bị tác động"
							/>
						</div>
					</div>

					<div className="audit-filter-controls">
						<Select
							className="ui-select-group--filter"
							aria-label="Phân hệ"
							value={filterModule}
							onChange={(e) => setFilterModule(e.target.value)}
							options={moduleOptions}
						/>

						<Select
							className="ui-select-group--filter"
							aria-label="Loại đối tượng"
							value={filterTargetType}
							onChange={(e) => setFilterTargetType(e.target.value)}
							options={targetTypeOptions}
						/>

						<Select
							className="ui-select-group--filter"
							aria-label="Khu vực"
							value={filterAreaId}
							onChange={(e) => setFilterAreaId(e.target.value)}
							options={[
								{ value: "", label: "Tất cả khu vực" },
								...areasList.map((a) => {
									const loc = formatLocation(a.building, a.floor);
									return { value: a.id, label: loc ? `${a.name} (${loc})` : a.name };
								}),
							]}
						/>

						<div className="audit-date-range">
							<Calendar size={14} className="audit-date-icon" aria-hidden="true" />
							<label
								className="audit-date-label"
								htmlFor="audit-filter-from"
							>
								Từ
							</label>
							<input
								id="audit-filter-from"
								type="date"
								className="audit-date-input tabular-nums"
								value={filterFrom}
								onChange={(e) => setFilterFrom(e.target.value)}
							/>
							<span className="audit-date-sep" aria-hidden="true">–</span>
							<label
								className="audit-date-label"
								htmlFor="audit-filter-to"
							>
								Đến
							</label>
							<input
								id="audit-filter-to"
								type="date"
								className="audit-date-input tabular-nums"
								value={filterTo}
								onChange={(e) => setFilterTo(e.target.value)}
							/>
						</div>

						<div className="audit-time-toggle" role="group" aria-label="Khoảng thời gian nhanh">
							<button
								type="button"
								className={`toggle-btn ${isAllRange ? "active" : ""}`}
								onClick={handleSelectAllTime}
							>
								Tất cả
							</button>
							<button
								type="button"
								className={`toggle-btn ${isTodayRange ? "active" : ""}`}
								onClick={handleSelectToday}
							>
								Hôm nay
							</button>
						</div>
					</div>

					{activeFilterChips.length > 0 && (
						<div className="audit-active-chips" aria-label="Bộ lọc đang áp dụng">
							{activeFilterChips.map((chip) => (
								<span key={chip.key} className="audit-active-chip">
									<span>{chip.label}</span>
									<button
										type="button"
										className="audit-active-chip__close"
										onClick={chip.onClear}
										aria-label={`Bỏ lọc ${chip.label}`}
									>
										<X size={12} />
									</button>
								</span>
							))}
						</div>
					)}
				</div>

				{/* Ledger Table */}
				{loadingLogs ? (
					<LoadingState text="Đang tải nhật ký thay đổi..." />
				) : loadError ? (
					<ErrorState
						message={loadError}
						onRetry={() => loadAuditLogs(currentPage)}
					/>
				) : logs.length === 0 ? (
					<EmptyState
						icon={History}
						title="Không tìm thấy bản ghi nhật ký phù hợp"
						description="Thử thay đổi bộ lọc tìm kiếm để xem kết quả khác."
					/>
				) : (
					<>
						<div className="table-wrapper">
							<table className="data-table audit-ledger-table">
								<thead>
									<tr>
										<th style={{ width: "128px" }}>THỜI GIAN</th>
										<th style={{ width: "185px" }}>NGƯỜI THỰC HIỆN</th>
										<th style={{ width: "160px" }}>LOẠI SỰ KIỆN</th>
										<th>HÀNH ĐỘNG &amp; CHI TIẾT</th>
										<th style={{ width: "210px" }}>ĐỐI TƯỢNG</th>
									</tr>
								</thead>
								<tbody>
									{logs.map((log) => {
										const reasonText = getAuditReasonText(log);
										const changeDetail = renderAuditChange(log);
										const isSystemActor =
											log.actorType === "SYSTEM" || !log.changedByName;
										return (
											<tr key={log.id}>
												<td className="audit-cell-time">
													<div className="flex-col-stack">
														<span className="audit-time-main tabular-nums">
															{formatTime(log.changedAt)}
														</span>
														<span className="audit-date-sub tabular-nums">
															{formatDate(log.changedAt)}
														</span>
													</div>
												</td>
												<td>
													{isSystemActor ? (
														<div className="audit-actor-box">
															<span className="audit-system-badge" title={log.actorSource || undefined}>
																<span className="audit-system-badge__dot" aria-hidden="true" />
																{renderSystemActor(log.actorSource)}
															</span>
														</div>
													) : (
														<div className="flex-col-stack">
															<span className="font-semibold">
																{log.changedByName}
															</span>
															{log.changedByUserCode && (
																<code className="audit-user-code">
																	{log.changedByUserCode}
																</code>
															)}
														</div>
													)}
												</td>
												<td>{renderCategoryBadge(log.targetType)}</td>
												<td className="audit-cell-action">
													<div className="flex-col-stack">
														<span className="audit-action-title">
															{getActionLabel(log.targetType, log.action)}
														</span>
														{changeDetail}
														{reasonText && (
															<div
																className="audit-reason-quote"
																title={reasonText}
															>
																<span className="audit-reason-quote__label">Lý do:</span>{" "}
																<span>{reasonText}</span>
															</div>
														)}
													</div>
												</td>
												<td>
													{log.areaName || log.subjectUserName ? (
														<div className="audit-target-meta">
															{log.areaName && (
																<div className="audit-target-item">
																	<span className="audit-target-item__k">Khu vực</span>
																	<span className="audit-target-item__v">{log.areaName}</span>
																</div>
															)}
															{log.subjectUserName && (
																<div className="audit-target-item">
																	<span className="audit-target-item__k">Người dùng</span>
																	<span className="audit-target-item__v">
																		{log.subjectUserName}
																		{log.subjectUserCode
																			? ` (${log.subjectUserCode})`
																			: ""}
																	</span>
																</div>
															)}
														</div>
													) : (
														<span className="text-muted">—</span>
													)}
												</td>
											</tr>
										);
									})}
								</tbody>
							</table>
						</div>

						{totalPages > 1 && (
							<div className="pagination-bar audit-pagination-bar">
								<span className="pagination-info tabular-nums">
									Trang <strong>{currentPage + 1}</strong> / {totalPages} · {totalElements.toLocaleString("vi-VN")} bản ghi
								</span>
								<div className="pagination-actions">
									<Button
										variant="outline"
										size="sm"
										disabled={currentPage === 0 || loadingLogs}
										onClick={() => loadAuditLogs(currentPage - 1)}
									>
										Trang trước
									</Button>
									<Button
										variant="outline"
										size="sm"
										disabled={currentPage >= totalPages - 1 || loadingLogs}
										onClick={() => loadAuditLogs(currentPage + 1)}
									>
										Trang sau
									</Button>
								</div>
							</div>
						)}
					</>
				)}
			</div>
		</div>
	);
}
