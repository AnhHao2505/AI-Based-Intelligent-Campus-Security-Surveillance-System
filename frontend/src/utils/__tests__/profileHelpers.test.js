import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { formatProfileCreatedDate } from "../profileHelpers.js";

describe("formatProfileCreatedDate (Ngày thêm vào ở trang Hồ sơ cá nhân, CR-05)", () => {
	it("dạng dd/mm/yyyy", () => {
		assert.equal(formatProfileCreatedDate("2026-10-05T08:03:00+07:00"), "05/10/2026");
	});

	it("00:30 ngày 04/12 giờ Việt Nam (17:30 UTC ngày 03/12) -> 04/12/2026, dù chuỗi ghi theo UTC hay +07:00", () => {
		assert.equal(formatProfileCreatedDate("2026-12-03T17:30:00Z"), "04/12/2026");
		assert.equal(formatProfileCreatedDate("2026-12-03T17:30:00+00:00"), "04/12/2026");
		assert.equal(formatProfileCreatedDate("2026-12-04T00:30:00+07:00"), "04/12/2026");
		assert.equal(formatProfileCreatedDate(new Date(Date.UTC(2026, 11, 3, 17, 30))), "04/12/2026");
	});

	it("23:59 giờ Việt Nam vẫn ở ngày đó; 00:00 giờ Việt Nam sang ngày kế (không lệch theo UTC)", () => {
		assert.equal(formatProfileCreatedDate("2026-12-03T23:59:59+07:00"), "03/12/2026");
		assert.equal(formatProfileCreatedDate("2026-12-04T00:00:00+07:00"), "04/12/2026");
		assert.equal(formatProfileCreatedDate("2026-12-31T20:00:00Z"), "01/01/2027");
	});

	it("chấp nhận số ms; phần giây nhỏ và offset khác vẫn đổi đúng về giờ Việt Nam", () => {
		assert.equal(formatProfileCreatedDate(Date.UTC(2026, 11, 3, 17, 30)), "04/12/2026");
		assert.equal(formatProfileCreatedDate("2026-12-03T10:30:00.123456-07:00"), "04/12/2026");
	});

	it("rỗng hoặc không hợp lệ -> \"—\", không ném lỗi", () => {
		for (const v of [null, undefined, "", "abc", NaN, new Date("x")]) {
			assert.equal(formatProfileCreatedDate(v), "—");
		}
	});
});
