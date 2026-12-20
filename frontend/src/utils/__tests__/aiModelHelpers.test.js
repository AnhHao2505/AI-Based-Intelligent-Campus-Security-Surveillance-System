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
	setClassMinConf,
	shouldPollModels,
	toClassPoliciesPayload,
	validateUploadInput,
	visibleAiProfileFilters,
} from "../aiModelHelpers.js";
import { buildInlineClassDraft, buildUnifiedChangeRows, classPoliciesForSave, hasPolicyChanges, classPickerView, classConfidenceSpec, validateClassInputs } from "../aiModelUiHelpers.js";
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

	it("ghim person, giữ theo tên, loại trùng, lớp mới kể cả động vật mặc định Bỏ qua", () => {
		const draft = buildClassPolicyDraft([...OLD, { className: "knife", action: "ALERT", minConf: 0.39 }],
			["knife", "person", "cat", "dog", "dog"], ["person", "knife", "dog", "car"], 0.28);
		assert.equal(draft.blocked, false);
		assert.deepEqual(draft.rows.map((r) => [r.className, r.action, r.minConf, r.isNew]), [
			["person", "EVALUATE_ACCESS", null, false], ["knife", "ALERT", 0.39, false],
			["cat", DEFAULT_NEW_CLASS_ACTION, 0.28, true], ["dog", "LOG_ONLY", 0.28, false],
		]);
		assert.deepEqual(draft.removed, ["car"]);
		assert.equal(hasPolicyChanges(draft.rows), false);
		assert.deepEqual(toClassPoliciesPayload(draft).map((p) => p.class_name), draft.classNames);
	});

	it("lớp cũ chưa cấu hình dùng mặc định edge, IGNORE tường minh được giữ", () => {
		const names = ["person", "cat", "dog", "knife"];
		const draft = buildClassPolicyDraft([{ class_name: "dog", action: "IGNORE" }], names, names, 0.37);
		assert.deepEqual(draft.rows.map((row) => row.action), ["EVALUATE_ACCESS", "ALERT", "IGNORE", "IGNORE"]);
		assert.equal(draft.rows[1].initialMinConf, 0.37);
		assert.equal(hasPolicyChanges(draft.rows), false);
	});

	it("chặn model thiếu person, chỉ có person vẫn dùng được", () => {
		const draft = buildClassPolicyDraft(OLD, ["car"]);
		assert.equal(draft.blocked, true);
		assert.equal(draft.blockMessage, MODEL_MESSAGES.NO_PERSON);
		assert.deepEqual(draft.removed, ["person", "knife", "dog"]);
		assert.equal(buildClassPolicyDraft([], ["person"]).rows[0].locked, true);
	});

	it("thao tác nhanh chỉ đổi các lớp đích, không chạm person và không tạo LOG_ONLY", () => {
		const draft = buildClassPolicyDraft([], ["person", "cat", "dog", "fire"], [], 0.32);
		let rows = setClassAction(draft.rows, ["cat", "dog"], "ALERT");
		rows = setClassAction(rows, "fire", "LOG_ONLY");
		rows = setClassMinConf(rows, "person", 0.4);
		assert.deepEqual(toClassPoliciesPayload({ ...draft, rows }), [
			{ class_name: "person", action: "EVALUATE_ACCESS" },
			{ class_name: "cat", action: "ALERT", min_conf: 0.32 },
			{ class_name: "dog", action: "ALERT", min_conf: 0.32 },
			{ class_name: "fire", action: "IGNORE" },
		]);
		rows = setClassAction(rows, draft.classNames, "IGNORE");
		assert.equal(rows[0].action, "EVALUATE_ACCESS");
		assert.equal(hasPolicyChanges(rows), false);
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

	it("xác nhận đổi model, imgsz, hành động, ngưỡng và lớp bị bỏ", () => {
		const activeModel = { id: "a", name: "A", imgsz: 640, classNames: ["person", "knife", "dog"] };
		const newModel = { id: "b", name: "B", imgsz: 320, classNames: ["person", "knife", "cat"] };
		const draft = buildClassPolicyDraft(OLD, newModel.classNames, activeModel.classNames, 0.25);
		draft.rows = setClassMinConf(setClassAction(draft.rows, "cat", "ALERT"), "knife", "0.40");
		const changes = buildModelChangeRows({ activeModel, newModel, oldPolicies: OLD, draft });
		assert.deepEqual(changes.map((r) => r.key), ["model", "imgsz", "min_conf:knife", "class:cat", "min_conf:cat", "class-removed:dog"]);
		assert.equal(changes[2].current, "0.25");
		assert.equal(changes[2].next, "0.40");
		assert.equal(changes[3].next, "Phát hiện");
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

describe("Bản nháp lớp phát hiện", () => {
	const activeModel = { id: "a", classNames: ["person", "dog", "cat", "fire", "Đèn đỏ"] };
	const activePolicies = [{ class_name: "dog", action: "ALERT", min_conf: 0.41 }];
	const params = [{ key: "animal_detection_confidence", minValue: "0.23", maxValue: "0.72", value: "0.31" }];
	const spec = classConfidenceSpec(params);
	const args = { activeModel, activePolicies, spec };

	it("mở trang không báo thay đổi, chỉ chỉnh tham số khác không gửi chính sách", () => {
		const draft = buildInlineClassDraft(args);
		assert.equal(hasPolicyChanges(draft.rows), false);
		assert.deepEqual(buildUnifiedChangeRows({ ...args, draft }), []);
		assert.equal(classPoliciesForSave({ modelChanged: false, draft }), null);
		assert.equal(draft.rows[1].minConf, 0.41);
		assert.equal(draft.rows[2].minConf, 0.31);
	});

	it("thay đổi chỉ ngưỡng làm bật lưu và ghi số trong payload, trả về ban đầu hết thay đổi", () => {
		const original = buildInlineClassDraft(args);
		const rows = setClassMinConf(original.rows, "dog", "0.40");
		const draft = buildInlineClassDraft({ ...args, previousDraft: { modelId: "a", rows } });
		assert.equal(hasPolicyChanges(draft.rows), true);
		assert.deepEqual(buildUnifiedChangeRows({ ...args, draft }), [
			{ key: "min_conf:dog", label: "Độ nhạy lớp dog", current: "0.41", next: "0.40" },
		]);
		const payload = classPoliciesForSave({ modelChanged: false, draft });
		assert.equal(payload.length, 5);
		assert.equal(payload[1].min_conf, 0.4);
		assert.equal(payload[2].min_conf, 0.31);
		assert.equal(hasPolicyChanges(setClassMinConf(rows, "dog", "0.410")), false);
	});

	it("đổi mô hình giữ min_conf theo tên, không lấy bản nháp của model khác", () => {
		const selectedModel = { id: "b", classNames: ["bird", "dog", "person"] };
		const previousDraft = { modelId: "a", rows: setClassMinConf(buildInlineClassDraft(args).rows, "dog", 0.5) };
		const draft = buildInlineClassDraft({ ...args, selectedModel, previousDraft });
		assert.deepEqual(classPoliciesForSave({ modelChanged: true, draft }), [
			{ class_name: "bird", action: "IGNORE" },
			{ class_name: "dog", action: "ALERT", min_conf: 0.41 },
			{ class_name: "person", action: "EVALUATE_ACCESS" },
		]);
	});

	it("độ nhạy lấy từ spec và bản nháp, kiểm tra khoảng cả khi bỏ trống", () => {
		const edited = classConfidenceSpec(params, { animal_detection_confidence: "0.38" });
		const draft = buildInlineClassDraft({ ...args, spec: edited });
		const rows = setClassAction(draft.rows, "fire", "ALERT");
		assert.equal(rows[3].minConf, 0.38);
		assert.equal(rows[1].minConf, 0.41);
		for (const value of ["", 0.22, 0.73]) {
			assert.match(validateClassInputs(setClassMinConf(rows, "fire", value), spec).fire, /0.23.*0.72/);
		}
		assert.deepEqual(validateClassInputs(setClassMinConf(rows, "fire", 0.72), spec), {});
		assert.ok(validateClassInputs(rows, null).fire);
	});

	it("tắt lớp loại bỏ min_conf khỏi payload, bật lại khôi phục ngưỡng riêng", () => {
		const draft = buildInlineClassDraft(args);
		draft.rows = setClassAction(draft.rows, "dog", "IGNORE");
		assert.deepEqual(classPoliciesForSave({ draft })[1], { class_name: "dog", action: "IGNORE" });
		draft.rows = setClassAction(draft.rows, "dog", "ALERT");
		assert.equal(draft.rows[1].minConf, 0.41);
		assert.equal(classPoliciesForSave({ draft }), null);
	});

	it("tìm không phân biệt hoa thường và dấu, đếm trước lọc, ghim người", () => {
		const { rows } = buildInlineClassDraft(args);
		for (const query of ["DEN DO", "đèn đỏ", "  den ĐỎ "]) {
			const view = classPickerView(rows, query);
			assert.deepEqual(view.visible.map((r) => r.className), ["Đèn đỏ"]);
			assert.equal(view.person.className, "person");
			assert.equal(view.others.length, 4);
			assert.equal(view.animals.length, 2);
			assert.equal(view.detected.length, 2);
		}
		assert.equal(classPickerView(rows, "fire", "animals").visible.length, 0);
		assert.equal(classPickerView(setClassAction(rows, "fire", "ALERT"), "", "detected").visible.length, 3);
	});

	it("mọi lớp ngoài person chỉ chọn Bỏ qua hoặc Phát hiện, LOG_ONLY cũ bị khóa", () => {
		for (const name of ["dog", "knife"]) {
			const draft = buildClassPolicyDraft([{ class_name: name, action: "LOG_ONLY" }], ["person", name], undefined, 0.41);
			assert.equal(classActionOptions(draft.rows[1])[2].disabled, true);
			assert.equal(toClassPoliciesPayload(draft)[1].action, "LOG_ONLY");
			const rows = setClassAction(draft.rows, name, "ALERT");
			assert.deepEqual(classActionOptions(rows[1]).map((o) => o.label), ["Bỏ qua", "Phát hiện"]);
			assert.deepEqual(toClassPoliciesPayload({ ...draft, rows })[1], { class_name: name, action: "ALERT", min_conf: 0.41 });
		}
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
