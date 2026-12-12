export const INCIDENT_UPDATES_TOPIC = "/topic/incidents/updates";

const G2_INCIDENT_TYPES = new Set(["SUSPICIOUS_MOVING_OBJECT", "ANIMAL_INTRUSION"]);

export const FALSE_ALARM_REASONS = [
	{ value: "ANIMAL", label: "Con vật" },
	{ value: "HANGING_OBJECT", label: "Rèm–vật treo" },
	{ value: "LIGHTING", label: "Ánh sáng" },
	{ value: "OTHER", label: "Khác" },
];

export const ONSITE_MANUAL_REASON_LABELS = {
	BACKLIGHT: "Ngược sáng",
	FACE_COVERED: "Che mặt",
	TOO_FAR: "Quá xa",
	OTHER: "Khác",
};

export function isG2IncidentType(eventType) {
	return typeof eventType === "string" && G2_INCIDENT_TYPES.has(eventType.toUpperCase());
}

export function isOnSiteBlocked(incident) {
	return Boolean(incident?.requiresOnSite && !incident.onSiteAt);
}

// REST returns a full snapshot. WebSocket messages only carry the fields that changed.
export function incidentWorkflowFields(data) {
	const fields = [
		"status", "dispatchStage", "claimedById", "claimedByName", "claimedByCode", "claimedAt",
		"requiresOnSite", "onSiteAt", "onSiteByName", "onSiteMethod",
		"onSiteManualReason", "onSiteManualImageKey", "onSiteCrosscheck",
		"falseAlarmReason", "relatedEvents",
	];
	const patch = Object.fromEntries(fields.filter((key) => Object.hasOwn(data, key)).map((key) => [key, data[key]]));
	// The release notification clears arrival but omits the previous guard's photo key.
	if (data.status === "NEW" && data.claimedById === null && data.onSiteAt === null) {
		patch.onSiteManualImageKey = null;
	}
	return patch;
}

export function needsIncidentDetailsRefresh(update) {
	// Arrival notices omit the manual reason, and attachment notices omit the relatedEvents list.
	return update.strangerAttached || (update.onSiteMethod === "MANUAL" && Boolean(update.onSiteAt));
}

export function securityEvidenceObjectPath(key) {
	if (typeof key !== "string" || !key.trim() || /[:\\?#]/.test(key)) return "";
	const segments = key.split("/");
	if (segments.some((segment) => !segment || segment === "." || segment === "..")) return "";
	return "/api/media/security-evidence/" + segments.map(encodeURIComponent).join("/");
}

export const VERIFIED_RESOLUTION_CATEGORIES = [
	{ value: "REMINDED_DISPERSED", label: "Nhắc nhở và giải tán" },
	{ value: "ESCORTED_OUT", label: "Đưa ra khỏi khu vực" },
	{ value: "REPORT_FILED", label: "Lập biên bản" },
	{ value: "DETAINED_ESCALATED", label: "Tạm giữ và báo cấp trên" },
	{ value: "OTHER", label: "Khác" },
];

export const ONSITE_REQUIRED_MESSAGE = "Cần đến tận nơi. Hãy chờ camera ghi nhận hoặc xác nhận đến nơi kèm ảnh trước khi kết luận.";

export function isOnSiteRequiredError(error) {
	return error?.status === 409 && (
		error.code === "INCIDENT_ONSITE_REQUIRED" || error.data?.errorCode === "INCIDENT_ONSITE_REQUIRED"
	);
}

export function isGuardHoldingG2Incident(incident, user) {
	return isG2IncidentType(incident?.eventType) && incident.status === "CLAIMED"
		&& user?.role === "GUARD" && Boolean(user.id) && incident.claimedById === user.id;
}

export function falseAlarmReasonsForIncident(eventType) {
	return eventType?.toUpperCase() === "ANIMAL_INTRUSION"
		? FALSE_ALARM_REASONS.filter(({ value }) => value !== "ANIMAL")
		: FALSE_ALARM_REASONS;
}

export function buildG2Resolution(eventType, mode, selection, notes) {
	const resolutionNotes = notes.trim() || null;
	if (mode === "dismiss" && falseAlarmReasonsForIncident(eventType).some(({ value }) => value === selection)) {
		return { outcome: "DISMISSED", resolutionCategory: "FALSE_ALARM", falseAlarmReason: selection, resolutionNotes };
	}
	if (mode === "verify" && VERIFIED_RESOLUTION_CATEGORIES.some(({ value }) => value === selection)) {
		return { outcome: "VERIFIED", resolutionCategory: selection, resolutionNotes };
	}
	return null;
}
