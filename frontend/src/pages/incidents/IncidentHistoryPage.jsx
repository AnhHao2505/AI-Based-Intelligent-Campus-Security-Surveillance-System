import { useCallback, useEffect, useState } from "react";
import { Camera as CameraIcon, CirclePlay, RotateCcw, Search, ShieldAlert } from "lucide-react";
import "../../styles/AccessHistoryPage.css";
import PageHeader from "../../components/ui/PageHeader";
import { Badge, Button, EmptyState, ErrorState, Input, LoadingState, Pagination, Select, Table } from "../../components/ui";
import AccessResultBadge from "../../components/accessHistory/AccessResultBadge";
import IncidentEvidenceModal from "../../components/incidents/IncidentEvidenceModal";
import { incidentApi } from "../../api/incidentApi";
import { useAuth } from "../../context/AuthContext";
import { ROLES } from "../../constants/roles";
import {
	dateRangeError,
	defaultDateRange,
	parseIncidentNotes,
	placeholderUserCodeLabel,
	toRangeParams,
} from "../../utils/accessHistoryHelpers";
import { formatDateTime } from "../../utils/formatDateTime";
import { useStompSubscription } from "../../hooks/useStompSubscription";
import {
	INCIDENT_UPDATES_TOPIC,
	incidentWorkflowFields,
	isG2IncidentType,
	needsIncidentDetailsRefresh,
} from "../../utils/incidentOnSite";

const PAGE_SIZE = 20;

const INCIDENT_TYPE_OPTIONS = [
	{ value: "", label: "Tất cả loại sự cố" },
	{ value: "UNAUTHORIZED_PERSON", label: "Không có quyền" },
	{ value: "UNKNOWN_PERSON", label: "Người lạ" },
	{ value: "PERSON_INTRUSION", label: "Đột nhập ngoài giờ" },
	{ value: "SUSPICIOUS_MOVING_OBJECT", label: "Vật thể bất thường" },
	{ value: "ANIMAL_INTRUSION", label: "Động vật xâm nhập" },
	{ value: "DISGUISED_PERSON", label: "Người hoá trang" },
	{ value: "FACE_SPOOF", label: "Giả mạo khuôn mặt" },
	{ value: "TAILGATING", label: "Bám đuôi trái phép" },
];

const INCIDENT_STATUS_OPTIONS = [
	{ value: "", label: "Tất cả trạng thái" },
	{ value: "NEW", label: "Chưa tiếp nhận" },
	{ value: "CLAIMED", label: "Đang xử lý" },
	{ value: "RESOLVED_VERIFIED", label: "Đã xác minh" },
	{ value: "RESOLVED_DISMISSED", label: "Đã bác bỏ" },
];

const STATUS_BADGE_META = {
	NEW: { label: "Chưa tiếp nhận", variant: "danger" },
	CLAIMED: { label: "Đang xử lý", variant: "warning" },
	RESOLVED_VERIFIED: { label: "Đã xác minh", variant: "success" },
	RESOLVED_DISMISSED: { label: "Đã bác bỏ", variant: "neutral" },
};

/**
 * Tra cứu sự cố an ninh toàn hệ thống (ADMIN, FACILITY_MANAGER, GUARD) — GET /api/incidents/search.
 * Lọc theo khu vực, từ khóa người / camera, loại sự cố, trạng thái và khoảng ngày (cùng bố cục Lịch sử vào khu vực).
 */
