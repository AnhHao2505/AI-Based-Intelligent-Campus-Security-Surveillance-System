import { it } from "node:test";
import assert from "node:assert/strict";
import { explainModelError } from "../modelError.js";

const prefix = "Edge edge-01 báo lỗi khi kiểm tra model: ";
for (const [reason, title, hint] of [
	[prefix + "AssertionError: torch.Size([0, 1]) (ERR_MODEL_LOAD)", /không chạy thử/, /xuất lại tệp .onnx/],
	[prefix + "HTTP 500 (ERR_MODEL_DOWNLOAD)", /không tải được/, /mạng/],
	[prefix + "File model vượt 128 MB (ERR_MODEL_DOWNLOAD)", /128 MB/, /Cấu hình hệ thống/],
	["File .onnx sau chuyển đổi vượt quá dung lượng tối đa 500 MB", /500 MB/, /nhỏ hơn/],
	["Edge e không chuyển được .pt sang .onnx: Edge không có Docker để chuyển .pt (ERR_MODEL_CONVERT)", /chưa cài Docker/, /thay vì .pt/],
	["Edge e không chuyển được .pt sang .onnx: lỗi (ERR_MODEL_CONVERT)", /Không chuyển được/, /Tự xuất/],
	["Edge e không chuyển được .pt sang .onnx: lỗi (ERR_MODEL_TIMEOUT)", /quá thời gian/, /nhỏ hơn/],
	["Edge e không phản hồi sau 300 s (kiểm tra model); bấm kiểm tra lại khi thiết bị biên trực tuyến", /^Thiết bị biên không phản hồi/, /trực tuyến/],
	["lỗi (ERR_MODEL_UPLOAD)", /không lưu được/, /kho lưu trữ/],
	["Thiếu model_id (ERR_MODEL_BAD_REQUEST)", /bị thiếu/, /quản trị viên/],
	["Edge chỉ kiểm được model ONNX, nhận format 'pt' (ERR_MODEL_BAD_REQUEST)", /chỉ kiểm tra được/, /onnx/],
	["sha256 không khớp (ERR_MODEL_SHA_MISMATCH)", /không khớp/, /tải lại/],
	["sha256 của file edge đã kiểm tra khác file đã lưu", /không khớp/, /tải lại/],
	["Kích thước file .onnx trên kho lưu trữ (12 byte) khác edge báo (34 byte)", /không khớp/, /tải lại/],
	["Edge báo sha256 của file .onnx không hợp lệ", /xác minh/, /tệp gốc/],
	["Edge báo vị trí file .onnx không hợp lệ: a/b", /vị trí/, /tự xuất/],
	["Không kiểm tra được file .onnx trên kho lưu trữ: HTTP 500", /không kiểm tra được/, /kết nối/],
	["Không thấy file .onnx edge đã tải lên (a/b)", /Không tìm thấy/, /trực tiếp/],
	["Bản .onnx sau chuyển đổi trùng model Campus; (v2) ACTIVE (123)", /Campus; \(v2\) ACTIVE/, /Dùng lại/],
	["Edge không báo task của model", /loại mô hình/, /phát hiện đối tượng/],
	["Edge không báo danh sách lớp (class_names) của model", /danh sách/, /person/],
	["Edge không báo kích thước ảnh đầu vào (imgsz)", /Kích thước/, /640/],
	["imgsz edge báo không hợp lệ: 0 (cần số nguyên dương hoặc [w, h] với w = h)", /Kích thước/, /640/],
	["non-square imgsz is not supported (ERR_MODEL_LOAD)", /không vuông/, /640/],
]) {
	it(reason, () => {
		const result = explainModelError(reason);
		assert.match(result.title, title);
		assert.match(result.hint, hint);
		assert.equal(result.technical, reason);
	});
}

it("tách đủ các lỗi theo thứ tự và giữ dấu chấm phẩy bên trong lời giải thích", () => {
	const raw = 'Model có task "pose", chỉ nhận model phát hiện đối tượng (detect); Model không có lớp "person"; imgsz [320, 640] không vuông; chỉ nhận ảnh đầu vào vuông (w = h)';
	const { title, hint, technical } = explainModelError(raw);
	assert.equal(technical, raw);
	assert.equal(title.split("\n").length, 3);
	assert.match(title, /1\. .*detect.*\n2\. .*person.*\n3\. .*không vuông/);
	assert.match(hint, /yolo26s.*\n2\. .*person.*\n3\. .*640/);
});

it("giữ lỗi từ thiết bị có dấu chấm phẩy thành một thông báo", () => {
	const raw = prefix + "AssertionError: shape; torch.Size([0, 1]) (ERR_MODEL_LOAD)";
	assert.equal(explainModelError(raw).title, "Thiết bị biên không chạy thử được mô hình.");
});

it("không diễn giải mã nằm giữa chuỗi, giữ nguyên khoảng trắng và xuống dòng", () => {
	const raw = "  (ERR_MODEL_LOAD)\nchi tiết khác  ";
	assert.deepEqual(explainModelError(raw), {
		title: "Thiết bị biên báo lỗi khi kiểm tra mô hình",
		hint: "Xem chi tiết kỹ thuật hoặc thử Kiểm tra lại",
		technical: raw,
	});
});
