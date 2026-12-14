import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { toast } from "sonner";
import { ErrorState, LoadingState } from "../ui";
import {
	createAiProfileVersion,
	getActiveAiProfile,
	getAiProfileRuntimeStatus,
	getAiProfileVersion,
	listAiModels,
	listAiProfileVersions,
	republishAiProfile,
	rollbackAiProfileVersion,
} from "../../services/aiProfileService";
import {
	NO_CHANGE_MESSAGE,
	aiDisplayText,
	buildChangeRows,
	buildCreatePayload,
	canManageAiProfile,
	initialEditValues,
	isParamModified,
	mapAiProfileError,
	validateParamInputs,
} from "../../utils/aiProfileHelpers";
import {
	MODEL_MESSAGES,
	buildClassPolicyDraft,
	buildModelChangeRows,
	canSeeModelBlock,
	modelAnchorId,
	setClassAction,
	shouldPollModels,
	startModelPolling,
	toClassPoliciesPayload,
} from "../../utils/aiModelHelpers";
import AiModelPanel, { AiModelSelect } from "./AiModelPanel";
import AiModelSwitchDialog from "./AiModelSwitchDialog";
import { AiProfileActiveCard, AiProfileParamsForm } from "./AiProfileParamsCard";
import AiProfileConfirmDialog from "./AiProfileConfirmDialog";
import { AiProfileRuntimeBanner, AiProfileRuntimePanel, RUNTIME_TABLE_ID } from "./AiProfileRuntimePanel";
import { AiProfileHistoryPanel, AiProfileVersionDetailModal } from "./AiProfileHistoryPanel";
import "../../styles/AiProfile.css";

/** Chu kỳ tự làm mới bảng trạng thái áp dụng khi tab đang mở. */
const RUNTIME_REFRESH_MS = 5000;
const HISTORY_PAGE_SIZE = 10;

const EMPTY_DIALOG = { reason: "", password: "", errors: {}, submitting: false };
/** Chu kỳ tự làm mới danh sách model khi còn model đang chờ edge (CONVERTING / VALIDATING / kiểm tra lại). */

/**
 * Các khối AI Profile có version ở đầu tab "AI & Camera": banner lỗi áp dụng, tham số nhận diện, trạng thái áp dụng,
 * lịch sử version. Chỉ gắn khi tab đang mở nên khoảng làm mới trạng thái tự dừng khi rời tab.
 * @param {string} role vai trò người xem; chỉ ADMIN lưu / rollback / gửi lại, FACILITY_MANAGER chỉ xem.
 * @param {number|null} initialVersionNo mở sẵn chi tiết version này (từ liên kết ở chi tiết sự cố)
 * @param {number|null} maxUploadMb AI_MODEL_MAX_UPLOAD_MB lấy từ danh sách cấu hình hệ thống (G4 P2+P3)
 */
