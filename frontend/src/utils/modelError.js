// AiModelService.errorText thêm mã vào cuối thông điệp do thiết bị biên gửi về.
const fallback = {
	title: "Thiết bị biên báo lỗi khi kiểm tra mô hình",
	hint: "Xem chi tiết kỹ thuật hoặc thử Kiểm tra lại",
};
const mismatch = {
	title: "Tệp trên thiết bị biên không khớp với tệp đã tải lên, có thể do lỗi khi truyền.",
	hint: "Bấm Kiểm tra lại. Nếu vẫn lỗi, hãy tải lại tệp.",
};
const squareHint = "Xuất lại mô hình với ảnh đầu vào hình vuông, ví dụ 640 × 640 pixel.";
const byCode = {
	ERR_MODEL_LOAD: {
		title: "Thiết bị biên không chạy thử được mô hình.",
		hint: "Tệp có thể bị hỏng, không tương thích hoặc không dùng để phát hiện đối tượng. Hãy xuất lại tệp .onnx từ mô hình detect rồi tải lên.",
	},
	ERR_MODEL_DOWNLOAD: {
		title: "Thiết bị biên không tải được tệp mô hình từ kho lưu trữ.",
		hint: "Kiểm tra kết nối mạng của thiết bị biên rồi bấm Kiểm tra lại.",
	},
	ERR_MODEL_TIMEOUT: {
		title: "Kiểm tra hoặc chuyển đổi mô hình quá thời gian cho phép.",
		hint: "Bấm Kiểm tra lại. Nếu vẫn lỗi, hãy dùng tệp .onnx hoặc mô hình nhỏ hơn.",
	},
	ERR_MODEL_CONVERT: {
		title: "Không chuyển được tệp .pt sang .onnx.",
		hint: "Tự xuất mô hình sang tệp .onnx rồi tải lên.",
	},
	ERR_MODEL_SHA_MISMATCH: mismatch,
	ERR_MODEL_UPLOAD: {
		title: "Thiết bị biên không lưu được tệp .onnx sau khi chuyển đổi.",
		hint: "Kiểm tra kết nối đến kho lưu trữ và dung lượng còn trống rồi bấm Kiểm tra lại.",
	},
	ERR_MODEL_BAD_REQUEST: {
		title: "Thông tin gửi đến thiết bị biên bị thiếu hoặc không hợp lệ.",
		hint: "Bấm Kiểm tra lại. Nếu vẫn lỗi, hãy gửi chi tiết kỹ thuật cho quản trị viên.",
	},
};

