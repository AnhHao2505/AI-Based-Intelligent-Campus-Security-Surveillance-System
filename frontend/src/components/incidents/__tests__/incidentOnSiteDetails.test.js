import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";

let server;
let Details;
let actions;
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
	actions = await server.ssrLoadModule("/src/components/incidents/IncidentResolutionActions.jsx");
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

const holdingGuard = { id: "guard", role: "GUARD" };
const claimed = { ...incident, status: "CLAIMED", claimedById: holdingGuard.id };

test("guard conclusion buttons stay disabled until onSiteAt arrives", () => {
	const render = (row, user) => renderToStaticMarkup(createElement(actions.IncidentResolutionActions, { incident: row, user }));
	const blocked = render(claimed, holdingGuard);
	assert.equal((blocked.match(/<button[^>]+disabled=""/g) || []).length, 2);
	const arrived = render({ ...claimed, onSiteAt: "2026-12-12T08:00:00+07:00" }, holdingGuard);
	assert.match(arrived, /Kết luận/);
	assert.match(arrived, /Bỏ qua/);
	assert.doesNotMatch(arrived, /disabled=""/);
	assert.equal(render(claimed, { id: "another", role: "GUARD" }), "");
});

test("release is available before arrival and only for the current guard holding an open incident", () => {
	const render = (row, user) => renderToStaticMarkup(createElement(actions.IncidentResolutionActions, { incident: row, user }));
	const otherType = { ...claimed, eventType: "UNKNOWN_PERSON" };
	assert.match(render(claimed, holdingGuard), /Trả lại sự cố/);
	assert.match(render(otherType, holdingGuard), /Trả lại sự cố/);
	assert.doesNotMatch(render(otherType, holdingGuard), /Kết luận/);
	assert.doesNotMatch(render({ ...claimed, status: "NEW" }, holdingGuard), /Trả lại sự cố/);
	assert.doesNotMatch(render({ ...claimed, status: "RESOLVED_VERIFIED" }, holdingGuard), /Trả lại sự cố/);
	assert.doesNotMatch(render(claimed, { ...holdingGuard, role: "ADMIN" }), /Trả lại sự cố/);
});

test("false-alarm popup requires a reason and presents the four backend choices and a notes field", () => {
	const html = renderToStaticMarkup(createElement(actions.IncidentResolutionDialog, {
		incident: { ...claimed, onSiteAt: "2026-12-12T08:00:00+07:00" },
		mode: "dismiss",
		user: holdingGuard,
	}));
	assert.match(html, /Bạn có chắc đây là báo động giả\? Vui lòng xem lại vật thể bất thường này nếu cần\. Nếu chắc chắn, nhấn Bỏ qua\./);
	assert.match(html, /<select[^>]+required=""/);
	for (const reason of ["ANIMAL", "HANGING_OBJECT", "LIGHTING", "OTHER"]) {
		assert.match(html, new RegExp(`<option value="${reason}"`));
	}
	assert.match(html, /<textarea/);
	assert.match(html, /<button[^>]+type="submit"[^>]+disabled=""/);
});
