// Model AI tải lên + đổi model qua AI Profile version (G4 P2+P3): logic thuần cho tab "AI & Camera".
// Tên field, trạng thái, mã lỗi khớp backend nhánh feat/g4-model-upload: AiModelDetailResponse, AiModelStatus,
// AiProfileException (MODEL_*), AiProfileCreateVersionRequest (modelId, classPolicies [{class_name, action}]),
// AiProfileService.validateClassPolicies (person = EVALUATE_ACCESS, lớp khác IGNORE / LOG_ONLY / ALERT).
// Dung lượng tối đa lấy từ cấu hình AI_MODEL_MAX_UPLOAD_MB, KHÔNG viết cứng ở đây.

import { aiDisplayText, canManageAiProfile } from "./aiProfileHelpers.js";

export const AI_MODEL_STATUS = {
	BUILT_IN: "BUILT_IN",
	UPLOADED: "UPLOADED",
	CONVERTING: "CONVERTING",
	CONVERTED: "CONVERTED",
	VALIDATING: "VALIDATING",
	VALIDATED: "VALIDATED",
	REJECTED: "REJECTED",
	RETIRED: "RETIRED",
};

export const AI_MODEL_ERROR = {
	DUPLICATE: "AI_MODEL_DUPLICATE",
	ALREADY_CONVERTED: "AI_MODEL_ALREADY_CONVERTED",
	NOT_USABLE: "AI_MODEL_NOT_USABLE",
	IN_USE: "AI_MODEL_IN_USE",
	BUSY: "AI_MODEL_BUSY",
	NO_EDGE_ONLINE: "AI_MODEL_NO_EDGE_ONLINE",
	RETIRED: "AI_MODEL_RETIRED",
	BUILT_IN: "AI_MODEL_BUILT_IN",
	STORAGE_ERROR: "AI_MODEL_STORAGE_ERROR",
	VALIDATION_ERROR: "VALIDATION_ERROR",
};

/** Khoá cấu hình hệ thống giới hạn dung lượng file model (V178). */
export const AI_MODELS_TAB = "ai-models";
export const MODEL_REFRESH_MS = 5000;

export function canOpenAiModelsTab(role, tab) {
	return tab === AI_MODELS_TAB && canManageAiProfile(role);
}

/** Hai pha xử lý .pt, cộng một nhịp để đọc kết quả hết hạn từ backend. */
export function modelPollLimitFromConfigs(configs) {
	const timeout = Number(configs.find((config) => config.configKey === "AI_MODEL_CONVERT_TIMEOUT_SECONDS")?.configValue);
	return timeout > 0 && Number.isFinite(timeout) ? Math.ceil(2 * timeout * 1000 / MODEL_REFRESH_MS) + 1 : 0;
}

/** Làm mới tuần tự, tối đa theo ngân sách của một lượt theo dõi. */
export function startModelPolling(load, limit, signal) {
	let remaining = limit;
	let timer;
	const schedule = () => {
		if (signal.aborted || remaining <= 0) return;
		timer = setTimeout(async () => {
			if (signal.aborted) return;
			if (typeof document === "undefined" || !document.hidden) {
				remaining -= 1;
				await load(signal);
			}
			schedule();
		}, MODEL_REFRESH_MS);
	};
	signal.addEventListener("abort", () => clearTimeout(timer), { once: true });
	schedule();
}

export const MAX_UPLOAD_CONFIG_KEY = "AI_MODEL_MAX_UPLOAD_MB";

/** Lớp bắt buộc của model (BR-AIM-07) và hành động cố định của nó. */
export const PERSON_CLASS = "person";
export const ACTION_EVALUATE_ACCESS = "EVALUATE_ACCESS";
export const ANIMAL_CLASS_NAMES = Object.freeze([
	"bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "teddy bear", "animal",
]);
const ANIMAL_POLICY_ROW = "animal";
const DEFAULT_ANIMAL_ACTION = "ALERT";

