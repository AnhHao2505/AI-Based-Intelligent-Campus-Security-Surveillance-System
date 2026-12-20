import { normalizeSearchText } from "./systemConfigHelpers.js";
import {
	buildChangeRows,
	formatParamValue,
	runtimeStatusView,
	versionBadges,
} from "./aiProfileHelpers.js";
import {
	buildClassPolicyDraft,
	buildModelChangeRows,
	buildClassChangeRows,
	confidenceNumber,
	isClassChanged,
	toClassPoliciesPayload,
} from "./aiModelHelpers.js";

/** Khóa cấu hình thuộc khối Cấu hình vận hành mô hình. */
export const AI_MODEL_OPS_GROUP = "AI_MODEL";

/** 3 tab nội bộ trong trang Quản lý model AI. */
export const AI_MODEL_TABS = [
	{ id: "tuning", label: "Mô hình & Độ nhạy" },
	{ id: "warehouse", label: "Kho mô hình & Thiết bị biên" },
	{ id: "ops", label: "Vận hành & Lịch sử" },
];

export const RUNTIME_FILTERS = [
	{ id: "ALL", label: "Tất cả" },
	{ id: "WAITING", label: "Đang chờ" },
	{ id: "FAILED", label: "Lỗi" },
];

/** Tổng hợp tỷ lệ camera đồng bộ cấu hình AI cho Hero Status Strip. */
export function summarizeRuntimeSync(runtime) {
	const cameras = Array.isArray(runtime?.cameras) ? runtime.cameras : [];
	const ctx = {
		activeVersionNo: runtime?.activeVersionNo,
		applyTimeoutSeconds: runtime?.applyTimeoutSeconds,
	};
	let applied = 0;
	let failed = 0;
	let waiting = 0;

	cameras.forEach((cam) => {
		const view = runtimeStatusView(cam, ctx);
		if (view.tone === "success") applied += 1;
		else if (view.tone === "danger") failed += 1;
		else waiting += 1;
	});

	const total = cameras.length;
	const pct = total > 0 ? Math.round((applied / total) * 100) : 100;
	const tone =
		failed > 0
			? "danger"
			: waiting > 0
				? "warning"
				: total > 0
					? "success"
					: "neutral";

	let headline = "Chưa có camera hoạt động";
	if (total > 0) {
		if (failed > 0) {
			headline = `${applied}/${total} camera ổn định · ${failed} lỗi`;
		} else if (waiting > 0) {
			headline = `${applied}/${total} camera ổn định · ${waiting} đang đồng bộ`;
		} else {
			headline = `${applied}/${total} camera đang chạy ổn định`;
		}
	}

	return { total, applied, waiting, failed, pct, tone, headline };
}

/** Lọc danh sách camera runtime theo trạng thái (ALL / WAITING / FAILED) kèm bộ đếm. */
export function filterRuntimeCameras(runtime, filter = "ALL") {
	const cameras = Array.isArray(runtime?.cameras) ? runtime.cameras : [];
	const ctx = {
		activeVersionNo: runtime?.activeVersionNo,
		applyTimeoutSeconds: runtime?.applyTimeoutSeconds,
	};
	const counts = { ALL: cameras.length, WAITING: 0, FAILED: 0 };
	const list = [];

	cameras.forEach((cam) => {
		const view = runtimeStatusView(cam, ctx);
		const bucket =
			view.tone === "danger"
				? "FAILED"
				: view.tone === "success"
					? "APPLIED"
					: "WAITING";
		if (bucket === "FAILED") counts.FAILED += 1;
		else if (bucket === "WAITING") counts.WAITING += 1;
		if (filter === "ALL" || bucket === filter) list.push(cam);
	});

	return { cameras: list, counts };
}

export function classConfidenceSpec(params = [], edited = {}) {
	const spec = params.find((param) => param.key === "animal_detection_confidence");
	if (!spec) return null;
	const min = confidenceNumber(spec.minValue);
	const max = confidenceNumber(spec.maxValue);
	const initial = confidenceNumber(spec.value);
	if (min == null || max == null || initial == null || min > max) return null;
	const value = confidenceNumber(edited[spec.key]);
	return { min, max, initial, value: value != null && value >= min && value <= max ? value : initial };
}

