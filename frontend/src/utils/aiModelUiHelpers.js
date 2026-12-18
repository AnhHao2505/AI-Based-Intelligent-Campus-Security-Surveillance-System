import {
	buildChangeRows,
	formatParamValue,
	runtimeStatusView,
	versionBadges,
} from "./aiProfileHelpers.js";
import {
	buildClassPolicyDraft,
	buildModelChangeRows,
	buildPerClassPolicyDraft,
	classActionLabel,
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

/** Dựng draft chính sách đối tượng cho model đang chọn (hoặc model đang chạy). */
export function buildInlineClassDraft({
	selectedModel,
	activeModel,
	activePolicies,
	previousDraft = null,
}) {
	const target = selectedModel || activeModel;
	if (!target) {
		return { rows: [], removed: [], blocked: false, blockMessage: null };
	}
	const switching = target.id !== activeModel?.id;
	const classNames = Array.isArray(target.classNames)
		? target.classNames
		: switching ? [] : (activePolicies || [])
				.map((p) => p?.class_name ?? p?.className)
				.filter(Boolean);
	const buildDraft = switching ? buildClassPolicyDraft : buildPerClassPolicyDraft;
	const draft = buildDraft(
		activePolicies,
		classNames,
		activeModel?.classNames || [],
	);
	if (previousDraft?.modelId === target.id && Array.isArray(previousDraft.rows)) {
		const prevMap = new Map(
			previousDraft.rows.map((row) => [row.className, row.action]),
		);
		draft.rows = draft.rows.map((row) => {
			if (row.locked || !prevMap.has(row.className)) return row;
			return { ...row, action: prevMap.get(row.className) };
		});
	}
	return draft;
}

/** So sánh chính sách đối tượng đang chỉnh với version ACTIVE. */
export function hasPolicyChanges(draftRows = [], activePolicies = []) {
	const prevMap = new Map(
		(activePolicies || []).map((p) => [
			p?.class_name ?? p?.className,
			p?.action,
		]),
	);
	return draftRows.some((row) => prevMap.get(row.className) !== row.action);
}

/** Chỉ gửi chính sách khi đổi mô hình hoặc khi bảng chỉnh chính sách được bật. */
export function classPoliciesForSave({ modelChanged, showClassPolicies, draft, activePolicies }) {
	if (!modelChanged && !(showClassPolicies && hasPolicyChanges(draft.rows, activePolicies))) {
		return null;
	}
	return toClassPoliciesPayload(draft);
}

/** Dòng tóm tắt thay đổi dùng cho hộp thoại xác nhận (gộp param + model + class policies). */
export function buildUnifiedChangeRows({
	activeModel,
	targetModel,
	activePolicies,
	draft,
	params,
	edited,
	showClassPolicies = true,
}) {
	const paramRows = buildChangeRows(params, edited);
	if (targetModel && activeModel && targetModel.id !== activeModel.id) {
		const modelRows = buildModelChangeRows({
			activeModel,
			newModel: targetModel,
			oldPolicies: activePolicies,
			draft,
			showClassPolicies,
		});
		return [...modelRows, ...paramRows];
	}
	if (!showClassPolicies) return paramRows;

	const prevMap = new Map(
		(activePolicies || []).map((p) => [p?.class_name ?? p?.className, p?.action]),
	);
	const classRows = (draft?.rows || [])
		.filter((row) => prevMap.get(row.className) !== row.action)
		.map((row) => ({
			key: `class:${row.className}`,
			label: `Lớp "${row.className}"`,
			current: prevMap.has(row.className)
				? classActionLabel(prevMap.get(row.className), row.className)
				: "Chưa có",
			next: classActionLabel(row.action, row.className),
		}));
	return [...classRows, ...paramRows];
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