/** Hành động chọn được cho lớp khác person (OTHER_CLASS_ACTIONS ở backend). */
export const CLASS_ACTION_OPTIONS = [
	{ value: "IGNORE", label: "Bỏ qua" },
	{ value: "LOG_ONLY", label: "Chỉ ghi nhật ký" },
	{ value: "ALERT", label: "Cảnh báo" },
];
export const DEFAULT_NEW_CLASS_ACTION = "IGNORE";
const CLASS_ACTIONS = new Set(CLASS_ACTION_OPTIONS.map(({ value }) => value));

const ACTION_LABELS = {
	[ACTION_EVALUATE_ACCESS]: "Xét quyền ra vào",
	IGNORE: "Bỏ qua",
	LOG_ONLY: "Chỉ ghi nhật ký",
	ALERT: "Cảnh báo",
};

export const ONNX_RECOMMENDATION =
	"Khuyến nghị dùng .onnx (nạp nhanh hơn, an toàn hơn). Tệp .pt sẽ được hệ thống chuyển sang .onnx trước khi dùng.";
export const UPLOAD_ACCEPT = ".onnx,.pt";
const UPLOAD_EXTENSIONS = ["onnx", "pt"];

export const MODEL_MESSAGES = {
	DUPLICATE: "Mô hình đã tồn tại",
	ALREADY_CONVERTED: "Tệp .pt này đã có bản .onnx, hãy kiểm tra lại bản .onnx đó",
	BUSY: "Mô hình đang chờ thiết bị biên xử lý, vui lòng chờ kết quả",
	NO_EDGE_ONLINE: "Không có thiết bị biên trực tuyến để kiểm tra",
	BUILT_IN: "Mô hình dựng sẵn không xoá / kiểm tra lại được",
	RETIRED: "Mô hình đã bị xoá",
	ROLLBACK_MODEL_NOT_USABLE: "Mô hình của phiên bản này không còn dùng được",
	NO_PERSON: `Mô hình mới không có lớp "${PERSON_CLASS}" nên không dùng để xét quyền ra vào được. Vui lòng chọn mô hình khác.`,
};

const EM_DASH = "—";

const STATUS_VIEW = {
	BUILT_IN: { variant: "brand", label: "Dựng sẵn" },
	UPLOADED: { variant: "neutral", label: "Chờ kiểm tra" },
	CONVERTING: { variant: "warning", label: "Đang chuyển sang .onnx" },
	CONVERTED: { variant: "neutral", label: "Đã chuyển sang .onnx" },
	VALIDATING: { variant: "warning", label: "Đang kiểm tra" },
	VALIDATED: { variant: "success", label: "Chạy thử thành công", tooltip: "Mô hình đã chạy thử thành công trên ảnh mẫu. Độ chính xác trên video thực tế chưa được đánh giá." },
	REJECTED: { variant: "danger", label: "Bị từ chối" },
	RETIRED: { variant: "neutral", label: "Đã xoá" },
};

/** Badge trạng thái model: { variant (Badge), label }. Trạng thái lạ hiện nguyên văn. */
export function modelStatusView(status) {
	return STATUS_VIEW[status] || { variant: "neutral", label: status || EM_DASH };
}

/** Model đang chờ edge (CONVERTING / VALIDATING, hoặc kiểm lại model đang chạy: rpcPending). */
export function isModelBusy(model) {
	return (
		model?.status === AI_MODEL_STATUS.CONVERTING ||
		model?.status === AI_MODEL_STATUS.VALIDATING ||
		model?.rpcPending === true
	);
}

/** Tự làm mới danh sách mỗi 5 s khi còn model đang chờ edge. */
export function shouldPollModels(models) {
	return (models || []).some(isModelBusy);
}

/** Có xoá được không: không phải dựng sẵn, chưa xoá. Đang dùng / đang chờ edge thì backend trả lỗi rõ ràng. */
export function canDeleteModel(model) {
	return Boolean(model) && model.status !== AI_MODEL_STATUS.BUILT_IN && model.status !== AI_MODEL_STATUS.RETIRED;
}

