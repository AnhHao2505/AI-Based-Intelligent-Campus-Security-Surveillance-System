import React, { useMemo } from "react";
import { Clock, Eye, History, Undo2 } from "lucide-react";
import { Badge, Button, LoadingState, Pagination } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { canRollback } from "../../utils/aiProfileHelpers";
import { buildHistoryTimelineRows } from "../../utils/aiModelUiHelpers";

/**
 * Tab 3 — Vận hành & Lịch sử:
 * Phía trên gắn khối Cấu hình vận hành mô hình (AI_MODEL);
 * phía dưới hiển thị Timeline lịch sử phiên bản AI kèm highlight thay đổi từng mốc.
 */
export default function AiModelOpsHistoryTab({
	opsSlot = null,
	historyPage,
	historyLoading = false,
	params = [],
	role,
	onPageChange,
	onDetail,
	onRollback,
}) {
	const timelineEntries = useMemo(
		() => buildHistoryTimelineRows(historyPage?.content || [], params),
		[historyPage, params],
	);

	return (
		<div className="aimp-tab-panel" data-testid="aimp-tab-ops">
			{opsSlot}

			<section
				className="aimp-card"
				aria-labelledby="aimp-timeline-heading"
				data-testid="aip-history-panel"
			>
				<header className="aimp-card__header">
					<div className="aimp-card__title-wrap">
						<History size={17} className="aimp-card__icon" />
						<h3 className="aimp-card__title" id="aimp-timeline-heading">
							Lịch sử phiên bản AI
						</h3>
					</div>
					{historyPage?.totalElements !== undefined && (
						<span className="aimp-card__meta">
							{historyPage.totalElements} phiên bản
						</span>
					)}
				</header>

				{historyLoading ? (
					<LoadingState message="Đang tải lịch sử phiên bản AI..." />
				) : timelineEntries.length === 0 ? (
					<div className="aimp-empty">
						<Clock size={26} />
						<p>Chưa có phiên bản AI nào được ghi nhận.</p>
					</div>
				) : (
					<ol className="aimp-timeline">
						{timelineEntries.map(({ row, badges, highlights }) => {
							const isActive = row.status === "ACTIVE";
							return (
								<li
									key={row.versionNo}
									className={`aimp-timeline__item ${isActive ? "aimp-timeline__item--active" : ""}`}
								>
									<span className="aimp-timeline__dot" aria-hidden="true" />
									<div className="aimp-timeline__card">
										<div className="aimp-timeline__top">
											<div className="aimp-timeline__title-row">
												<strong className="aimp-timeline__ver">
													v{row.versionNo}
												</strong>
												{row.modelName && (
													<Badge variant="neutral">{row.modelName}</Badge>
												)}
												{badges.map((b) => (
													<Badge key={b.text} variant={b.variant}>
														{b.text}
													</Badge>
												))}
											</div>

											<div className="aimp-timeline__actions">
												<Button
													variant="ghost"
													size="sm"
													icon={<Eye size={14} />}
													onClick={() => onDetail?.(row.versionNo)}
												>
													Chi tiết
												</Button>
												{canRollback(row, role) && (
													<Button
														variant="outline"
														size="sm"
														icon={<Undo2 size={14} />}
														onClick={() => onRollback?.(row)}
													>
														Khôi phục
													</Button>
												)}
											</div>
										</div>

										{highlights.length > 0 && (
											<div className="aimp-timeline__diffs">
												{highlights.map((item) => (
													<span key={item.key} className="aimp-diff-chip">
														{item.text}
													</span>
												))}
											</div>
										)}

										{row.changeReason && (
											<p className="aimp-timeline__reason">
												{row.changeReason}
											</p>
										)}

										<div className="aimp-timeline__meta">
											<span>
												{row.createdByName
													? `${row.createdByName}${row.createdByCode ? ` (${row.createdByCode})` : ""}`
													: "Hệ thống"}
											</span>
											<span>·</span>
											<span>
												{formatDateTime(row.activatedAt || row.createdAt, true)}
											</span>
										</div>
									</div>
								</li>
							);
						})}
					</ol>
				)}

				{historyPage && historyPage.totalPages > 1 && (
					<Pagination
						currentPage={historyPage.number ?? 0}
						totalPages={historyPage.totalPages}
						totalElements={historyPage.totalElements}
						pageSize={historyPage.size ?? timelineEntries.length}
						onPageChange={onPageChange}
						itemLabel="phiên bản"
					/>
				)}
			</section>
		</div>
	);
}
