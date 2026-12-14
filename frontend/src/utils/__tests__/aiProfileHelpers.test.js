import assert from "node:assert/strict";
import { describe, it } from "node:test";
import {
	AI_PROFILE_ERROR,
	NO_CHANGE_MESSAGE,
	VERSION_CONFLICT_MESSAGE,
	aiProfileVersionPath,
	buildChangeRows,
	buildCreatePayload,
	buildRollbackPayload,
	canManageAiProfile,
	canRollback,
	describeActiveProfile,
	describeIncidentAiProfile,
	diffRowsView,
	groupParams,
	initialEditValues,
	isParamModified,
	timingBudget,
	mapAiProfileError,
	runtimeBanner,
	runtimeStatusView,
	shortSha,
	validateParamInputs,
	versionBadges,
} from "../aiProfileHelpers.js";

// Param specs như GET /api/ai-profile/active (AiProfileParamResponse): min / max / unit lấy từ API
const PARAMS = [
	{ key: "face_match_threshold", value: 0.55, dataType: "DECIMAL", minValue: 0.5, maxValue: 0.65, unit: null, groupCode: "A", displayOrder: 1, label: "Ngưỡng trùng khớp danh tính", tooltip: "t1", editable: true },
	{ key: "identity_grace_seconds", value: 1.5, dataType: "DECIMAL", minValue: 0.5, maxValue: 3, unit: "giây", groupCode: "A", displayOrder: 3, label: "Thời gian chờ xác định danh tính", tooltip: "t2", editable: true },
	{ key: "unknown_marker_seconds", value: 3, dataType: "INTEGER", minValue: 1, maxValue: 10, unit: "giây", groupCode: "A", displayOrder: 5, label: "Thời gian hiển thị nhãn người lạ", tooltip: null, editable: true },
	{ key: "detection_confidence", value: 0.4, dataType: "DECIMAL", minValue: 0.3, maxValue: 0.65, unit: null, groupCode: "B", displayOrder: 1, label: "Ngưỡng phát hiện người", tooltip: null, editable: true },
	{ key: "imgsz", value: 640, dataType: "INTEGER", minValue: null, maxValue: null, unit: "px", groupCode: "B", displayOrder: 2, label: "Kích thước ảnh đầu vào model", tooltip: null, editable: false },
	{ key: "animal_detection_confidence", value: 0.25, dataType: "DECIMAL", minValue: 0.25, maxValue: 0.65, unit: null, groupCode: "B", displayOrder: 5, label: "Ngưỡng phát hiện động vật", editable: true },
];