export function buildInlineClassDraft({ selectedModel, activeModel, activePolicies, previousDraft, spec }) {
	const target = selectedModel || activeModel;
	if (!target) return { rows: [], removed: [], blocked: false, blockMessage: null };
	const oldNames = activeModel?.classNames ?? (activePolicies || []).map((p) => p.class_name ?? p.className);
	const names = target.classNames ?? (target.id === activeModel?.id ? oldNames : []);
	const draft = buildClassPolicyDraft(activePolicies, names, oldNames, spec?.initial);
	const previous = new Map(previousDraft?.rows && previousDraft.modelId === target.id
		? previousDraft.rows.map((row) => [row.className, row]) : []);
	const rows = draft.rows.map((row) => {
		if (row.locked) return row;
		const saved = previous.get(row.className);
		const usesDefault = saved?.usesDefault ?? row.usesDefault;
		const minConf = usesDefault ? spec?.value ?? row.minConf : saved?.minConf ?? row.minConf;
		return { ...row, action: saved?.action ?? row.action, minConf, usesDefault };
	});
	return { ...draft, rows };
}

export function classPickerView(rows, query = "", filter = "all") {
	const term = normalizeSearchText(query.trim());
	const others = rows.filter((row) => !row.locked);
	const detected = others.filter((row) => row.action === "ALERT");
	const animals = others.filter((row) => row.isAnimal);
	const groups = { all: others, detected, animals };
	const visible = groups[filter].filter((row) => normalizeSearchText(row.className).includes(term));
	return { person: rows.find((row) => row.locked), others, detected, animals, visible };
}

export function validateClassInputs(rows, spec) {
	const errors = [];
	for (const row of rows) {
		if (row.action !== "ALERT") continue;
		const n = confidenceNumber(row.minConf);
		if (!spec) errors.push([row.className, "Thiếu thông số độ nhạy động vật. Hãy tải lại cấu hình."]);
		else if (n == null || n < spec.min || n > spec.max) {
			errors.push([row.className, `Độ nhạy của lớp ${row.className} phải từ ${spec.min} đến ${spec.max}.`]);
		}
	}
	return Object.fromEntries(errors);
}

export function hasPolicyChanges(rows = []) {
	return rows.some(isClassChanged);
}

export function classPoliciesForSave({ modelChanged, draft }) {
	return modelChanged || hasPolicyChanges(draft.rows) ? toClassPoliciesPayload(draft) : null;
}

export function buildUnifiedChangeRows({ activeModel, targetModel, activePolicies, draft, params, edited }) {
	const classRows = targetModel && activeModel && targetModel.id !== activeModel.id
		? buildModelChangeRows({ activeModel, newModel: targetModel, oldPolicies: activePolicies, draft })
		: buildClassChangeRows(draft?.rows);
	return [...classRows, ...buildChangeRows(params, edited)];
}

/** Nhãn trực quan 2 đầu thanh kéo độ nhạy. */
export function sensitivityRangeLabels(paramKey) {
	if (paramKey === "animal_detection_confidence") {
		return {
			left: "Nhạy cao (bắt động vật nhỏ)",
			right: "Chặt hơn (ít báo nhầm)",
		};
	}
	return {
		left: "Nhạy cao (ít bỏ sót)",
		right: "Chặt hơn (ít báo nhầm)",
	};
}

/** Tạo dữ liệu timeline lịch sử phiên bản kèm highlight khác biệt so với mốc kế trước. */
export function buildHistoryTimelineRows(versions = [], paramSpecs = []) {
	const list = Array.isArray(versions) ? versions : [];
	const specByKey = new Map((paramSpecs || []).map((spec) => [spec.key, spec]));

	return list.map((row, idx) => {
		const prev = idx + 1 < list.length ? list[idx + 1] : null;
		const highlights = [];

		if (prev && row.modelName && prev.modelName && prev.modelName !== row.modelName) {
			highlights.push({
				key: "model",
				text: `Đổi mô hình: ${prev.modelName} → ${row.modelName}`,
			});
		}

		if (prev?.params && row?.params) {
			const keys = new Set([
				...Object.keys(prev.params),
				...Object.keys(row.params),
			]);
			keys.forEach((key) => {
				const oldVal = prev.params[key];
				const newVal = row.params[key];
				if (oldVal === newVal || Number(oldVal) === Number(newVal)) return;
				const spec = specByKey.get(key);
				const label = spec?.label || key;
				highlights.push({
					key,
					text: `${label}: ${formatParamValue(oldVal, spec?.unit)} → ${formatParamValue(newVal, spec?.unit)}`,
				});
			});
		}

		return {
			row,
			badges: versionBadges(row),
			highlights,
		};
	});
}
