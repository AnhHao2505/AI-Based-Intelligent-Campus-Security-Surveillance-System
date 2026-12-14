import React from "react";
import { Cpu, MonitorCheck, RefreshCw } from "lucide-react";
import { Badge, Button } from "../ui";
import { describeActiveProfile } from "../../utils/aiProfileHelpers";
import { shortHash } from "../../utils/aiModelHelpers";
import { summarizeRuntimeSync } from "../../utils/aiModelUiHelpers";
import { formatDateTime } from "../../utils/formatDateTime";

const RING_RADIUS = 18;
const RING_CIRCUMFERENCE = 2 * Math.PI * RING_RADIUS;

/**
 * Hero Status Strip: hiển thị trực quan model đang chạy, phiên bản ACTIVE
 * và vòng tròn tiến độ đồng bộ trên camera/thiết bị biên.
 */
export default function AiHeroStatusStrip({
	active,
	runtime,
	onViewDevices,
	onRefresh,
	refreshing = false,
}) {
	const info = describeActiveProfile(active);
	const model = active?.model;
	const sync = summarizeRuntimeSync(runtime);
	const dashOffset = RING_CIRCUMFERENCE * (1 - sync.pct / 100);
	const formatTag = model?.format ? String(model.format).toUpperCase() : "ONNX";
	const imgszTag = model?.imgsz ? `${model.imgsz}px` : "—";

	return (
		<section
			className={`aimp-hero aimp-hero--${sync.tone}`}
			aria-label="Trạng thái mô hình AI đang hoạt động"
			data-testid="aip-active-card"
		>
			<div className="aimp-hero__left">
				<div className="aimp-hero__badge-row">
					<span className="aimp-hero__live-dot" aria-hidden="true" />
					<span className="aimp-hero__version">
						Phiên bản #{active?.versionNo ?? "—"}
					</span>
					<Badge variant="brand">
						<Cpu size={12} />
						<span>
							{model?.name || "Chưa có mô hình"} · {formatTag} · {imgszTag}
						</span>
					</Badge>
					{model?.sha256 && (
						<span
							className="aimp-hero__checksum"
							title={`Mã kiểm tra: ${model.sha256}`}
						>
							Mã: {shortHash(model.sha256)}
						</span>
					)}
				</div>

				<p className="aimp-hero__meta">
					Kích hoạt bởi <strong>{info.byText}</strong>
					{info.activatedAt ? ` lúc ${formatDateTime(info.activatedAt, true)}` : ""}
				</p>
			</div>

			<div className="aimp-hero__right">
				<div className={`aimp-sync-pill aimp-sync-pill--${sync.tone}`}>
					<svg
						className="aimp-sync-ring"
						width="44"
						height="44"
						viewBox="0 0 44 44"
						aria-hidden="true"
					>
						<circle
							className="aimp-sync-ring__track"
							cx="22"
							cy="22"
							r={RING_RADIUS}
						/>
						<circle
							className="aimp-sync-ring__fill"
							cx="22"
							cy="22"
							r={RING_RADIUS}
							strokeDasharray={RING_CIRCUMFERENCE}
							strokeDashoffset={dashOffset}
						/>
						<text
							x="22"
							y="22"
							textAnchor="middle"
							dominantBaseline="central"
							className="aimp-sync-ring__text"
						>
							{sync.pct}%
						</text>
					</svg>
					<div className="aimp-sync-pill__text">
						<span className="aimp-sync-pill__title">{sync.headline}</span>
						<span className="aimp-sync-pill__sub">
							{sync.total > 0
								? `${sync.applied}/${sync.total} camera đã áp dụng v${runtime?.activeVersionNo ?? active?.versionNo ?? "—"}`
								: "Chờ thiết bị biên gửi nhịp"}
						</span>
					</div>
				</div>

				<div className="aimp-hero__actions">
					{onViewDevices && (
						<Button
							variant={sync.failed > 0 || sync.waiting > 0 ? "primary" : "outline"}
							size="sm"
							icon={<MonitorCheck size={14} />}
							onClick={onViewDevices}
						>
							Xem thiết bị
						</Button>
					)}
					{onRefresh && (
						<Button
							variant="ghost"
							size="sm"
							icon={<RefreshCw size={14} />}
							loading={refreshing}
							onClick={onRefresh}
							title="Làm mới trạng thái"
						>
							Làm mới
						</Button>
					)}
				</div>
			</div>
		</section>
	);
}