describe("AI Profile: form theo param specs", () => {
	it("gom theo nhóm A/B và sắp theo displayOrder", () => {
		const groups = groupParams(PARAMS);
		assert.deepEqual(groups.map((g) => g.code), ["A", "B"]);
		assert.deepEqual(groups[0].items.map((p) => p.key), ["face_match_threshold", "identity_grace_seconds", "unknown_marker_seconds"]);
		assert.deepEqual(groups[1].items.map((p) => p.key), ["detection_confidence", "imgsz", "animal_detection_confidence"]);
	});

	it("giá trị ban đầu của form là chuỗi theo version ACTIVE", () => {
		assert.deepEqual(initialEditValues(PARAMS).face_match_threshold, "0.55");
		assert.equal(initialEditValues(PARAMS).imgsz, "640");
	});

	it("imgsz (editable=false) không bao giờ tính là đã sửa, kể cả khi giá trị lệch", () => {
		assert.equal(isParamModified(PARAMS[4], "320"), false);
		const rows = buildChangeRows(PARAMS, { ...initialEditValues(PARAMS), imgsz: "320" });
		assert.deepEqual(rows, []);
	});

	it("kiểm nhanh theo min / max của API, không có khoảng viết cứng ở client", () => {
		const edited = { ...initialEditValues(PARAMS), face_match_threshold: "0.9", unknown_marker_seconds: "2.5", identity_grace_seconds: "abc" };
		const errors = validateParamInputs(PARAMS, edited);
		assert.equal(errors.face_match_threshold, "Giá trị phải từ 0.5 đến 0.65");
		assert.equal(errors.unknown_marker_seconds, "Giá trị phải là số nguyên");
		assert.equal(errors.identity_grace_seconds, "Vui lòng nhập số hợp lệ");
		assert.equal(errors.detection_confidence, undefined);
		// Khoảng đổi theo API thì kết quả đổi theo
		const widened = PARAMS.map((p) => (p.key === "face_match_threshold" ? { ...p, maxValue: 0.95 } : p));
		assert.equal(validateParamInputs(widened, edited).face_match_threshold, undefined);
	});

	it("bảng xác nhận chỉ có tham số đổi: Tham số | Hiện tại | Mới (kèm đơn vị)", () => {
		const edited = { ...initialEditValues(PARAMS), face_match_threshold: "0.6", identity_grace_seconds: "2" };
		assert.deepEqual(buildChangeRows(PARAMS, edited), [
			{ key: "face_match_threshold", label: "Ngưỡng trùng khớp danh tính", unit: null, current: "0.55", next: "0.6" },
			{ key: "identity_grace_seconds", label: "Thời gian chờ xác định danh tính", unit: "giây", current: "1.5 giây", next: "2 giây" },
		]);
	});

	it("body POST /versions: chỉ tham số đổi, số (không phải chuỗi), kèm baseVersionNo", () => {
		const edited = { ...initialEditValues(PARAMS), face_match_threshold: "0,6", unknown_marker_seconds: "4" };
		assert.deepEqual(
			buildCreatePayload({ baseVersionNo: 7, params: PARAMS, edited, reason: "Giảm báo nhầm" }),
			{ baseVersionNo: 7, params: { face_match_threshold: 0.6, unknown_marker_seconds: 4 }, reason: "Giảm báo nhầm" },
		);
	});

	it("body POST /versions và /rollback không bao giờ có trường password (kể cả khi người gọi truyền vào)", () => {
		const legacy = buildCreatePayload({ baseVersionNo: 7, params: PARAMS, edited: initialEditValues(PARAMS), reason: "Giảm báo nhầm", password: "pw" });
		assert.equal("password" in legacy, false);
		assert.deepEqual(buildRollbackPayload({ baseVersionNo: 7, reason: "Khôi phục", password: "pw" }), { baseVersionNo: 7, reason: "Khôi phục" });
		const body = buildCreatePayload({
			baseVersionNo: 7, params: PARAMS, edited: initialEditValues(PARAMS), reason: "Đổi model nhẹ hơn",
			modelId: "m-2", classPolicies: [{ class_name: "person", action: "EVALUATE_ACCESS" }],
		});
		assert.equal("password" in body, false);
		assert.equal(body.modelId, "m-2");
		assert.equal(body.reason, "Đổi model nhẹ hơn");
	});

	it("kiểm khoảng điểm tin cậy động vật và lưu thay đổi dưới dạng số", () => {
		const key = "animal_detection_confidence";
		const initial = initialEditValues(PARAMS);
		assert.equal(initial[key], "0.25");
		for (const value of ["0.24", "0.66"]) {
			assert.equal(validateParamInputs(PARAMS, { ...initial, [key]: value })[key], "Giá trị phải từ 0.25 đến 0.65");
		}
		const edited = { ...initial, [key]: "0,65" };
		assert.deepEqual(validateParamInputs(PARAMS, edited), {});
		const payload = buildCreatePayload({ baseVersionNo: 7, params: PARAMS, edited });
		assert.deepEqual(payload.params, { [key]: 0.65 });
		assert.equal(payload.modelId, undefined);
	});
});

describe("AI Profile: thẻ version đang chạy", () => {
	it("sha256 rút gọn 8 ký tự đầu", () => {
		assert.equal(shortSha("9b09cc8bf347f0fc8a5f7657480587f25db09b34bf33b0652110fb03a8ad4fef"), "9b09cc8b");
		assert.equal(shortSha(null), "—");
	});

	it("model, người kích hoạt, thời điểm", () => {
		const info = describeActiveProfile({
			versionNo: 7,
			model: { name: "yolo26n", format: "pt", sha256: "9b09cc8bf347f0fc" },
			createdByName: "Quản trị viên",
			createdByCode: "AD-001",
			activatedAt: "2026-12-10T01:00:00Z",
		});
		assert.equal(info.versionNo, 7);
		assert.equal(info.modelText, "yolo26n (pt, 9b09cc8b)");
		assert.equal(info.byText, "Quản trị viên (AD-001)");
		assert.equal(describeActiveProfile({ versionNo: 1, model: null }).modelText, "chưa rõ");
	});
});

