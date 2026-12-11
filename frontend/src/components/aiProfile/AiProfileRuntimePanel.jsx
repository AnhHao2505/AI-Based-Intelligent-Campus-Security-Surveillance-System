import React from "react";
import { AlertTriangle, Send } from "lucide-react";
import { Badge, Button, Table } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { runtimeBanner, runtimeStatusView } from "../../utils/aiProfileHelpers";
import { modelLabel } from "../../utils/aiModelHelpers";
import "../../styles/AiProfile.css";

export const RUNTIME_TABLE_ID = "aip-runtime-table";

/** Banner đầu tab: "x/y camera chưa áp dụng v{N}" khi có camera FAILED; bấm để cuộn tới bảng trạng thái. */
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

/** Bảng trạng thái áp dụng version ACTIVE trên từng camera (dữ liệu GET /runtime-status, tự làm mới ở component cha). */
export function AiProfileRuntimePanel({ runtime, activeModel, canManage, republishing = false, onRepublish }) {
	const ctx = {
		activeVersionNo: runtime?.activeVersionNo,
		applyTimeoutSeconds: runtime?.applyTimeoutSeconds,
	};
	const columns = [
		{ key: "cameraCode", title: "Mã camera", isCode: true },
		{
			key: "runningProfileVersion",
			title: "Version đang chạy",
			render: (value) => (value === null || value === undefined ? "—" : `v${value}`),
		},
		{
			// G4 P2+P3: model edge đang chạy cho camera (tên + 8 ký tự đầu sha256) theo heartbeat
			key: "runningModelName",
			title: "Model đang chạy",
			render: (_value, cam) => (
				<span className="aim-mono aim-status" title={cam.runningModelSha256 || undefined}>
					{modelLabel(cam.runningModelName, cam.runningModelSha256)}
					{activeModel?.sha256 && cam.runningModelSha256 &&
						activeModel.sha256.toLowerCase() !== cam.runningModelSha256.toLowerCase() && (
						<Badge variant="warning">Khác model ACTIVE</Badge>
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
				<h3 className="aip-block__title">Trạng thái áp dụng</h3>
				{canManage && (
					<Button variant="outline" size="sm" icon={<Send size={14} />} loading={republishing} onClick={onRepublish}>
						Gửi lại
					</Button>
				)}
			</div>
			<Table
				columns={columns}
				data={runtime?.cameras || []}
				rowKey="cameraId"
				emptyText="Chưa có camera nào đang hoạt động"
			/>
		</div>
	);
}
