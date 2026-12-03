import { useCallback, useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import "../../styles/AccessHistoryPage.css";
import PageHeader from "../../components/ui/PageHeader";
import { StatusTabs } from "../../components/ui";
import AccessHistoryAdminPage from "./AccessHistoryAdminPage";
import IncidentHistoryPage from "../incidents/IncidentHistoryPage";
import { incidentApi } from "../../api/incidentApi";
import { getAreas } from "../../services/areaService";
import { defaultDateRange } from "../../utils/accessHistoryHelpers";

const TAB_ITEMS = [
	{ key: "valid", label: "Truy cập hợp lệ" },
	{ key: "incidents", label: "Tra cứu sự cố" },
];

const VALID_TAB_KEYS = new Set(TAB_ITEMS.map((t) => t.key));

/**
 * Trang gộp "Lịch sử vào khu vực và sự cố" cho FACILITY_MANAGER và ADMIN:
 * - Tab "Truy cập hợp lệ": GET /api/access-history (chỉ lượt hợp lệ)
 * - Tab "Tra cứu sự cố": GET /api/incidents/search
 * Dùng chung bộ lọc Khu vực và Từ ngày / Đến ngày khi chuyển đổi giữa 2 tab.
 */
export default function AccessAndIncidentHistoryPage() {
	const [searchParams, setSearchParams] = useSearchParams();
	const rawTab = searchParams.get("tab") || "valid";
	const activeTab = VALID_TAB_KEYS.has(rawTab) ? rawTab : "valid";

	const [areaOptions, setAreaOptions] = useState([{ value: "", label: "Tất cả khu vực" }]);
	const [areaId, setAreaId] = useState("");
	const [fromDate, setFromDate] = useState(() => defaultDateRange().from);
	const [toDate, setToDate] = useState(() => defaultDateRange().to);

	useEffect(() => {
		let cancelled = false;
		const fetchAreas = async () => {
			try {
				const areas = await incidentApi.getAreaOptions();
				const list = Array.isArray(areas) ? areas : [];
				if (!cancelled && list.length > 0) {
					setAreaOptions([
						{ value: "", label: "Tất cả khu vực" },
						...list.map((a) => ({ value: a.id, label: a.name })),
					]);
					return;
				}
			} catch {
				// fallback sang getAreas bên dưới
			}
			try {
				const res = await getAreas({ size: 200 });
				const areas = res?.content || [];
				if (!cancelled) {
					setAreaOptions([
						{ value: "", label: "Tất cả khu vực" },
						...areas.map((a) => ({ value: a.id, label: a.name })),
					]);
				}
			} catch (err) {
				console.error("Lỗi tải danh sách khu vực:", err);
			}
		};
		fetchAreas();
		return () => {
			cancelled = true;
		};
	}, []);

	const handleTabChange = (nextKey) => {
		const next = new URLSearchParams(searchParams);
		if (nextKey === "valid") next.delete("tab");
		else next.set("tab", nextKey);
		setSearchParams(next, { replace: true });
	};

	const resetShared = useCallback(() => {
		const range = defaultDateRange();
		setAreaId("");
		setFromDate(range.from);
		setToDate(range.to);
	}, []);

	const sharedFilters = useMemo(
		() => ({ areaId, fromDate, toDate, setAreaId, setFromDate, setToDate, resetShared }),
		[areaId, fromDate, toDate, resetShared],
	);

	return (
		<div className="ahp-container">
			<PageHeader
				title="Lịch sử vào khu vực và sự cố"
				description="Theo dõi các lượt truy cập hợp lệ và tra cứu sự cố an ninh theo khu vực và khoảng thời gian."
			/>
			<div className="ahp-tabs-bar">
				<StatusTabs
					items={TAB_ITEMS}
					value={activeTab}
					onChange={handleTabChange}
					ariaLabel="Chế độ xem lịch sử vào khu vực và sự cố"
				/>
			</div>
			<div className="ahp-card" role="tabpanel">
				{activeTab === "valid" ? (
					<AccessHistoryAdminPage embedded areaOptions={areaOptions} sharedFilters={sharedFilters} />
				) : (
					<IncidentHistoryPage embedded areaOptions={areaOptions} sharedFilters={sharedFilters} />
				)}
			</div>
		</div>
	);
}
