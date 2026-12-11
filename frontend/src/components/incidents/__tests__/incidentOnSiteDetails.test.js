import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";

let server;
let Details;
const incident = { eventType: "SUSPICIOUS_MOVING_OBJECT", requiresOnSite: true };

before(async () => {
	server = await createServer({
		root: fileURLToPath(new URL("../../../..", import.meta.url)),
		configFile: false,
		envDir: false,
		plugins: [react()],
		appType: "custom",
		logLevel: "silent",
		server: { middlewareMode: true, hmr: false, watch: null },
		optimizeDeps: { noDiscovery: true, include: [] },
	});
	Details = (await server.ssrLoadModule("/src/components/incidents/IncidentOnSiteDetails.jsx")).default;
});

after(async () => server?.close());

test("shows the arrival requirement, guard and camera method", () => {
	const awaiting = renderToStaticMarkup(createElement(Details, { incident }));
	assert.match(awaiting, /Cần đến tận nơi/);
	assert.match(awaiting, /Chưa ghi nhận đến nơi/);
	const arrived = renderToStaticMarkup(createElement(Details, { incident: {
		...incident, onSiteAt: "2026-12-12T08:00:00+07:00", onSiteMethod: "CAMERA", onSiteByName: "Bảo vệ A",
	} }));
	assert.match(arrived, /Đã ghi nhận đến nơi/);
	assert.match(arrived, /Bảo vệ A/);
	assert.match(arrived, /<dd>Camera<\/dd>/);
});

test("shows the manual reason, crosscheck, and separately available related evidence", () => {
	const manual = { ...incident, onSiteAt: "2026-12-12T08:00:00+07:00", onSiteMethod: "MANUAL",
		onSiteByName: "Bảo vệ B", onSiteManualReason: "FACE_COVERED", falseAlarmReason: "ANIMAL",
		relatedEvents: [{ id: "r1", cameraId: "camera-id", occurredAt: "2026-12-12T08:01:00+07:00", snapshotKey: "cam/photo.jpg" }],
	};
	const render = (extra) => renderToStaticMarkup(createElement(Details, { incident: { ...manual, ...extra } }));
	const pending = render({});
	for (const text of ["Thủ công", "Che mặt", "Đang chờ", "Ảnh xác nhận đến nơi hiện chưa xem được",
		"Con vật", "camera-id", "Xem ảnh cảnh báo"]) {
		assert.match(pending, new RegExp(text));
	}
	assert.match(render({ onSiteCrosscheck: "PERSON_SEEN", onSiteManualImageKey: "cam/onsite.jpg" }), /Thấy người.*Xem ảnh xác nhận đến nơi/);
	assert.match(render({ onSiteCrosscheck: "NO_PERSON" }), /Không thấy người/);
	assert.match(render({ onSiteCrosscheck: "CAMERA_OFFLINE" }), /Camera offline/);
});
