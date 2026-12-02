import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { passwordPolicyError, passwordPolicyHint } from "../passwordPolicy.js";

const POLICY = { minLength: 8, requireLetterAndDigit: true };

describe("passwordPolicyError (đổi mật khẩu theo chính sách từ /api/auth/password-policy)", () => {
	it("chưa có chính sách thì không kiểm trước (backend kiểm)", () => {
		assert.equal(passwordPolicyError("a", null), null);
	});

	it("ngắn hơn minLength hoặc thiếu chữ / số thì báo lỗi nội suy minLength", () => {
		const expected = "Mật khẩu mới phải có ít nhất 8 ký tự, gồm cả chữ cái và chữ số.";
		assert.equal(passwordPolicyError("abc1", POLICY), expected);
		assert.equal(passwordPolicyError("abcdefgh", POLICY), expected);
		assert.equal(passwordPolicyError("12345678", POLICY), expected);
	});

	it("đủ độ dài, có chữ và số thì hợp lệ; đếm theo code point", () => {
		assert.equal(passwordPolicyError("abcdefg1", POLICY), null);
		assert.equal(passwordPolicyError("mậtkhẩu1", POLICY), null);
	});

	it("độ dài theo giá trị cấu hình, không viết cứng", () => {
		const policy = { minLength: 12, requireLetterAndDigit: true };
		assert.equal(
			passwordPolicyError("abcdefg1", policy),
			"Mật khẩu mới phải có ít nhất 12 ký tự, gồm cả chữ cái và chữ số.",
		);
	});
});

describe("passwordPolicyHint", () => {
	it("nêu số theo chính sách, chưa có chính sách thì không nêu số", () => {
		assert.equal(passwordPolicyHint(POLICY), "Tối thiểu 8 ký tự, có chữ và số");
		assert.equal(passwordPolicyHint(null), "Nhập mật khẩu mới");
	});
});
