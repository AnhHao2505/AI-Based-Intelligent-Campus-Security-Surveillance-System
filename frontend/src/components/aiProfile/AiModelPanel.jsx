import React, { useId, useState } from "react";
import { toast } from "sonner";
import { AlertCircle, AlertTriangle, Link2, RefreshCw, Trash2, Upload } from "lucide-react";
import { Badge, Button, Input, Modal, Select, Table } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { deleteAiModel, revalidateAiModel, uploadAiModel } from "../../services/aiProfileService";
import {
	AI_MODEL_STATUS,
	ONNX_RECOMMENDATION,
	UPLOAD_ACCEPT,
	canDeleteModel,
	canRevalidateModel,
	formatBytes,
	formatInferMs,
	isModelBusy,
	isPtFile,
	lastCheckView,
	mapAiModelError,
	modelAnchorId,
	modelStatusView,
	selectableModelOptions,
	shortHash,
	validateUploadInput,
} from "../../utils/aiModelHelpers";
import "../../styles/AiProfile.css";

const MODEL_PANEL_ID = "aim-model-panel";

function ModelJumpLink({ modelId, label, onJump }) {
	if (!modelId) return null;
	return (
		<button type="button" className="aim-link" onClick={() => onJump?.(modelId)} data-testid="aim-jump-link">
			<Link2 size={12} />
			<span>{label}</span>
		</button>
	);
}

/**
 * Bảng model AI: tên, định dạng, trạng thái (badge), số lớp, imgsz, thời gian chạy 1 khung, số version dùng / đang chạy,
 * kết quả kiểm tra gần nhất (FAILED = cảnh báo vàng). Nút Kiểm tra lại / Xoá theo trạng thái (BUILT_IN không có nút xoá).
 */
export function AiModelList({ models, loading = false, highlightId = null, actingId = null, onRevalidate, onDelete, onJump }) {
	const byId = new Map((models || []).map((m) => [m.id, m]));
	const columns = [
		{
			key: "name",
			title: "Model",
			render: (_v, m) => (
				<div
					id={modelAnchorId(m.id)}
					className={`aim-name ${highlightId === m.id ? "aim-name--highlight" : ""}`}
					data-model-id={m.id}
				>
					<strong>{m.name}</strong>
					<span className="aim-muted aim-mono" title={m.sha256 || undefined}>
						{shortHash(m.sha256)} · {formatBytes(m.sizeBytes)}
					</span>
					{m.note && <span className="aim-muted">{m.note}</span>}
					{m.sourceModelId && byId.has(m.sourceModelId) && (
						<ModelJumpLink modelId={m.sourceModelId} label={`Chuyển từ ${byId.get(m.sourceModelId).name}`} onJump={onJump} />
					)}
				</div>
			),
		},
		{ key: "format", title: "Định dạng", render: (v) => (v ? `.${String(v).toLowerCase()}` : "—") },
		{
			key: "status",
			title: "Trạng thái",
			render: (_v, m) => {
				const view = modelStatusView(m.status);
				return (
					<div className="aim-status">
						<Badge variant={view.variant} dot data-status={m.status}>
							{view.label}
						</Badge>
						{m.rpcPending && m.status !== AI_MODEL_STATUS.CONVERTING && m.status !== AI_MODEL_STATUS.VALIDATING && (
							<span className="aim-muted">Đang kiểm tra lại{m.rpcEdgeId ? ` trên ${m.rpcEdgeId}` : ""}</span>
						)}
						{(m.status === AI_MODEL_STATUS.CONVERTING || m.status === AI_MODEL_STATUS.VALIDATING) && m.rpcEdgeId && (
							<span className="aim-muted">Thiết bị biên {m.rpcEdgeId}</span>
						)}
						{m.status === AI_MODEL_STATUS.REJECTED && m.rejectReason && (
							<span className="aip-error-text" data-testid="aim-reject-reason">
								Lý do: {m.rejectReason}
							</span>
						)}
						{m.convertedModelId && (
							<ModelJumpLink
								modelId={m.convertedModelId}
								label={`Bản .onnx: ${byId.get(m.convertedModelId)?.name || shortHash(m.convertedModelId)}`}
								onJump={onJump}
							/>
						)}
					</div>
				);
			},
		},
		{
			key: "classNames",
			title: "Số lớp",
			render: (v) => (Array.isArray(v) ? <span title={v.join(", ")}>{v.length}</span> : "—"),
		},
		{ key: "imgsz", title: "imgsz", render: (v) => (v ? `${v} px` : "—") },
		{ key: "inferMs", title: "Thời gian 1 khung", render: (v) => formatInferMs(v) },
		{ key: "uploadedByName", title: "Người tải lên", render: (value) => value || "—" },
		{
			key: "createdAt",
			title: "Thời điểm tải lên",
			render: (value) => (value ? formatDateTime(value, true) : "—"),
		},
		{
			key: "versionCount",
			title: "Version dùng",
			render: (v, m) => (
				<span className="aip-badges">
					<span>{v ?? 0}</span>
					{m.usedByActiveVersion && <Badge variant="success">Đang chạy</Badge>}
				</span>
			),
		},
		{
			key: "lastCheckStatus",
			title: "Kiểm tra gần nhất",
			render: (_v, m) => {
				const check = lastCheckView(m);
				if (!check) return "—";
				return (
					<div className={`aim-check aim-check--${check.tone}`} data-testid="aim-last-check" data-tone={check.tone}>
						<span className="aim-check__label">
							{check.tone === "warning" && <AlertTriangle size={12} />}
							{check.label}
						</span>
						{check.message && <span className="aim-check__message">{check.message}</span>}
						<span className="aim-muted">
							{check.edgeId || "—"}
							{check.at ? ` · ${formatDateTime(check.at, true)}` : ""}
						</span>
					</div>
				);
			},
		},
		{
			key: "actions",
			title: "",
			mobileLabel: false,
			render: (_v, m) => (
				<span className="aip-row-actions">
					{canRevalidateModel(m) && (
						<Button
							variant="outline"
							size="sm"
							icon={<RefreshCw size={14} />}
							loading={actingId === m.id}
							disabled={Boolean(actingId)}
							onClick={() => onRevalidate?.(m)}
						>
							Kiểm tra lại
						</Button>
					)}
					{canDeleteModel(m) && (
						<Button
							variant="ghost"
							size="sm"
							icon={<Trash2 size={14} />}
							disabled={Boolean(actingId)}
							onClick={() => onDelete?.(m)}
						>
							Xoá
						</Button>
					)}
				</span>
			),
		},
	];
	return <Table columns={columns} data={models || []} rowKey="id" loading={loading} emptyText="Chưa có model nào" />;
}

