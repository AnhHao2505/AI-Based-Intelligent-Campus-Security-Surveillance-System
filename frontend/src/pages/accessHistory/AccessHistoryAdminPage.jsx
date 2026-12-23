import { useCallback, useEffect, useState } from "react";
import { History, RotateCcw, Search } from "lucide-react";
import "../../styles/AccessHistoryPage.css";
import PageHeader from "../../components/ui/PageHeader";
import { Button, EmptyState, ErrorState, Input, LoadingState, Pagination, Select, Table } from "../../components/ui";
import AccessResultBadge from "../../components/accessHistory/AccessResultBadge";
import { searchAccessHistory } from "../../services/accessHistoryService";
import { getAreas } from "../../services/areaService";
import {
	dateRangeError,
	defaultDateRange,
	isNonPersonDetection,
	placeholderUserCodeLabel,
	stripRoiEntryPrefix,
	toRangeParams,
} from "../../utils/accessHistoryHelpers";
import { formatDateTime } from "../../utils/formatDateTime";

const PAGE_SIZE = 20;

/**
 * Tab Truy cập hợp lệ toàn hệ thống (FACILITY_MANAGER, ADMIN) — GET /api/access-history.
 * Chỉ hiển thị các lượt hợp lệ; lọc theo khu vực, mã người dùng, khoảng ngày.
 */
export default function AccessHistoryAdminPage({
	embedded = false,
	areaOptions: externalAreaOptions,
	sharedFilters,
}) {
	const [localAreaOptions, setLocalAreaOptions] = useState([{ value: "", label: "Tất cả khu vực" }]);
	const [localAreaId, setLocalAreaId] = useState("");
	const [userCodeInput, setUserCodeInput] = useState("");
	const [userCode, setUserCode] = useState("");
	const [localFromDate, setLocalFromDate] = useState(() => defaultDateRange().from);
	const [localToDate, setLocalToDate] = useState(() => defaultDateRange().to);

	const areaOptions = externalAreaOptions ?? localAreaOptions;
	const areaId = sharedFilters ? sharedFilters.areaId : localAreaId;
	const fromDate = sharedFilters ? sharedFilters.fromDate : localFromDate;
	const toDate = sharedFilters ? sharedFilters.toDate : localToDate;

	const [logs, setLogs] = useState([]);
	const [page, setPage] = useState(0);
	const [totalPages, setTotalPages] = useState(0);
	const [totalElements, setTotalElements] = useState(0);
	const [loading, setLoading] = useState(true);
	const [error, setError] = useState(null);

	const rangeError = dateRangeError(fromDate, toDate);

	useEffect(() => {
		if (externalAreaOptions) return;
		const fetchAreas = async () => {
			try {
				const res = await getAreas({ size: 200 });
				const areas = res?.content || [];
				setLocalAreaOptions([
					{ value: "", label: "Tất cả khu vực" },
					...areas.map((a) => ({ value: a.id, label: a.name })),
				]);
			} catch (err) {
				console.error("Lỗi tải danh sách khu vực:", err);
			}
		};
		fetchAreas();
	}, [externalAreaOptions]);

	// Gõ mã người dùng: chờ 400ms rồi mới lọc
	useEffect(() => {
		const handler = setTimeout(() => {
			setUserCode(userCodeInput.trim());
			setPage(0);
		}, 400);
		return () => clearTimeout(handler);
	}, [userCodeInput]);

	const loadLogs = useCallback(async () => {
		if (rangeError) return;
		setLoading(true);
		setError(null);
		try {
			const res = await searchAccessHistory({
				areaId,
				userCode,
				accessResult: "AUTHORIZED_PERSON",
				...toRangeParams(fromDate, toDate),
				page,
				size: PAGE_SIZE,
			});
			setLogs(res?.content || []);
			setTotalPages(res?.totalPages || 0);
			setTotalElements(res?.totalElements || 0);
		} catch (err) {
			setError(err?.message || "Không tải được lịch sử truy cập hợp lệ");
			setLogs([]);
		} finally {
			setLoading(false);
		}
	}, [areaId, userCode, fromDate, toDate, page, rangeError]);

	useEffect(() => {
		loadLogs();
	}, [loadLogs]);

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
		setUserCodeInput("");
		setUserCode("");
		setPage(0);
	};

	const columns = [
		{ key: "loggedAt", title: "Thời gian", width: "170px", render: (v) => <span className="ahp-time">{formatDateTime(v, true)}</span> },
		{
			key: "userCode",
			title: "Người",
			render: (v, record) => {
				// Động vật / vật thể: không có người, không hiện "Người lạ"
				if (isNonPersonDetection(record.accessResult)) {
					return <span className="ahp-muted">—</span>;
				}
				const placeholder = placeholderUserCodeLabel(v);
				if (placeholder) {
					return (
						<span className="ahp-person">
							<span className="ahp-person__placeholder">{record.fullName || placeholder}</span>
						</span>
					);
				}
				return (
					<span className="ahp-person">
						<span className="ahp-person__code">{v || "—"}</span>
						{record.fullName && <span className="ahp-person__name">{record.fullName}</span>}
					</span>
				);
			},
		},
		{ key: "areaName", title: "Khu vực", render: (v) => v || "—" },
		{ key: "cameraCode", title: "Camera", isCode: true, width: "130px" },
		{ key: "accessResult", title: "Kết quả", width: "130px", render: (v) => <AccessResultBadge result={v} /> },
		{ key: "reasonDetails", title: "Lý do", render: (v) => <span className="ahp-muted">{stripRoiEntryPrefix(v) || "—"}</span> },
	];

	const renderBody = () => {
		if (rangeError) {
			return <EmptyState icon={History} title="Khoảng ngày không hợp lệ" description={rangeError} />;
		}
		if (loading) return <LoadingState text="Đang tải lịch sử truy cập hợp lệ..." />;
		if (error) return <ErrorState message={error} onRetry={loadLogs} />;
		if (logs.length === 0) {
			return (
				<EmptyState
					icon={History}
					title="Không có lượt truy cập hợp lệ nào"
					description="Không có bản ghi truy cập hợp lệ khớp bộ lọc trong khoảng ngày đã chọn."
				/>
			);
		}
		return (
			<>
				<Table columns={columns} data={logs} />
				<Pagination
					currentPage={page}
					totalPages={totalPages}
					totalElements={totalElements}
					pageSize={PAGE_SIZE}
					onPageChange={setPage}
					itemLabel="lượt"
				/>
			</>
		);
	};

	const panel = (
		<>
			<div className="ahp-toolbar">
				<Select label="Khu vực" value={areaId} onChange={handleAreaChange} options={areaOptions} />
				<Input
					label="Mã người dùng"
					value={userCodeInput}
					onChange={(e) => setUserCodeInput(e.target.value)}
					placeholder="VD: SV001"
					icon={Search}
				/>
				<Input label="Từ ngày" type="date" value={fromDate} onChange={handleFromChange} />
				<Input label="Đến ngày" type="date" value={toDate} onChange={handleToChange} error={rangeError || undefined} />
				<div className="ahp-toolbar__actions">
					<Button variant="secondary" icon={RotateCcw} onClick={resetFilters}>
						Đặt lại
					</Button>
				</div>
			</div>
			<div className="ahp-body">{renderBody()}</div>
		</>
	);

	if (embedded) return panel;

	return (
		<div className="ahp-container">
			<PageHeader
				title="Truy cập hợp lệ"
				description="Các lượt ra vào khu vực được hệ thống xác nhận hợp lệ."
			/>
			<div className="ahp-card">{panel}</div>
		</div>
	);
}
