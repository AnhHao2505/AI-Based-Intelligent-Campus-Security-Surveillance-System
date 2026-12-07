import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
	findMatchingRecording,
	formatEvidenceImageUrl,
	formatIncidentCameraDisplay,
	toLocalYyyyMmDd,
} from "../evidenceHelpers.js";

describe("formatEvidenceImageUrl", () => {
	it("preserves /api/media/ paths and converts MinIO URLs or bucket keys", () => {
		assert.equal(formatEvidenceImageUrl(""), "");
		assert.equal(
			formatEvidenceImageUrl("/api/media/security-evidence/inc-1.jpg"),
			"/api/media/security-evidence/inc-1.jpg",
		);
		assert.equal(
			formatEvidenceImageUrl("http://localhost:9000/security-evidence/2026/12/a.jpg"),
			"/api/media/security-evidence/2026/12/a.jpg",
		);
		assert.equal(
			formatEvidenceImageUrl("security-evidence/2026/12/a.jpg"),
			"/api/media/security-evidence/2026/12/a.jpg",
		);
	});
});

describe("toLocalYyyyMmDd", () => {
	it("formats valid timestamps in local YYYY-MM-DD and returns empty string for invalid inputs", () => {
		const dt = new Date(2026, 11, 5, 16, 10, 10).getTime();
		assert.equal(toLocalYyyyMmDd(dt), "2026-12-05");
		assert.equal(toLocalYyyyMmDd(NaN), "");
	});
});

describe("findMatchingRecording", () => {
	it("prefers covering SECURITY_EVENT recording over periodic recording", () => {
		const target = Date.parse("2026-12-05T16:10:10+07:00");
		const periodic = {
			id: "r1",
			eventType: "NORMAL_RECORDING",
			startTime: "2026-12-05T16:00:00+07:00",
			endTime: "2026-12-05T16:15:00+07:00",
		};
		const incidentClip = {
			id: "r2",
			eventType: "SECURITY_EVENT",
			startTime: "2026-12-05T16:10:00+07:00",
			endTime: "2026-12-05T16:10:30+07:00",
		};
		assert.equal(
			findMatchingRecording([periodic, incidentClip], target)?.id,
			"r2",
		);
	});

	it("returns nearest clip within 30 minutes or null when too far", () => {
		const target = Date.parse("2026-12-05T16:10:10+07:00");
		const nearby = {
			id: "near",
			eventType: "NORMAL_RECORDING",
			startTime: "2026-12-05T16:20:00+07:00",
		};
		const far = {
			id: "far",
			eventType: "NORMAL_RECORDING",
			startTime: "2026-12-05T18:00:00+07:00",
		};
		assert.equal(findMatchingRecording([far, nearby], target)?.id, "near");
		assert.equal(findMatchingRecording([far], target), null);
	});
});

describe("formatIncidentCameraDisplay", () => {
	it("avoids duplicating camera code when cameraName matches or mirrors cameraCode", () => {
		assert.equal(formatIncidentCameraDisplay("CAM-0001", "CAM-0001"), "CAM-0001");
		assert.equal(formatIncidentCameraDisplay("Camera-0001", "CAM-0001"), "CAM-0001");
		assert.equal(formatIncidentCameraDisplay("", "CAM-0001"), "CAM-0001");
		assert.equal(formatIncidentCameraDisplay("Camera giám sát", "CAM-0001"), "CAM-0001");
		assert.equal(formatIncidentCameraDisplay("Cổng chính (CAM-0001)", "CAM-0001"), "Cổng chính (CAM-0001)");
		assert.equal(formatIncidentCameraDisplay("Cổng chính", "CAM-0001"), "Cổng chính (CAM-0001)");
		assert.equal(formatIncidentCameraDisplay("", ""), "—");
	});
});
