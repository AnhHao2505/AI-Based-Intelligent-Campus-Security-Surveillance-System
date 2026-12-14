import assert from "node:assert/strict";
import { describe, it } from "node:test";
import {
	REASON_CHARACTERS_MESSAGE,
	hasValidReasonCharacters,
	isSwitchReasonValid,
	switchReasonError,
} from "../reasonRules.js";

const LIMITS = { min: 10, max: 500, loaded: true };
const UNLOADED = { min: 10, max: 500, loaded: false };

describe("reasonRules: quy tắc ký tự lý do đổi model", () => {
	it("chấp nhận chữ Unicode (có dấu), chữ số, dấu cách và các dấu cho phép", () => {
		for (const ok of [
			"Đổi sang model nhẹ hơn cho camera cổng chính",
			"Thử model v2 (imgsz 640), giảm tải 30%; xem #123 - OK?",
			"Ghi chú: a/b_c + d! 'ổn' \"tốt\".",
			"Hạ tầng 24/7",
			"e\u0302\u0323 decomposed", // tổ hợp dấu (NFD)
		]) {
			assert.equal(hasValidReasonCharacters(ok), true, ok);
		}
	});

	it("từ chối ký tự điều khiển, xuống dòng, tab, < > \\ và ký tự ngoài danh sách", () => {
		for (const bad of [
			"dòng một\ndòng hai",
			"dòng một\r\ndòng hai",
			"có tab\tở giữa",
			"kết thúc xuống dòng\n",
			"nul\u0000byte",
			"<script>alert(1)</script>",
			"a > b",
			"đường dẫn C:\\temp",
			"email@abc.com",
			"giá $5",
			"a & b",
			"emoji 😀 không cho",
			"ngoặc [x] {y}",
		]) {
			assert.equal(hasValidReasonCharacters(bad), false, JSON.stringify(bad));
		}
	});

	it("từ chối chuỗi rỗng, chỉ dấu cách hoặc chỉ dấu câu", () => {
		for (const bad of ["", "          ", ".........", "- - - - - -", "?! ?! ?!", " ( ) ( ) "]) {
			assert.equal(hasValidReasonCharacters(bad), false, JSON.stringify(bad));
		}
		assert.equal(hasValidReasonCharacters(null), false);
		assert.equal(hasValidReasonCharacters(undefined), false);
	});

	it("switchReasonError: trống -> chưa báo lỗi; sai ký tự -> câu quy tắc; sai độ dài -> nêu khoảng cấu hình", () => {
		assert.equal(switchReasonError("", LIMITS), null);
		assert.equal(switchReasonError("     ", LIMITS), null);
		assert.equal(switchReasonError("Lý do có <b> thẻ", LIMITS), REASON_CHARACTERS_MESSAGE);
		assert.equal(switchReasonError("ngắn", LIMITS), "Lý do thay đổi phải có từ 10 đến 500 ký tự (hiện có 4).");
		assert.match(switchReasonError("x".repeat(501), LIMITS), /từ 10 đến 500 ký tự \(hiện có 501\)/);
		assert.equal(switchReasonError("Lý do hợp lệ đủ dài", LIMITS), null);
	});

	it("chủ ngữ câu lỗi độ dài theo luồng: rollback dùng 'Lý do khôi phục' như backend", () => {
		assert.equal(switchReasonError("ngắn", LIMITS, "Lý do khôi phục"), "Lý do khôi phục phải có từ 10 đến 500 ký tự (hiện có 4).");
	});

	it("chưa đọc được giới hạn từ backend thì không báo lỗi độ dài (backend quyết định)", () => {
		assert.equal(switchReasonError("ngắn", UNLOADED), null);
		assert.equal(switchReasonError("ngắn <", UNLOADED), REASON_CHARACTERS_MESSAGE);
	});

	it("isSwitchReasonValid: khoá khi trống / sai ký tự / sai độ dài, mở khi hợp lệ", () => {
		assert.equal(isSwitchReasonValid("", LIMITS), false);
		assert.equal(isSwitchReasonValid("            ", LIMITS), false);
		assert.equal(isSwitchReasonValid("ngắn", LIMITS), false);
		assert.equal(isSwitchReasonValid("Lý do có ký tự < cấm", LIMITS), false);
		assert.equal(isSwitchReasonValid("dòng một\ndòng hai đủ dài", LIMITS), false);
		assert.equal(isSwitchReasonValid("..........", LIMITS), false);
		assert.equal(isSwitchReasonValid("Đổi sang model mới cho camera cổng", LIMITS), true);
		assert.equal(isSwitchReasonValid("  Lý do có khoảng trắng hai đầu  ", LIMITS), true);
	});
});
