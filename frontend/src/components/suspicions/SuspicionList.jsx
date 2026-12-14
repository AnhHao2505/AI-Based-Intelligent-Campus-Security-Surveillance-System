import { useState } from "react";
import { toast } from "sonner";
import { Button, Modal, ReasonTextarea } from "../ui";
import EvidenceImage from "../incidents/EvidenceImage";
import { dismissSuspicion, escalateSuspicion } from "../../services/suspicionService";
import {
	SUSPICION_STATUS_LABELS,
	SUSPICION_TRIGGER_LABELS,
	formatRemaining,
	remainingMs,
} from "../../utils/suspicionHelpers";
import "../../styles/Suspicions.css";

// Khớp SuspicionDismissRequest ở backend: bắt buộc, tối đa 500 ký tự (độ dài cột dismiss_reason)
const REASON_MAX = 500;

const formatTime = (value) => (value ? new Date(value).toLocaleString("vi-VN") : "—");

/**
 * Danh sách thẻ nghi ngờ, dùng chung cho panel ở Trung tâm Giám sát và trang lịch sử.
 *
 * @param {Object} props
 * @param {Array} props.items - SuspicionResponse
 * @param {number} props.now - mốc thời gian để tính thời gian còn lại
 * @param {boolean} props.canHandle - GUARD được nâng sự cố hoặc bỏ qua
 * @param {(updated: Object) => void} props.onChanged - sau khi xử lý thành công
 * @param {() => void} props.onStale - thao tác bị từ chối (đã được xử lý / tự nâng cấp) -> tải lại
 * @param {(cameraCode: string) => void} [props.onSelectCamera] - focus camera trên lưới khi bấm tên camera
 */
export default function SuspicionList({ items, now, canHandle, onChanged, onStale, onSelectCamera }) {
	const [busyId, setBusyId] = useState(null);
	const [dismissTarget, setDismissTarget] = useState(null);
	const [reason, setReason] = useState("");
	const [preview, setPreview] = useState(null);

	const run = async (id, action, successMessage) => {
		setBusyId(id);
		try {
			const updated = await action();
			onChanged?.(updated);
			toast.success(successMessage);
			return true;
		} catch (e) {
			toast.error(e.message || "Thao tác thất bại");
			onStale?.();
			return false;
		} finally {
			setBusyId(null);
		}
	};

	const closeDismiss = () => {
		setDismissTarget(null);
		setReason("");
	};

	const confirmDismiss = async () => {
		const target = dismissTarget;
		const ok = await run(
			target.id,
			() => dismissSuspicion(target.id, reason.trim()),
			"Đã bỏ qua nghi ngờ",
		);
		if (ok) closeDismiss();
	};

	return (
		<>
			<ul className="susp-list">
				{items.map((s) => {
					const pending = s.status === "PENDING";
					const left = remainingMs(s, now);
					return (
						<li key={s.id} className={`susp-card susp-card--${String(s.status).toLowerCase()}`}>
							<button
								type="button"
								className="susp-card__thumb"
								onClick={() => setPreview(s)}
								title="Xem ảnh toàn cảnh"
							>
								<EvidenceImage
									src={s.cropUrl || s.snapshotUrl}
									alt="Người bị nghi ngờ"
									errorText="Không có ảnh"
									loadingText=""
								/>
							</button>

							<div className="susp-card__body">
								<strong className="susp-card__trigger">
									{SUSPICION_TRIGGER_LABELS[s.trigger] || s.trigger}
								</strong>
								<span className="susp-card__meta">
									{onSelectCamera && s.cameraCode ? (
										<button
											type="button"
											className="susp-card__camera-btn"
											onClick={() => onSelectCamera(s.cameraCode)}
											title={`Xem camera ${s.cameraName || s.cameraCode}`}
										>
											{s.cameraName || s.cameraCode}
										</button>
									) : (
										s.cameraName || s.cameraCode
									)}
									{s.areaName ? ` · ${s.areaName}` : ""}
								</span>
								<span className="susp-card__meta">{formatTime(s.detectedAt)}</span>
								{pending ? (
									<span className="susp-card__remaining">
										{left > 0
											? `Tự nâng thành sự cố sau ${formatRemaining(left)}`
											: "Đang tự nâng thành sự cố..."}
									</span>
								) : (
									<span className="susp-card__meta">
										{SUSPICION_STATUS_LABELS[s.status] || s.status}
										{s.handledByName
											? ` bởi ${s.handledByName}`
											: s.status === "ESCALATED"
												? " tự động bởi Hệ thống"
												: ""}
										{s.handledAt ? ` lúc ${formatTime(s.handledAt)}` : ""}
									</span>
								)}
								{s.dismissReason && (
									<span className="susp-card__meta">Lý do: {s.dismissReason}</span>
								)}

								{pending && canHandle && (
									<div className="susp-card__actions">
										<Button
											size="sm"
											variant="danger"
											loading={busyId === s.id && !dismissTarget}
											disabled={busyId !== null}
											onClick={() =>
												run(s.id, () => escalateSuspicion(s.id), "Đã nâng thành sự cố")
											}
										>
											Nâng thành sự cố
										</Button>
										<Button
											size="sm"
											variant="secondary"
											disabled={busyId !== null}
											onClick={() => setDismissTarget(s)}
										>
											Bỏ qua
										</Button>
									</div>
								)}
							</div>
						</li>
					);
				})}
			</ul>

			<Modal
				isOpen={Boolean(dismissTarget)}
				onClose={closeDismiss}
				title="Bỏ qua nghi ngờ"
				subtitle={dismissTarget?.cameraName || dismissTarget?.cameraCode}
				size="sm"
				initialFocus="field"
				footer={
					<>
						<Button variant="secondary" onClick={closeDismiss}>
							Huỷ
						</Button>
						<Button
							loading={Boolean(dismissTarget) && busyId === dismissTarget.id}
							disabled={!reason.trim()}
							onClick={confirmDismiss}
						>
							Xác nhận bỏ qua
						</Button>
					</>
				}
			>
				<ReasonTextarea
					label="Lý do bỏ qua"
					value={reason}
					onChange={(e) => setReason(e.target.value)}
					min={1}
					max={REASON_MAX}
					placeholder="Ví dụ: hai người đi cùng nhau, đã xác nhận tại chỗ"
					hint="Bắt buộc"
				/>
			</Modal>

			<Modal
				isOpen={Boolean(preview)}
				onClose={() => setPreview(null)}
				title="Ảnh lúc phát hiện"
				subtitle={preview ? SUSPICION_TRIGGER_LABELS[preview.trigger] : undefined}
				size="lg"
				closeOnBackdrop
			>
				{preview && (
					<div className="susp-preview">
						<EvidenceImage
							src={preview.snapshotUrl || preview.cropUrl}
							alt="Ảnh toàn cảnh lúc phát hiện"
							errorText="Không tải được ảnh"
						/>
					</div>
				)}
			</Modal>
		</>
	);
}
