import { useCallback, useEffect, useState } from "react";
import { History, RotateCcw, Search } from "lucide-react";
import "../../styles/AccessHistoryPage.css";
import PageHeader from "../../components/ui/PageHeader";
import { Button, EmptyState, ErrorState, Input, LoadingState, Pagination, Select, Table } from "../../components/ui";
import AccessResultBadge from "../../components/accessHistory/AccessResultBadge";
import { useAuth } from "../../context/AuthContext";
import { getMyAccessAreaOptions, getMyAccessHistory } from "../../services/accessHistoryService";
import {
	ACCESS_RESULT_OPTIONS,
	dateRangeError,
	defaultDateRange,
	stripRoiEntryPrefix,
	toRangeParams,
} from "../../utils/accessHistoryHelpers";
import { formatDateTime } from "../../utils/formatDateTime";

const PAGE_SIZE = 20;

/**
 * Lịch sử ra vào của chính người dùng (NORMAL_USER) — GET /api/access-history/my.
 * Gồm cả lượt được vào và bị từ chối. Mặc định 7 ngày gần nhất.
 * Danh sách khu vực lấy từ /api/access-history/my/area-options (chỉ các khu đã phát sinh lượt của chính user).
 */
export default function AccessHistoryPage() {
	const { user } = useAuth();
	const [areaOptions, setAreaOptions] = useState([{ value: "", label: "Tất cả khu vực" }]);
	const [areaId, setAreaId] = useState("");
	const [searchInput, setSearchInput] = useState("");
	const [search, setSearch] = useState("");
	const [accessResult, setAccessResult] = useState("");
	const [fromDate, setFromDate] = useState(() => defaultDateRange().from);
	const [toDate, setToDate] = useState(() => defaultDateRange().to);

	const [logs, setLogs] = useState([]);
	const [page, setPage] = useState(0);
	const [totalPages, setTotalPages] = useState(0);
	const [totalElements, setTotalElements] = useState(0);
	const [loading, setLoading] = useState(true);
	const [error, setError] = useState(null);

	const rangeError = dateRangeError(fromDate, toDate);

	useEffect(() => {
		let cancelled = false;
		const fetchMyAreas = async () => {
			try {
				const list = await getMyAccessAreaOptions();
				const areas = Array.isArray(list) ? list : [];
				if (!cancelled) {
					setAreaOptions([
						{ value: "", label: "Tất cả khu vực" },
						...areas.map((a) => ({ value: a.id, label: a.name })),
					]);
				}
			} catch (err) {
				console.error("Lỗi tải danh sách khu vực của tôi:", err);
			}
		};
		fetchMyAreas();
		return () => {
			cancelled = true;
		};
	}, []);

	useEffect(() => {
		const handler = setTimeout(() => {
			setSearch(searchInput.trim());
			setPage(0);
		}, 400);
		return () => clearTimeout(handler);
	}, [searchInput]);

	const loadLogs = useCallback(async () => {
		if (rangeError) return;
		setLoading(true);
		setError(null);
		try {
			const res = await getMyAccessHistory({
				areaId,
				accessResult,
				search,
				...toRangeParams(fromDate, toDate),
				page,
				size: PAGE_SIZE,
			});
			setLogs(res?.content || []);
			setTotalPages(res?.totalPages || 0);
			setTotalElements(res?.totalElements || 0);
		} catch (err) {
			setError(err?.message || "Không tải được lịch sử vào khu vực");
			setLogs([]);
		} finally {
			setLoading(false);
		}
	}, [areaId, accessResult, search, fromDate, toDate, page, rangeError]);

	useEffect(() => {
		loadLogs();
	}, [loadLogs]);

	const onFilter = (setter) => (e) => {
		setter(e.target.value);
		setPage(0);
	};

	const resetFilters = () => {
		const range = defaultDateRange();
		setAreaId("");
		setSearchInput("");
		setSearch("");
		setAccessResult("");
		setFromDate(range.from);
		setToDate(range.to);
		setPage(0);
	};

	const columns = [
		{ key: "loggedAt", title: "Thời gian", width: "170px", render: (v) => <span className="ahp-time">{formatDateTime(v, true)}</span> },
		{ key: "areaName", title: "Khu vực", render: (v) => v || "—" },
		{ key: "cameraCode", title: "Camera", isCode: true, width: "140px" },
		{ key: "accessResult", title: "Kết quả", width: "140px", render: (v) => <AccessResultBadge result={v} /> },
		{ key: "reasonDetails", title: "Lý do", render: (v) => <span className="ahp-muted">{stripRoiEntryPrefix(v) || "—"}</span> },
	];

	const renderBody = () => {
		if (rangeError) {
			return <EmptyState icon={History} title="Khoảng ngày không hợp lệ" description={rangeError} />;
		}
		if (loading) return <LoadingState text="Đang tải lịch sử vào khu vực..." />;
		if (error) return <ErrorState message={error} onRetry={loadLogs} />;
		if (logs.length === 0) {
			return (
				<EmptyState
					icon={History}
					title="Không có lượt vào nào"
					description="Không có bản ghi khớp bộ lọc trong khoảng ngày đã chọn."
				/>
			);
		}
		return (
			<>
				<Table columns={columns} data={logs} mobileCard />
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

	return (
		<div className="ahp-container">
			<PageHeader
				title="Lịch sử vào khu vực của tôi"
				description={
					user?.fullName
						? `Các lần camera nhận diện ${user.fullName} tại các khu vực giám sát, gồm cả lượt bị từ chối.`
						: "Các lần camera nhận diện bạn tại các khu vực giám sát, gồm cả lượt bị từ chối."
				}
			/>
			<div className="ahp-card">
				<div className="ahp-toolbar">
					<Select label="Khu vực" value={areaId} onChange={onFilter(setAreaId)} options={areaOptions} />
					<Input
						label="Tìm kiếm"
						value={searchInput}
						onChange={(e) => setSearchInput(e.target.value)}
						placeholder="Khu vực, camera hoặc lý do..."
						icon={Search}
					/>
					<Select label="Kết quả" value={accessResult} onChange={onFilter(setAccessResult)} options={ACCESS_RESULT_OPTIONS} />
					<Input label="Từ ngày" type="date" value={fromDate} onChange={onFilter(setFromDate)} />
					<Input label="Đến ngày" type="date" value={toDate} onChange={onFilter(setToDate)} error={rangeError || undefined} />
					<div className="ahp-toolbar__actions">
						<Button variant="secondary" icon={RotateCcw} onClick={resetFilters}>
							Đặt lại
						</Button>
					</div>
				</div>
				<div className="ahp-body">{renderBody()}</div>
			</div>
		</div>
	);
}
