import { useId, useState } from "react";
import { incidentApi } from "../../api/incidentApi";
import Button from "../ui/Button";
import Input from "../ui/Input";
import Select from "../ui/Select";
import Modal from "../ui/Modal";
import {
	ONSITE_MANUAL_REASON_LABELS,
	ONSITE_REQUIRED_MESSAGE,
	VERIFIED_RESOLUTION_CATEGORIES,
	buildG2Resolution,
	falseAlarmReasonsForIncident,
	isG2IncidentType,
	isGuardHoldingG2Incident,
	isOnSiteBlocked,
	isOnSiteRequiredError,
} from "../../utils/incidentOnSite";
import "./IncidentResolutionActions.css";

const MANUAL_REASON_OPTIONS = Object.entries(ONSITE_MANUAL_REASON_LABELS)
	.map(([value, label]) => ({ value, label }));

export function IncidentResolutionActions({ incident, user, onChange, onOpenResolution }) {
	const [claiming, setClaiming] = useState(false);
	const [error, setError] = useState("");
	const showClaim = isG2IncidentType(incident.eventType) && incident.status === "NEW" && user?.role === "GUARD";
	const isHolding = isGuardHoldingG2Incident(incident, user);
	const blocked = isOnSiteBlocked(incident);
	if (!showClaim && !isHolding && !error) return null;

	const claim = async () => {
		setClaiming(true);
		setError("");
		try {
			const result = await incidentApi.claimIncident(incident.id);
			onChange(incident.id, {
				status: result.status,
				claimedById: result.claimedById,
				claimedByName: result.claimantName,
				claimedAt: result.claimedAt,
			});
		} catch (err) {
			setError(err?.message || "Không thể tiếp nhận sự cố.");
		} finally {
			setClaiming(false);
		}
	};

	return (
		<div className="incident-resolution-actions">
			<div className="incident-resolution-buttons">
				{showClaim && <Button size="sm" loading={claiming} onClick={claim}>Tiếp nhận</Button>}
				{isHolding && (
					<>
						{!incident.onSiteAt && <Button size="sm" variant="outline" onClick={() => onOpenResolution("onSite")}>Xác nhận đến nơi</Button>}
						<Button size="sm" variant="outline" onClick={() => onOpenResolution("release")}>Trả lại sự cố</Button>
						<Button size="sm" variant="outline" disabled={blocked} onClick={() => onOpenResolution("dismiss")}>Bỏ qua</Button>
						<Button size="sm" disabled={blocked} onClick={() => onOpenResolution("verify")}>Kết luận</Button>
					</>
				)}
			</div>
			{error && <p className="incident-resolution-error" role="alert">{error}</p>}
		</div>
	);
}

export async function submitOnSiteConfirmation({ incident, image, reason, onChange, onConflict, onClose }) {
	if (image?.type !== "image/jpeg") {
		return { fields: { image: "Vui lòng chọn ảnh định dạng JPEG." } };
	}

	let arrival;
	try {
		arrival = await incidentApi.confirmOnSite(incident.id, image, reason);
	} catch (err) {
		const message = err?.message || "Không thể xác nhận đến nơi.";
		if (err?.status === 403 || err?.status === 409) {
			await onConflict(incident.id, message);
			onClose();
			return null;
		}
		return { message, fields: err?.data?.data };
	}

	const { onSiteCrosscheck, ...confirmed } = arrival;
	// A completed crosscheck may arrive over WebSocket before this response.
	onChange(incident.id, {
		...confirmed,
		...(incident.claimedByName && { onSiteByName: incident.claimedByName }),
		...(onSiteCrosscheck && { onSiteCrosscheck }),
	}, incident);
	onClose();
	return null;
}

export function IncidentOnSiteDialog({ incident, user, onClose, onChange, onConflict }) {
	const formId = useId();
	const [saving, setSaving] = useState(false);
	const [error, setError] = useState(null);
	const canConfirm = isGuardHoldingG2Incident(incident, user) && !incident.onSiteAt;

	const submit = async (event) => {
		event.preventDefault();
		if (saving || !canConfirm) return;
		const fields = new FormData(event.currentTarget);
		setSaving(true);
		setError(null);
		try {
			setError(await submitOnSiteConfirmation({
				incident,
				image: fields.get("image"),
				reason: fields.get("reason"),
				onChange,
				onConflict,
				onClose,
			}));
		} finally {
			setSaving(false);
		}
	};

	return (
		<div className="soc-incident-resolution-popup">
			<Modal
				isOpen
				onClose={() => { if (!saving) onClose(); }}
				title="Xác nhận đến nơi"
				size="sm"
				initialFocus="field"
				footer={(
					<>
						<Button variant="secondary" disabled={saving} onClick={onClose}>Hủy</Button>
						<Button type="submit" form={formId} loading={saving} disabled={!canConfirm}>Xác nhận</Button>
					</>
				)}
			>
				<form id={formId} className="incident-resolution-form" onSubmit={submit} onChange={() => setError(null)}>
					<Select
						name="reason"
						label="Lý do camera không nhận ra"
						options={MANUAL_REASON_OPTIONS}
						placeholder="Chọn lý do"
						defaultValue=""
						error={error?.fields?.reason}
						disabled={saving || !canConfirm}
						required
					/>
					<Input
						name="image"
						type="file"
						label="Ảnh tại hiện trường (JPEG)"
						accept="image/jpeg,.jpg,.jpeg"
						capture="environment"
						error={error?.fields?.image}
						disabled={saving || !canConfirm}
						required
					/>
					{!canConfirm && <p role="status">Sự cố hiện không thể xác nhận đến nơi.</p>}
					{error && !error.fields?.image && !error.fields?.reason && (
						<p className="incident-resolution-error" role="alert">{error.message}</p>
					)}
				</form>
			</Modal>
		</div>
	);
}