/** Có kiểm tra lại được không: không dựng sẵn / đã xoá / đang chờ edge; file .pt đã chuyển thì kiểm bản .onnx. */
export function canRevalidateModel(model) {
	if (!model) return false;
	if (model.status === AI_MODEL_STATUS.BUILT_IN || model.status === AI_MODEL_STATUS.RETIRED) return false;
	if (model.status === AI_MODEL_STATUS.CONVERTED) return false;
	return !isModelBusy(model);
}

/** Khối Model (và ô chọn model) chỉ ADMIN thấy: API /api/ai-profile/models chỉ mở cho ADMIN. parts null = mọi phần. */
export function canSeeModelBlock(role, parts = null) {
	return canManageAiProfile(role) && (!parts || parts.includes("models"));
}

/** Bộ lọc mục con AI Profile theo vai trò: mục adminOnly (Model) ẩn với vai trò khác ADMIN. */
export function visibleAiProfileFilters(filters, role) {
	return (filters || []).filter((f) => !f.adminOnly || canManageAiProfile(role));
}

/** id phần tử dòng model, dùng cho liên kết "bản .onnx" / "model cũ" cuộn tới dòng đó. */
export function modelAnchorId(modelId) {
	return `aim-model-${modelId}`;
}

/** Model chọn được cho version: VALIDATED hoặc BUILT_IN (AiProfileService.resolveVersionModel). */
export function isModelSelectable(model) {
	return model?.status === AI_MODEL_STATUS.VALIDATED || model?.status === AI_MODEL_STATUS.BUILT_IN;
}

/** sha256 rút gọn (mặc định 8 ký tự). */
export function shortHash(sha, length = 8) {
	return typeof sha === "string" && sha ? sha.slice(0, length) : EM_DASH;
}

export function modelLabel(name, sha256, duplicate = false) {
	return name && duplicate && sha256 ? name + " (mã " + shortHash(sha256) + ")" : name || EM_DASH;
}

export function selectableModelOptions(models, activeModel) {
	const choices = (models || []).filter((m) => isModelSelectable(m) || m.id === activeModel?.id);
	if (activeModel?.id && !choices.some((m) => m.id === activeModel.id)) choices.unshift(activeModel);
	const counts = new Map();
	for (const m of choices) counts.set(m.name, (counts.get(m.name) || 0) + 1);
	return choices.map((m) => ({
		value: m.id,
		disabled: !isModelSelectable(m),
		label: modelLabel(m.name, m.sha256, counts.get(m.name) > 1) + (m.id === activeModel?.id ? " (đang chạy)" : ""),
	})).sort((a, b) => Number(b.value === activeModel?.id) - Number(a.value === activeModel?.id));
}

/** "12.3 ms" / "—". */
export function formatInferMs(value) {
	if (value === null || value === undefined || Number.isNaN(Number(value))) return EM_DASH;
	const n = Number(value);
	return `${n >= 100 ? Math.round(n) : Math.round(n * 10) / 10} ms`;
}

/** Dung lượng dễ đọc. */
export function formatBytes(bytes) {
	if (bytes === null || bytes === undefined || Number.isNaN(Number(bytes))) return EM_DASH;
	const n = Number(bytes);
	if (n < 1024) return `${n} B`;
	const oneDecimal = (v) => Math.round(v * 10) / 10;
	if (n < 1024 * 1024) return `${oneDecimal(n / 1024)} KB`;
	return `${oneDecimal(n / (1024 * 1024))} MB`;
}

/** Kết quả kiểm tra gần nhất: null khi chưa kiểm; FAILED → tone warning (cảnh báo vàng). */
export function lastCheckView(model) {
	if (!model?.lastCheckStatus) return null;
	const failed = model.lastCheckStatus === "FAILED";
	return {
		tone: failed ? "warning" : "success",
		label: failed ? "Kiểm tra lỗi" : "Kiểm tra đạt",
		message: aiDisplayText(model.lastCheckMessage) || null,
		edgeId: model.lastCheckEdgeId || null,
		at: model.lastCheckAt || null,
	};
}

