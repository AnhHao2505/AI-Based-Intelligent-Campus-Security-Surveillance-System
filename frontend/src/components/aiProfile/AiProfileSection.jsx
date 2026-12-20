import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { toast } from "sonner";
import { Cpu, Database, Settings } from "lucide-react";
import { ErrorState, LoadingState } from "../ui";
import AiHeroStatusStrip from "./AiHeroStatusStrip";
import AiModelTuningTab from "./AiModelTuningTab";
import AiModelSwitchDialog from "./AiModelSwitchDialog";
import AiModelWarehouseTab from "./AiModelWarehouseTab";
import AiModelOpsHistoryTab from "./AiModelOpsHistoryTab";
import { AiProfileVersionDetailModal } from "./AiProfileHistoryPanel";
import AiProfileReasonDialogs from "./AiProfileReasonDialogs";
import {
	NO_CHANGE_MESSAGE,
	aiDisplayText,
	buildCreatePayload,
	buildRollbackPayload,
	canManageAiProfile,
	initialEditValues,
	isParamModified,
	mapAiProfileError,
	validateParamInputs,
} from "../../utils/aiProfileHelpers";
import {
	canSeeModelBlock,
	classPolicyErrorsOf,
	isModelBusy,
	modelAnchorId,
	setClassAction,
	setClassMinConf,
	shouldPollModels,
	startModelPolling,
} from "../../utils/aiModelHelpers";
import {
	AI_MODEL_TABS,
	buildInlineClassDraft,
	buildUnifiedChangeRows,
	classPoliciesForSave,
	classConfidenceSpec,
	validateClassInputs,
	summarizeRuntimeSync,
} from "../../utils/aiModelUiHelpers";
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
import { useReasonLimits } from "../../hooks/useReasonLimits";
import "../../styles/AiProfile.css";

const EMPTY_DIALOG = { reason: "", submitting: false, errors: {} };
const RUNTIME_REFRESH_MS = 5000;
const AI_PROFILE_PAGE_SIZE = 10;

const TAB_ICONS = {
	tuning: Cpu,
	warehouse: Database,
	ops: Settings,
};

/**
 * Khối quản lý AI Profile theo bố cục 3 tab + Hero Status Strip:
 * - Tab 1 (tuning): Mô hình & Độ nhạy (split 2 cột: model + chính sách đối tượng vs slider conf + imgsz)
 * - Tab 2 (warehouse): Kho mô hình (.onnx dropzone + bảng) & Thiết bị biên (lọc trạng thái + gửi lại)
 * - Tab 3 (ops): Cấu hình vận hành mô hình (opsSlot) + Timeline lịch sử phiên bản
 */
