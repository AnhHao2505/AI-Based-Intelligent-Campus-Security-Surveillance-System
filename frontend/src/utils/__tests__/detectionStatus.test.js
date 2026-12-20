import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
	DETECTION_ALERTS,
	alertInactiveReason,
	alertPeriodsText,
	summarizeDetection,
} from "../detectionStatus.js";

const base = {
	aiEnabled: true,
	dayEnabled: true,
	nightEnabled: true,
	unknownAlertEnabled: true,
	unauthorizedAlertEnabled: true,
	intrusionAlertEnabled: true,
	suspiciousMotionEnabled: true,
	tailgatingAlertEnabled: false,
	animalAlertEnabled: true,
};

describe("DETECTION_ALERTS", () => {
	it("đủ 6 loại cảnh báo, khoá không trùng, khung giờ hợp lệ", () => {
		assert.equal(DETECTION_ALERTS.length, 6);
		assert.equal(new Set(DETECTION_ALERTS.map((a) => a.key)).size, 6);
		for (const a of DETECTION_ALERTS) {
			assert.ok(a.periods.length >= 1 && a.periods.every((p) => p === "day" || p === "night"), a.key);
		}
	});

	it("giữ nhãn 'Vật thể chuyển động trong khung hình', 'Người không có quyền', 'Trà trộn sau người có quyền'", () => {
		assert.equal(DETECTION_ALERTS.find((a) => a.key === "suspiciousMotionEnabled").label, "Vật thể chuyển động trong khung hình");
		assert.equal(DETECTION_ALERTS.find((a) => a.key === "unauthorizedAlertEnabled").label, "Người không có quyền");
		assert.equal(DETECTION_ALERTS.find((a) => a.key === "tailgatingAlertEnabled").label, "Trà trộn sau người có quyền");
	});

	it("ghi rõ ngày / đêm", () => {
		assert.equal(alertPeriodsText(["day"]), "Ban ngày");
		assert.equal(alertPeriodsText(["night"]), "Ban đêm");
		assert.equal(alertPeriodsText(["day", "night"]), "Cả ngày lẫn đêm");
	});
});

describe("alertInactiveReason", () => {
	const unknown = DETECTION_ALERTS.find((a) => a.key === "unknownAlertEnabled");
	const intrusion = DETECTION_ALERTS.find((a) => a.key === "intrusionAlertEnabled");
	const motion = DETECTION_ALERTS.find((a) => a.key === "suspiciousMotionEnabled");

	it("có tác dụng khi khung giờ của nó được bật", () => {
		assert.equal(alertInactiveReason(unknown, base), null);
		assert.equal(alertInactiveReason(intrusion, base), null);
	});

	it("báo cần bật khung giờ tương ứng", () => {
		assert.equal(alertInactiveReason(unknown, { ...base, dayEnabled: false }), "Chỉ hiệu lực khi bật Ban ngày");
		assert.equal(alertInactiveReason(intrusion, { ...base, nightEnabled: false }), "Chỉ hiệu lực khi bật Ban đêm");
	});

	it("loại cả ngày lẫn đêm chỉ mất tác dụng khi tắt cả hai khung", () => {
		assert.equal(alertInactiveReason(motion, { ...base, dayEnabled: false }), null);
		assert.equal(
			alertInactiveReason(motion, { ...base, dayEnabled: false, nightEnabled: false }),
			"Chỉ hiệu lực khi bật Ban ngày hoặc Ban đêm",
		);
	});

	it("tắt Chạy AI thì mọi công tắc không có tác dụng", () => {
		assert.equal(alertInactiveReason(motion, { ...base, aiEnabled: false }), "Đang tắt Chạy AI");
	});
});

describe("summarizeDetection", () => {
	it("không có cài đặt thì không tóm tắt", () => {
		assert.equal(summarizeDetection(null), null);
	});

	it("Chạy AI bật: nêu lịch và số cảnh báo đang bật theo cài đặt đã lưu", () => {
		assert.deepEqual(summarizeDetection(base), {
			state: "on",
			headline: "",
			detail: "Ban ngày + Ban đêm · 5/6 cảnh báo",
			alertText: "5/6 cảnh báo",
		});
	});

	it("nêu đúng khung giờ được bật", () => {
		assert.equal(summarizeDetection({ ...base, dayEnabled: false }).detail, "Chỉ ban đêm · 5/6 cảnh báo");
		assert.equal(summarizeDetection({ ...base, nightEnabled: false }).detail, "Chỉ ban ngày · 5/6 cảnh báo");
		assert.equal(
			summarizeDetection({ ...base, dayEnabled: false, nightEnabled: false }).detail,
			"Chưa bật khung giờ · 5/6 cảnh báo",
		);
	});

	it("tắt Chạy AI thì báo đã tắt", () => {
		const off = summarizeDetection({ ...base, aiEnabled: false });
		assert.equal(off.state, "off");
		assert.equal(off.headline, "Đã tắt Chạy AI");
	});

	it("đếm số cảnh báo theo đủ 6 loại, không còn cố định /4", () => {
		const none = Object.fromEntries(DETECTION_ALERTS.map((a) => [a.key, false]));
		assert.equal(summarizeDetection({ ...base, ...none }).alertText, "0/6 cảnh báo");
		const all = Object.fromEntries(DETECTION_ALERTS.map((a) => [a.key, true]));
		assert.equal(summarizeDetection({ ...base, ...all }).alertText, "6/6 cảnh báo");
	});
});
