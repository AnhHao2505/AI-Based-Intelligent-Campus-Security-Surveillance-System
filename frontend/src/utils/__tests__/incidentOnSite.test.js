import assert from "node:assert/strict";
import { test } from "node:test";
import {
	buildG2Resolution,
	incidentWorkflowFields,
	isG2IncidentType,
	isOnSiteBlocked,
	isOnSiteRequiredError,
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

	const reset = incidentWorkflowFields({
		status: "NEW", claimedById: null, onSiteAt: null, onSiteMethod: null, dispatchStage: "STEP1",
	});
	assert.equal(isOnSiteBlocked({ ...updated, ...reset }), true);
	assert.equal(reset.claimedById, null);
	assert.equal(reset.onSiteManualImageKey, null);
	assert.equal(reset.dispatchStage, "STEP1");
});

test("evidence keys go through the authenticated media endpoint", () => {
	assert.equal(securityEvidenceObjectPath("2026-12-12/CAM-1/người lạ.jpg"),
		"/api/media/security-evidence/2026-12-12/CAM-1/ng%C6%B0%E1%BB%9Di%20l%E1%BA%A1.jpg");
	for (const value of [null, "", "../abc.jpg", "/file.jpg", "https://storage.invalid/a.jpg", "camera/pic.jpg?x=1"]) {
		assert.equal(securityEvidenceObjectPath(value), "");
	}
});

test("G2 includes moving objects and animal intrusions", () => {
	assert.equal(isG2IncidentType("SUSPICIOUS_MOVING_OBJECT"), true);
	assert.equal(isG2IncidentType("ANIMAL_INTRUSION"), true);
	assert.equal(isG2IncidentType("animal_intrusion"), true);
	assert.equal(isG2IncidentType("UNKNOWN_PERSON"), false);
	assert.equal(isG2IncidentType(undefined), false);
});

test("dismiss sends FALSE_ALARM only with an allowed reason and preserves notes", () => {
	const eventType = "SUSPICIOUS_MOVING_OBJECT";
	assert.equal(buildG2Resolution(eventType, "dismiss", "", ""), null);
	assert.equal(buildG2Resolution(eventType, "dismiss", "PERSON_SEEN", ""), null);
	for (const reason of ["ANIMAL", "HANGING_OBJECT", "LIGHTING", "OTHER"]) {
		assert.deepEqual(buildG2Resolution(eventType, "dismiss", reason, "  xác nhận  "), {
			outcome: "DISMISSED", resolutionCategory: "FALSE_ALARM", falseAlarmReason: reason, resolutionNotes: "xác nhận",
		});
	}
	assert.deepEqual(buildG2Resolution(eventType, "verify", "REPORT_FILED", " "), {
		outcome: "VERIFIED", resolutionCategory: "REPORT_FILED", resolutionNotes: null,
	});
	assert.equal(buildG2Resolution(eventType, "verify", "FALSE_ALARM", ""), null);
});

test("animal intrusions cannot submit ANIMAL as their false-alarm reason", () => {
	const eventType = "ANIMAL_INTRUSION";
	assert.equal(buildG2Resolution(eventType, "dismiss", "ANIMAL", ""), null);
	for (const reason of ["HANGING_OBJECT", "LIGHTING", "OTHER"]) {
		assert.equal(buildG2Resolution(eventType, "dismiss", reason, "")?.falseAlarmReason, reason);
	}
});

test("recognizes the backend arrival conflict from either error code field", () => {
	assert.equal(isOnSiteRequiredError({ status: 409, code: "INCIDENT_ONSITE_REQUIRED" }), true);
	assert.equal(isOnSiteRequiredError({ status: 409, data: { errorCode: "INCIDENT_ONSITE_REQUIRED" } }), true);
	assert.equal(isOnSiteRequiredError({ status: 409, code: "INCIDENT_ALREADY_RESOLVED" }), false);
	assert.equal(isOnSiteRequiredError({ status: 400, code: "INCIDENT_ONSITE_REQUIRED" }), false);
});