export default function AiProfileSection({ role, initialVersionNo = null, parts = null, modelsTab = false, maxUploadMb = null, modelPollLimit = 0 }) {
	const canManage = canManageAiProfile(role);
	const canLoadModels = canManage && modelsTab;

	const [active, setActive] = useState(null);
	const [loading, setLoading] = useState(true);
	const [loadError, setLoadError] = useState(null);
	const [edited, setEdited] = useState({});
	const [fieldErrors, setFieldErrors] = useState({});
	const [formAlert, setFormAlert] = useState(null);

	const [runtime, setRuntime] = useState(null);
	const [republishing, setRepublishing] = useState(false);

	const [history, setHistory] = useState(null);
	const [historyLoading, setHistoryLoading] = useState(false);

	const [saveDialog, setSaveDialog] = useState(null); // { rows } | null
	const [rollbackTarget, setRollbackTarget] = useState(null); // dòng lịch sử | null
	const [dialog, setDialog] = useState(EMPTY_DIALOG);

	const [detail, setDetail] = useState({ open: false, loading: false, data: null, error: null });
	const openedInitialRef = useRef(false);

	// G4 P2+P3: model AI (chỉ ADMIN), model chọn cho version mới, bước ghép tham số khi đổi model
	const [highlightId, setHighlightId] = useState(null);
	const [models, setModels] = useState([]);
	const [modelsLoading, setModelsLoading] = useState(false);
	const [pollGeneration, setPollGeneration] = useState(0);
	const [selectedModelId, setSelectedModelId] = useState(null);
	const [modelError, setModelError] = useState(null);
	const [switchOpen, setSwitchOpen] = useState(false);
	const [switchState, setSwitchState] = useState(null); // { modelId, keepB, draft, errors } | null

	const params = useMemo(() => active?.params || [], [active]);
	const paramKeys = useMemo(() => params.map((p) => p.key), [params]);
	const activeModel = active?.model || null;
	const newModel = useMemo(
		() => (selectedModelId && selectedModelId !== activeModel?.id ? models.find((m) => m.id === selectedModelId) || null : null),
		[models, selectedModelId, activeModel],
	);
	const modelChanged = Boolean(newModel);
	const dirty = params.some((p) => isParamModified(p, edited[p.key])) || modelChanged;

	const loadActive = useCallback(async () => {
		const data = await getActiveAiProfile();
		setActive(data);
		setEdited(initialEditValues(data?.params));
		setFieldErrors({});
		setSelectedModelId(data?.model?.id || null);
		setModelError(null);
		setSwitchState(null);
		setSwitchOpen(false);
		return data;
	}, []);

	const loadModels = useCallback(async ({ silent = false, signal } = {}) => {
		if (!canLoadModels || signal?.aborted) return;
		if (!silent) setModelsLoading(true);
		try {
			const data = await listAiModels({ signal });
			if (signal?.aborted) return;
			setModels(Array.isArray(data) ? data : []);
		} catch (err) {
			if (signal?.aborted) return;
			console.error("Lỗi khi tải danh sách mô hình AI:", err);
			if (!silent) toast.error(aiDisplayText(err?.message) || "Không tải được danh sách mô hình.");
		} finally {
			if (!silent && !signal?.aborted) setModelsLoading(false);
		}
	}, [canLoadModels]);

	const loadHistory = useCallback(async (pageIndex = 0) => {
		setHistoryLoading(true);
		try {
			setHistory(await listAiProfileVersions({ page: pageIndex, size: HISTORY_PAGE_SIZE }));
		} catch (err) {
			console.error("Lỗi khi tải lịch sử cấu hình AI:", err);
			toast.error(aiDisplayText(err?.message) || "Không tải được lịch sử phiên bản.");
		} finally {
			setHistoryLoading(false);
		}
	}, []);

	const loadRuntime = useCallback(async () => {
		try {
			setRuntime(await getAiProfileRuntimeStatus());
		} catch (err) {
			console.error("Lỗi khi tải trạng thái áp dụng cấu hình AI:", err);
		}
	}, []);

	const reloadAll = useCallback(async () => {
		setFormAlert(null);
		try {
			await Promise.all([loadActive(), loadHistory(0), loadRuntime(), loadModels({ silent: true })]);
		} catch (err) {
			console.error("Lỗi khi tải cấu hình AI:", err);
			setLoadError(aiDisplayText(err?.message) || "Không tải được cấu hình AI.");
		}
	}, [loadActive, loadHistory, loadRuntime, loadModels]);

	useEffect(() => {
		let cancelled = false;
		(async () => {
			setLoading(true);
			setLoadError(null);
			try {
				await Promise.all([loadActive(), loadHistory(0), loadRuntime()]);
			} catch (err) {
				console.error("Lỗi khi tải cấu hình AI:", err);
				if (!cancelled) setLoadError(aiDisplayText(err?.message) || "Không tải được cấu hình AI.");
			} finally {
				if (!cancelled) setLoading(false);
			}
		})();
		return () => {
			cancelled = true;
		};
	}, [loadActive, loadHistory, loadRuntime]);

	// Tự làm mới trạng thái áp dụng mỗi 5 s khi tab đang mở (bỏ qua lúc trình duyệt ẩn tab); cleanup khi rời tab.
	useEffect(() => {
		const timer = setInterval(() => {
			if (typeof document !== "undefined" && document.hidden) return;
			loadRuntime();
		}, RUNTIME_REFRESH_MS);
		return () => clearInterval(timer);
	}, [loadRuntime]);

	// Danh sách model: tải một lần khi mở tab (chỉ ADMIN); lỗi không chặn các khối khác.
	useEffect(() => {
		const controller = new AbortController();
		loadModels({ signal: controller.signal });
		return () => controller.abort();
	}, [loadModels]);

	// Còn model CONVERTING / VALIDATING / đang kiểm tra lại → làm mới mỗi 5 s; hết thì dừng. Rời tab (unmount) thì dừng.
	const pollModels = canLoadModels && shouldPollModels(models);
	useEffect(() => {
		if (!pollModels || !modelPollLimit) return undefined;
		const controller = new AbortController();
		startModelPolling((signal) => loadModels({ silent: true, signal }), modelPollLimit, controller.signal);
		return () => controller.abort();
	}, [pollModels, loadModels, modelPollLimit, pollGeneration]);

	const openDetail = useCallback(async (versionNo) => {
		setDetail({ open: true, loading: true, data: null, error: null });
		try {
			const data = await getAiProfileVersion(versionNo);
			setDetail({ open: true, loading: false, data, error: null });
		} catch (err) {
			setDetail({ open: true, loading: false, data: null, error: aiDisplayText(err?.message) || "Không tải được chi tiết phiên bản." });
		}
	}, []);

	useEffect(() => {
		if (initialVersionNo === null || initialVersionNo === undefined || loading || openedInitialRef.current) return;
		openedInitialRef.current = true;
		openDetail(initialVersionNo);
	}, [initialVersionNo, loading, openDetail]);

	const handleChange = (key, value) => {
		setEdited((prev) => ({ ...prev, [key]: value }));
		setFieldErrors((prev) => {
			if (!prev[key]) return prev;
			const next = { ...prev };
			delete next[key];
			return next;
		});
		setFormAlert(null);
	};

	const handleReset = () => {
		setEdited(initialEditValues(params));
		setFieldErrors({});
		setFormAlert(null);
		setSelectedModelId(activeModel?.id || null);
		setModelError(null);
		setSwitchState(null);
	};

	const closeDialogs = () => {
		setSaveDialog(null);
		setRollbackTarget(null);
		setDialog(EMPTY_DIALOG);
	};

	const jumpTo = (modelId) => {
		setHighlightId(modelId);
		if (typeof document !== "undefined") {
			document.getElementById(modelAnchorId(modelId))?.scrollIntoView({ behavior: "smooth", block: "center" });
		}
	};

	const reloadModels = async () => {
		await loadModels({ silent: true });
		setPollGeneration((generation) => generation + 1);
	};

	const handleSelectModel = (modelId) => {
		setSelectedModelId(modelId || activeModel?.id || null);
		setModelError(null);
		setSwitchState(null);
		setFormAlert(null);
		const target = models.find((model) => model.id === modelId && model.id !== activeModel?.id);
		if (target) openSwitchStep(target, true);
	};

	/** Mở bước ghép tham số: nhóm B mặc định "Giữ giá trị cũ" (trừ ô đã sửa trên form), nhóm C theo lớp của model mới. */
	const openSwitchStep = (target = newModel, reset = false) => {
		setSwitchState((prev) => {
			if (!reset && prev && prev.modelId === target.id) return { ...prev, errors: {} };
			const keepB = {};
			params
				.filter((p) => p.groupCode === "B" && p.editable !== false)
				.forEach((p) => {
					keepB[p.key] = !isParamModified(p, edited[p.key]);
				});
			return {
				modelId: target.id,
				keepB,
				draft: buildClassPolicyDraft(active?.classPolicies, target.classNames, activeModel?.classNames),
				errors: {},
			};
		});
		setSwitchOpen(true);
	};

	const handleToggleKeep = (key, keep) => {
		setSwitchState((prev) => ({ ...prev, keepB: { ...prev.keepB, [key]: keep } }));
		if (keep) {
			const spec = params.find((p) => p.key === key);
			setEdited((prev) => ({ ...prev, [key]: spec?.value === null || spec?.value === undefined ? "" : String(spec.value) }));
		}
	};

	const handleSwitchContinue = () => {
		if (!switchState || switchState.draft.blocked) return;
		const errors = validateParamInputs(params, edited);
		if (Object.keys(errors).length > 0) {
			setSwitchState((prev) => ({ ...prev, errors: { params: errors } }));
			return;
		}
		const rows = [
			...buildModelChangeRows({
				activeModel,
				newModel,
				oldPolicies: active?.classPolicies,
				draftRows: switchState.draft.rows,
			}),
			...buildChangeRows(params, edited),
		];
		setSwitchOpen(false);
		setDialog(EMPTY_DIALOG);
		setSaveDialog({ rows });
	};

	const handleSaveClick = () => {
		const errors = validateParamInputs(params, edited);
		setFieldErrors(errors);
		if (Object.keys(errors).length > 0) return;
		if (modelChanged) {
			openSwitchStep();
			return;
		}
		const rows = buildChangeRows(params, edited);
		if (rows.length === 0) {
			setFormAlert({ kind: "info", message: NO_CHANGE_MESSAGE });
			return;
		}
		setDialog(EMPTY_DIALOG);
		setSaveDialog({ rows });
	};

	const finishSuccess = async (message) => {
		closeDialogs();
		toast.success(message);
		await reloadAll();
	};

	/**
	 * Lỗi từ POST /versions và /rollback → đúng chỗ: ô tham số, ô lý do, ô mật khẩu, banner xung đột;
	 * G4 P2+P3: model không dùng được → dưới ô chọn Model (rollback: trong dialog), lỗi theo lớp → mở lại bước ghép.
	 */
	const handleSubmitError = (err) => {
		const mapped = mapAiProfileError(err, paramKeys, { params, edited });
		if (mapped.kind === "model" || mapped.modelError) {
			if (rollbackTarget) {
				setDialog((prev) => ({
					...prev,
					submitting: false,
					errors: { general: MODEL_MESSAGES.ROLLBACK_MODEL_NOT_USABLE },
				}));
				return;
			}
			closeDialogs();
			setModelError(mapped.modelError || mapped.message);
			loadModels({ silent: true });
			return;
		}
		if (Object.keys(mapped.classPolicyErrors || {}).length > 0 && switchState) {
			closeDialogs();
			setSwitchState((prev) => ({ ...prev, errors: { classes: mapped.classPolicyErrors, general: mapped.message || null } }));
			setSwitchOpen(true);
			return;
		}
		if (mapped.kind === "timingBudget") {
			closeDialogs();
			setFormAlert(mapped);
			return;
		}
		if (mapped.kind === "conflict") {
			closeDialogs();
			setFormAlert({ kind: "conflict", message: mapped.message });
			return;
		}
		if (mapped.kind === "noChange") {
			closeDialogs();
			setFormAlert({ kind: "info", message: mapped.message });
			return;
		}
		if (Object.keys(mapped.paramErrors).length > 0) {
			closeDialogs();
			setFieldErrors(mapped.paramErrors);
			return;
		}
		setDialog((prev) => ({
			...prev,
			submitting: false,
			password: mapped.kind === "password" ? "" : prev.password,
			errors: {
				reason: mapped.reasonError,
				password: mapped.passwordError,
				general: mapped.kind === "password" ? null : mapped.message || null,
			},
		}));
	};

	const handleSubmitSave = async () => {
		setDialog((prev) => ({ ...prev, submitting: true, errors: {} }));
		try {
			const created = await createAiProfileVersion(
				buildCreatePayload({
					baseVersionNo: active.versionNo,
					params,
					edited,
					reason: dialog.reason.trim(),
					password: dialog.password,
					modelId: modelChanged ? newModel.id : null,
					classPolicies: modelChanged && switchState ? toClassPoliciesPayload(switchState.draft.rows) : null,
				}),
			);
			await finishSuccess(`Đã kích hoạt phiên bản ${created?.versionNo ?? ""}`.trim());
		} catch (err) {
			handleSubmitError(err);
		}
	};

	const handleSubmitRollback = async () => {
		setDialog((prev) => ({ ...prev, submitting: true, errors: {} }));
		try {
			const created = await rollbackAiProfileVersion(rollbackTarget.versionNo, {
				baseVersionNo: active.versionNo,
				reason: dialog.reason.trim(),
				password: dialog.password,
			});
			await finishSuccess(`Đã khôi phục phiên bản ${rollbackTarget.versionNo} thành phiên bản ${created?.versionNo ?? ""}`.trim());
		} catch (err) {
			handleSubmitError(err);
		}
	};

	const handleRepublish = async () => {
		setRepublishing(true);
		try {
			const result = await republishAiProfile();
			if (result?.published === false) toast.warning("Chưa kết nối MQTT, cấu hình chưa được gửi tới thiết bị biên.");
			else toast.success("Đã gửi lại cấu hình AI cho thiết bị biên.");
			await loadRuntime();
		} catch (err) {
			toast.error(aiDisplayText(err?.message) || "Không gửi lại được cấu hình.");
		} finally {
			setRepublishing(false);
		}
	};

	const jumpToRuntimeTable = () => {
		if (typeof document === "undefined") return;
		document.getElementById(RUNTIME_TABLE_ID)?.scrollIntoView({ behavior: "smooth", block: "start" });
	};

	if (loading) return <LoadingState text="Đang tải cấu hình AI..." />;
	if (loadError) return <ErrorState message={loadError} onRetry={() => window.location.reload()} />;
	if (!active) return null;

	// parts: phần được hiện theo bộ lọc mục con ("params:A", "params:B", "runtime", "history"); null = tất cả
	const showPart = (part) => !parts || parts.includes(part);
	const paramGroupCodes = parts
		? parts.filter((p) => p.startsWith("params:")).map((p) => p.slice("params:".length))
		: null;
	const showParams = !paramGroupCodes || paramGroupCodes.length > 0;

	return (
		<div className="aip-section" data-testid="aip-section">
			<AiProfileRuntimeBanner runtime={runtime} onJump={jumpToRuntimeTable} />

			{showParams && (
			<div className="aip-block">
				<div className="aip-block__header">
					<h3 className="aip-block__title">Tham số nhận diện</h3>
				</div>
				<AiProfileActiveCard active={active} />
				{canLoadModels && (
					<AiModelSelect
						models={models}
						activeModel={activeModel}
						value={selectedModelId}
						error={modelError}
						onChange={handleSelectModel}
						maxUploadMb={maxUploadMb}
						onReload={reloadModels}
						onJump={jumpTo}
					/>
				)}
				<AiProfileParamsForm
					active={active}
					edited={edited}
					errors={fieldErrors}
					canManage={canManage}
					dirty={dirty}
					alert={formAlert}
					onChange={handleChange}
					onReset={handleReset}
					onSave={handleSaveClick}
					onReload={reloadAll}
					groupCodes={paramGroupCodes}
				/>
			</div>
			)}

			{canLoadModels && canSeeModelBlock(role, parts) && (
				<AiModelPanel
					models={models}
					loading={modelsLoading}
					highlightId={highlightId}
					onReload={reloadModels}
					onJump={jumpTo}
				/>
			)}

			{showPart("runtime") && (
			<AiProfileRuntimePanel
				activeModel={activeModel}
				runtime={runtime}
				canManage={canManage}
				republishing={republishing}
				onRepublish={handleRepublish}
			/>
			)}

			{showPart("history") && (
			<AiProfileHistoryPanel
				page={history}
				role={role}
				loading={historyLoading}
				onPageChange={loadHistory}
				onDetail={openDetail}
				onRollback={(row) => {
					setDialog(EMPTY_DIALOG);
					setRollbackTarget(row);
				}}
			/>
			)}

			{switchState && newModel && (
				<AiModelSwitchDialog
					isOpen={switchOpen}
					activeModel={activeModel}
					newModel={newModel}
					params={params}
					edited={edited}
					keepB={switchState.keepB}
					draft={switchState.draft}
					errors={switchState.errors}
					onToggleKeep={handleToggleKeep}
					onChangeValue={handleChange}
					onChangeAction={(className, action) =>
						setSwitchState((prev) => ({
							...prev,
							draft: { ...prev.draft, rows: setClassAction(prev.draft.rows, className, action) },
							errors: { ...prev.errors, classes: { ...(prev.errors.classes || {}), [className]: null } },
						}))
					}
					onContinue={handleSwitchContinue}
					onClose={() => setSwitchOpen(false)}
				/>
			)}

			<AiProfileConfirmDialog
				isOpen={Boolean(saveDialog)}
				title="Lưu thành phiên bản mới"
				intro={
					modelChanged
						? "Xác nhận đổi mô hình và các thay đổi dưới đây sẽ được kích hoạt thành phiên bản mới và gửi tới thiết bị biên."
						: "Xác nhận các thay đổi tham số dưới đây sẽ được kích hoạt thành phiên bản mới và gửi tới thiết bị biên."
				}
				rows={saveDialog?.rows || []}
				reason={dialog.reason}
				password={dialog.password}
				errors={dialog.errors}
				submitting={dialog.submitting}
				submitLabel="Lưu & kích hoạt"
				onChangeReason={(value) => setDialog((prev) => ({ ...prev, reason: value, errors: { ...prev.errors, reason: null } }))}
				onChangePassword={(value) => setDialog((prev) => ({ ...prev, password: value, errors: { ...prev.errors, password: null } }))}
				onSubmit={handleSubmitSave}
				onClose={closeDialogs}
			/>

			<AiProfileConfirmDialog
				isOpen={Boolean(rollbackTarget)}
				title={rollbackTarget ? `Khôi phục phiên bản ${rollbackTarget.versionNo}` : "Khôi phục phiên bản này"}
				intro="Hệ thống sẽ tạo một phiên bản mới từ cấu hình này."
				reason={dialog.reason}
				password={dialog.password}
				errors={dialog.errors}
				submitting={dialog.submitting}
				submitLabel="Khôi phục phiên bản này"
				onChangeReason={(value) => setDialog((prev) => ({ ...prev, reason: value, errors: { ...prev.errors, reason: null } }))}
				onChangePassword={(value) => setDialog((prev) => ({ ...prev, password: value, errors: { ...prev.errors, password: null } }))}
				onSubmit={handleSubmitRollback}
				onClose={closeDialogs}
			/>

			<AiProfileVersionDetailModal
				isOpen={detail.open}
				detail={detail.data}
				loading={detail.loading}
				error={detail.error}
				onClose={() => setDetail({ open: false, loading: false, data: null, error: null })}
			/>
		</div>
	);
}
