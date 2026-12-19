import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, it } from "node:test";
import {
	AI_MODEL_ERROR,
	AI_MODEL_STATUS,
	ANIMAL_CLASS_NAMES,
	DEFAULT_NEW_CLASS_ACTION,
	MODEL_MESSAGES,
	ONNX_RECOMMENDATION,
	buildClassPolicyDraft,
	buildModelChangeRows,
	effectiveAnimalPolicy,
	canDeleteModel,
	canRevalidateModel,
	canSeeModelBlock,
	classActionOptions,
	classPolicyErrorsOf,
	formatInferMs,
	imgszChange,
	isModelSelectable,
	lastCheckView,
	mapAiModelError,
	maxUploadMbFromConfigs,
	modelLabel,
	modelStatusView,
	selectableModelOptions,
	setClassAction,
	shouldPollModels,
	toClassPoliciesPayload,
	validateUploadInput,
	visibleAiProfileFilters,
} from "../aiModelHelpers.js";
import { buildInlineClassDraft, buildUnifiedChangeRows, classPoliciesForSave, hasPolicyChanges } from "../aiModelUiHelpers.js";
import { AI_PROFILE_ERROR, buildCreatePayload, mapAiProfileError } from "../aiProfileHelpers.js";

// Lỗi giống apiClient: Error có .status, .code, .data = body lỗi (map theo ô ở .data.data)
function apiError(status, code, message, data) {
	const err = new Error(message);
	err.status = status;
	err.code = code;
	err.data = { httpCode: status, errorCode: code, code, message, ...(data ? { data } : {}) };
	return err;
}

const ALL_STATUSES = ["BUILT_IN", "UPLOADED", "CONVERTING", "CONVERTED", "VALIDATING", "VALIDATED", "REJECTED", "RETIRED"];

describe("Model AI: trạng thái", () => {
	it("đủ 8 trạng thái của AiModelStatus, mỗi trạng thái có badge và nhãn riêng", () => {
		assert.deepEqual(Object.values(AI_MODEL_STATUS), ALL_STATUSES);
		const labels = new Set();
		ALL_STATUSES.forEach((s) => {
			const v = modelStatusView(s);
			assert.ok(["brand", "neutral", "warning", "success", "danger"].includes(v.variant), s);
			labels.add(v.label);
		});
		assert.equal(labels.size, ALL_STATUSES.length);
		assert.equal(modelStatusView("VALIDATED").variant, "success");
		assert.equal(modelStatusView("REJECTED").variant, "danger");
		assert.equal(modelStatusView("CONVERTING").variant, "warning");
		assert.equal(modelStatusView("LẠ").label, "LẠ");
	});

	it("tự làm mới khi còn CONVERTING / VALIDATING / rpcPending, dừng khi không còn", () => {
		assert.equal(shouldPollModels([{ status: "VALIDATED" }, { status: "CONVERTING" }]), true);
		assert.equal(shouldPollModels([{ status: "VALIDATING" }]), true);
		assert.equal(shouldPollModels([{ status: "VALIDATED", rpcPending: true }]), true);
		assert.equal(shouldPollModels([{ status: "VALIDATED" }, { status: "REJECTED" }, { status: "BUILT_IN" }]), false);
		assert.equal(shouldPollModels([]), false);
	});

	it("BUILT_IN không xoá / không kiểm tra lại; RETIRED cũng không; đang chờ edge không kiểm tra lại; .pt CONVERTED không kiểm tra lại", () => {
		assert.equal(canDeleteModel({ status: "BUILT_IN" }), false);
		assert.equal(canDeleteModel({ status: "RETIRED" }), false);
		assert.equal(canDeleteModel({ status: "VALIDATED" }), true);
		assert.equal(canDeleteModel({ status: "REJECTED" }), true);
		assert.equal(canRevalidateModel({ status: "BUILT_IN" }), false);
		assert.equal(canRevalidateModel({ status: "VALIDATING" }), false);
		assert.equal(canRevalidateModel({ status: "VALIDATED", rpcPending: true }), false);
		assert.equal(canRevalidateModel({ status: "CONVERTED" }), false);
		assert.equal(canRevalidateModel({ status: "UPLOADED" }), true);
		assert.equal(canRevalidateModel({ status: "REJECTED" }), true);
		assert.equal(canRevalidateModel({ status: "VALIDATED" }), true);
	});

	it("kết quả kiểm tra gần nhất: FAILED = cảnh báo vàng, PASSED = đạt, chưa kiểm = null", () => {
		const failed = lastCheckView({ lastCheckStatus: "FAILED", lastCheckMessage: "Edge edge-01 không phản hồi sau 300 s", lastCheckEdgeId: "edge-01", lastCheckAt: "2026-12-11T01:00:00Z" });
		assert.equal(failed.tone, "warning");
		assert.equal(failed.message, "Thiết bị biên edge-01 không phản hồi sau 300 s");
		assert.equal(failed.edgeId, "edge-01");
		assert.equal(lastCheckView({ lastCheckStatus: "PASSED" }).tone, "success");
		assert.equal(lastCheckView({ lastCheckStatus: null }), null);
	});

	it("định dạng: infer_ms, tên + 8 ký tự sha256", () => {
		assert.equal(formatInferMs(12.345), "12.3 ms");
		assert.equal(formatInferMs(null), "—");
		assert.equal(modelLabel("yolo26n", "9b09cc8bf347f0fc"), "yolo26n");
		assert.equal(modelLabel("yolo26n", "9b09cc8bf347f0fc", true), "yolo26n (mã 9b09cc8b)");
		assert.equal(modelLabel(null, null), "—");
		assert.equal(modelLabel("yolo26n", null), "yolo26n");
	});
});

