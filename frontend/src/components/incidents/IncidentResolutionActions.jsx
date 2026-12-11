import { useId, useState } from "react";
import { incidentApi } from "../../api/incidentApi";
import Button from "../ui/Button";
import Select from "../ui/Select";
import Modal from "../ui/Modal";
import {
	FALSE_ALARM_REASONS,
	ONSITE_REQUIRED_MESSAGE,
	VERIFIED_RESOLUTION_CATEGORIES,
	buildObjectResolution,
	canConcludeObjectIncident,
	canReleaseIncident,
	isObjectIncident,
	isOnSiteBlocked,
	isOnSiteRequiredError,
} from "../../utils/incidentOnSite";
import "./IncidentResolutionActions.css";

export function IncidentResolutionActions({ incident, user, onChange, onOpenResolution }) {
	const [claiming, setClaiming] = useState(false);
	const [error, setError] = useState("");
	const showClaim = isObjectIncident(incident) && incident.status === "NEW" && user?.role === "GUARD";
	const showRelease = canReleaseIncident(incident, user);
	const showConclusion = canConcludeObjectIncident(incident, user);
	const blocked = isOnSiteBlocked(incident);
	if (!showClaim && !showRelease && !error) return null;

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
				{showRelease && <Button size="sm" variant="outline" onClick={() => onOpenResolution("release")}>Trả lại sự cố</Button>}
				{showConclusion && (
					<>
						<Button size="sm" variant="outline" disabled={blocked} onClick={() => onOpenResolution("dismiss")}>Bỏ qua</Button>
						<Button size="sm" disabled={blocked} onClick={() => onOpenResolution("verify")}>Kết luận</Button>
					</>
				)}
			</div>
			{error && <p className="incident-resolution-error" role="alert">{error}</p>}
		</div>
	);
}

export function IncidentReleaseDialog({ incident, user, onClose, onReleased }) {
	const [releasing, setReleasing] = useState(false);
	const [error, setError] = useState("");
	const canRelease = canReleaseIncident(incident, user);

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
	const canSubmit = canConcludeObjectIncident(incident, user) && !blocked;
	const payload = buildObjectResolution(mode, selection, notes);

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
						<p>Bạn có chắc đây là báo động giả? Vui lòng xem lại vật thể bất thường này nếu cần. Nếu chắc chắn, nhấn Bỏ qua.</p>
					)}
					<Select
						label={dismissing ? "Lý do báo động giả" : "Biện pháp xử lý"}
						options={dismissing ? FALSE_ALARM_REASONS : VERIFIED_RESOLUTION_CATEGORIES}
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