export function IncidentReleaseDialog({ incident, user, onClose, onReleased }) {
	const [releasing, setReleasing] = useState(false);
	const [error, setError] = useState("");
	const canRelease = isGuardHoldingG2Incident(incident, user);

	const release = async () => {
		if (releasing || !canRelease) return;
		setReleasing(true);
		setError("");
		try {
			const released = await incidentApi.releaseIncident(incident.id);
			onReleased(incident, released);
			onClose();
		} catch (err) {
			if (err?.status === 403) {
				setError("Chỉ bảo vệ đang giữ sự cố mới có thể trả lại.");
			} else if (err?.status === 409) {
				setError("Sự cố đã được kết luận và không thể trả lại.");
			} else {
				setError(err?.message || "Không thể trả lại sự cố.");
			}
		} finally {
			setReleasing(false);
		}
	};

	return (
		<div className="soc-incident-resolution-popup">
			<Modal
				isOpen
				onClose={() => { if (!releasing) onClose(); }}
				title="Trả lại sự cố"
				size="sm"
				footer={
					<>
						<Button variant="secondary" disabled={releasing} onClick={onClose}>Hủy</Button>
						<Button variant="danger" loading={releasing} disabled={!canRelease} onClick={release}>Trả lại sự cố</Button>
					</>
				}
			>
				<div className="incident-resolution-form">
					<p>Bạn có muốn trả lại sự cố để hệ thống điều phối lại?</p>
					{(error || !canRelease) && (
						<p className="incident-resolution-error" role="alert">
							{error || "Trạng thái sự cố đã thay đổi. Sự cố hiện không thể trả lại."}
						</p>
					)}
				</div>
			</Modal>
		</div>
	);
}

export function IncidentResolutionDialog({ incident, user, mode, onClose, onChange, onArrivalConflict }) {
	const formId = useId();
	const [selection, setSelection] = useState("");
	const [notes, setNotes] = useState("");
	const [saving, setSaving] = useState(false);
	const [error, setError] = useState(null);
	const dismissing = mode === "dismiss";
	const blocked = isOnSiteBlocked(incident);
	const canSubmit = isGuardHoldingG2Incident(incident, user) && !blocked;
	const payload = buildG2Resolution(incident.eventType, mode, selection, notes);

	const submit = async (event) => {
		event.preventDefault();
		if (saving || !canSubmit || !payload) return;
		setSaving(true);
		setError(null);
		try {
			const resolved = await incidentApi.resolveIncident(incident.id, payload);
			onChange(incident.id, resolved);
			onClose();
		} catch (err) {
			const arrivalRequired = isOnSiteRequiredError(err);
			if (arrivalRequired) onArrivalConflict(incident.id);
			setError({
				arrivalRequired,
				message: arrivalRequired ? ONSITE_REQUIRED_MESSAGE : err?.message || "Không thể kết luận sự cố.",
				reason: err?.data?.data?.falseAlarmReason,
			});
		} finally {
			setSaving(false);
		}
	};

	return (
		<div className="soc-incident-resolution-popup">
			<Modal
				isOpen
				onClose={() => { if (!saving) onClose(); }}
				title={dismissing ? "Xác nhận báo động giả" : "Kết luận sự cố"}
				initialFocus="field"
				footer={
					<>
						<Button variant="secondary" disabled={saving} onClick={onClose}>Hủy</Button>
						<Button
							type="submit"
							form={formId}
							variant={dismissing ? "danger" : "primary"}
							loading={saving}
							disabled={!canSubmit || !payload}
						>
							{dismissing ? "Bỏ qua" : "Kết luận"}
						</Button>
					</>
				}
			>
				<form id={formId} className="incident-resolution-form" onSubmit={submit}>
					{dismissing && (
						<p>Bạn có chắc đây là báo động giả? Hãy kiểm tra lại sự cố trước khi xác nhận bỏ qua.</p>
					)}
					<Select
						label={dismissing ? "Lý do báo động giả" : "Biện pháp xử lý"}
						options={dismissing ? falseAlarmReasonsForIncident(incident.eventType) : VERIFIED_RESOLUTION_CATEGORIES}
						placeholder={dismissing ? "Chọn lý do" : "Chọn biện pháp"}
						value={selection}
						onChange={(event) => { setSelection(event.target.value); setError(null); }}
						error={error?.reason}
						disabled={saving}
						required
					/>
					<label className="incident-resolution-notes">
						Ghi chú
						<textarea rows={3} value={notes} onChange={(event) => setNotes(event.target.value)} disabled={saving} />
					</label>
					{blocked && <p role={error?.arrivalRequired ? "alert" : "status"} className="incident-resolution-error">{ONSITE_REQUIRED_MESSAGE}</p>}
					{error && !error.arrivalRequired && !error.reason && (
						<p role="alert" className="incident-resolution-error">{error.message}</p>
					)}
				</form>
			</Modal>
		</div>
	);
}
