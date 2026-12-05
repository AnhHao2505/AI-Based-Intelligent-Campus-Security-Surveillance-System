import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { ROLES } from "../../constants/roles.js";
import {
	buildStaffUserCode,
	getStaffCodePrefix,
	sanitizeStaffCodeSuffix,
	validateStaffCodeSuffix,
} from "../staffCodeHelpers.js";

describe("staffCodeHelpers", () => {
	it("trả về tiền tố FM cho FACILITY_MANAGER và SO cho GUARD", () => {
		assert.equal(getStaffCodePrefix(ROLES.FACILITY_MANAGER), "FM");
		assert.equal(getStaffCodePrefix(ROLES.GUARD), "SO");
	});

	it("lọc chỉ giữ tối đa 3 chữ số ở phần đuôi", () => {
		assert.equal(sanitizeStaffCodeSuffix("a1b2c34"), "123");
		assert.equal(sanitizeStaffCodeSuffix("007"), "007");
		assert.equal(sanitizeStaffCodeSuffix(""), "");
	});

	it("validate bắt buộc đủ 3 chữ số", () => {
		assert.equal(validateStaffCodeSuffix(""), "Mã cán bộ là bắt buộc");
		assert.equal(
			validateStaffCodeSuffix("12"),
			"Vui lòng nhập đủ 3 chữ số phía sau (ví dụ: 001)",
		);
		assert.equal(validateStaffCodeSuffix("001"), null);
		assert.equal(validateStaffCodeSuffix("120"), null);
	});

	it("ghép mã cán bộ viết liền không dấu gạch nối", () => {
		assert.equal(buildStaffUserCode(ROLES.FACILITY_MANAGER, "002"), "FM002");
		assert.equal(buildStaffUserCode(ROLES.GUARD, "001"), "SO001");
	});
});
