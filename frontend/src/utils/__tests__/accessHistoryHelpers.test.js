import test from "node:test";
import assert from "node:assert/strict";
import { isReasonRedundantWithType, minimizeReason, parseIncidentNotes, stripRoiEntryPrefix } from "../accessHistoryHelpers.js";

test("parseIncidentNotes strips redundant Tên / Vị trí and extracts Lý do from single-line AI note", () => {
	const raw = "Tên: Nguyễn Hoàng Minh (SE194249) Lý do: Cấp độ không đủ Vị trí: Phòng Họp";
	const parsed = parseIncidentNotes(raw);
	assert.equal(parsed.subject, "Nguyễn Hoàng Minh (SE194249)");
	assert.equal(parsed.reason, "Cấp độ không đủ");
	assert.equal(parsed.location, "Phòng Họp");
	assert.deepEqual(parsed.extraLines, []);
});

test("parseIncidentNotes handles multiline AI log plus manual guard note", () => {
	const raw = "[UNAUTHORIZED_PERSON] Tên: Trần Văn A (SE123456)\nLý do: Hết hạn đơn duyệt\nVị trí: Phòng Lab\nBảo vệ đã nhắc nhở rời khu vực.";
	const parsed = parseIncidentNotes(raw);
	assert.equal(parsed.subject, "Trần Văn A (SE123456)");
	assert.equal(parsed.reason, "Hết hạn đơn duyệt");
	assert.equal(parsed.location, "Phòng Lab");
	assert.deepEqual(parsed.extraLines, ["Bảo vệ đã nhắc nhở rời khu vực."]);
});

test("parseIncidentNotes preserves plain guard note without AI tags", () => {
	const raw = "Sinh viên quên thẻ, đã xác minh hợp lệ.";
	const parsed = parseIncidentNotes(raw);
	assert.equal(parsed.reason, null);
	assert.equal(parsed.location, null);
	assert.deepEqual(parsed.extraLines, ["Sinh viên quên thẻ, đã xác minh hợp lệ."]);
});

test("stripRoiEntryPrefix removes redundant VÀO ROI labels", () => {
	assert.equal(
		stripRoiEntryPrefix("[VÀO ROI: Vùng phát hiện xâm nhập 1] Cấp độ truy cập không đủ (Khu vực Cấp 2, người dùng Cấp 1)"),
		"Cấp độ truy cập không đủ (Khu vực Cấp 2, người dùng Cấp 1)",
	);
	assert.equal(stripRoiEntryPrefix("[VÀO ROI: Vùng giám sát] Có đơn xin quyền hợp lệ"), "Có đơn xin quyền hợp lệ");
	assert.equal(stripRoiEntryPrefix("[VÀO ROI: Toàn khung hình] Cấp độ truy cập không đủ"), "Cấp độ truy cập không đủ");
});

test("minimizeReason keeps the lost-track reason and unknown reasons instead of mapping them to Không có quyền", () => {
	assert.equal(minimizeReason("Mất dấu trước khi xác thực xong"), "Mất dấu trước khi xác thực");
	assert.equal(minimizeReason("[VÀO ROI: Vùng giám sát] Lý do khác của hệ thống."), "Lý do khác của hệ thống");
	assert.equal(minimizeReason("Không có quyền ra vào khu vực này."), "Không có quyền");
	assert.equal(minimizeReason(""), "Không có quyền");
	assert.equal(minimizeReason(null), "Không có quyền");
	assert.equal(minimizeReason("Cấp độ truy cập không đủ"), "Cấp độ không đủ");
});

test("isReasonRedundantWithType hides only the 'Không có quyền' reason of UNAUTHORIZED_PERSON", () => {
	assert.equal(isReasonRedundantWithType("UNAUTHORIZED_PERSON", "Không có quyền"), true);
	assert.equal(isReasonRedundantWithType("unauthorized_person", " Không có quyền. "), true);
	assert.equal(isReasonRedundantWithType("UNAUTHORIZED_PERSON", "Cấp độ không đủ"), false);
	assert.equal(isReasonRedundantWithType("UNAUTHORIZED_PERSON", "Không có quyền truy cập khu vực này"), false);
	assert.equal(isReasonRedundantWithType("UNKNOWN_PERSON", "Không có quyền"), false);
	assert.equal(isReasonRedundantWithType("UNAUTHORIZED_PERSON", null), false);
});
