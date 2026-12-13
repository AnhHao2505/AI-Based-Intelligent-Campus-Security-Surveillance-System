import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
	DETECTION_ALERTS,
	DETECTION_SETTINGS_EVENT,
	alertInactiveReason,
	alertPeriodsText,
	isNightNow,
	summarizeDetection,
} from "../detectionStatus.js";

// Giờ Việt Nam (UTC+7): 23:00 = 16:00Z, 14:00 = 07:00Z
const at = (utc) => new Date(`2026-12-13T${utc}:00Z`);
const NIGHT = at("16:00"); // 23:00
const DAY = at("07:00"); // 14:00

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
	disguisedAlertEnabled: true,
	nightStart: "22:00",
	nightEnd: "06:00",
};

describe("DETECTION_ALERTS", () => {
	it("đủ 7 loại cảnh báo, khoá không trùng, khung giờ hợp lệ", () => {
		assert.equal(DETECTION_ALERTS.length, 7);
		assert.equal(new Set(DETECTION_ALERTS.map((a) => a.key)).size, 7);
		for (const a of DETECTION_ALERTS) {
			assert.ok(a.periods.length >= 1 && a.periods.every((p) => p === "day" || p === "night"), a.key);
		}
	});

	it("giữ nhãn 'Chuyển động lạ'", () => {
		assert.equal(DETECTION_ALERTS.find((a) => a.key === "suspiciousMotionEnabled").label, "Chuyển động lạ");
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

describe("isNightNow", () => {
	it("khung đêm vắt qua nửa đêm (22:00–06:00)", () => {
		assert.equal(isNightNow("22:00", "06:00", at("16:00")), true); // 23:00
		assert.equal(isNightNow("22:00", "06:00", at("20:00")), true); // 03:00
		assert.equal(isNightNow("22:00", "06:00", at("22:59")), true); // 05:59
		assert.equal(isNightNow("22:00", "06:00", at("23:00")), false); // 06:00 (hết khung)
		assert.equal(isNightNow("22:00", "06:00", at("07:00")), false); // 14:00
		assert.equal(isNightNow("22:00", "06:00", at("15:00")), true); // 22:00 (đầu khung)
	});

	it("khung đêm trong cùng một ngày và giá trị không đọc được", () => {
		assert.equal(isNightNow("01:00", "05:00", at("20:00")), true); // 03:00
		assert.equal(isNightNow("01:00", "05:00", at("16:00")), false); // 23:00
		assert.equal(isNightNow(undefined, "06:00", NIGHT), null);
		assert.equal(isNightNow("22:00", "22:00", NIGHT), false);
	});
});

describe("summarizeDetection", () => {
	it("không có cài đặt thì không tóm tắt", () => {
		assert.equal(summarizeDetection(null), null);
	});

	it("đang chạy: ban đêm / ban ngày theo giờ hiện tại", () => {
		assert.deepEqual(summarizeDetection(base, NIGHT), {
			state: "running",
			headline: "Đang chạy AI · ban đêm",
			detail: "Ban ngày + Ban đêm · 6/7 cảnh báo",
			alertText: "6/7 cảnh báo",
		});
		assert.equal(summarizeDetection(base, DAY).headline, "Đang chạy AI · ban ngày");
	});

	it("đang nghỉ khi khung giờ hiện tại không được bật, và tự đổi khi giờ trôi qua", () => {
		const nightOnly = { ...base, dayEnabled: false };
		const day = summarizeDetection(nightOnly, DAY);
		assert.equal(day.state, "idle");
		assert.equal(day.headline, "Đang nghỉ · ban ngày không chạy AI");
		assert.equal(day.detail, "Chỉ ban đêm · 6/7 cảnh báo");
		assert.equal(summarizeDetection(nightOnly, NIGHT).state, "running");
	});

	it("tắt Chạy AI thì báo đã tắt dù đang trong khung giờ", () => {
		const off = summarizeDetection({ ...base, aiEnabled: false }, NIGHT);
		assert.equal(off.state, "off");
		assert.equal(off.headline, "Đã tắt Chạy AI");
	});

	it("đếm số cảnh báo theo đủ 7 loại, không còn cố định /4", () => {
		const none = Object.fromEntries(DETECTION_ALERTS.map((a) => [a.key, false]));
		assert.equal(summarizeDetection({ ...base, ...none }, DAY).alertText, "0/7 cảnh báo");
		const all = Object.fromEntries(DETECTION_ALERTS.map((a) => [a.key, true]));
		assert.equal(summarizeDetection({ ...base, ...all }, DAY).alertText, "7/7 cảnh báo");
	});

	it("không đọc được giờ cấu hình thì chỉ nêu lịch, không khẳng định đang chạy", () => {
		const s = summarizeDetection({ ...base, nightStart: undefined }, DAY);
		assert.equal(s.state, "unknown");
		assert.equal(s.headline, "Ban ngày + Ban đêm");
	});
});

describe("sự kiện cập nhật tức thì", () => {
	it("tên sự kiện cố định để service và hook dùng chung", () => {
		assert.equal(DETECTION_SETTINGS_EVENT, "icss:camera-detection-settings");
	});
});
