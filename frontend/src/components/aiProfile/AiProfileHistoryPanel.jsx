import React from "react";
import { Eye, Undo2 } from "lucide-react";
import { Badge, Button, LoadingState, Modal, Pagination, Table } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { canRollback, describeActiveProfile, diffRowsView, versionBadges } from "../../utils/aiProfileHelpers";
import "../../styles/AiProfile.css";

/** Lịch sử version (phân trang): số, người, lúc, lý do, badge ACTIVE / "Rollback từ vX", nút Chi tiết / Rollback. */
export function AiProfileHistoryPanel({ page, role, loading = false, onPageChange, onDetail, onRollback }) {
	const rows = page?.content || [];
	const columns = [
		{ key: "versionNo", title: "Phiên bản", render: (v) => `v${v}` },
		{
			key: "createdByName",
			title: "Người thực hiện",
			render: (_v, row) => (row.createdByName ? `${row.createdByName}${row.createdByCode ? ` (${row.createdByCode})` : ""}` : "—"),
		},
		{
			key: "createdAt",
			title: "Lúc",
			render: (_v, row) => formatDateTime(row.activatedAt || row.createdAt, true),
		},
		{ key: "modelName", title: "Mô hình", render: (v) => v || "—" },
		{ key: "changeReason", title: "Lý do", render: (v) => v || "—" },
		{
			key: "status",
			title: "Trạng thái",
			render: (_v, row) => {
				const badges = versionBadges(row);
				return badges.length === 0 ? (
					"—"
				) : (
					<span className="aip-badges">
						{badges.map((b) => (
							<Badge key={b.text} variant={b.variant}>
								{b.text}
							</Badge>
						))}
					</span>
				);
			},
		},
		{
			key: "actions",
			title: "",
			mobileLabel: false,
			render: (_v, row) => (
				<span className="aip-row-actions">
					<Button variant="ghost" size="sm" icon={<Eye size={14} />} onClick={() => onDetail(row.versionNo)}>
						Chi tiết
					</Button>
					{canRollback(row, role) && (
						<Button variant="outline" size="sm" icon={<Undo2 size={14} />} onClick={() => onRollback(row)}>
							Khôi phục phiên bản này
						</Button>
					)}
				</span>
			),
		},
	];

	return (
		<div className="aip-block" data-testid="aip-history-panel">
			<div className="aip-block__header">
				<h3 className="aip-block__title">Lịch sử phiên bản</h3>
			</div>
			<Table columns={columns} data={rows} rowKey="versionNo" loading={loading} emptyText="Chưa có phiên bản nào" />
			{page && page.totalPages > 1 && (
				<Pagination
					currentPage={page.number ?? 0}
					totalPages={page.totalPages}
					totalElements={page.totalElements}
					pageSize={page.size ?? rows.length}
					onPageChange={onPageChange}
					itemLabel="phiên bản"
				/>
			)}
		</div>
	);
}

/** Chi tiết một version: thông tin chung + bảng khác biệt với version liền trước. */
export function AiProfileVersionDetailModal({ isOpen, detail, loading = false, error = null, onClose }) {
	const version = detail?.version;
	const info = describeActiveProfile(version);
	const diff = diffRowsView(detail?.diff);
	return (
		<Modal isOpen={isOpen} onClose={onClose} title={version ? `Cấu hình AI phiên bản ${version.versionNo}` : "Cấu hình AI"} size="lg">
			{loading ? (
				<LoadingState text="Đang tải chi tiết phiên bản..." />
			) : error ? (
				<p className="aip-error-text" role="alert">
					{error}
				</p>
			) : version ? (
				<div className="aip-detail" data-testid="aip-version-detail">
					<dl className="aip-detail__meta">
						<dt>Người thực hiện</dt>
						<dd>{info.byText}</dd>
						<dt>Lúc</dt>
						<dd>{info.activatedAt ? formatDateTime(info.activatedAt, true) : "—"}</dd>
						<dt>Mô hình</dt>
						<dd>{info.modelText}</dd>
						<dt>Lý do</dt>
						<dd>{version.changeReason || "—"}</dd>
					</dl>
					<h4 className="aip-detail__subtitle">
						{detail.previousVersionNo === null || detail.previousVersionNo === undefined
							? "Phiên bản đầu tiên (không có phiên bản trước để so sánh)"
							: `Khác biệt so với v${detail.previousVersionNo}`}
					</h4>
					{diff.length === 0 ? (
						<p className="aip-muted">Không có tham số nào khác biệt.</p>
					) : (
						<table className="aip-change-table" data-testid="aip-diff-table">
							<thead>
								<tr>
									<th>Tham số</th>
									<th>Trước</th>
									<th>Sau</th>
								</tr>
							</thead>
							<tbody>
								{diff.map((row) => (
									<tr key={row.key}>
										<td>{row.label}</td>
										<td>{row.oldText}</td>
										<td className="aip-change-table__new">{row.newText}</td>
									</tr>
								))}
							</tbody>
						</table>
					)}
				</div>
			) : null}
		</Modal>
	);
}
