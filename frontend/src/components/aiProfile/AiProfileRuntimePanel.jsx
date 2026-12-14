import React, { useState } from "react";
import { AlertTriangle, Send } from "lucide-react";
import { Badge, Button, Table } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { runtimeBanner, runtimeStatusView } from "../../utils/aiProfileHelpers";
import { RUNTIME_FILTERS, filterRuntimeCameras } from "../../utils/aiModelUiHelpers";
import "../../styles/AiProfile.css";

export const RUNTIME_TABLE_ID = "aip-runtime-table";

/** Banner đầu tab: "x/y camera chưa áp dụng v{N}" khi có camera FAILED; bấm để chuyển/cuộn tới bảng trạng thái. */
export function AiProfileRuntimeBanner({ runtime, onJump }) {
	const banner = runtimeBanner(runtime);
	if (!banner) return null;
	return (
		<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aip-runtime-banner">
			<AlertTriangle size={18} className="syscfg-alert__icon" />
			<span className="syscfg-alert__text">{banner.text}</span>
			<Button variant="outline" size="sm" onClick={onJump}>
				Xem trạng thái
			</Button>
		</div>
	);
}

/** Bảng trạng thái áp dụng version ACTIVE trên từng camera (có bộ lọc nhanh Tất cả / Đang chờ / Lỗi). */
export function AiProfileRuntimePanel({ runtime, activeModel, canManage, republishing = false, onRepublish }) {
	const [statusFilter, setStatusFilter] = useState("ALL");
	const ctx = {
		activeVersionNo: runtime?.activeVersionNo,
		applyTimeoutSeconds: runtime?.applyTimeoutSeconds,
	};
	const { cameras: filteredCameras, counts } = filterRuntimeCameras(runtime, statusFilter);
	const columns = [
		{ key: "cameraCode", title: "Mã camera", isCode: true },
		{
			key: "runningProfileVersion",
			title: "Phiên bản camera đang dùng",
			align: "center",
			render: (value) => (value === null || value === undefined ? "—" : `v${value}`),
		},
		{
			// G4 P2+P3: model thiết bị biên đang chạy cho camera theo heartbeat
			key: "runningModelName",
			title: "Mô hình camera đang dùng",
			render: (_value, cam) => (
				<span className="aim-mono aim-status" title={cam.runningModelSha256 || undefined}>
					{cam.runningModelName || "—"}
					{activeModel?.sha256 && cam.runningModelSha256 &&
						activeModel.sha256.toLowerCase() !== cam.runningModelSha256.toLowerCase() && (
						<Badge variant="warning">Khác phiên bản đã kích hoạt</Badge>
					)}
				</span>
			),
		},
		{
			key: "status",
			title: "Trạng thái",
			render: (_value, cam) => {
				const view = runtimeStatusView(cam, ctx);
				return (
					<Badge variant={view.tone} dot data-status={cam.status}>
						{view.label}
					</Badge>
				);
			},
		},
		{
			key: "reportedAt",
			title: "Báo lúc",
			render: (value) => (value ? formatDateTime(value, true) : "—"),
		},
		{
			key: "reason",
			title: "Lỗi",
			render: (_value, cam) => {
				const view = runtimeStatusView(cam, ctx);
				return view.tone === "danger" ? <span className="aip-error-text">{view.detail || "—"}</span> : "—";
			},
		},
	];

	return (
		<div id={RUNTIME_TABLE_ID} className="aip-block" data-testid="aip-runtime-panel">
			<div className="aip-block__header">
				<h3 className="aip-block__title">Trạng thái áp dụng trên thiết bị</h3>
				<div className="aip-row-actions">
					<div className="aimp-filter-pills" role="group" aria-label="Lọc trạng thái camera">
						{RUNTIME_FILTERS.map((f) => (
							<button
								key={f.id}
								type="button"
								className={`aimp-filter-pill ${statusFilter === f.id ? "aimp-filter-pill--active" : ""}`}
								onClick={() => setStatusFilter(f.id)}
								aria-pressed={statusFilter === f.id}
							>
								<span>{f.label}</span>
								<span className="aimp-filter-pill__count">{counts[f.id]}</span>
							</button>
						))}
					</div>
					{canManage && (
						<Button
							variant="outline"
							size="sm"
							icon={<Send size={14} />}
							loading={republishing}
							onClick={onRepublish}
							title="Gửi lại cấu hình AI cho thiết bị biên"
						>
							Gửi lại
						</Button>
					)}
				</div>
			</div>
			<Table
				columns={columns}
				data={filteredCameras}
				rowKey="cameraId"
				emptyText={statusFilter === "ALL" ? "Chưa có camera nào đang hoạt động" : "Không có camera nào khớp bộ lọc"}
			/>
		</div>
	);
}