describe("AI Profile: map mã lỗi backend ra thông điệp", () => {
	const keys = PARAMS.map((p) => p.key);
	const apiError = (status, code, message, data) => Object.assign(new Error(message), { status, code, data: { code, message, data } });

	it("409 AI_PROFILE_VERSION_CONFLICT → câu tải lại", () => {
		const m = mapAiProfileError(apiError(409, AI_PROFILE_ERROR.VERSION_CONFLICT, "AI Profile đã được đổi sang version 8 ..."), keys);
		assert.equal(m.kind, "conflict");
		assert.equal(m.message, VERSION_CONFLICT_MESSAGE);
		assert.equal(m.message, "Có người vừa lưu phiên bản mới. Tải lại để xem");
	});

	it("VALIDATION_ERROR → đỏ dưới từng ô theo param_key, reason về đúng ô", () => {
		const m = mapAiProfileError(
			apiError(400, "VALIDATION_ERROR", "Tham số AI Profile không hợp lệ", {
				face_match_threshold: "Giá trị phải từ 0.5 đến 0.65",
				reason: "Lý do thay đổi phải từ 10 đến 500 ký tự",
			}),
			keys,
		);
		assert.equal(m.kind, "validation");
		assert.deepEqual(m.paramErrors, { face_match_threshold: "Giá trị phải từ 0.5 đến 0.65" });
		assert.equal(m.reasonError, "Lý do thay đổi phải từ 10 đến 500 ký tự");
		assert.equal(m.message, "");
	});

	it("VALIDATION_ERROR với khoá lạ (vd 'params') → thông điệp chung, không mất lỗi", () => {
		const m = mapAiProfileError(apiError(400, "VALIDATION_ERROR", "x", { params: "Chưa có tham số nào" }), keys);
		assert.equal(m.message, "Chưa có tham số nào");
		assert.deepEqual(m.paramErrors, {});
	});

	it("không còn lỗi mật khẩu: mã cũ AI_PROFILE_PASSWORD_INVALID rơi vào lỗi chung, không có kind 'password' / passwordError", () => {
		assert.equal("PASSWORD_INVALID" in AI_PROFILE_ERROR, false);
		const m = mapAiProfileError(apiError(400, "AI_PROFILE_PASSWORD_INVALID", "Mật khẩu xác nhận không đúng"), keys);
		assert.equal(m.kind, "generic");
		assert.equal("passwordError" in m, false);
	});

	it("VALIDATION_ERROR data.reason (ký tự cấm) → lỗi dưới ô lý do, không thông điệp chung", () => {
		const text = "Lý do chỉ được dùng chữ cái, chữ số ...";
		const m = mapAiProfileError(apiError(400, "VALIDATION_ERROR", "x", { reason: text }), keys);
		assert.equal(m.reasonError, text);
		assert.equal(m.message, "");
	});

	it("AI_PROFILE_NO_CHANGE → 'Không có thay đổi'", () => {
		const m = mapAiProfileError(apiError(400, AI_PROFILE_ERROR.NO_CHANGE, "Tham số mới trùng version đang chạy"), keys);
		assert.equal(m.kind, "noChange");
		assert.equal(m.message, NO_CHANGE_MESSAGE);
		assert.equal(NO_CHANGE_MESSAGE, "Không có thay đổi");
	});

	it("mã khác (vd khoá do sai mật khẩu nhiều lần, backend thêm sau) → hiện nguyên thông điệp backend", () => {
		const m = mapAiProfileError(apiError(429, "AI_PROFILE_LOCKED", "Bạn đã nhập sai quá nhiều lần, thử lại sau 15 phút"), keys);
		assert.equal(m.kind, "generic");
		assert.equal(m.message, "Bạn đã nhập sai quá nhiều lần, thử lại sau 15 phút");
		assert.equal(mapAiProfileError(new Error("Không thể kết nối đến máy chủ."), keys).message, "Không thể kết nối đến máy chủ.");
	});
});

describe("AI Profile: trạng thái áp dụng trên camera", () => {
	const ctx = { activeVersionNo: 7, applyTimeoutSeconds: 180 };

	it("đủ 5 trạng thái: nhãn và tông màu", () => {
		assert.deepEqual(runtimeStatusView({ status: "APPLIED", runningProfileVersion: 7 }, ctx), { tone: "success", label: "v7", detail: null });
		assert.deepEqual(runtimeStatusView({ status: "PENDING" }, ctx), { tone: "warning", label: "Đang chờ v7 (tối đa 180 s)", detail: null });
		assert.deepEqual(runtimeStatusView({ status: "WAITING_CAMERA" }, ctx), { tone: "neutral", label: "Chờ camera trực tuyến", detail: null });
		assert.deepEqual(runtimeStatusView({ status: "UNKNOWN_VERSION" }, ctx), { tone: "neutral", label: "Thiết bị biên chưa báo phiên bản", detail: null });
		assert.deepEqual(runtimeStatusView({ status: "FAILED", reason: "model không nạp được" }, ctx), { tone: "danger", label: "Lỗi áp dụng", detail: "mô hình không nạp được" });
	});

	it("banner chỉ hiện khi có FAILED: 'x/y camera chưa áp dụng v{N}'", () => {
		const runtime = {
			activeVersionNo: 7,
			cameras: [{ status: "APPLIED" }, { status: "FAILED" }, { status: "PENDING" }, { status: "FAILED" }, { status: "WAITING_CAMERA" }],
		};
		assert.equal(runtimeBanner(runtime).text, "2/5 camera chưa áp dụng v7");
		assert.equal(runtimeBanner({ activeVersionNo: 7, cameras: [{ status: "APPLIED" }, { status: "PENDING" }] }), null);
		assert.equal(runtimeBanner(null), null);
	});
});

