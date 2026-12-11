import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { toast } from "sonner";
import { ErrorState, LoadingState } from "../ui";
import {
	createAiProfileVersion,
	getActiveAiProfile,
	getAiProfileRuntimeStatus,
	getAiProfileVersion,
	listAiProfileVersions,
	republishAiProfile,
	rollbackAiProfileVersion,
} from "../../services/aiProfileService";
import {
	NO_CHANGE_MESSAGE,
	APPLY_STATUS,
	buildChangeRows,
	buildCreatePayload,
	canManageAiProfile,
	initialEditValues,
	isParamModified,
	mapAiProfileError,
	validateParamInputs,
} from "../../utils/aiProfileHelpers";
import { AiProfileActiveCard, AiProfileParamsForm } from "./AiProfileParamsCard";
import AiProfileConfirmDialog from "./AiProfileConfirmDialog";
import { AiProfileRuntimeBanner, AiProfileRuntimePanel, RUNTIME_TABLE_ID } from "./AiProfileRuntimePanel";
import { AiProfileHistoryPanel, AiProfileVersionDetailModal } from "./AiProfileHistoryPanel";
import "../../styles/AiProfile.css";

/** Chu kỳ tự làm mới bảng trạng thái áp dụng khi tab đang mở. */
const RUNTIME_REFRESH_MS = 5000;
const HISTORY_PAGE_SIZE = 10;

const EMPTY_DIALOG = { reason: "", password: "", errors: {}, submitting: false };

/**
 * Các khối AI Profile có version ở đầu tab "AI & Camera": banner lỗi áp dụng, tham số nhận diện, trạng thái áp dụng,
 * lịch sử version. Chỉ gắn khi tab đang mở nên khoảng làm mới trạng thái tự dừng khi rời tab.
 * @param {string} role vai trò người xem; chỉ ADMIN lưu / rollback / gửi lại, FACILITY_MANAGER chỉ xem.
 * @param {number|null} initialVersionNo mở sẵn chi tiết version này (từ liên kết ở chi tiết sự cố)
 */