/** Đọc giới hạn MB từ danh sách cấu hình hệ thống; không có / sai kiểu → null (không hiện, backend vẫn chặn). */
export function maxUploadMbFromConfigs(configs) {
	const row = (configs || []).find((c) => c?.configKey === MAX_UPLOAD_CONFIG_KEY);
	const n = Number.parseInt(row?.configValue ?? "", 10);
	return Number.isFinite(n) && n > 0 ? n : null;
}

function extensionOf(fileName) {
	const name = typeof fileName === "string" ? fileName : "";
	const dot = name.lastIndexOf(".");
	return dot >= 0 ? name.slice(dot + 1).toLowerCase() : "";
}

/**
 * Kiểm nhanh phía client trước khi tải lên (backend vẫn kiểm lại): có file, đuôi .onnx / .pt, không vượt maxMb.
 * @returns {{file?: string}} lỗi theo ô
 */
export function validateUploadInput({ file, maxMb }) {
	if (!file) return { file: "Vui lòng chọn tệp mô hình (.onnx hoặc .pt)" };
	if (!UPLOAD_EXTENSIONS.includes(extensionOf(file.name))) return { file: "Chỉ nhận tệp mô hình .onnx hoặc .pt" };
	if (maxMb && Number(file.size) > maxMb * 1024 * 1024) {
		return { file: `Tệp mô hình vượt quá dung lượng tối đa ${maxMb} MB` };
	}
	return {};
}

/** File đang chọn là .pt (hiện thêm ghi chú sẽ được chuyển sang .onnx). */
export function isPtFile(file) {
	return extensionOf(file?.name) === "pt";
}

function errorCodeOf(err) {
	return err?.code || err?.data?.code || err?.data?.errorCode || null;
}

function errorDataOf(err) {
	const data = err?.data?.data;
	return data && typeof data === "object" ? data : {};
}

/**
 * Quy lỗi API /api/ai-profile/models về một dạng để giao diện hiển thị đúng chỗ.
 * @param {Error} err lỗi từ apiClient (.code, .status, .data = body lỗi, map theo ô ở .data.data)
 * @param {{model?: Object}} ctx model đang thao tác (để nêu số version khi AI_MODEL_IN_USE)
 * @returns {{kind: string, code: string|null, message: string, fieldErrors: Object, linkModelId: string|null, linkModelName: string|null}}
 */
export function mapAiModelError(err, ctx = {}) {
	const code = errorCodeOf(err);
	const data = errorDataOf(err);
	const backendMessage = typeof err?.message === "string" && err.message ? aiDisplayText(err.message) : "Đã có lỗi xảy ra. Vui lòng thử lại.";
	const base = { kind: "generic", code, message: backendMessage, fieldErrors: {}, linkModelId: null, linkModelName: null };

	switch (code) {
		case AI_MODEL_ERROR.DUPLICATE:
			return {
				...base,
				kind: "duplicate",
				message: MODEL_MESSAGES.DUPLICATE,
				linkModelId: data.existingModelId || null,
				linkModelName: data.existingModelName || null,
			};
		case AI_MODEL_ERROR.ALREADY_CONVERTED:
			return { ...base, kind: "alreadyConverted", message: MODEL_MESSAGES.ALREADY_CONVERTED, linkModelId: data.convertedModelId || null };
		case AI_MODEL_ERROR.IN_USE: {
			const count = Number(ctx.model?.versionCount);
			const who = Number.isFinite(count) && count > 0 ? `${count} phiên bản cấu hình AI` : "phiên bản cấu hình AI";
			const active = ctx.model?.usedByActiveVersion ? " (gồm phiên bản đang chạy)" : "";
			return { ...base, kind: "inUse", message: `Mô hình đang được ${who}${active} dùng, không xoá được` };
		}
		case AI_MODEL_ERROR.BUSY:
			return { ...base, kind: "busy", message: MODEL_MESSAGES.BUSY };
		case AI_MODEL_ERROR.NO_EDGE_ONLINE:
			return { ...base, kind: "noEdge", message: MODEL_MESSAGES.NO_EDGE_ONLINE };
		case AI_MODEL_ERROR.BUILT_IN:
			return { ...base, kind: "builtIn", message: MODEL_MESSAGES.BUILT_IN };
		case AI_MODEL_ERROR.RETIRED:
			return { ...base, kind: "retired", message: MODEL_MESSAGES.RETIRED };
		case AI_MODEL_ERROR.VALIDATION_ERROR: {
			const fieldErrors = {};
			const others = [];
			Object.entries(data).forEach(([key, text]) => {
				if (key === "file" || key === "name" || key === "note") fieldErrors[key] = aiDisplayText(String(text));
				else others.push(aiDisplayText(String(text)));
			});
			return {
				...base,
				kind: "validation",
				fieldErrors,
				message: others.length > 0 ? others.join(". ") : Object.keys(fieldErrors).length > 0 ? "" : backendMessage,
			};
		}
		default:
			return base;
	}
}