describe("AI Profile: lịch sử, quyền, chi tiết sự cố", () => {
	it("badge ACTIVE và 'Khôi phục từ phiên bản X'", () => {
		assert.deepEqual(versionBadges({ status: "ACTIVE", rollbackOfVersionNo: null }), [{ variant: "success", text: "Phiên bản đã kích hoạt" }]);
		assert.deepEqual(versionBadges({ status: "SUPERSEDED", rollbackOfVersionNo: 3 }), [{ variant: "warning", text: "Khôi phục từ phiên bản 3" }]);
		assert.deepEqual(versionBadges({ status: "SUPERSEDED", rollbackOfVersionNo: null }), []);
	});

	it("chỉ ADMIN thấy rollback, không hiện ở version ACTIVE; FM không thao tác được", () => {
		assert.equal(canRollback({ status: "SUPERSEDED" }, "ADMIN"), true);
		assert.equal(canRollback({ status: "ACTIVE" }, "ADMIN"), false);
		assert.equal(canRollback({ status: "SUPERSEDED" }, "FACILITY_MANAGER"), false);
		assert.equal(canManageAiProfile("ADMIN"), true);
		assert.equal(canManageAiProfile("FACILITY_MANAGER"), false);
		assert.equal(canManageAiProfile(undefined), false);
	});

	it("diff với version trước: giá trị null hiện '—'", () => {
		assert.deepEqual(diffRowsView([{ key: "k", label: "Nhãn", oldValue: null, newValue: 3 }]), [{ key: "k", label: "Nhãn", oldText: "—", newText: "3" }]);
	});

	it("chi tiết sự cố: null → 'Không rõ'; có version → 'v{N}' và đường dẫn mở lịch sử", () => {
		assert.deepEqual(describeIncidentAiProfile(null), { text: "Không rõ", versionNo: null });
		assert.deepEqual(describeIncidentAiProfile(undefined), { text: "Không rõ", versionNo: null });
		assert.deepEqual(describeIncidentAiProfile(7), { text: "v7", versionNo: 7 });
		assert.equal(aiProfileVersionPath(7), "/admin/system-configurations?tab=ai-models&aiProfileVersion=7");
	});
});

describe("Tổng thời gian chờ", () => {
	const params = [
		{ key: "identity_grace_seconds", value: 1 },
		{ key: "identity_hold_seconds", value: 1.2 },
		{ key: "access_check_timeout_seconds", value: 1.5 },
		{ key: "alert_target_seconds", value: 5 },
	];
	const edited = { ...initialEditValues(params), identity_grace_seconds: "2,6" };
	const keys = params.map((p) => p.key);
	it("chỉ gửi thời gian đã thay đổi, giữ giới hạn của version ACTIVE", () => {
		assert.deepEqual(buildCreatePayload({ params, edited }).params, { identity_grace_seconds: 2.6 });
	});

	it("so sánh đúng số thập phân và dùng giá trị mặc định cho phiên bản cũ", () => {
		const legacy = [
			{ key: "identity_grace_seconds", value: 1.4 },
			{ key: "identity_hold_seconds", value: 1.1 },
		];
		assert.deepEqual(timingBudget(legacy, { identity_grace_seconds: "1.5", identity_hold_seconds: "1" }),
			{ sum: "4", limit: "4", blocksSave: false });
		assert.equal(timingBudget(legacy, { identity_grace_seconds: "1.4000000000001" }).blocksSave, true);
		assert.equal(timingBudget(params, { alert_target_seconds: "3.6" }).blocksSave, true);
	});
	it("lỗi chung trên ba ô hiển thị giới hạn ACTIVE và tổng mới, không lộ tên khoá", () => {
		const data = Object.fromEntries(keys.slice(0, 3).map((key) => [key, "vượt giới hạn alert_target_seconds"]));
		const err = { code: AI_PROFILE_ERROR.VALIDATION_ERROR, data: { data } };
		const result = mapAiProfileError(err, keys, { params, edited });
		assert.equal(result.kind, "timingBudget");
		assert.equal(result.message, "Tổng của Thời gian chờ xác định danh tính, Thời gian giữ thêm và Thời gian chờ kiểm tra quyền không được vượt quá 5 giây (hiện là 5,3 giây).");
		assert.deepEqual(result.paramErrors, {});
		delete data.identity_hold_seconds;
		assert.equal(mapAiProfileError(err, keys, { params, edited }).kind, "validation");
	});
});