export default function AiProfileSection({ role, initialVersionNo = null, parts = null }) {
	const canManage = canManageAiProfile(role);

	const [active, setActive] = useState(null);
	const [loading, setLoading] = useState(true);
	const [loadError, setLoadError] = useState(null);
	const [edited, setEdited] = useState({});
	const [fieldErrors, setFieldErrors] = useState({});
	const [formAlert, setFormAlert] = useState(null);

	const [runtime, setRuntime] = useState(null);
	const [republishing, setRepublishing] = useState(false);
	const [now, setNow] = useState(() => Date.now());

	const [history, setHistory] = useState(null);
	const [historyLoading, setHistoryLoading] = useState(false);

	const [saveDialog, setSaveDialog] = useState(null); // { rows } | null
	const [rollbackTarget, setRollbackTarget] = useState(null); // dòng lịch sử | null
	const [dialog, setDialog] = useState(EMPTY_DIALOG);

	const [detail, setDetail] = useState({ open: false, loading: false, data: null, error: null });
	const openedInitialRef = useRef(false);

	const params = useMemo(() => active?.params || [], [active]);
	const paramKeys = useMemo(() => params.map((p) => p.key), [params]);
	const dirty = params.some((p) => isParamModified(p, edited[p.key]));

	const loadActive = useCallback(async () => {
		const data = await getActiveAiProfile();
		setActive(data);
		setEdited(initialEditValues(data?.params));
		setFieldErrors({});
		return data;
	}, []);

	const loadHistory = useCallback(async (pageIndex = 0) => {
		setHistoryLoading(true);
		try {
			setHistory(await listAiProfileVersions({ page: pageIndex, size: HISTORY_PAGE_SIZE }));
		} catch (err) {
			console.error("Lỗi khi tải lịch sử AI Profile:", err);
			toast.error(err?.message || "Không tải được lịch sử version.");
		} finally {
			setHistoryLoading(false);
		}
	}, []);

	const loadRuntime = useCallback(async () => {
		try {
			setRuntime(await getAiProfileRuntimeStatus());
			setNow(Date.now());
		} catch (err) {
			console.error("Lỗi khi tải trạng thái áp dụng AI Profile:", err);
		}
	}, []);

	const reloadAll = useCallback(async () => {
		setFormAlert(null);
		try {
			await Promise.all([loadActive(), loadHistory(0), loadRuntime()]);
		} catch (err) {
			console.error("Lỗi khi tải AI Profile:", err);
			setLoadError(err?.message || "Không tải được AI Profile.");
		}
	}, [loadActive, loadHistory, loadRuntime]);

	useEffect(() => {
		let cancelled = false;
		(async () => {
			setLoading(true);
			setLoadError(null);
			try {
				await Promise.all([loadActive(), loadHistory(0), loadRuntime()]);
			} catch (err) {
				console.error("Lỗi khi tải AI Profile:", err);
				if (!cancelled) setLoadError(err?.message || "Không tải được AI Profile.");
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

	// Đếm giây "Đang chờ v7 (12 s)" mượt hơn chu kỳ 5 s, chỉ chạy khi còn camera PENDING.
	const hasPending = (runtime?.cameras || []).some((c) => c.status === APPLY_STATUS.PENDING);
	useEffect(() => {
		if (!hasPending) return undefined;
		const timer = setInterval(() => setNow(Date.now()), 1000);
		return () => clearInterval(timer);
	}, [hasPending]);

	const openDetail = useCallback(async (versionNo) => {
		setDetail({ open: true, loading: true, data: null, error: null });
		try {
			const data = await getAiProfileVersion(versionNo);
			setDetail({ open: true, loading: false, data, error: null });
		} catch (err) {
			setDetail({ open: true, loading: false, data: null, error: err?.message || "Không tải được chi tiết version." });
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
	};

	const closeDialogs = () => {
		setSaveDialog(null);
		setRollbackTarget(null);
		setDialog(EMPTY_DIALOG);
	};

	const handleSaveClick = () => {
		const errors = validateParamInputs(params, edited);
		setFieldErrors(errors);
		if (Object.keys(errors).length > 0) return;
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

	/** Lỗi từ POST /versions và /rollback → đúng chỗ: ô tham số, ô lý do, ô mật khẩu, banner xung đột. */
	const handleSubmitError = (err) => {
		const mapped = mapAiProfileError(err, paramKeys);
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
				buildCreatePayload({ baseVersionNo: active.versionNo, params, edited, reason: dialog.reason.trim(), password: dialog.password }),
			);
			await finishSuccess(`Đã kích hoạt AI Profile version ${created?.versionNo ?? ""}`.trim());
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
			await finishSuccess(`Đã khôi phục v${rollbackTarget.versionNo} thành version ${created?.versionNo ?? ""}`.trim());
		} catch (err) {
			handleSubmitError(err);
		}
	};

	const handleRepublish = async () => {
		setRepublishing(true);
		try {
			const result = await republishAiProfile();
			if (result?.published === false) toast.warning("Chưa kết nối MQTT, cấu hình chưa được gửi tới thiết bị biên.");
			else toast.success("Đã gửi lại cấu hình AI Profile cho thiết bị biên.");
			await loadRuntime();
		} catch (err) {
			toast.error(err?.message || "Không gửi lại được cấu hình.");
		} finally {
			setRepublishing(false);
		}
	};

	const jumpToRuntimeTable = () => {
		if (typeof document === "undefined") return;
		document.getElementById(RUNTIME_TABLE_ID)?.scrollIntoView({ behavior: "smooth", block: "start" });
	};

	if (loading) return <LoadingState text="Đang tải AI Profile..." />;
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
					<h3 className="aip-block__title">Tham số nhận diện (có version)</h3>
				</div>
				<AiProfileActiveCard active={active} />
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

			{showPart("runtime") && (
			<AiProfileRuntimePanel
				runtime={runtime}
				canManage={canManage}
				republishing={republishing}
				now={now}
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

			<AiProfileConfirmDialog
				isOpen={Boolean(saveDialog)}
				title="Lưu thành version mới"
				intro="Xác nhận các thay đổi tham số dưới đây sẽ được kích hoạt thành version mới và gửi tới thiết bị biên."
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
				title={rollbackTarget ? `Rollback về v${rollbackTarget.versionNo}` : "Rollback"}
				intro={
					rollbackTarget
						? `Tham số của v${rollbackTarget.versionNo} sẽ được khôi phục thành một version mới (version hiện tại v${active.versionNo} không bị xoá).`
						: null
				}
				reason={dialog.reason}
				password={dialog.password}
				errors={dialog.errors}
				submitting={dialog.submitting}
				submitLabel="Rollback"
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