// ------------------------------------------------------------------ đổi model khi lưu version

/** Tên lớp của một class policy ({class_name, action}; chấp nhận className như backend). */
function policyClassName(p) {
	return p?.class_name ?? p?.className ?? null;
}

function isAnimalPolicy(className) {
	return className === ANIMAL_POLICY_ROW || (typeof className === "string" && isAnimalClass(className));
}

export function classActionOptions({ className, action }) {
	if (!isAnimalPolicy(className)) return CLASS_ACTION_OPTIONS;
	const options = [
		{ value: "IGNORE", label: ACTION_LABELS.IGNORE },
		{ value: "ALERT", label: classActionLabel("ALERT", className) },
	];
	if (action === "LOG_ONLY") {
		options.push({ value: action, label: "Chỉ ghi nhật ký (cấu hình cũ)", disabled: true });
	}
	return options;
}

export function classActionLabel(action, className) {
	if (action === "ALERT" && isAnimalPolicy(className)) return "Phát hiện";
	return ACTION_LABELS[action] || action || EM_DASH;
}

function usesDefaultAnimalAction(row) {
	return row.className === ANIMAL_POLICY_ROW && row.isNew;
}

export function currentClassActionLabel(row, noPolicyLabel) {
	if (row.hasMixedActions) return "Khác nhau";
	if (usesDefaultAnimalAction(row)) return "Phát hiện (mặc định)";
	return row.previousAction ? classActionLabel(row.previousAction, row.className) : noPolicyLabel;
}

function isAnimalClass(name) {
	return ANIMAL_CLASS_NAMES.includes(name.trim().toLowerCase());
}

export function animalClassNamesOf(classNames) {
	return Array.isArray(classNames)
		? [...new Set(classNames.filter((name) => typeof name === "string" && isAnimalClass(name)))]
		: [];
}

/** null: chưa đọc được model ACTIVE, giữ nguyên quyền thao tác trên camera. */
export function effectiveAnimalPolicy(profile) {
	const names = profile?.model?.classNames;
	if (!Array.isArray(names) || (profile.status && profile.status !== "ACTIVE")) return null;
	const animals = animalClassNamesOf(names);
	if (!animals.length) return { status: "inactive", reason: "Mô hình AI không có lớp động vật." };

	const policies = new Map();
	for (const policy of profile.classPolicies ?? []) {
		const name = policyClassName(policy);
		const action = policy?.action?.trim().toUpperCase();
		if (typeof name === "string" && CLASS_ACTIONS.has(action)) {
			policies.set(name.trim().toLowerCase(), action);
		}
	}
	const actions = new Set(animals.map((name) => policies.get(name.trim().toLowerCase()) ?? DEFAULT_ANIMAL_ACTION));
	if (actions.has("ALERT")) return { status: actions.size === 1 ? "active" : "partial" };

	const label = [...actions].map(classActionLabel).join(" / ");
	return { status: "inactive", reason: `Đang tắt ở cấu hình mô hình AI (Động vật: ${label}).` };
}