export default function IncidentHistoryPage({
	embedded = false,
	areaOptions: externalAreaOptions,
	sharedFilters,
}) {
	const { user } = useAuth();
	const canViewVideo = user?.role === ROLES.ADMIN || user?.role === ROLES.GUARD;
	// Màn Cấu hình hệ thống (lịch sử AI Profile) chỉ ADMIN vào được
	const canOpenAiProfile = user?.role === ROLES.ADMIN;

	const [localAreaOptions, setLocalAreaOptions] = useState([{ value: "", label: "Tất cả khu vực" }]);
	const [localAreaId, setLocalAreaId] = useState("");
	const [searchInput, setSearchInput] = useState("");
	const [search, setSearch] = useState("");
	const [eventType, setEventType] = useState("");
	const [status, setStatus] = useState("");
	const [includeSuperseded, setIncludeSuperseded] = useState(false);
	const [localFromDate, setLocalFromDate] = useState(() => defaultDateRange().from);
	const [localToDate, setLocalToDate] = useState(() => defaultDateRange().to);

	const areaOptions = externalAreaOptions ?? localAreaOptions;
	const areaId = sharedFilters ? sharedFilters.areaId : localAreaId;
	const fromDate = sharedFilters ? sharedFilters.fromDate : localFromDate;
	const toDate = sharedFilters ? sharedFilters.toDate : localToDate;

	const [incidents, setIncidents] = useState([]);
	const [page, setPage] = useState(0);
	const [totalPages, setTotalPages] = useState(0);
	const [totalElements, setTotalElements] = useState(0);
	const [loading, setLoading] = useState(true);
	const [error, setError] = useState(null);
	const [evidenceModal, setEvidenceModal] = useState(null);

	const rangeError = dateRangeError(fromDate, toDate);

	useEffect(() => {
		if (externalAreaOptions) return;
		const fetchAreas = async () => {
			try {
				const areas = await incidentApi.getAreaOptions();
				const list = Array.isArray(areas) ? areas : [];
				setLocalAreaOptions([
					{ value: "", label: "Tất cả khu vực" },
					...list.map((a) => ({ value: a.id, label: a.name })),
				]);
			} catch (err) {
				console.error("Lỗi tải danh sách khu vực lọc sự cố:", err);
			}
		};
		fetchAreas();
	}, [externalAreaOptions]);

	// Gõ từ khóa tìm kiếm: chờ 400ms rồi mới gọi API
	useEffect(() => {
		const handler = setTimeout(() => {
			setSearch(searchInput.trim());
			setPage(0);
		}, 400);
		return () => clearTimeout(handler);
	}, [searchInput]);

	const loadIncidents = useCallback(async ({ silent = false } = {}) => {
		if (rangeError) return;
		if (!silent) {
			setLoading(true);
			setError(null);
		}
		try {
			const res = await incidentApi.searchIncidents({
				areaId,
				search,
				eventType,
				status,
				...(includeSuperseded ? { includeSuperseded: true } : {}),
				...toRangeParams(fromDate, toDate),
				page,
				size: PAGE_SIZE,
			});
			const rows = res?.content || [];
			setIncidents(rows);
			setEvidenceModal((current) => {
				if (!current) return current;
				const fresh = rows.find((row) => row.id === current.incident.id);
				return fresh ? { ...current, incident: fresh } : current;
			});
			setTotalPages(res?.totalPages || 0);
			setTotalElements(res?.totalElements || 0);
		} catch (err) {
			if (!silent) {
				setError(err?.message || "Không tải được danh sách sự cố an ninh");
				setIncidents([]);
			}
		} finally {
			if (!silent) setLoading(false);
		}
	}, [areaId, search, eventType, status, includeSuperseded, fromDate, toDate, page, rangeError]);

	useEffect(() => {
		loadIncidents();
	}, [loadIncidents]);

	useStompSubscription(evidenceModal ? INCIDENT_UPDATES_TOPIC : null, (update) => {
		if (!update?.incidentId || update.incidentId !== evidenceModal?.incident.id) return;
		if (update.deleted || update.status === "DELETED" || update.mergedIntoIncidentId || (update.aiSuperseded && !includeSuperseded)) {
			setIncidents((rows) => rows.filter((row) => row.id !== update.incidentId));
			setEvidenceModal((current) => current?.incident.id === update.incidentId ? null : current);
			loadIncidents({ silent: true });
			return;
		}
		const patch = incidentWorkflowFields(update);
		setIncidents((rows) => rows.map((row) => row.id === update.incidentId ? { ...row, ...patch } : row));
		setEvidenceModal((current) => current?.incident.id === update.incidentId
			? { ...current, incident: { ...current.incident, ...patch } }
			: current);
		if (needsIncidentDetailsRefresh(update) || update.status?.startsWith("RESOLVED")) {
			loadIncidents({ silent: true });
		}
	});

	const evidenceOpen = Boolean(evidenceModal);
	useEffect(() => {
		if (!evidenceOpen) return undefined;
		const refresh = () => loadIncidents({ silent: true });
		refresh();
		window.addEventListener("icss-ws-reconnected", refresh);
		return () => window.removeEventListener("icss-ws-reconnected", refresh);
	}, [evidenceOpen, loadIncidents]);

	const onFilter = (setter) => (e) => {
		setter(e.target.value);
		setPage(0);
	};

	const handleAreaChange = (e) => {
		const val = e.target.value;
		if (sharedFilters) sharedFilters.setAreaId(val);
		else setLocalAreaId(val);
		setPage(0);
	};

	const handleFromChange = (e) => {
		const val = e.target.value;
		if (sharedFilters) sharedFilters.setFromDate(val);
		else setLocalFromDate(val);
		setPage(0);
	};

	const handleToChange = (e) => {
		const val = e.target.value;
		if (sharedFilters) sharedFilters.setToDate(val);
		else setLocalToDate(val);
		setPage(0);
	};

	const resetFilters = () => {
		if (sharedFilters) {
			sharedFilters.resetShared();
		} else {
			const range = defaultDateRange();
			setLocalAreaId("");
			setLocalFromDate(range.from);
			setLocalToDate(range.to);
		}
		setSearchInput("");
		setSearch("");
		setEventType("");
		setStatus("");
		setIncludeSuperseded(false);
		setPage(0);
	};

	const columns = [
		{
			key: "detectedAt",
			title: "Thời gian",
			width: "165px",
			render: (v) => <span className="ahp-time">{formatDateTime(v, true)}</span>,
		},
		{
			key: "subjectUserCode",
			title: "Người",
			render: (v, record) => {
				const placeholder = placeholderUserCodeLabel(v);
				if (!v || placeholder) {
					const fallbackText =
						record.subjectFullName || placeholder || (isG2IncidentType(record.eventType) ? null : "Người lạ");
					if (!fallbackText) {
						return <span className="ahp-muted">—</span>;
					}
					return (
						<span className="ahp-person">
							<span className="ahp-person__placeholder">{fallbackText}</span>
						</span>
					);
				}
				return (
					<span className="ahp-person">
						<span className="ahp-person__code">{v}</span>
						{record.subjectFullName && <span className="ahp-person__name">{record.subjectFullName}</span>}
					</span>
				);
			},
		},
		{
			key: "areaName",
			title: "Khu vực",
			render: (v, record) =>
				v ||
				(String(record.cameraType || "").toUpperCase() === "CORRIDOR"
					? "Hành lang"
					: "") ||
				record.building ||
				"—",
		},
		{ key: "cameraCode", title: "Camera", isCode: true, width: "130px" },
		{
			key: "eventType",
			title: "Loại sự cố",
			width: "160px",
			render: (v) => <AccessResultBadge result={v} />,
		},
		{
			key: "status",
			title: "Trạng thái",
			width: "140px",
			render: (v) => {
				const meta = STATUS_BADGE_META[v] || { label: v || "—", variant: "neutral" };
				return <Badge variant={meta.variant}>{meta.label}</Badge>;
			},
		},
		{
			key: "resolutionNotes",
			title: "Ghi chú",
			render: (v, record) => {
				const parsed = parseIncidentNotes(v);
				const handler = record.resolvedByName || record.claimedByName;
				const handlerCode = record.resolvedByName ? record.resolvedByCode : record.claimedByCode;
				const handlerDisplay = handler ? (handlerCode ? `${handler} (${handlerCode})` : handler) : null;
				const fallbackLocation = !record.areaName && parsed.location ? parsed.location : null;
				const hasPrimary = Boolean(parsed.reason || parsed.extraLines.length > 0 || fallbackLocation);

				return (
					<div className="ahp-note" title={v || undefined}>
						{parsed.reason && (
							<span className="ahp-note__row">
								<span className="ahp-note__label">Lý do:</span>{" "}
								<span className="ahp-note__value">{parsed.reason}</span>
							</span>
						)}
						{parsed.extraLines.length > 0 && (
							<span className="ahp-note__extra">{parsed.extraLines.join("\n")}</span>
						)}
						{fallbackLocation && (
							<span className="ahp-note__row">
								<span className="ahp-note__label">Vị trí:</span>{" "}
								<span className="ahp-note__value">{fallbackLocation}</span>
							</span>
						)}
						{!hasPrimary && !handlerDisplay && <span className="ahp-muted">—</span>}
						{handlerDisplay && (
							<span className="ahp-note__handler">
								<span className="ahp-note__label">Người xử lý:</span>{" "}
								<span className="ahp-note__handler-name">{handlerDisplay}</span>
							</span>
						)}
					</div>
				);
			},
		},
		{
			key: "media",
			title: "Ảnh / Video",
			align: "center",
			width: "110px",
			render: (_, record) => {
				const hasImage = Boolean(record.imageUrl || record.evidenceImageUrl);
				const canOpenVideo = canViewVideo && Boolean(record.cameraCode);
				if (!hasImage && !canOpenVideo && isG2IncidentType(record.eventType)) {
					return (
						<Button variant="outline" size="sm" onClick={() => setEvidenceModal({ incident: record, tab: "image" })}>
							Chi tiết
						</Button>
					);
				}
				if (!hasImage && !canOpenVideo) {
					return <span className="ahp-muted">—</span>;
				}
				return (
					<div className="inc-media-actions">
						{hasImage && (
							<button
								type="button"
								className="inc-media-icon-btn inc-media-icon-btn--image"
								onClick={(e) => {
									e.stopPropagation();
									setEvidenceModal({ incident: record, tab: "image" });
								}}
								title="Xem ảnh chụp bằng chứng sự cố"
								aria-label="Xem ảnh sự cố"
							>
								<CameraIcon size={14} />
							</button>
						)}
						{canOpenVideo && (
							<button
								type="button"
								className="inc-media-icon-btn inc-media-icon-btn--video"
								onClick={(e) => {
									e.stopPropagation();
									setEvidenceModal({ incident: record, tab: "video" });
								}}
								title="Xem video hiện trường sự cố"
								aria-label="Xem video sự cố"
							>
								<CirclePlay size={14} />
							</button>
						)}
					</div>
				);
			},
		},
	];

	const renderBody = () => {
		if (rangeError) {
			return <EmptyState icon={ShieldAlert} title="Khoảng ngày không hợp lệ" description={rangeError} />;
		}
		if (loading) return <LoadingState text="Đang tải danh sách sự cố..." />;
		if (error) return <ErrorState message={error} onRetry={loadIncidents} />;
		if (incidents.length === 0) {
			return (
				<EmptyState
					icon={ShieldAlert}
					title="Không tìm thấy sự cố nào"
					description="Không có bản ghi sự cố khớp bộ lọc trong khoảng ngày đã chọn."
				/>
			);
		}
		return (
			<>
				<Table columns={columns} data={incidents} />
				<Pagination
					currentPage={page}
					totalPages={totalPages}
					totalElements={totalElements}
					pageSize={PAGE_SIZE}
					onPageChange={setPage}
					itemLabel="sự cố"
				/>
			</>
		);
	};

	const panel = (
		<>
			<div className="ahp-toolbar">
				<Select label="Khu vực" value={areaId} onChange={handleAreaChange} options={areaOptions} />
				<Input
					label="Người / Camera"
					value={searchInput}
					onChange={(e) => setSearchInput(e.target.value)}
					placeholder="Mã, họ tên hoặc camera..."
					icon={Search}
				/>
				<Select label="Loại sự cố" value={eventType} onChange={onFilter(setEventType)} options={INCIDENT_TYPE_OPTIONS} />
				<Select label="Trạng thái" value={status} onChange={onFilter(setStatus)} options={INCIDENT_STATUS_OPTIONS} />
				<Input label="Từ ngày" type="date" value={fromDate} onChange={handleFromChange} />
				<Input label="Đến ngày" type="date" value={toDate} onChange={handleToChange} error={rangeError || undefined} />
				<label
					className="ahp-superseded-toggle"
					title="Bao gồm các thẻ sự cố tạm đã được AI tự đóng khi xác minh danh tính muộn hoặc gộp thẻ"
					style={{ display: "inline-flex", alignItems: "center", gap: "6px", fontSize: "13px", cursor: "pointer", whiteSpace: "nowrap" }}
				>
					<input
						type="checkbox"
						checked={includeSuperseded}
						onChange={(e) => {
							setIncludeSuperseded(e.target.checked);
							setPage(0);
						}}
					/>
					<span>Hiện thẻ AI tự đóng/gộp</span>
				</label>
				<div className="ahp-toolbar__actions">
					<Button variant="secondary" icon={RotateCcw} onClick={resetFilters}>
						Đặt lại
					</Button>
				</div>
			</div>
			<div className="ahp-body">{renderBody()}</div>
			{evidenceModal && (
				<IncidentEvidenceModal
					incident={evidenceModal.incident}
					initialTab={evidenceModal.tab}
					canViewVideo={canViewVideo}
					canOpenAiProfile={canOpenAiProfile}
					onClose={() => setEvidenceModal(null)}
				/>
			)}
		</>
	);

	if (embedded) return panel;

	return (
		<div className="ahp-container">
			<PageHeader
				title="Tra cứu sự cố"
				description="Tìm kiếm lịch sử sự cố an ninh theo người, khu vực, loại cảnh báo và khoảng thời gian."
			/>
			<div className="ahp-card">{panel}</div>
		</div>
	);
}