describe("Model AI: tải lên", () => {
	it("hướng dẫn .onnx đúng câu chữ", () => {
		assert.equal(
			ONNX_RECOMMENDATION,
			"Hệ thống chỉ nhận mô hình ONNX. Hãy xuất mô hình sang .onnx trước khi tải lên.",
		);
	});

	it("giới hạn dung lượng đọc từ cấu hình AI_MODEL_MAX_UPLOAD_MB, không có thì null", () => {
		assert.equal(maxUploadMbFromConfigs([{ configKey: "X", configValue: "1" }, { configKey: "AI_MODEL_MAX_UPLOAD_MB", configValue: "150" }]), 150);
		assert.equal(maxUploadMbFromConfigs([{ configKey: "X", configValue: "1" }]), null);
		assert.equal(maxUploadMbFromConfigs([{ configKey: "AI_MODEL_MAX_UPLOAD_MB", configValue: "abc" }]), null);
	});

	it("kiểm phía client: thiếu file, sai đuôi, vượt giới hạn theo cấu hình", () => {
		assert.ok(validateUploadInput({ file: null, maxMb: 200 }).file);
		for (const name of ["a.pt", "A.PT"]) {
			assert.equal(validateUploadInput({ file: { name, size: 1 }, maxMb: 200 }).file, "Chỉ nhận tệp mô hình .onnx");
		}
		assert.match(validateUploadInput({ file: { name: "a.zip", size: 1 }, maxMb: 200 }).file, /\.onnx/);
		assert.match(validateUploadInput({ file: { name: "a.onnx", size: 11 * 1024 * 1024 }, maxMb: 10 }).file, /tối đa 10 MB/);
		assert.deepEqual(validateUploadInput({ file: { name: "A.ONNX", size: 9 * 1024 * 1024 }, maxMb: 10 }), {});
		// Chưa biết giới hạn (backend chưa có khoá): không chặn theo dung lượng, backend vẫn kiểm
		assert.deepEqual(validateUploadInput({ file: { name: "a.onnx", size: 900 * 1024 * 1024 }, maxMb: null }), {});
	});
});

