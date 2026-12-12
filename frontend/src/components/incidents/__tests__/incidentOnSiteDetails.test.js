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
let incidentApi;
const holdingGuard = { id: "guard", role: "GUARD" };
const arrivalTime = "2026-12-12T08:00:00+07:00";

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
	({ incidentApi } = await server.ssrLoadModule("/src/api/incidentApi.js"));
});

after(async () => server?.close());

for (const eventType of ["SUSPICIOUS_MOVING_OBJECT", "ANIMAL_INTRUSION"]) {
	const incident = { eventType, requiresOnSite: true };
	const claimed = { ...incident, status: "CLAIMED", claimedById: holdingGuard.id };
	const renderDetails = (row) => renderToStaticMarkup(createElement(Details, { incident: row }));
	const renderActions = (row, user = holdingGuard) => renderToStaticMarkup(
		createElement(actions.IncidentResolutionActions, { incident: row, user }),
	);

	test(`${eventType} shows the arrival details even where arrival is optional`, () => {
		const optional = renderDetails({ ...incident, requiresOnSite: false });
		assert.match(optional, /Chưa ghi nhận đến nơi/);
		assert.doesNotMatch(optional, /Cần đến tận nơi/);
		const awaiting = renderDetails(incident);
		assert.match(awaiting, /Cần đến tận nơi/);
		assert.match(awaiting, /Chờ ghi nhận đến nơi trước khi kết luận/);
		const arrived = renderDetails({ ...incident, onSiteAt: arrivalTime, onSiteMethod: "CAMERA", onSiteByName: "Bảo vệ A" });
		assert.match(arrived, /Đã ghi nhận đến nơi/);
		assert.match(arrived, /Bảo vệ A/);
		assert.match(arrived, /<dd>Camera<\/dd>/);
	});

	test(`${eventType} shows the manual reason, crosscheck and related evidence`, () => {
		const manual = {
			...incident, onSiteAt: arrivalTime, onSiteMethod: "MANUAL",
			onSiteByName: "Bảo vệ B", onSiteManualReason: "FACE_COVERED", falseAlarmReason: "ANIMAL",
			relatedEvents: [{ id: "r1", cameraId: "camera-id", occurredAt: "2026-12-12T08:01:00+07:00", snapshotKey: "cam/photo.jpg" }],
		};
		const render = (extra) => renderDetails({ ...manual, ...extra });
		const pending = render({});
		for (const label of ["Thủ công", "Che mặt", "Đang chờ", "Ảnh xác nhận đến nơi hiện chưa xem được",
			"Con vật", "camera-id", "Xem ảnh cảnh báo"]) {
			assert.match(pending, new RegExp(label));
		}
		assert.match(render({ onSiteCrosscheck: "PERSON_SEEN", onSiteManualImageKey: "cam/onsite.jpg" }), /Thấy người.*Xem ảnh xác nhận đến nơi/);
		assert.match(render({ onSiteCrosscheck: "NO_PERSON" }), /Không thấy người/);
		assert.match(render({ onSiteCrosscheck: "CAMERA_OFFLINE" }), /Camera offline/);
	});

	test(`${eventType} blocks both conclusion buttons until required arrival`, () => {
		const blocked = renderActions(claimed);
		assert.match(blocked, /<button[^>]+disabled=""[^>]*><span[^>]*>Bỏ qua<\/span>/);
		assert.match(blocked, /<button[^>]+disabled=""[^>]*><span[^>]*>Kết luận<\/span>/);
		for (const row of [{ ...claimed, onSiteAt: arrivalTime }, { ...claimed, requiresOnSite: false }]) {
			const unlocked = renderActions(row);
			assert.match(unlocked, /Kết luận/);
			assert.match(unlocked, /Bỏ qua/);
			assert.doesNotMatch(unlocked, /disabled=""/);
		}
	});

	test(`${eventType} can be claimed and only its current guard can release or confirm arrival`, () => {
		const unclaimed = renderActions({ ...claimed, status: "NEW" });
		assert.match(unclaimed, /Tiếp nhận/);
		assert.doesNotMatch(unclaimed, /Trả lại sự cố|Xác nhận đến nơi/);
		const held = renderActions(claimed);
		assert.match(held, /Trả lại sự cố/);
		assert.match(held, /Xác nhận đến nơi/);
		const arrived = renderActions({ ...claimed, onSiteAt: arrivalTime });
		assert.match(arrived, /Trả lại sự cố/);
		assert.doesNotMatch(arrived, /Xác nhận đến nơi/);
		assert.equal(renderActions(claimed, { id: "another", role: "GUARD" }), "");
		assert.equal(renderActions(claimed, { ...holdingGuard, role: "ADMIN" }), "");
		assert.equal(renderActions({ ...claimed, status: "RESOLVED_VERIFIED" }), "");
	});

	test(`${eventType} false-alarm dialog requires a reason and has a notes field`, () => {
		const html = renderToStaticMarkup(createElement(actions.IncidentResolutionDialog, {
			incident: { ...claimed, onSiteAt: arrivalTime },
			mode: "dismiss",
			user: holdingGuard,
		}));
		assert.match(html, /Lý do báo động giả/);
		assert.match(html, /<select[^>]+required=""/);
		const reasonValues = Array.from(html.matchAll(/<option value="([A-Z_]+)"/g), ([, value]) => value);
		assert.deepEqual(reasonValues, eventType === "ANIMAL_INTRUSION"
			? ["HANGING_OBJECT", "LIGHTING", "OTHER"]
			: ["ANIMAL", "HANGING_OBJECT", "LIGHTING", "OTHER"]);
		assert.match(html, /<textarea/);
		assert.match(html, /<button[^>]+type="submit"[^>]+disabled=""/);
	});

	test(`${eventType} manual arrival dialog requires a reason and a JPEG`, () => {
		const html = renderToStaticMarkup(createElement(actions.IncidentOnSiteDialog, { incident: claimed, user: holdingGuard }));
		assert.match(html, /<select[^>]+name="reason"[^>]+required=""/);
		for (const reason of ["BACKLIGHT", "FACE_COVERED", "TOO_FAR", "OTHER"]) {
			assert.match(html, new RegExp(`<option value="${reason}"`));
		}
		const upload = html.match(/<input[^>]+type="file"[^>]*>/)?.[0] ?? "";
		assert.match(upload, /name="image"/);
		assert.match(upload, /required=""/);
		assert.match(upload, /accept="image\/jpeg,\.jpg,\.jpeg"/);
		assert.doesNotMatch(html, /<button[^>]+type="submit"[^>]+disabled=""/);
	});
}

