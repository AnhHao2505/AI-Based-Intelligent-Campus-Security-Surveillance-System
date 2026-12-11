import assert from "node:assert/strict";
import { test } from "node:test";
import {
	incidentWorkflowFields,
	isOnSiteBlocked,
	needsIncidentDetailsRefresh,
	securityEvidenceObjectPath,
} from "../incidentOnSite.js";

test("an arrival update unlocks the incident, keeping omitted metadata intact", () => {
	const incident = { requiresOnSite: true, onSiteAt: null, onSiteManualReason: "BACKLIGHT", relatedEvents: [{ id: 1 }] };
	assert.equal(isOnSiteBlocked(incident), true);

	const arrival = { status: "CLAIMED", onSiteAt: "2026-12-12T08:00:00+07:00", onSiteMethod: "MANUAL", onSiteByName: "Bảo vệ A" };
	const updated = { ...incident, ...incidentWorkflowFields(arrival) };
	assert.equal(isOnSiteBlocked(updated), false);
	assert.equal(updated.onSiteManualReason, "BACKLIGHT");
	assert.deepEqual(updated.relatedEvents, [{ id: 1 }]);
	assert.equal(needsIncidentDetailsRefresh(arrival), true);
	assert.equal(needsIncidentDetailsRefresh({ strangerAttached: true }), true);

	const reset = incidentWorkflowFields({ status: "NEW", claimedById: null, onSiteAt: null, onSiteMethod: null });
	assert.equal(isOnSiteBlocked({ ...updated, ...reset }), true);
	assert.equal(reset.claimedById, null);
});

test("evidence keys go through the authenticated media endpoint", () => {
	assert.equal(securityEvidenceObjectPath("2026-12-12/CAM-1/người lạ.jpg"),
		"/api/media/security-evidence/2026-12-12/CAM-1/ng%C6%B0%E1%BB%9Di%20l%E1%BA%A1.jpg");
	for (const value of [null, "", "../abc.jpg", "/file.jpg", "https://storage.invalid/a.jpg", "camera/pic.jpg?x=1"]) {
		assert.equal(securityEvidenceObjectPath(value), "");
	}
});
