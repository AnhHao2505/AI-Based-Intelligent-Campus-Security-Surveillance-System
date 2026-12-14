import { useCallback, useEffect, useState } from "react";
import { RefreshCw } from "lucide-react";
import {
	Button,
	EmptyState,
	ErrorState,
	LoadingState,
	PageHeader,
	Pagination,
	StatusTabs,
} from "../../components/ui";
import SuspicionList from "../../components/suspicions/SuspicionList";
import { useAuth } from "../../context/AuthContext";
import { useStompSubscription } from "../../hooks/useStompSubscription";
import { fetchSuspicions, SUSPICIONS_TOPIC } from "../../services/suspicionService";
import { SUSPICION_STATUS_LABELS } from "../../utils/suspicionHelpers";
import { ROLES } from "../../constants/roles";
import "../../styles/Suspicions.css";

const PAGE_SIZE = 20;

const STATUS_TABS = [
	{ key: "ALL", label: "Tất cả" },
	...Object.entries(SUSPICION_STATUS_LABELS).map(([key, label]) => ({ key, label })),
];

/** Lịch sử nghi ngờ người ẩn nấp sau người khác. Chỉ GUARD xem và xử lý các mục đang chờ. */
export default function SuspicionHistoryPage() {
	const { user } = useAuth();
	const canHandle = user?.role === ROLES.GUARD;

	const [status, setStatus] = useState("ALL");
	const [page, setPage] = useState(0);
	const [data, setData] = useState(null);
	const [error, setError] = useState("");
	const [now, setNow] = useState(() => Date.now());

	const load = useCallback(
		() =>
			fetchSuspicions({
				status: status === "ALL" ? undefined : status,
				page,
				size: PAGE_SIZE,
			})
				.then((result) => {
					setData(result);
					setNow(Date.now());
					setError("");
				})
				.catch((e) => setError(e.message || "Không tải được lịch sử nghi ngờ")),
		[status, page],
	);

	useEffect(() => {
		load();
	}, [load]);

	// Backend chỉ cho ADMIN / GUARD subscribe; FACILITY_MANAGER bấm "Tải lại" để cập nhật
	useStompSubscription(canHandle ? SUSPICIONS_TOPIC : null, load);

	useEffect(() => {
		const timer = setInterval(() => setNow(Date.now()), 1000);
		return () => clearInterval(timer);
	}, []);

	const items = data?.content || [];

	return (
		<div className="susp-page">
			<PageHeader
				title="Lịch sử nghi ngờ người ẩn nấp sau người khác"
				description="Cảnh báo theo luật khi có người đứng khuất sau người có quyền hoặc xuất hiện đột ngột giữa vùng giám sát. Nếu không xác nhận trong thời gian chờ, hệ thống tự nâng thành sự cố an ninh."
				actions={
					<Button variant="secondary" icon={RefreshCw} onClick={load}>
						Tải lại
					</Button>
				}
			/>
			<StatusTabs
				items={STATUS_TABS}
				value={status}
				onChange={(key) => {
					setStatus(key);
					setPage(0);
					setData(null);
				}}
			/>

			{error ? (
				<ErrorState message={error} onRetry={load} />
			) : !data ? (
				<LoadingState />
			) : items.length === 0 ? (
				<EmptyState title="Không có nghi ngờ nào" />
			) : (
				<SuspicionList items={items} now={now} canHandle={canHandle} onChanged={load} onStale={load} />
			)}

			<Pagination
				currentPage={page}
				totalPages={data?.totalPages || 1}
				totalElements={data?.totalElements || 0}
				pageSize={PAGE_SIZE}
				onPageChange={setPage}
				itemLabel="nghi ngờ"
			/>
		</div>
	);
}