/** Nhóm C khi đổi mô hình. Giữ tên lớp gốc để dựng đủ payload từ hai dòng nghiệp vụ. */
export function buildClassPolicyDraft(oldPolicies, newClassNames, oldClassNames = []) {
	const classNames = Array.isArray(newClassNames)
		? [...new Set(newClassNames.filter((name) => typeof name === "string" && name))]
		: [];
	const blocked = !classNames.includes(PERSON_CLASS);
	const previous = new Map((oldPolicies || []).map((policy) => [policyClassName(policy), policy?.action]));
	const rows = [];
	if (!blocked) {
		const previousAction = previous.get(PERSON_CLASS) ?? (oldClassNames.includes(PERSON_CLASS) ? ACTION_EVALUATE_ACCESS : null);
		rows.push({
			className: PERSON_CLASS, classNames: [PERSON_CLASS], label: "Người", action: ACTION_EVALUATE_ACCESS,
			previousAction, locked: true, isNew: previousAction === null,
		});
	}
	const animalNames = animalClassNamesOf(classNames);
	if (animalNames.length > 0) {
		const previousAnimalActions = [...new Set(
			animalClassNamesOf([...previous.keys()]).map((name) => previous.get(name)).filter((action) => CLASS_ACTIONS.has(action)),
		)];
		const previousAction = previousAnimalActions.length === 1 ? previousAnimalActions[0] : null;
		rows.push({
			className: ANIMAL_POLICY_ROW, classNames: animalNames, label: "Động vật", action: previousAction ?? DEFAULT_ANIMAL_ACTION,
			previousAction, locked: false, isNew: previousAnimalActions.length === 0, hasMixedActions: previousAnimalActions.length > 1,
		});
	}
	const oldNames = [...new Set([...oldClassNames, ...previous.keys()])];
	const removed = oldNames.filter((name) =>
		typeof name === "string" && (name === PERSON_CLASS || isAnimalClass(name)) && !classNames.includes(name),
	);
	return { classNames, rows, removed, blocked, blockMessage: blocked ? MODEL_MESSAGES.NO_PERSON : null };
}

/** Dựng bảng chỉnh từng lớp cho mô hình đang chạy khi giao diện bật tùy chọn này. */
export function buildPerClassPolicyDraft(oldPolicies, newClassNames, oldClassNames = []) {
	const names = Array.isArray(newClassNames) ? newClassNames.filter((n) => typeof n === "string" && n) : [];
	const previous = new Map(oldClassNames.map((name) => [name, DEFAULT_NEW_CLASS_ACTION]));
	(oldPolicies || []).forEach((p) => {
		const name = policyClassName(p);
		if (name) previous.set(name, p.action);
	});
	const rows = [];
	const seen = new Set();
	names.forEach((name) => {
		if (seen.has(name)) return;
		seen.add(name);
		const prev = previous.has(name) ? previous.get(name) : null;
		if (name === PERSON_CLASS) {
			rows.push({ className: name, action: ACTION_EVALUATE_ACCESS, previousAction: prev, locked: true, isNew: prev === null });
			return;
		}
		const action = prev !== null && CLASS_ACTIONS.has(prev) ? prev : DEFAULT_NEW_CLASS_ACTION;
		rows.push({ className: name, action, previousAction: prev, locked: false, isNew: prev === null });
	});
	// person lên đầu, các lớp khác giữ thứ tự class_names của model
	rows.sort((a, b) => (a.className === PERSON_CLASS ? -1 : b.className === PERSON_CLASS ? 1 : 0));
	const removed = Array.from(previous.keys()).filter((name) => !seen.has(name));
	const blocked = !seen.has(PERSON_CLASS);
	return { rows, removed, blocked, blockMessage: blocked ? MODEL_MESSAGES.NO_PERSON : null };
}