export default function AiProfileSection({
	role,
	initialVersionNo = null,
	parts = null,
	modelsTab = true,
	maxUploadMb = null,
	modelPollLimit = 0,
	opsSlot = null,
}) {
	const canManage = canManageAiProfile(role);
	const canLoadModels = canSeeModelBlock(role, parts) && modelsTab;
	const reasonLimits = useReasonLimits();

	const [activeTab, setActiveTab] = useState(
		initialVersionNo !== null && initialVersionNo !== undefined ? "ops" : "tuning",
	);
	const [active, setActive] = useState(null);
	const [edited, setEdited] = useState({});
	const [fieldErrors, setFieldErrors] = useState({});
	const [formAlert, setFormAlert] = useState(null);
	const [loading, setLoading] = useState(true);
	const [loadError, setLoadError] = useState(null);

	const [models, setModels] = useState([]);
	const [modelsLoading, setModelsLoading] = useState(false);
	const [modelsError, setModelsError] = useState(null);
	const [selectedModelId, setSelectedModelId] = useState(null);
	const [modelError, setModelError] = useState(null);
	const [classDraftState, setClassDraftState] = useState(null);
	const [classErrors, setClassErrors] = useState({});
	const [highlightId, setHighlightId] = useState(null);
	const [pollGeneration, setPollGeneration] = useState(0);

	const [runtime, setRuntime] = useState(null);
	const [republishing, setRepublishing] = useState(false);

	const [historyPage, setHistoryPage] = useState(null);
	const [historyLoading, setHistoryLoading] = useState(false);

	const [detail, setDetail] = useState({ open: false, loading: false, data: null, error: null });
	const [switchKeepB, setSwitchKeepB] = useState(null);
	const [saveDialog, setSaveDialog] = useState(null);
	const [rollbackTarget, setRollbackTarget] = useState(null);
	const [dialog, setDialog] = useState(EMPTY_DIALOG);
	const openedInitialRef = useRef(false);

	const params = useMemo(() => active?.params || [], [active]);
	const paramKeys = useMemo(() => params.map((p) => p.key), [params]);
	const activeModel = active?.model || null;
	const newModel = useMemo(
		() => models.find((m) => m.id === selectedModelId) || activeModel,
		[models, selectedModelId, activeModel],
	);
	const modelChanged = Boolean(
		canLoadModels && selectedModelId && activeModel?.id && selectedModelId !== activeModel.id,
	);

	const classSpec = useMemo(() => classConfidenceSpec(params, edited), [params, edited]);
	const classDraft = useMemo(
		() =>
			buildInlineClassDraft({
				selectedModel: newModel,
				activeModel,
				activePolicies: active?.classPolicies,
				previousDraft: classDraftState,
				spec: classSpec,
			}),
		[newModel, activeModel, active?.classPolicies, classDraftState, classSpec],
	);

	const loadActive = useCallback(async () => {
		setLoading(true);
		setLoadError(null);
		try {
			const data = await getActiveAiProfile();
			setActive(data);
			setEdited(initialEditValues(data?.params || []));
			setFieldErrors({});
			setFormAlert(null);
			setSelectedModelId(data?.model?.id || null);
			setModelError(null);
			setClassDraftState(null);
			setClassErrors({});
		} catch (err) {
			setLoadError(aiDisplayText(err?.message) || "Không tải được cấu hình AI đang hoạt động.");
		} finally {
			setLoading(false);
		}
	}, []);

	const loadRuntime = useCallback(async () => {
		try {
			setRuntime(await getAiProfileRuntimeStatus());
		} catch {
			/* Trạng thái thiết bị tự cập nhật ở nhịp kế tiếp. */
		}
	}, []);

	const loadHistory = useCallback(async (pageNo = 0) => {
		setHistoryLoading(true);
		try {
			setHistoryPage(await listAiProfileVersions({ page: pageNo, size: AI_PROFILE_PAGE_SIZE }));
		} catch {
			setHistoryPage(null);
		} finally {
			setHistoryLoading(false);
		}
	}, []);

	const loadModels = useCallback(
		async ({ silent = false, signal } = {}) => {
			if (!canLoadModels) return;
			if (!silent) setModelsLoading(true);
			setModelsError(null);
			try {
				const list = await listAiModels({ signal });
				if (!signal?.aborted) setModels(list || []);
			} catch (err) {
				if (signal?.aborted) return;
				if (!silent) setModelsError(aiDisplayText(err?.message) || "Không tải được danh sách mô hình.");
			} finally {
				if (!signal?.aborted && !silent) setModelsLoading(false);
			}
		},
		[canLoadModels],
	);

	const reloadAll = useCallback(async () => {
		await Promise.all([loadActive(), loadRuntime(), loadHistory(0), loadModels({ silent: true })]);
	}, [loadActive, loadRuntime, loadHistory, loadModels]);

	useEffect(() => {
		loadActive();
		loadRuntime();
		loadHistory(0);
	}, [loadActive, loadRuntime, loadHistory]);

	useEffect(() => {
		const timer = setInterval(() => {
			if (typeof document !== "undefined" && document.hidden) return;
			loadRuntime();
		}, RUNTIME_REFRESH_MS);
		return () => clearInterval(timer);
	}, [loadRuntime]);

	useEffect(() => {
		const controller = new AbortController();
		loadModels({ signal: controller.signal });
		return () => controller.abort();
	}, [loadModels]);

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

	const handleSelectModel = (modelId) => {
		setSelectedModelId(modelId || activeModel?.id || null);
		setModelError(null);
		setClassDraftState(null);
		setClassErrors({});
		setFormAlert(null);
	};

	const updateClassRows = (names, rows) => {
		if (!canManage) return;
		setClassDraftState({ modelId: newModel.id, rows });
		const changed = new Set(Array.isArray(names) ? names : [names]);
		setClassErrors((prev) => Object.fromEntries(Object.entries(prev).filter(([name]) => !changed.has(name))));
		setFormAlert(null);
	};

	const handleChangeClassAction = (names, action) =>
		updateClassRows(names, setClassAction(classDraft.rows, names, action));
	const handleChangeClassMinConf = (name, value) =>
		updateClassRows(name, setClassMinConf(classDraft.rows, name, value));

	const handleReset = () => {
		setEdited(initialEditValues(params));
		setFieldErrors({});
		setFormAlert(null);
		setSelectedModelId(activeModel?.id || null);
		setModelError(null);
		setClassDraftState(null);
		setClassErrors({});
	};

	const closeDialogs = () => {
		setSwitchKeepB(null);
		setSaveDialog(null);
		setRollbackTarget(null);
		setDialog(EMPTY_DIALOG);
	};

	const jumpToModel = (modelId) => {
		setHighlightId(modelId);
		setActiveTab("warehouse");
		if (typeof document !== "undefined") {
			setTimeout(() => {
				document.getElementById(modelAnchorId(modelId))?.scrollIntoView({ behavior: "smooth", block: "center" });
			}, 60);
		}
	};

	const reloadModels = async () => {
		await loadModels({ silent: true });
		setPollGeneration((generation) => generation + 1);
	};

	const unifiedChanges = useMemo(
		() =>
			buildUnifiedChangeRows({
				activeModel,
				targetModel: newModel,
				activePolicies: active?.classPolicies,
				draft: classDraft,
				params,
				edited,
			}),
		[activeModel, newModel, active?.classPolicies, classDraft, params, edited],
	);

	const openSwitchDialog = () => {
		setSwitchKeepB(Object.fromEntries(params.map((param) => [param.key, !isParamModified(param, edited[param.key])])));
	};

	const openSaveDialog = () => {
		const errors = validateClassInputs(classDraft.rows, classSpec);
		setClassErrors(errors);
		if (Object.keys(errors).length) return;
		setSwitchKeepB(null);
		setDialog(EMPTY_DIALOG);
		setSaveDialog({ rows: unifiedChanges });
	};

	const handleSaveClick = () => {
		const errors = validateParamInputs(params, edited);
		setFieldErrors(errors);
		if (Object.keys(errors).length > 0 || classDraft.blocked) return;
		if (unifiedChanges.length === 0) {
			setFormAlert({ kind: "info", message: NO_CHANGE_MESSAGE });
			return;
		}
		if (modelChanged) {
			openSwitchDialog();
			return;
		}
		openSaveDialog();
	};

	const handleToggleSwitchParam = (key, keep) => {
		setSwitchKeepB((previous) => ({ ...previous, [key]: keep }));
		if (keep) handleChange(key, initialEditValues(params)[key]);
	};

	const handleContinueSwitch = () => {
		const errors = validateParamInputs(params, edited);
		setFieldErrors(errors);
		if (modelChanged && !classDraft.blocked && Object.keys(errors).length === 0) openSaveDialog();
	};

	const finishSuccess = async (message) => {
		closeDialogs();
		toast.success(message);
		await reloadAll();
	};

	const handleSubmitError = (err) => {
		const mapped = mapAiProfileError(err, paramKeys, { params, edited });
		if (mapped.kind === "model" || mapped.modelError) {
			if (rollbackTarget) {
				setDialog((prev) => ({
					...prev,
					submitting: false,
					errors: { general: "Mô hình của phiên bản này không còn dùng được." },
				}));
				return;
			}
			closeDialogs();
			setActiveTab("tuning");
			setModelError(mapped.modelError || mapped.message);
			loadModels({ silent: true });
			return;
		}
		const indexedPolicyErrors = mapped.kind === "validation" ? classPolicyErrorsOf(err?.data?.data).general : [];
		if (Object.keys(mapped.classPolicyErrors).length > 0 || indexedPolicyErrors.length > 0) {
			closeDialogs();
			setActiveTab("tuning");
			setClassErrors(mapped.classPolicyErrors);
			if (modelChanged && !rollbackTarget) openSwitchDialog();
			setFormAlert(mapped.message ? { kind: "error", message: mapped.message } : null);
			return;
		}
		if (mapped.kind === "conflict") {
			closeDialogs();
			setActiveTab("tuning");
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
			setActiveTab("tuning");
			setFieldErrors(mapped.paramErrors);
			return;
		}
		setDialog((prev) => ({
			...prev,
			submitting: false,
			errors: {
				reason: mapped.reasonError,
				general: mapped.message || null,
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
					modelId: modelChanged ? newModel.id : null,
					classPolicies: classPoliciesForSave({ modelChanged, draft: classDraft }),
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
			const created = await rollbackAiProfileVersion(
				rollbackTarget.versionNo,
				buildRollbackPayload({ baseVersionNo: active.versionNo, reason: dialog.reason.trim() }),
			);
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

	const syncSummary = useMemo(() => summarizeRuntimeSync(runtime), [runtime]);
	const busyModelCount = useMemo(() => (models || []).filter(isModelBusy).length, [models]);
	const warehouseBadge = syncSummary.failed + syncSummary.waiting + busyModelCount;

	if (loading && !active) return <LoadingState message="Đang tải cấu hình AI..." />;
	if (loadError) return <ErrorState message={loadError} onRetry={loadActive} />;

	return (
		<div className="aimp-shell" data-testid="aip-section">
			<AiHeroStatusStrip
				active={active}
				runtime={runtime}
				refreshing={loading}
				onRefresh={reloadAll}
				onViewDevices={() => setActiveTab("warehouse")}
			/>

			<nav className="aimp-tabs" role="tablist" aria-label="Chức năng quản lý model AI">
				{AI_MODEL_TABS.map((tab) => {
					const Icon = TAB_ICONS[tab.id];
					const isSelected = activeTab === tab.id;
					return (
						<button
							key={tab.id}
							type="button"
							role="tab"
							aria-selected={isSelected}
							className={`aimp-tab ${isSelected ? "aimp-tab--active" : ""}`}
							onClick={() => setActiveTab(tab.id)}
						>
							{Icon && <Icon size={15} />}
							<span>{tab.label}</span>
							{tab.id === "warehouse" && warehouseBadge > 0 && (
								<span className={`aimp-tab__badge ${syncSummary.failed > 0 ? "aimp-tab__badge--danger" : ""}`}>
									{warehouseBadge}
								</span>
							)}
						</button>
					);
				})}
			</nav>

			{activeTab === "tuning" && (
				<AiModelTuningTab
					activeModel={activeModel}
					selectedModel={newModel}
					models={models}
					canManage={canManage}
					canLoadModels={canLoadModels}
					maxUploadMb={maxUploadMb}
					selectedModelId={selectedModelId}
					modelError={modelError}
					classDraft={classDraft}
					classErrors={classErrors}
					modelChanged={modelChanged}
					params={params}
					edited={edited}
					fieldErrors={fieldErrors}
					formAlert={formAlert}
					isDirty={unifiedChanges.length > 0}
					onSelectModel={handleSelectModel}
					onChangeClassAction={handleChangeClassAction}
					onChangeMinConf={handleChangeClassMinConf}
					onChangeParam={handleChange}
					onReset={handleReset}
					onSave={handleSaveClick}
					onReloadAll={reloadAll}
					onReloadModels={reloadModels}
					onJumpModel={jumpToModel}
				/>
			)}

			{activeTab === "warehouse" && (
				<AiModelWarehouseTab
					canManage={canManage}
					canLoadModels={canLoadModels}
					maxUploadMb={maxUploadMb}
					models={models}
					modelsLoading={modelsLoading}
					modelsError={modelsError}
					highlightId={highlightId}
					runtime={runtime}
					activeModel={activeModel}
					republishing={republishing}
					onJumpModel={jumpToModel}
					onReloadModels={reloadModels}
					onRepublish={handleRepublish}
				/>
			)}

			{activeTab === "ops" && (
				<AiModelOpsHistoryTab
					opsSlot={opsSlot}
					historyPage={historyPage}
					historyLoading={historyLoading}
					params={params}
					role={role}
					onPageChange={(pageNo) => {
						loadHistory(pageNo);
					}}
					onDetail={openDetail}
					onRollback={(target) => {
						setDialog(EMPTY_DIALOG);
						setRollbackTarget(target);
					}}
				/>
			)}

			<AiProfileVersionDetailModal
				isOpen={detail.open}
				detail={detail.data}
				loading={detail.loading}
				error={detail.error}
				onClose={() => setDetail((prev) => ({ ...prev, open: false }))}
			/>

			{modelChanged && switchKeepB !== null && (
				<AiModelSwitchDialog
					isOpen
					activeModel={activeModel}
					newModel={newModel}
					params={params}
					edited={edited}
					keepB={switchKeepB}
					draft={classDraft}
					errors={{ params: fieldErrors, classes: classErrors }}
					onToggleKeep={handleToggleSwitchParam}
					onChangeValue={handleChange}
					onChangeAction={handleChangeClassAction}
					onChangeMinConf={handleChangeClassMinConf}
					onContinue={handleContinueSwitch}
					onClose={closeDialogs}
				/>
			)}

			<AiProfileReasonDialogs
				saveDialog={saveDialog}
				rollbackTarget={rollbackTarget}
				modelChanged={modelChanged}
				dialog={dialog}
				reasonLimits={reasonLimits}
				onChangeReason={(reason) => setDialog((prev) => ({ ...prev, reason, errors: { ...prev.errors, reason: null } }))}
				onSubmitSave={handleSubmitSave}
				onSubmitRollback={handleSubmitRollback}
				onClose={closeDialogs}
			/>
		</div>
	);
}