test("related events prefer the camera code and can render older responses", () => {
	const incident = {
		eventType: "ANIMAL_INTRUSION",
		relatedEvents: [
			{ id: "first", cameraCode: "CAM-012", cameraId: "first-camera-id", occurredAt: arrivalTime },
			{ id: "second", cameraId: "legacy-camera-id", occurredAt: arrivalTime },
			{ id: "third", occurredAt: arrivalTime },
		],
	};
	const html = renderToStaticMarkup(createElement(Details, { incident }));
	assert.match(html, /· CAM-012<\/span>/);
	assert.doesNotMatch(html, /first-camera-id/);
	assert.match(html, /· legacy-camera-id<\/span>/);
	assert.match(html, /· Camera không xác định<\/span>/);
});

test("non-G2 incidents do not show Release to the holding guard", () => {
	const incident = { eventType: "UNKNOWN_PERSON", status: "CLAIMED", claimedById: holdingGuard.id };
	assert.equal(renderToStaticMarkup(createElement(Details, { incident })), "");
	assert.equal(renderToStaticMarkup(createElement(actions.IncidentResolutionActions, { incident, user: holdingGuard })), "");
});

for (const status of [403, 409]) {
	test(`manual arrival submit refreshes the incident and closes on HTTP ${status}`, async (t) => {
		const incident = { id: "incident-id" };
		const image = new File(["sample"], "photo.jpg", { type: "image/jpeg" });
		const error = Object.assign(new Error("Trạng thái sự cố đã thay đổi."), { status });
		const confirm = t.mock.method(incidentApi, "confirmOnSite", async () => { throw error; });
		const onChange = t.mock.fn();
		const calls = [];
		const result = await actions.submitOnSiteConfirmation({
			incident,
			image,
			reason: "BACKLIGHT",
			onChange,
			onConflict: async (id, message) => {
				await Promise.resolve();
				calls.push(["refresh", id, message]);
			},
			onClose: () => calls.push(["close"]),
		});

		assert.equal(confirm.mock.callCount(), 1);
		assert.deepEqual(confirm.mock.calls[0].arguments, [incident.id, image, "BACKLIGHT"]);
		assert.deepEqual(calls, [["refresh", incident.id, error.message], ["close"]]);
		assert.equal(onChange.mock.callCount(), 0);
		assert.equal(result, null);
	});
}