/** Hộp thoại tải model lên: chọn file .onnx / .pt, tên, ghi chú; dòng khuyến nghị .onnx luôn hiện. */
export function AiModelUploadDialog({
	isOpen,
	maxUploadMb = null,
	file = null,
	name = "",
	note = "",
	errors = {},
	duplicate = null,
	submitting = false,
	progress = null,
	onChangeFile,
	onChangeName,
	onChangeNote,
	onSubmit,
	onClose,
	onJump,
}) {
	const fileId = useId();
	const noteId = useId();
	return (
		<Modal
			isOpen={isOpen}
			onClose={submitting ? undefined : onClose}
			title="Tải model lên"
			icon={Upload}
			size="md"
			footer={
				<>
					<Button variant="secondary" onClick={onClose} disabled={submitting}>
						Hủy
					</Button>
					<Button variant="primary" onClick={onSubmit} loading={submitting}>
						Tải lên
					</Button>
				</>
			}
		>
			<form
				className="aip-dialog"
				data-testid="aim-upload-dialog"
				onSubmit={(e) => {
					e.preventDefault();
					onSubmit?.();
				}}
			>
				<div className={`aip-field ${errors.file ? "aip-field--error" : ""}`}>
					<label htmlFor={fileId} className="aip-field__label">
						File model (.onnx hoặc .pt) <span className="aip-field__required">*</span>
					</label>
					<input
						id={fileId}
						type="file"
						accept={UPLOAD_ACCEPT}
						className="aim-file-input"
						disabled={submitting}
						onChange={(e) => onChangeFile?.(e.target.files?.[0] || null)}
						aria-invalid={Boolean(errors.file)}
					/>
					<p className="aim-hint" data-testid="aim-onnx-hint">
						{ONNX_RECOMMENDATION}
					</p>
					<p className="aim-muted" data-testid="aim-size-limit">
						{maxUploadMb ? `Dung lượng tối đa: ${maxUploadMb} MB (theo cấu hình hệ thống).` : "Dung lượng tối đa theo cấu hình hệ thống."}
					</p>
					{file && (
						<p className="aim-muted">
							Đã chọn: {file.name} ({formatBytes(file.size)})
							{isPtFile(file) ? " · sẽ được chuyển sang .onnx" : ""}
						</p>
					)}
					{errors.file && <p className="aip-field__error">{errors.file}</p>}
				</div>

				<Input
					label="Tên model"
					value={name}
					placeholder="Để trống: lấy theo tên file"
					onChange={(e) => onChangeName?.(e.target.value)}
					error={errors.name}
					disabled={submitting}
				/>

				<div className={`aip-field ${errors.note ? "aip-field--error" : ""}`}>
					<label htmlFor={noteId} className="aip-field__label">
						Ghi chú
					</label>
					<textarea
						id={noteId}
						className="aip-textarea"
						rows={2}
						value={note}
						onChange={(e) => onChangeNote?.(e.target.value)}
						disabled={submitting}
					/>
					{errors.note && <p className="aip-field__error">{errors.note}</p>}
				</div>

				{submitting && (
					<label className="aim-upload-progress">
						{progress === 100 ? "Đang chờ máy chủ xử lý…" : `Đang tải lên${progress === null ? "…" : ` ${progress}%`}`}
						<progress max="100" value={progress ?? undefined} />
					</label>
				)}
				{errors.general && (
					<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aim-upload-error">
						<AlertCircle size={18} className="syscfg-alert__icon" />
						<span className="syscfg-alert__text">
							{errors.general}
							{duplicate?.id && (
								<>
									{" "}
									<ModelJumpLink
										modelId={duplicate.id}
										label={`Xem model cũ${duplicate.name ? `: ${duplicate.name}` : ""}`}
										onJump={onJump}
									/>
								</>
							)}
						</span>
					</div>
				)}
			</form>
		</Modal>
	);
}