/** Đổi hành động một lớp (person khoá, hành động lạ bị bỏ qua). */
export function setClassAction(rows, className, action) {
	if (!CLASS_ACTIONS.has(action)) return rows;
	return rows.map((r) => (r.className === className && !r.locked ? { ...r, action } : r));
}

/** class_policies gửi backend: [{class_name, action}] theo tên field của AiProfileService. */
export function toClassPoliciesPayload({ rows, classNames }) {
	if (!classNames) return rows.map((row) => ({ class_name: row.className, action: row.action }));
	const actionByName = new Map(rows.flatMap((row) => row.classNames.map((name) => [name, row.action])));
	return classNames.map((name) => ({ class_name: name, action: actionByName.get(name) ?? DEFAULT_NEW_CLASS_ACTION }));
}

/** imgsz: model mới (chỉ đọc) và ghi chú khi khác model cũ. */
export function imgszChange(oldImgsz, newImgsz) {
	const toNum = (v) => (v === null || v === undefined || v === "" ? null : Number(v));
	const before = toNum(oldImgsz);
	const after = toNum(newImgsz);
	const changed = after !== null && before !== null && after !== before;
	return {
		value: after,
		changed,
		note: changed ? `Mô hình mới dùng ảnh đầu vào ${after} px (mô hình đang chạy ${before} px); hệ thống tự ghi theo mô hình mới.` : null,
	};
}

/**
 * Các dòng thêm vào bảng xác nhận khi đổi model: Model, imgsz (nếu khác), lớp đổi hành động / lớp mới / lớp bỏ.
 * Cùng khung { key, label, current, next } với buildChangeRows của aiProfileHelpers.
 */
export function buildModelChangeRows({ activeModel, newModel, oldPolicies, draft, showClassPolicies = true }) {
	if (!newModel || newModel.id === activeModel?.id) return [];
	const rows = [
		{
			key: "model",
			label: "Mô hình",
			current: modelLabel(activeModel?.name, activeModel?.sha256, activeModel?.name === newModel?.name),
			next: modelLabel(newModel.name, newModel.sha256, activeModel?.name === newModel?.name),
		},
	];
	const imgsz = imgszChange(activeModel?.imgsz, newModel.imgsz);
	if (imgsz.changed) {
		rows.push({ key: "imgsz", label: "Kích thước ảnh đầu vào", current: `${activeModel.imgsz} px`, next: `${newModel.imgsz} px` });
	}
	if (!showClassPolicies) return rows;
	const previous = new Map((oldPolicies || []).map((p) => [policyClassName(p), p.action]));
	(draft?.rows || []).forEach((r) => {
		const currentAction = usesDefaultAnimalAction(r) ? DEFAULT_ANIMAL_ACTION : r.previousAction;
		if (currentAction === r.action) return;
		rows.push({
			key: `class:${r.className}`,
			label: r.label,
			current: currentClassActionLabel(r, "Chưa có"),
			next: classActionLabel(r.action, r.className),
		});
	});
	(draft?.removed || []).forEach((name) => {
		rows.push({ key: `class-removed:${name}`, label: `Lớp "${name}"`, current: classActionLabel(previous.get(name), name), next: "Không có trong mô hình mới" });
	});
	return rows;
}

/**
 * Lỗi theo lớp của VALIDATION_ERROR khi tạo version: data { "classPolicies.<lớp>" | "classPolicies[i]": câu }.
 * @returns {{byClass: Object<string,string>, general: string[]}}
 */
export function classPolicyErrorsOf(fields) {
	const byClass = {};
	const general = [];
	Object.entries(fields || {}).forEach(([key, text]) => {
		if (key.startsWith("classPolicies.")) byClass[key.slice("classPolicies.".length)] = aiDisplayText(String(text));
		else if (key.startsWith("classPolicies[")) general.push(aiDisplayText(String(text)));
	});
	return { byClass, general };
}