function explainIssue(reason) {
	const code = reason.match(/\((ERR_MODEL_[A-Z_]+)\)$/)?.[1];
	// Một mã có thể dùng cho nhiều lỗi. Ưu tiên lý do cụ thể khi có.
	const limit = reason.match(/vượt (?:quá dung lượng tối đa )?(\d+) MB/i);
	if (limit) return {
		title: `Tệp mô hình vượt giới hạn ${limit[1]} MB.`,
		hint: "Dùng mô hình nhỏ hơn hoặc tăng giới hạn ở Cấu hình hệ thống.",
	};
	if (/không có Docker để chuyển \.pt/i.test(reason)) return {
		title: "Thiết bị biên chưa cài Docker nên không chuyển được tệp .pt.",
		hint: "Tải tệp .onnx thay vì .pt.",
	};
	if (/non-square imgsz|^imgsz .*không vuông/i.test(reason)) return {
		title: "Mô hình dùng ảnh đầu vào không vuông.",
		hint: squareHint,
	};
	if (/chỉ kiểm được model ONNX/i.test(reason)) return {
		title: "Thiết bị biên chỉ kiểm tra được tệp .onnx.",
		hint: "Xuất mô hình sang định dạng .onnx rồi tải lên.",
	};
	if (/sha256 (?:của file \.onnx )?không hợp lệ/i.test(reason)) return {
		title: "Thông tin dùng để xác minh tệp mô hình không hợp lệ.",
		hint: "Tải lại tệp gốc hoặc xuất lại tệp .onnx rồi tải lên.",
	};
	if (code && byCode[code]) return byCode[code];

	const duplicate = reason.match(/^Bản \.onnx sau chuyển đổi trùng (?:model|mô hình) (.+) \([^)]+\)$/i);
	if (duplicate) return {
		title: `Bản .onnx sau chuyển đổi trùng mô hình ${duplicate[1]}.`,
		hint: "Dùng lại mô hình đã có.",
	};
	if (/^Model có task /i.test(reason)) return {
		title: "Mô hình này không phải loại phát hiện đối tượng (detect).",
		hint: "Chọn mô hình detect, ví dụ yolo26s.pt, rồi xuất sang .onnx và tải lên.",
	};
	if (/không có (?:lớp )?"?person"?$/i.test(reason)) return {
		title: 'Mô hình không có lớp "person" nên không nhận ra người để xét quyền ra vào.',
		hint: "Chọn mô hình có lớp person.",
	};
	if (/^Edge không báo task/i.test(reason)) return {
		title: "Thiết bị biên không xác định được loại mô hình.",
		hint: "Kiểm tra lại tệp gốc rồi xuất sang .onnx từ mô hình phát hiện đối tượng.",
	};
	if (/^Edge không báo danh sách lớp/i.test(reason)) return {
		title: "Thiết bị biên không đọc được danh sách đối tượng mà mô hình nhận diện.",
		hint: "Xuất lại tệp .onnx kèm tên các lớp đối tượng, trong đó có lớp person.",
	};
	if (/^Edge không báo kích thước ảnh|^imgsz edge báo không hợp lệ/i.test(reason)) return {
		title: "Kích thước ảnh đầu vào của mô hình bị thiếu hoặc không hợp lệ.",
		hint: squareHint,
	};
	if (/^sha256 của file edge .*khác file|^Kích thước file .*khác edge báo/i.test(reason)) return mismatch;
	if (/^Edge báo vị trí file \.onnx không hợp lệ/i.test(reason)) return {
		title: "Tệp .onnx sau chuyển đổi không nằm ở vị trí lưu trữ dự kiến.",
		hint: "Bấm Kiểm tra lại hoặc tự xuất tệp .onnx rồi tải lên.",
	};
	if (/^Không kiểm tra được file \.onnx trên kho/i.test(reason)) return {
		title: "Hệ thống không kiểm tra được tệp .onnx trong kho lưu trữ.",
		hint: "Kiểm tra kết nối đến kho lưu trữ rồi bấm Kiểm tra lại.",
	};
	if (/^Không thấy file \.onnx edge đã tải lên/i.test(reason)) return {
		title: "Không tìm thấy tệp .onnx sau chuyển đổi trong kho lưu trữ.",
		hint: "Bấm Kiểm tra lại hoặc tải trực tiếp tệp .onnx.",
	};
	if (/^Edge .*không phản hồi sau/i.test(reason)) return {
		title: "Thiết bị biên không phản hồi trong thời gian cho phép.",
		hint: "Khi thiết bị biên trực tuyến, hãy bấm Kiểm tra lại.",
	};
	if (/^Edge .*không chuyển được \.pt sang \.onnx/i.test(reason)) return byCode.ERR_MODEL_CONVERT;
	return fallback;
}

export function explainModelError(rawReason) {
	const text = (rawReason ?? "").trim();
	// Tên mô hình trùng và nội dung lỗi do edge trả về có thể chứa dấu chấm phẩy.
	// AiModelService trả riêng các lỗi này, chỉ nối danh sách lỗi khi kiểm tra thông số.
	const single = /^Bản \.onnx sau chuyển đổi trùng |^(?:Edge|Thiết bị biên) .+? (?:báo lỗi khi kiểm tra|không chuyển được) /i.test(text);
	const reasons = single ? [text] : text.split(/; (?!chỉ nhận ảnh đầu vào vuông|bấm kiểm tra lại khi thiết bị biên)/i);
	const issues = reasons.map(explainIssue);
	const lines = (key) => issues.map((issue, i) => issues.length > 1 ? `${i + 1}. ${issue[key]}` : issue[key]).join("\n");
	return { title: lines("title"), hint: lines("hint"), technical: rawReason };
}
