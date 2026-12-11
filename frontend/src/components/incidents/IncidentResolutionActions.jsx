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
	isObjectIncident,
	isOnSiteBlocked,
	isOnSiteRequiredError,
} from "../../utils/incidentOnSite";
import "./IncidentResolutionActions.css";

export function IncidentResolutionActions({ incident, user, onChange, onOpenResolution }) {
	const [claiming, setClaiming] = useState(false);
	const [error, setError] = useState("");
	if (!isObjectIncident(incident) || user?.role !== "GUARD") return null;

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

	const showConclusion = canConcludeObjectIncident(incident, user);
	const blocked = isOnSiteBlocked(incident);
	if (incident.status !== "NEW" && !showConclusion && !error) return null;
	return (
		<div className="incident-resolution-actions">
			<div className="incident-resolution-buttons">
				{incident.status === "NEW" && <Button size="sm" loading={claiming} onClick={claim}>Tiếp nhận</Button>}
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