describe("Model AI: map mã lỗi", () => {
	it("AI_MODEL_DUPLICATE → 'Mô hình đã tồn tại' + liên kết model cũ", () => {
		const m = mapAiModelError(apiError(409, AI_MODEL_ERROR.DUPLICATE, "File model này đã được tải lên: a (VALIDATED)", { existingModelId: "id-1", existingModelName: "a" }));
		assert.equal(m.kind, "duplicate");
		assert.equal(m.message, "Mô hình đã tồn tại");
		assert.equal(m.linkModelId, "id-1");
		assert.equal(m.linkModelName, "a");
	});

	it("AI_MODEL_IN_USE → 'Mô hình đang được ... version ... dùng, không xoá được'", () => {
		const m = mapAiModelError(apiError(409, AI_MODEL_ERROR.IN_USE, "x"), { model: { versionCount: 2, usedByActiveVersion: true } });
		assert.equal(m.kind, "inUse");
		assert.equal(m.message, "Mô hình đang được 2 phiên bản cấu hình AI (gồm phiên bản đang chạy) dùng, không xoá được");
		assert.equal(mapAiModelError(apiError(409, AI_MODEL_ERROR.IN_USE, "x")).message, "Mô hình đang được phiên bản cấu hình AI dùng, không xoá được");
	});

	it("AI_MODEL_NO_EDGE_ONLINE → 'Không có thiết bị biên trực tuyến để kiểm tra'", () => {
		const m = mapAiModelError(apiError(503, AI_MODEL_ERROR.NO_EDGE_ONLINE, "Chưa có thiết bị biên..."));
		assert.equal(m.kind, "noEdge");
		assert.equal(m.message, "Không có thiết bị biên trực tuyến để kiểm tra");
	});

	it("AI_MODEL_BUSY, AI_MODEL_ALREADY_CONVERTED (liên kết bản .onnx), AI_MODEL_BUILT_IN, AI_MODEL_RETIRED", () => {
		assert.equal(mapAiModelError(apiError(409, AI_MODEL_ERROR.BUSY, "x")).message, MODEL_MESSAGES.BUSY);
		const conv = mapAiModelError(apiError(409, AI_MODEL_ERROR.ALREADY_CONVERTED, "x", { convertedModelId: "onnx-1" }));
		assert.equal(conv.kind, "alreadyConverted");
		assert.equal(conv.linkModelId, "onnx-1");
		assert.equal(mapAiModelError(apiError(400, AI_MODEL_ERROR.BUILT_IN, "x")).kind, "builtIn");
		assert.equal(mapAiModelError(apiError(400, AI_MODEL_ERROR.RETIRED, "x")).message, MODEL_MESSAGES.RETIRED);
	});

	it("VALIDATION_ERROR khi tải lên → lỗi đúng ô file / name / note", () => {
		const m = mapAiModelError(apiError(400, "VALIDATION_ERROR", "File model vượt quá dung lượng tối đa 200 MB", { file: "File model vượt quá dung lượng tối đa 200 MB" }));
		assert.equal(m.kind, "validation");
		assert.equal(m.fieldErrors.file, "Tệp mô hình vượt quá dung lượng tối đa 200 MB");
		assert.equal(m.message, "");
		const n = mapAiModelError(apiError(400, "VALIDATION_ERROR", "x", { name: "Tên model tối đa 100 ký tự", note: "Ghi chú tối đa 500 ký tự" }));
		assert.deepEqual(n.fieldErrors, { name: "Tên mô hình tối đa 100 ký tự", note: "Ghi chú tối đa 500 ký tự" });
	});

	it("mã lạ (AI_MODEL_STORAGE_ERROR...) → hiện câu backend nguyên văn", () => {
		const m = mapAiModelError(apiError(503, AI_MODEL_ERROR.STORAGE_ERROR, "Kho lưu trữ model tạm thời không truy cập được, vui lòng thử lại"));
		assert.equal(m.kind, "generic");
		assert.equal(m.message, "Kho lưu trữ mô hình tạm thời không truy cập được, vui lòng thử lại");
	});
});

describe("Đổi model khi lưu version: ô chọn model", () => {
	const MODELS = [
		{ id: "m-up", name: "up", format: "onnx", status: "UPLOADED", sha256: "11111111aa" },
		{ id: "m-ok", name: "yolo-campus", format: "onnx", status: "VALIDATED", sha256: "22222222bb" },
		{ id: "m-rej", name: "bad", format: "onnx", status: "REJECTED", sha256: "33333333cc" },
		{ id: "m-pt", name: "yolo-campus-pt", format: "pt", status: "CONVERTED", sha256: "44444444dd" },
		{ id: "m-built", name: "yolo26n", format: "pt", status: "BUILT_IN", sha256: "9b09cc8bff" },
	];

	it("chỉ VALIDATED hoặc BUILT_IN; model đang chạy lên đầu", () => {
		assert.equal(isModelSelectable({ status: "VALIDATED" }), true);
		assert.equal(isModelSelectable({ status: "BUILT_IN" }), true);
		["UPLOADED", "CONVERTING", "CONVERTED", "VALIDATING", "REJECTED", "RETIRED"].forEach((s) => assert.equal(isModelSelectable({ status: s }), false));
		const options = selectableModelOptions(MODELS, { id: "m-built", name: "yolo26n" });
		assert.deepEqual(options.map((o) => o.value), ["m-built", "m-ok"]);
		const duplicate = selectableModelOptions([...MODELS, { ...MODELS[1], id: "other", sha256: "123456789" }]);
		assert.deepEqual(duplicate.map((o) => o.label), ["yolo-campus (mã 22222222)", "yolo26n", "yolo-campus (mã 12345678)"]);
		assert.match(options[0].label, /yolo26n \(đang chạy\)/);
	});
});