test("manual arrival submit rejects non-JPEG MIME types with an image field error before calling the API", async (t) => {
	const confirm = t.mock.method(incidentApi, "confirmOnSite", async () => ({}));
	const onChange = t.mock.fn();
	const onConflict = t.mock.fn();
	const onClose = t.mock.fn();
	for (const type of ["image/png", ""]) {
		const result = await actions.submitOnSiteConfirmation({
			incident: { id: "incident-id" },
			image: new File(["sample"], "photo.jpg", { type }),
			reason: "BACKLIGHT",
			onChange,
			onConflict,
			onClose,
		});
		assert.equal(confirm.mock.callCount(), 0);
		assert.equal(result?.fields?.image, "Vui lòng chọn ảnh định dạng JPEG.");
	}
	assert.equal(onChange.mock.callCount(), 0);
	assert.equal(onConflict.mock.callCount(), 0);
	assert.equal(onClose.mock.callCount(), 0);
});

test("manual arrival submit keeps backend validation errors in the form", async (t) => {
	const fields = { image: "Ảnh không được vượt quá giới hạn." };
	const error = Object.assign(new Error("Ảnh không hợp lệ."), { status: 400, data: { data: fields } });
	t.mock.method(incidentApi, "confirmOnSite", async () => { throw error; });
	const onConflict = t.mock.fn();
	const onClose = t.mock.fn();
	const result = await actions.submitOnSiteConfirmation({
		incident: { id: "incident-id" },
		image: new File(["sample"], "photo.jpg", { type: "image/jpeg" }),
		reason: "BACKLIGHT",
		onConflict,
		onClose,
	});
	assert.deepEqual(result, { message: error.message, fields });
	assert.equal(onConflict.mock.callCount(), 0);
	assert.equal(onClose.mock.callCount(), 0);
});

test("manual confirmation posts the image and reason as multipart and reads the stored evidence key", async (t) => {
	const storageDescriptor = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
	Object.defineProperty(globalThis, "localStorage", { configurable: true, value: { getItem: () => null } });
	t.after(() => {
		if (storageDescriptor) Object.defineProperty(globalThis, "localStorage", storageDescriptor);
		else delete globalThis.localStorage;
	});
	const stored = {
		incidentId: "incident-id", onSiteAt: arrivalTime, onSiteMethod: "MANUAL", onSiteManualReason: "BACKLIGHT",
		onSiteManualImageKey: "onsite/incident-id/photo.jpg", onSiteCrosscheck: null, imageStored: true,
	};
	const transport = t.mock.method(globalThis, "fetch", async () => Response.json({ data: stored, httpCode: 200, message: "Đã ghi nhận" }));
	const image = new File([new Uint8Array([255, 216, 255, 255, 217])], "photo.jpg", { type: "image/jpeg" });
	const response = await incidentApi.confirmOnSite(stored.incidentId, image, stored.onSiteManualReason);
	assert.equal(transport.mock.callCount(), 1);
	const [url, options] = transport.mock.calls[0].arguments;
	assert.match(url, /\/api\/incidents\/incident-id\/on-site$/);
	assert.equal(options.method, "POST");
	assert.equal(new Headers(options.headers).has("Content-Type"), false);
	assert.equal(options.body.get("reason"), stored.onSiteManualReason);
	assert.equal(options.body.get("image"), image);
	assert.equal(response.onSiteManualImageKey, stored.onSiteManualImageKey);
	assert.equal(response.onSiteCrosscheck, null);
});