/** Hộp thoại xác nhận xoá model; lỗi (đang được version dùng, đang chờ edge...) hiện ngay trong hộp thoại. */
export function AiModelDeleteDialog({ model, submitting = false, error = null, onConfirm, onClose }) {
	return (
		<Modal
			isOpen={Boolean(model)}
			onClose={submitting ? undefined : onClose}
			title="Xoá model"
			icon={Trash2}
			size="sm"
			footer={
				<>
					<Button variant="secondary" onClick={onClose} disabled={submitting}>
						Hủy
					</Button>
					<Button variant="danger" onClick={onConfirm} loading={submitting}>
						Xoá
					</Button>
				</>
			}
		>
			<div className="aip-dialog" data-testid="aim-delete-dialog">
				<p className="aip-dialog__intro">
					Xoá model <strong>{model?.name}</strong> ({shortHash(model?.sha256)})? File model sẽ bị gỡ khỏi kho lưu trữ; dòng
					model vẫn được giữ cho lịch sử.
				</p>
				{error && (
					<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aim-delete-error">
						<AlertCircle size={18} className="syscfg-alert__icon" />
						<span className="syscfg-alert__text">{error}</span>
					</div>
				)}
			</div>
		</Modal>
	);
}

/** Ô chọn model cho version mới (chỉ model VALIDATED / BUILT_IN; mặc định model đang chạy). */
export function AiModelSelect({ models, activeModel, value, error = null, disabled = false, onChange }) {
	const options = selectableModelOptions(models, activeModel);
	return (
		<div className="aim-select" data-testid="aim-model-select">
			<Select
				label="Model"
				name="aiProfileModel"
				value={value || ""}
				options={options}
				error={error || undefined}
				disabled={disabled || options.length === 0}
				hint="Chỉ chọn được model đã kiểm tra đạt hoặc model dựng sẵn. Đổi model sẽ có bước ghép tham số trước khi lưu."
				onChange={(e) => onChange?.(e.target.value)}
			/>
		</div>
	);
}

const EMPTY_UPLOAD = { open: false, file: null, name: "", note: "", errors: {}, duplicate: null, submitting: false };

/**
 * Khối "Model" (chỉ ADMIN): danh sách model, tải lên, kiểm tra lại, xoá. Dữ liệu và chu kỳ làm mới 5 s nằm ở
 * AiProfileSection (dùng chung với ô chọn model); khối này gọi onReload sau mỗi thao tác.
 */