describe("Đổi model khi lưu version: ghép lớp (nhóm C)", () => {
	const OLD = [
		{ class_name: "person", action: "EVALUATE_ACCESS" },
		{ class_name: "knife", action: "ALERT" },
		{ class_name: "dog", action: "LOG_ONLY" },
	];

	it("chỉ có dòng Người và Động vật; giữ hành động động vật thống nhất và chỉ liệt kê lớp xử lý bị mất", () => {
		const draft = buildClassPolicyDraft(OLD, ["knife", "person", "cat", "horse"], ["person", "dog", "car"]);
		assert.equal(draft.blocked, false);
		assert.deepEqual(
			draft.rows.map((r) => [r.label, r.action, r.previousAction, r.locked, r.isNew]),
			[
				["Người", "EVALUATE_ACCESS", "EVALUATE_ACCESS", true, false],
				["Động vật", "LOG_ONLY", "LOG_ONLY", false, false],
			],
		);
		assert.deepEqual(draft.removed, ["dog"]);
	});

	it("thiếu chính sách động vật trong version đang chạy thì mặc định ALERT", () => {
		const draft = buildClassPolicyDraft([OLD[0]], ["person", "bird"], ["person", "bird"]);
		assert.equal(draft.rows[1].isNew, true);
		assert.equal(draft.rows[1].action, "ALERT");
		assert.equal(draft.rows[1].previousAction, null);
	});

	it("giữ cả chính sách IGNORE rõ ràng của version đang chạy", () => {
		const draft = buildClassPolicyDraft([{ className: "Dog", action: "IGNORE" }], ["person", "CAT"]);
		assert.equal(draft.rows[1].action, "IGNORE");
		assert.equal(draft.rows[1].previousAction, "IGNORE");
		assert.deepEqual(draft.rows[1].classNames, ["CAT"]);
	});

	it("các hành động động vật cũ khác nhau thì hiện trạng thái hỗn hợp và chọn ALERT", () => {
		const draft = buildClassPolicyDraft([...OLD, { class_name: "cat", action: "IGNORE" }], ["person", "dog", "cat"]);
		assert.equal(draft.rows[1].hasMixedActions, true);
		assert.equal(draft.rows[1].action, "ALERT");
	});

	it("model chỉ có person thì chỉ sinh dòng Người", () => {
		const draft = buildClassPolicyDraft(OLD, ["person"]);
		assert.deepEqual(draft.rows.map((row) => row.label), ["Người"]);
	});

	it("mô hình mới không có person → bị chặn, báo rõ", () => {
		const draft = buildClassPolicyDraft(OLD, ["car", "truck"]);
		assert.equal(draft.blocked, true);
		assert.equal(draft.blockMessage, MODEL_MESSAGES.NO_PERSON);
		assert.match(draft.blockMessage, /không có lớp "person"/);
		assert.deepEqual(draft.removed, ["person", "dog"]);
	});

	it("khóa Người và áp lựa chọn LOG_ONLY cho mọi lớp động vật trong payload", () => {
		const draft = buildClassPolicyDraft([OLD[0]], ["person", "cat", "dog", "backpack"]);
		let rows = setClassAction(draft.rows, "person", "IGNORE");
		assert.equal(rows[0].action, "EVALUATE_ACCESS");
		rows = setClassAction(rows, "animal", "LOG_ONLY");
		rows = setClassAction(rows, "animal", "EVALUATE_ACCESS");
		assert.deepEqual(toClassPoliciesPayload({ ...draft, rows }), [
			{ class_name: "person", action: "EVALUATE_ACCESS" },
			{ class_name: "cat", action: "LOG_ONLY" },
			{ class_name: "dog", action: "LOG_ONLY" },
			{ class_name: "backpack", action: DEFAULT_NEW_CLASS_ACTION },
		]);
	});

	it("danh sách động vật frontend khớp với ai-service, không phân biệt hoa thường", () => {
		const path = new URL("../../../../ai-service/src/core/human_detector.py", import.meta.url);
		const source = readFileSync(path, "utf8");
		const declaration = source.match(/^ANIMAL_CLASS_NAMES\s*=\s*frozenset\s*\(\s*\{([\s\S]*?)\}\s*\)/m);
		assert.ok(declaration, "Không tìm thấy khai báo ANIMAL_CLASS_NAMES trong ai-service");
		const values = declaration[1].replace(/#.*$/gm, "");
		const names = [...values.matchAll(/["']([^"']+)["']/g)].map((match) => match[1].toLowerCase());
		assert.deepEqual(new Set(ANIMAL_CLASS_NAMES.map((name) => name.toLowerCase())), new Set(names));
	});

	it("imgsz theo mô hình mới, ghi chú khi khác model cũ", () => {
		assert.deepEqual(imgszChange(640, 640), { value: 640, changed: false, note: null });
		const c = imgszChange(640, 960);
		assert.equal(c.changed, true);
		assert.match(c.note, /960 px.*640 px/);
	});

	it("bảng xác nhận: dòng Model, imgsz và các lớp đổi hành động / lớp mới / lớp bỏ", () => {
		const draft = buildClassPolicyDraft(OLD, ["person", "knife", "bird"]);
		const rows = buildModelChangeRows({
			activeModel: { id: "a", name: "yolo26n", sha256: "9b09cc8bff", imgsz: 640 },
			newModel: { id: "b", name: "yolo-campus", sha256: "22222222bb", imgsz: 960 },
			oldPolicies: OLD,
			draft: { ...draft, rows: setClassAction(draft.rows, "animal", "ALERT") },
		});
		assert.deepEqual(
			rows.map((r) => [r.key, r.current, r.next]),
			[
				["model", "yolo26n", "yolo-campus"],
				["imgsz", "640 px", "960 px"],
				["class:animal", "Chỉ ghi nhật ký", "Phát hiện"],
				["class-removed:dog", "Chỉ ghi nhật ký", "Không có trong mô hình mới"],
			],
		);
		assert.deepEqual(buildModelChangeRows({ activeModel: { id: "a" }, newModel: { id: "a" } }), []);
	});

	it("bảng xác nhận so chính sách động vật mới với ALERT mặc định đang có hiệu lực", () => {
		const oldPolicies = [OLD[0]];
		const activeModel = { id: "a", name: "yolo26n", classNames: ["person", "cat"] };
		const newModel = { id: "b", name: "yolo26s", classNames: ["person", "cat", "dog"] };
		const draft = buildClassPolicyDraft(oldPolicies, newModel.classNames, activeModel.classNames);
		const args = { activeModel, newModel, oldPolicies, draft };
		assert.deepEqual(buildModelChangeRows(args).map((row) => row.key), ["model"]);

		for (const [action, label] of [["LOG_ONLY", "Chỉ ghi nhật ký"], ["IGNORE", "Bỏ qua"]]) {
			const rows = setClassAction(draft.rows, "animal", action);
			assert.deepEqual(buildModelChangeRows({ ...args, draft: { ...draft, rows } }).slice(1), [
				{ key: "class:animal", label: "Động vật", current: "Phát hiện (mặc định)", next: label },
			]);
		}
	});
});

describe("Đổi model khi lưu version: payload và lỗi", () => {
	const PARAMS = [{ key: "detection_confidence", value: 0.4, editable: true }];

	it("gửi modelId + classPolicies [{class_name, action}] đúng tên field backend", () => {
		const draft = buildClassPolicyDraft([{ class_name: "person", action: "EVALUATE_ACCESS" }], ["person", "knife"]);
		const body = buildCreatePayload({
			baseVersionNo: 7,
			params: PARAMS,
			edited: { detection_confidence: "0.4" },
			reason: "Đổi model",
			modelId: "m-ok",
			classPolicies: toClassPoliciesPayload(draft),
		});
		assert.deepEqual(body, {
			baseVersionNo: 7,
			params: {},
			reason: "Đổi model",
			modelId: "m-ok",
			classPolicies: [
				{ class_name: "person", action: "EVALUATE_ACCESS" },
				{ class_name: "knife", action: "IGNORE" },
			],
		});
	});

	it("không đổi model → không gửi modelId / classPolicies (giữ payload G4 P1)", () => {
		const body = buildCreatePayload({ baseVersionNo: 7, params: PARAMS, edited: { detection_confidence: "0.5" }, reason: "r" });
		assert.deepEqual(body, { baseVersionNo: 7, params: { detection_confidence: 0.5 }, reason: "r" });
	});

	it("AI_MODEL_NOT_USABLE / AI_MODEL_RETIRED → lỗi dưới ô Model (data.modelId)", () => {
		const m = mapAiProfileError(apiError(400, AI_PROFILE_ERROR.MODEL_NOT_USABLE, "Model a đang ở trạng thái REJECTED", { modelId: "Model a đang ở trạng thái REJECTED" }), []);
		assert.equal(m.kind, "model");
		assert.equal(m.modelError, "Mô hình a đang ở trạng thái bị từ chối");
		const r = mapAiProfileError(apiError(400, AI_PROFILE_ERROR.MODEL_RETIRED, "Model a đã bị xoá, vui lòng chọn model khác", { modelId: "Model a đã bị xoá, vui lòng chọn model khác" }), []);
		assert.equal(r.kind, "model");
		assert.equal(r.modelError, "Mô hình a đã bị xoá, vui lòng chọn mô hình khác");
		assert.equal(MODEL_MESSAGES.ROLLBACK_MODEL_NOT_USABLE, "Mô hình của phiên bản này không còn dùng được");
	});

	it("giữ nguyên tên mô hình và tên lớp ghép trong lỗi từ backend", () => {
		const name = "Version Model Rollback ACTIVE";
		const text = "Model " + name + " đang ở trạng thái REJECTED";
		const err = mapAiProfileError(apiError(400, AI_PROFILE_ERROR.MODEL_NOT_USABLE, text, { modelId: text }));
		assert.equal(err.modelError, "Mô hình " + name + " đang ở trạng thái bị từ chối");
		const field = 'Model ' + name + ' không có lớp "' + name + '"';
		const policies = mapAiProfileError(apiError(400, "VALIDATION_ERROR", field, { ["classPolicies." + name]: field }));
		assert.equal(policies.classPolicyErrors[name], 'Mô hình ' + name + ' không có lớp "' + name + '"');
	});

	it("VALIDATION_ERROR theo lớp → classPolicyErrors[lớp]; classPolicies[i] → câu chung", () => {
		const m = mapAiProfileError(
			apiError(400, "VALIDATION_ERROR", "Chính sách theo lớp...", {
				"classPolicies.person": 'Lớp "person" phải có hành động EVALUATE_ACCESS',
				"classPolicies.knife": 'Model a không có lớp "knife"',
			}),
			["detection_confidence"],
		);
		assert.equal(m.kind, "validation");
		assert.deepEqual(m.classPolicyErrors, {
			person: 'Lớp "person" phải có hành động EVALUATE_ACCESS',
			knife: 'Mô hình a không có lớp "knife"',
		});
		assert.equal(m.message, "");
		const g = classPolicyErrorsOf({ "classPolicies[0]": "Thiếu tên lớp (class_name)", "classPolicies.car": "x" });
		assert.deepEqual(g, { byClass: { car: "x" }, general: ["Thiếu tên lớp (class_name)"] });
	});
});

describe("Phân quyền khối Model", () => {
	const FILTERS = [
		{ id: "AIP_A", parts: ["params:A"] },
		{ id: "AIP_MODELS", parts: ["models"], adminOnly: true },
		{ id: "AIP_RUNTIME", parts: ["runtime"] },
	];

	it("FACILITY_MANAGER không thấy khối Model và mục lọc Model; ADMIN thấy", () => {
		assert.equal(canSeeModelBlock("FACILITY_MANAGER"), false);
		assert.equal(canSeeModelBlock("ADMIN"), true);
		assert.equal(canSeeModelBlock("ADMIN", ["runtime"]), false);
		assert.equal(canSeeModelBlock("ADMIN", ["models"]), true);
		assert.deepEqual(visibleAiProfileFilters(FILTERS, "FACILITY_MANAGER").map((f) => f.id), ["AIP_A", "AIP_RUNTIME"]);
		assert.deepEqual(visibleAiProfileFilters(FILTERS, "ADMIN").map((f) => f.id), ["AIP_A", "AIP_MODELS", "AIP_RUNTIME"]);
	});
});

it("chỉ ADMIN được mở tab model từ URL", async () => {
	const { canOpenAiModelsTab } = await import("../aiModelHelpers.js");
	assert.equal(canOpenAiModelsTab("ADMIN", "ai-models"), true);
	for (const role of ["FACILITY_MANAGER", "GUARD", "NORMAL_USER"]) {
		assert.equal(canOpenAiModelsTab(role, "ai-models"), false);
	}
	assert.equal(canOpenAiModelsTab("ADMIN", null), false);
});

it("polling dừng khi rời tab và khi chạm giới hạn", async (t) => {
	const { MODEL_REFRESH_MS, modelPollLimitFromConfigs, startModelPolling } = await import("../aiModelHelpers.js");
	t.mock.timers.enable({ apis: ["setTimeout"] });
	const limit = modelPollLimitFromConfigs([{ configKey: "AI_MODEL_CONVERT_TIMEOUT_SECONDS", configValue: "60" }]);
	assert.equal(limit, 25);
	const controller = new AbortController();
	let calls = 0;
	startModelPolling(() => { calls += 1; }, limit, controller.signal);
	t.mock.timers.tick(MODEL_REFRESH_MS);
	await Promise.resolve();
	controller.abort();
	t.mock.timers.tick(MODEL_REFRESH_MS * limit);
	assert.equal(calls, 1);

	startModelPolling(() => { calls += 1; }, 1, new AbortController().signal);
	t.mock.timers.tick(MODEL_REFRESH_MS);
	await Promise.resolve();
	t.mock.timers.tick(MODEL_REFRESH_MS);
	assert.equal(calls, 2);
});

describe("Ẩn bảng chính sách trong Quản lý model AI", () => {
	const activeModel = { id: "m1", name: "Current", imgsz: 640, classNames: ["person", "dog", "bag"] };
	const activePolicies = [
		{ class_name: "person", action: "EVALUATE_ACCESS" },
		{ class_name: "dog", action: "ALERT" },
	];
	const targetModel = { id: "m2", name: "Replacement", imgsz: 320, classNames: ["person", "dog", "bicycle"] };

	it("lớp chưa có chính sách không khiến bản đang chạy có thay đổi hoặc gửi chính sách khi chỉ sửa ngưỡng", () => {
		const draft = buildInlineClassDraft({ activeModel, activePolicies });
		assert.equal(hasPolicyChanges(draft.rows, activePolicies), true);
		assert.deepEqual(buildUnifiedChangeRows({
			activeModel, targetModel: activeModel, activePolicies, draft, showClassPolicies: false,
		}), []);
		const classPolicies = classPoliciesForSave({
			modelChanged: false, showClassPolicies: false, draft, activePolicies,
		});
		const payload = buildCreatePayload({
			baseVersionNo: 1, reason: "Điều chỉnh ngưỡng phát hiện", classPolicies,
			params: [{ key: "detection_confidence", value: 0.35 }],
			edited: { detection_confidence: "0.4" },
		});
		assert.deepEqual(payload.params, { detection_confidence: 0.4 });
		assert.ok(!Object.hasOwn(payload, "classPolicies"));
	});

	it("đổi mô hình vẫn gửi chính sách nhưng bỏ các dòng theo lớp khỏi hộp thoại xác nhận", () => {
		const draft = buildInlineClassDraft({ activeModel, selectedModel: targetModel, activePolicies });
		assert.deepEqual(buildUnifiedChangeRows({
			activeModel, targetModel, activePolicies, draft, showClassPolicies: false,
		}).map((row) => row.key), ["model", "imgsz"]);
		const payload = buildCreatePayload({
			baseVersionNo: 1, reason: "Cập nhật mô hình", modelId: targetModel.id,
			classPolicies: classPoliciesForSave({ modelChanged: true, showClassPolicies: false, draft, activePolicies }),
		});
		assert.equal(payload.modelId, targetModel.id);
		assert.deepEqual(payload.classPolicies, [
			{ class_name: "person", action: "EVALUATE_ACCESS" },
			{ class_name: "dog", action: "ALERT" },
			{ class_name: "bicycle", action: "IGNORE" },
		]);
	});

	it("giữ lựa chọn LOG_ONLY từ hộp ghép tham số tới lúc lưu khi bảng theo lớp bị ẩn", () => {
		const selectedModel = { ...targetModel, classNames: ["person", "dog", "cat", "bicycle"] };
		const original = buildInlineClassDraft({ activeModel, selectedModel, activePolicies });
		const rows = setClassAction(original.rows, "animal", "LOG_ONLY");
		const draft = buildInlineClassDraft({
			activeModel, selectedModel, activePolicies, previousDraft: { modelId: selectedModel.id, rows },
		});
		const payload = buildCreatePayload({
			baseVersionNo: 1, reason: "Cập nhật mô hình", modelId: selectedModel.id,
			classPolicies: classPoliciesForSave({ modelChanged: true, showClassPolicies: false, draft, activePolicies }),
		});
		assert.deepEqual(payload.classPolicies, [
			{ class_name: "person", action: "EVALUATE_ACCESS" },
			{ class_name: "dog", action: "LOG_ONLY" },
			{ class_name: "cat", action: "LOG_ONLY" },
			{ class_name: "bicycle", action: "IGNORE" },
		]);
	});
});

describe("classActionOptions", () => {
	it("giữ chính sách cũ đến khi người dùng chủ động chọn Phát hiện hoặc Bỏ qua", () => {
		const draft = buildClassPolicyDraft([{ class_name: "dog", action: "LOG_ONLY" }], ["person", "dog"]);
		const animal = draft.rows[1];
		assert.equal(classActionOptions(animal).find((opt) => opt.value === "LOG_ONLY").disabled, true);
		assert.equal(toClassPoliciesPayload(draft)[1].action, "LOG_ONLY");
		for (const action of ["ALERT", "IGNORE"]) {
			const rows = setClassAction(draft.rows, animal.className, action);
			assert.deepEqual(classActionOptions(rows[1]).map((opt) => opt.value), ["IGNORE", "ALERT"]);
			assert.deepEqual(toClassPoliciesPayload({ ...draft, rows }), [
				{ class_name: "person", action: "EVALUATE_ACCESS" },
				{ class_name: "dog", action },
			]);
		}
	});

	it("chỉ giới hạn lựa chọn của động vật trong bảng từng lớp", () => {
		assert.deepEqual(classActionOptions({ className: "cat" }).map((opt) => opt.label), ["Bỏ qua", "Phát hiện"]);
		assert.deepEqual(classActionOptions({ className: "car" }).map((opt) => opt.label), ["Bỏ qua", "Chỉ ghi nhật ký", "Cảnh báo"]);
	});
});

describe("effectiveAnimalPolicy", () => {
	const model = { classNames: ["person", "cat", "DOG", "car"] };
	const policy = (cat, dog) => effectiveAnimalPolicy({
		model,
		classPolicies: [
			{ class_name: "cat", action: cat },
			{ className: "dog", action: dog },
			{ class_name: "car", action: "ALERT" },
		],
	});

	it("mặc định ALERT cho lớp thiếu chính sách, bỏ qua lớp ngoài model", () => {
		assert.equal(policy("ALERT", "ALERT").status, "active");
		assert.equal(effectiveAnimalPolicy({ model }).status, "active");
		assert.equal(effectiveAnimalPolicy({ model, classPolicies: [{ class_name: "bird", action: "IGNORE" }] }).status, "active");
		assert.equal(policy("LOG_ONLY").status, "partial");
		assert.equal(policy("ALERT", "IGNORE").status, "partial");
	});

	it("không hiệu lực khi không loài nào ALERT, kể cả trộn hai cách tắt", () => {
		for (const [cat, dog, label] of [
			["LOG_ONLY", "LOG_ONLY", "Chỉ ghi nhật ký"],
			["IGNORE", "IGNORE", "Bỏ qua"],
			["IGNORE", "LOG_ONLY", "Bỏ qua / Chỉ ghi nhật ký"],
		]) {
			assert.deepEqual(policy(cat, dog), {
				status: "inactive",
				reason: `Đang tắt ở cấu hình mô hình AI (Động vật: ${label}).`,
			});
		}
	});

	it("phân biệt model không có động vật và thiếu dữ liệu ACTIVE", () => {
		for (const classNames of [[], ["person", "hot dog"]]) {
			assert.equal(effectiveAnimalPolicy({ model: { classNames } }).status, "inactive");
		}
		for (const profile of [null, {}, { model: { classNames: null } }, { model, status: "SUPERSEDED" }]) {
			assert.equal(effectiveAnimalPolicy(profile), null);
		}
	});
});
