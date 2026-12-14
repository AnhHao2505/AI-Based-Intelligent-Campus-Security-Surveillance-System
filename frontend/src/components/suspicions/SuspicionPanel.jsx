import { Link } from "react-router-dom";
import { UserSearch } from "lucide-react";
import { ErrorState } from "../ui";
import SuspicionList from "./SuspicionList";
import "../../styles/Suspicions.css";

/**
 * Panel nghi ngờ chờ xử lý ở Trung tâm Giám sát. Màu hổ phách để không lẫn với danh sách sự cố.
 * Dữ liệu lấy từ usePendingSuspicions ở trang cha, để âm báo vẫn chạy khi panel bị ẩn (chế độ phóng to).
 */
export default function SuspicionPanel({ items, now, error, reload, apply, onSelectCamera }) {
	return (
		<section className="susp-panel" data-testid="suspicion-panel" aria-label="Nghi ngờ người ẩn nấp sau người khác">
			<header className="susp-panel__header">
				<span className="susp-panel__title">
					<UserSearch size={16} /> NGHI NGỜ NGƯỜI ẨN NẤP SAU NGƯỜI KHÁC
				</span>
				<span className={`susp-panel__count ${items.length > 0 ? "susp-panel__count--active" : ""}`}>
					{items.length}
				</span>
				<Link to="/suspicions" className="susp-panel__link">
					Lịch sử
				</Link>
			</header>
			{error && (
				<ErrorState size="sm" title="Không tải được nghi ngờ" message={error} onRetry={reload} />
			)}
			{items.length > 0 && (
				<div className="susp-panel__body">
					<SuspicionList
						items={items}
						now={now}
						canHandle
						onChanged={apply}
						onStale={reload}
						onSelectCamera={onSelectCamera}
					/>
				</div>
			)}
		</section>
	);
}
