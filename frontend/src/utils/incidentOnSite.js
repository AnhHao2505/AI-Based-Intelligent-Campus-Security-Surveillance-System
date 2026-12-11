export const INCIDENT_UPDATES_TOPIC = "/topic/incidents/updates";

export const FALSE_ALARM_REASONS = [
	{ value: "ANIMAL", label: "Con vật" },
	{ value: "HANGING_OBJECT", label: "Rèm–vật treo" },
	{ value: "LIGHTING", label: "Ánh sáng" },
	{ value: "OTHER", label: "Khác" },
];

export function isObjectIncident(incident) {
	return incident?.eventType === "SUSPICIOUS_MOVING_OBJECT";
}

export function isOnSiteBlocked(incident) {
	return Boolean(incident?.requiresOnSite && !incident.onSiteAt);
}

// REST returns a full snapshot. WebSocket messages only carry the fields that changed.
export function incidentWorkflowFields(data) {
	const fields = [
		"status", "claimedById", "claimedByName", "claimedAt",
		"requiresOnSite", "onSiteAt", "onSiteByName", "onSiteMethod",
		"onSiteManualReason", "onSiteManualImageKey", "onSiteCrosscheck",
		"falseAlarmReason", "relatedEvents",
	];
	return Object.fromEntries(fields.filter((key) => Object.hasOwn(data, key)).map((key) => [key, data[key]]));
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
