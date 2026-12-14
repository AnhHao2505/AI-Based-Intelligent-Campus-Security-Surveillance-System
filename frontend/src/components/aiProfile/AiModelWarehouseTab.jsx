import React, { useId, useRef, useState } from "react";
import { toast } from "sonner";
import { AlertCircle, CloudUpload, FileCode2, Link2, Upload, X } from "lucide-react";
import { Button, Input } from "../ui";
import AiModelPanel from "./AiModelPanel";
import { AiProfileRuntimePanel } from "./AiProfileRuntimePanel";
import { aiDisplayText } from "../../utils/aiProfileHelpers";
import { uploadAiModel } from "../../services/aiProfileService";
import {
	ONNX_RECOMMENDATION,
	UPLOAD_ACCEPT,
	formatBytes,
	isPtFile,
	mapAiModelError,
	validateUploadInput,
} from "../../utils/aiModelHelpers";

const EMPTY_DROP = {
	file: null,
	name: "",
	note: "",
	errors: {},
	duplicate: null,
	submitting: false,
	progress: null,
};

/**
 * Tab 2 — Kho mô hình & Thiết bị biên:
 * Dropzone tải tệp .onnx/.pt, Bảng kho mô hình và Bảng trạng thái áp dụng trên Camera.
 */
export default function AiModelWarehouseTab({
	canManage,
	canLoadModels,
	maxUploadMb,
	models,
	modelsLoading,
	modelsError,
	highlightId,
	runtime,
	activeModel,
	republishing,
	onJumpModel,
	onReloadModels,
	onRepublish,
}) {
	const [upload, setUpload] = useState(EMPTY_DROP);
	const [dragActive, setDragActive] = useState(false);
	const fileInputRef = useRef(null);
	const fileId = useId();
	const noteId = useId();

	const handlePickFile = (picked) => {
		if (!picked) return;
		setUpload((prev) => ({
			...prev,
			file: picked,
			errors: { ...prev.errors, file: null, general: null },
			duplicate: null,
		}));
	};

	const handleDrop = (e) => {
		e.preventDefault();
		setDragActive(false);
		if (upload.submitting) return;
		const dropped = e.dataTransfer?.files?.[0];
		if (dropped) handlePickFile(dropped);
	};

	const handleSubmitUpload = async (e) => {
		e.preventDefault();
		if (upload.submitting) return;
		const clientErrors = validateUploadInput({ file: upload.file, maxMb: maxUploadMb });
		if (Object.keys(clientErrors).length > 0) {
			setUpload((prev) => ({ ...prev, errors: clientErrors, duplicate: null }));
			return;
		}
		setUpload((prev) => ({
			...prev,
			submitting: true,
			progress: null,
			errors: {},
			duplicate: null,
		}));
		try {
			const result = await uploadAiModel({
				file: upload.file,
				name: upload.name,
				note: upload.note,
				onProgress: (progress) => setUpload((prev) => ({ ...prev, progress })),
			});
			setUpload(EMPTY_DROP);
			if (fileInputRef.current) fileInputRef.current.value = "";
			if (result?.rpcDispatched === false) {
				toast.warning(
					aiDisplayText(result?._message) ||
						"Đã tải mô hình lên, hiện chưa có thiết bị biên trực tuyến để kiểm tra.",
				);
			} else {
				toast.success(aiDisplayText(result?._message) || "Đã tải mô hình lên.");
			}
			await onReloadModels?.();
		} catch (err) {
			const mapped = mapAiModelError(err);
			setUpload((prev) => ({
				...prev,
				submitting: false,
				errors: { ...mapped.fieldErrors, general: mapped.message || null },
				duplicate:
					mapped.kind === "duplicate"
						? { id: mapped.linkModelId, name: mapped.linkModelName }
						: null,
			}));
		}
	};

	return (
		<div className="aimp-tab-panel" data-testid="aimp-tab-warehouse">
			{canLoadModels && (
				<section className="aimp-card" aria-labelledby="aimp-upload-heading">
					<header className="aimp-card__header">
						<div className="aimp-card__title-wrap">
							<CloudUpload size={17} className="aimp-card__icon" />
							<h3 className="aimp-card__title" id="aimp-upload-heading">
								Tải mô hình mới (.onnx / .pt)
							</h3>
						</div>
						<span className="aimp-card__meta">
							{maxUploadMb
								? `Tối đa ${maxUploadMb} MB`
								: "Giới hạn theo cấu hình hệ thống"}
						</span>
					</header>

					<form className="aimp-upload-form" onSubmit={handleSubmitUpload}>
						<div
							className={`aimp-dropzone ${dragActive ? "aimp-dropzone--drag" : ""} ${upload.errors.file ? "aimp-dropzone--error" : ""}`}
							onDragOver={(e) => {
								e.preventDefault();
								if (!upload.submitting) setDragActive(true);
							}}
							onDragLeave={() => setDragActive(false)}
							onDrop={handleDrop}
							onClick={() => !upload.submitting && fileInputRef.current?.click()}
							role="button"
							tabIndex={0}
							onKeyDown={(e) => {
								if ((e.key === "Enter" || e.key === " ") && !upload.submitting) {
									e.preventDefault();
									fileInputRef.current?.click();
								}
							}}
						>
							<input
								ref={fileInputRef}
								id={fileId}
								type="file"
								accept={UPLOAD_ACCEPT}
								className="aimp-dropzone__input"
								disabled={upload.submitting}
								onChange={(e) => handlePickFile(e.target.files?.[0] || null)}
								onClick={(e) => e.stopPropagation()}
							/>
							{upload.file ? (
								<div
									className="aimp-dropzone__picked"
									onClick={(e) => e.stopPropagation()}
								>
									<FileCode2 size={22} className="aimp-dropzone__file-icon" />
									<div className="aimp-dropzone__file-info">
										<strong>{upload.file.name}</strong>
										<span>
											{formatBytes(upload.file.size)}
											{isPtFile(upload.file)
												? " · Sẽ chuyển sang .onnx trên thiết bị biên"
												: " · Định dạng ONNX tối ưu"}
										</span>
									</div>
									{!upload.submitting && (
										<button
											type="button"
											className="aimp-dropzone__clear"
											onClick={() => {
												setUpload((prev) => ({
													...prev,
													file: null,
													errors: { ...prev.errors, file: null },
												}));
												if (fileInputRef.current) fileInputRef.current.value = "";
											}}
											aria-label="Bỏ chọn tệp"
										>
											<X size={15} />
										</button>
									)}
								</div>
							) : (
								<div className="aimp-dropzone__prompt">
									<CloudUpload size={26} className="aimp-dropzone__icon" />
									<div>
										<strong>Kéo thả tệp mô hình vào đây hoặc bấm để chọn</strong>
										<p className="aim-muted">{ONNX_RECOMMENDATION}</p>
									</div>
								</div>
							)}
						</div>

						{upload.errors.file && (
							<p className="aip-field__error">{upload.errors.file}</p>
						)}

						<div className="aimp-upload-meta">
							<Input
								label="Tên hiển thị (tuỳ chọn)"
								placeholder="Để trống nếu dùng tên tệp"
								value={upload.name}
								onChange={(e) =>
									setUpload((prev) => ({
										...prev,
										name: e.target.value,
										errors: { ...prev.errors, name: null },
									}))
								}
								error={upload.errors.name}
								disabled={upload.submitting}
							/>

							<div className="aip-field">
								<label htmlFor={noteId} className="aip-field__label">
									Ghi chú (tuỳ chọn)
								</label>
								<input
									id={noteId}
									type="text"
									className="aimp-text-input"
									placeholder="Ví dụ: bản tối ưu phát hiện ban đêm..."
									value={upload.note}
									onChange={(e) =>
										setUpload((prev) => ({
											...prev,
											note: e.target.value,
											errors: { ...prev.errors, note: null },
										}))
									}
									disabled={upload.submitting}
								/>
								{upload.errors.note && (
									<p className="aip-field__error">{upload.errors.note}</p>
								)}
							</div>

							<div className="aimp-upload-meta__submit">
								<Button
									type="submit"
									variant="primary"
									icon={<Upload size={15} />}
									loading={upload.submitting}
									disabled={!upload.file}
								>
									Tải mô hình lên
								</Button>
							</div>
						</div>

						{upload.submitting && (
							<label className="aim-upload-progress">
								{upload.progress === 100
									? "Đang gửi tệp lên kho lưu trữ…"
									: `Đang tải lên${upload.progress === null ? "…" : ` ${upload.progress}%`}`}
								<progress max="100" value={upload.progress ?? undefined} />
							</label>
						)}

						{upload.errors.general && (
							<div className="syscfg-alert syscfg-alert--error" role="alert">
								<AlertCircle size={18} className="syscfg-alert__icon" />
								<span className="syscfg-alert__text">
									{upload.errors.general}
									{upload.duplicate?.id && (
										<>
											{" "}
											<button
												type="button"
												className="aim-link"
												onClick={() => onJumpModel?.(upload.duplicate.id)}
											>
												<Link2 size={12} />
												<span>
													Xem mô hình trùng
													{upload.duplicate.name ? `: ${upload.duplicate.name}` : ""}
												</span>
											</button>
										</>
									)}
								</span>
							</div>
						)}
					</form>
				</section>
			)}

			{canLoadModels && (
				<section className="aimp-card">
					{modelsError ? (
						<div className="syscfg-alert syscfg-alert--error" role="alert">
							<AlertCircle size={18} className="syscfg-alert__icon" />
							<span className="syscfg-alert__text">{modelsError}</span>
							<Button variant="outline" size="sm" onClick={onReloadModels}>
								Thử lại
							</Button>
						</div>
					) : (
						<AiModelPanel
							models={models}
							loading={modelsLoading}
							highlightId={highlightId}
							onJump={onJumpModel}
							onReload={onReloadModels}
						/>
					)}
				</section>
			)}

			<section className="aimp-card">
				<AiProfileRuntimePanel
					runtime={runtime}
					activeModel={activeModel}
					canManage={canManage}
					republishing={republishing}
					onRepublish={onRepublish}
				/>
			</section>
		</div>
	);
}