export default function AiModelPanel({ models, loading = false, maxUploadMb = null, onReload }) {
	const [upload, setUpload] = useState(EMPTY_UPLOAD);
	const [deleteState, setDeleteState] = useState({ model: null, submitting: false, error: null });
	const [actingId, setActingId] = useState(null);
	const [highlightId, setHighlightId] = useState(null);

	const jumpTo = (modelId) => {
		setUpload(EMPTY_UPLOAD);
		setHighlightId(modelId);
		if (typeof document !== "undefined") {
			document.getElementById(modelAnchorId(modelId))?.scrollIntoView({ behavior: "smooth", block: "center" });
		}
	};

	const handleUpload = async () => {
		if (upload.submitting) return;
		const clientErrors = validateUploadInput({ file: upload.file, maxMb: maxUploadMb });
		if (Object.keys(clientErrors).length > 0) {
			setUpload((prev) => ({ ...prev, errors: clientErrors, duplicate: null }));
			return;
		}
		setUpload((prev) => ({ ...prev, submitting: true, progress: null, errors: {}, duplicate: null }));
		try {
			const result = await uploadAiModel({
				file: upload.file,
				name: upload.name,
				note: upload.note,
				onProgress: (progress) => setUpload((prev) => ({ ...prev, progress })),
			});
			setUpload(EMPTY_UPLOAD);
			if (result?.rpcDispatched === false) toast.warning(result?._message || "Đã tải model lên, chưa có thiết bị biên trực tuyến để kiểm tra.");
			else toast.success(result?._message || "Đã tải model lên.");
			await onReload?.();
		} catch (err) {
			const mapped = mapAiModelError(err);
			setUpload((prev) => ({
				...prev,
				submitting: false,
				errors: { ...mapped.fieldErrors, general: mapped.message || null },
				duplicate: mapped.kind === "duplicate" ? { id: mapped.linkModelId, name: mapped.linkModelName } : null,
			}));
		}
	};

	const handleRevalidate = async (model) => {
		setActingId(model.id);
		try {
			const result = await revalidateAiModel(model.id);
			toast.success(result?._message || "Đã gửi lệnh kiểm tra model cho thiết bị biên.");
			await onReload?.();
		} catch (err) {
			const mapped = mapAiModelError(err, { model });
			toast.error(mapped.message);
			if (mapped.linkModelId) jumpTo(mapped.linkModelId);
			if (mapped.kind === "busy" || mapped.kind === "retired") await onReload?.();
		} finally {
			setActingId(null);
		}
	};

	const handleDelete = async () => {
		const model = deleteState.model;
		setDeleteState((prev) => ({ ...prev, submitting: true, error: null }));
		try {
			await deleteAiModel(model.id);
			setDeleteState({ model: null, submitting: false, error: null });
			toast.success(`Đã xoá model ${model.name}.`);
			await onReload?.();
		} catch (err) {
			const mapped = mapAiModelError(err, { model });
			setDeleteState((prev) => ({ ...prev, submitting: false, error: mapped.message }));
		}
	};

	const busyCount = (models || []).filter(isModelBusy).length;

	return (
		<div id={MODEL_PANEL_ID} className="aip-block" data-testid="aim-model-panel">
			<div className="aip-block__header">
				<h3 className="aip-block__title">Model</h3>
				<Button variant="primary" size="sm" icon={<Upload size={14} />} onClick={() => setUpload({ ...EMPTY_UPLOAD, open: true })}>
					Tải model lên
				</Button>
				<Button variant="outline" size="sm" onClick={onReload}>Làm mới</Button>
			</div>
			{busyCount > 0 && (
				<p className="aim-muted" data-testid="aim-polling-note">
					{busyCount} model đang chờ thiết bị biên xử lý; danh sách tự làm mới trong thời gian theo dõi.
				</p>
			)}
			<AiModelList
				models={models}
				loading={loading}
				highlightId={highlightId}
				actingId={actingId}
				onRevalidate={handleRevalidate}
				onDelete={(model) => setDeleteState({ model, submitting: false, error: null })}
				onJump={jumpTo}
			/>

			<AiModelUploadDialog
				isOpen={upload.open}
				maxUploadMb={maxUploadMb}
				file={upload.file}
				name={upload.name}
				note={upload.note}
				errors={upload.errors}
				duplicate={upload.duplicate}
				submitting={upload.submitting}
				progress={upload.progress}
				onChangeFile={(file) => setUpload((prev) => ({ ...prev, file, errors: { ...prev.errors, file: null, general: null }, duplicate: null }))}
				onChangeName={(name) => setUpload((prev) => ({ ...prev, name, errors: { ...prev.errors, name: null } }))}
				onChangeNote={(note) => setUpload((prev) => ({ ...prev, note, errors: { ...prev.errors, note: null } }))}
				onSubmit={handleUpload}
				onClose={() => setUpload(EMPTY_UPLOAD)}
				onJump={jumpTo}
			/>

			<AiModelDeleteDialog
				model={deleteState.model}
				submitting={deleteState.submitting}
				error={deleteState.error}
				onConfirm={handleDelete}
				onClose={() => setDeleteState({ model: null, submitting: false, error: null })}
			/>
		</div>
	);
}
