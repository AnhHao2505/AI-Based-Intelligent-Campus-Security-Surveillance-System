import { useEffect, useState } from "react";
import { fetchAllSimpleCameras } from "../../services/cameraService";
import { formatDateTime } from "../../utils/formatDateTime";
import {
	FALSE_ALARM_REASONS,
	isObjectIncident,
	securityEvidenceObjectPath,
} from "../../utils/incidentOnSite";
import EvidenceImage from "./EvidenceImage";
import "./IncidentOnSiteDetails.css";

const MANUAL_REASONS = {
	BACKLIGHT: "Ngược sáng",
	FACE_COVERED: "Che mặt",
	TOO_FAR: "Quá xa",
	OTHER: "Khác",
};

const CROSSCHECKS = {
	PERSON_SEEN: "Thấy người",
	NO_PERSON: "Không thấy người",
	CAMERA_OFFLINE: "Camera offline",
};

export function IncidentOnSiteBanner({ incident }) {
	if (!incident?.requiresOnSite) return null;
	return (
		<div className="incident-onsite-banner" role="status">
			<strong>Cần đến tận nơi</strong>
			<span>{incident.onSiteAt ? "Đã ghi nhận đến nơi" : "Chờ ghi nhận đến nơi trước khi kết luận"}</span>
		</div>
	);
}

function OnSiteEvidence({ path, label }) {
	const [visible, setVisible] = useState(false);
	return (
		<details className="incident-onsite-evidence" onToggle={(event) => setVisible(event.currentTarget.open)}>
			<summary>{label}</summary>
			{visible && <EvidenceImage key={path} src={path} alt={label} />}
		</details>
	);
}

export default function IncidentOnSiteDetails({ incident }) {
	const events = incident.relatedEvents || [];
	const hasRelatedCameras = events.some((event) => event.cameraId);
	const [cameraNames, setCameraNames] = useState({});

	useEffect(() => {
		if (!hasRelatedCameras) return undefined;
		let cancelled = false;
		fetchAllSimpleCameras()
			.then((cameras) => {
				if (cancelled || !Array.isArray(cameras)) return;
				setCameraNames(Object.fromEntries(cameras.map((camera) => [camera.id, camera.cameraCode || camera.name])));
			})
			.catch(() => {});
		return () => { cancelled = true; };
	}, [hasRelatedCameras]);

	if (!isObjectIncident(incident) && !incident.requiresOnSite && !incident.onSiteAt && !events.length) return null;
	const manual = incident.onSiteMethod === "MANUAL";
	const manualPath = securityEvidenceObjectPath(incident.onSiteManualImageKey);
	const falseAlarm = FALSE_ALARM_REASONS.find(({ value }) => value === incident.falseAlarmReason);
	return (
		<div className="incident-onsite-details">
			<IncidentOnSiteBanner incident={incident} />
			<section>
				<h5>Đến nơi</h5>
				{incident.onSiteAt ? (
					<dl className="incident-onsite-fields">
						<div><dt>Thời điểm</dt><dd>{formatDateTime(incident.onSiteAt, true)}</dd></div>
						<div><dt>Người xác nhận</dt><dd>{incident.onSiteByName || "—"}</dd></div>
						<div><dt>Cách xác nhận</dt><dd>{manual ? "Thủ công" : incident.onSiteMethod === "CAMERA" ? "Camera" : "—"}</dd></div>
						{manual && (
							<>
								<div><dt>Lý do</dt><dd>{MANUAL_REASONS[incident.onSiteManualReason] || "—"}</dd></div>
								<div><dt>Đối chiếu</dt><dd aria-live="polite">{CROSSCHECKS[incident.onSiteCrosscheck] || "Đang chờ"}</dd></div>
							</>
						)}
					</dl>
				) : <p>Chưa ghi nhận đến nơi.</p>}
				{incident.onSiteAt && manual && (
					manualPath ? <OnSiteEvidence path={manualPath} label="Xem ảnh xác nhận đến nơi" />
						: <p>Ảnh xác nhận đến nơi hiện chưa xem được.</p>
				)}
			</section>
			{falseAlarm && <p><strong>Lý do báo động giả</strong> {falseAlarm.label}</p>}
			{events.length > 0 && (
				<section>
					<h5>Cảnh báo người lạ liên quan</h5>
					<ul className="incident-onsite-events">
						{events.map((event) => {
							const label = cameraNames[event.cameraId] || event.cameraId || "Camera không xác định";
							const path = securityEvidenceObjectPath(event.snapshotKey);
							return (
								<li key={event.id || event.eventId}>
									<span>{formatDateTime(event.occurredAt, true)} · {label}</span>
									{path ? <OnSiteEvidence path={path} label="Xem ảnh cảnh báo" /> : <p>Không có ảnh</p>}
								</li>
							);
						})}
					</ul>
				</section>
			)}
		</div>
	);
}
