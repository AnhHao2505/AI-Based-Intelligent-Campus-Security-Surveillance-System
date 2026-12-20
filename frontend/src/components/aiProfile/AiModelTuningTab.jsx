import React from "react";
import {
	AlertCircle,
	Cpu,
	HelpCircle,
	Info,
	Layers,
	RotateCcw,
	Save,
	ShieldAlert,
	Sliders,
} from "lucide-react";
import AiClassPicker, { ClassSensitivity } from "./AiClassPicker";
import { Button } from "../ui";
import { AiModelSelect } from "./AiModelPanel";
import { aiDisplayText } from "../../utils/aiProfileHelpers";
import { imgszChange, modelLabel } from "../../utils/aiModelHelpers";
import { classConfidenceSpec, sensitivityRangeLabels } from "../../utils/aiModelUiHelpers";

export default function AiModelTuningTab({
	activeModel,
	selectedModel,
	models,
	canManage,
	canLoadModels,
	maxUploadMb,
	selectedModelId,
	modelError,
	classDraft,
	classErrors = {},
	modelChanged = false,
	params = [],
	edited = {},
	fieldErrors = {},
	formAlert,
	isDirty,
	onSelectModel,
	onChangeClassAction,
	onChangeMinConf,
	onChangeParam,
	onReset,
	onSave,
	onReloadAll,
	onReloadModels,
	onJumpModel,
}) {
	const imgszParam = params.find((p) => p.key === "imgsz");
	const tunableParams = params.filter((p) => p.key !== "imgsz");
	const targetImgsz = selectedModel?.imgsz ?? activeModel?.imgsz ?? imgszParam?.value;
	const imgszInfo = imgszChange(activeModel?.imgsz, targetImgsz);
	const saveBlocked = Boolean(classDraft?.blocked);
	const showPicker = canManage && !modelChanged && Boolean(activeModel);
	const rows = classDraft?.rows ?? [];
	const detected = rows.filter((row) => row.action === "ALERT");
	const spec = classConfidenceSpec(params, edited);
	const visible = new Set(showPicker ? rows.map((row) => row.className) : []);
	const hiddenClassErrors = [...new Set(Object.entries(classErrors)
		.filter(([name]) => !visible.has(name))
		.map(([, error]) => error))];

	return (
		<div className="aimp-tab-panel" data-testid="aimp-tab-tuning">
			{formAlert && (
				<div
					className={`syscfg-alert ${formAlert.kind === "info" ? "aim-hint" : "syscfg-alert--error"}`}
					role={formAlert.kind === "info" ? "status" : "alert"}
				>
					{formAlert.kind === "info" ? (
						<Info size={18} className="syscfg-alert__icon" />
					) : (
						<AlertCircle size={18} className="syscfg-alert__icon" />
					)}
					<span className="syscfg-alert__text">{formAlert.message}</span>
					{formAlert.kind === "conflict" && (
						<Button variant="outline" size="sm" onClick={onReloadAll}>
							Tải lại
						</Button>
					)}
				</div>
			)}

			<div className={showPicker ? "aimp-split-grid aimp-split-grid--picker" : "aimp-split-grid"}>
				{/* CỘT TRÁI: MÔ HÌNH & CHÍNH SÁCH ĐỐI TƯỢNG */}
				<section className="aimp-card" aria-labelledby="aimp-col-model-title">
					<header className="aimp-card__header">
						<div className="aimp-card__title-wrap">
							<Cpu size={17} className="aimp-card__icon" />
							<h3 className="aimp-card__title" id="aimp-col-model-title">
								Mô hình
							</h3>
						</div>
					</header>

					<div className="aimp-card__body">
						{canLoadModels ? (
							<AiModelSelect
								models={models}
								activeModel={activeModel}
								value={selectedModelId || activeModel?.id || ""}
								error={modelError}
								onChange={onSelectModel}
								maxUploadMb={maxUploadMb}
								onReload={onReloadModels}
								onJump={onJumpModel}
							/>
						) : (
							<div className="aimp-readonly-model">
								<span className="aimp-readonly-model__label">Mô hình đang chạy</span>
								<strong>
									{modelLabel(activeModel?.name, activeModel?.sha256, false)}
								</strong>
							</div>
						)}

						{classDraft?.blocked && (
							<div
								className="syscfg-alert syscfg-alert--error"
								role="alert"
								data-testid="aim-switch-blocked"
							>
								<AlertCircle size={18} className="syscfg-alert__icon" />
								<span className="syscfg-alert__text">
									{classDraft.blockMessage}
								</span>
							</div>
						)}

						{hiddenClassErrors.length > 0 && (
							<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aimp-class-policy-errors">
								<AlertCircle size={18} className="syscfg-alert__icon" />
								<ul className="syscfg-alert__text">
									{hiddenClassErrors.map((message) => <li key={message}>{message}</li>)}
								</ul>
							</div>
						)}
					</div>
				</section>
				{showPicker && (
					<section className="aimp-card" aria-labelledby="aimp-picker-heading">
						<header className="aimp-card__header">
							<div className="aimp-card__title-wrap">
								<Layers size={17} className="aimp-card__icon" />
								<h3 className="aimp-card__title" id="aimp-picker-heading">
									Lớp phát hiện của mô hình đang dùng · {activeModel.name}
								</h3>
							</div>
						</header>
						<AiClassPicker key={activeModel.id} rows={rows} spec={spec} classErrors={classErrors}
							onChangeAction={onChangeClassAction} onChangeMinConf={onChangeMinConf} />
					</section>
				)}

				{/* CỘT PHẢI: ĐỘ NHẠY & THÔNG SỐ IMGSZ */}
				<section className="aimp-card aimp-tuning-card" aria-labelledby="aimp-col-tuning-title">
					<header className="aimp-card__header">
						<div className="aimp-card__title-wrap">
							<Sliders size={17} className="aimp-card__icon" />
							<h3 className="aimp-card__title" id="aimp-col-tuning-title">
								Độ nhạy &amp; Thông số đầu vào
							</h3>
						</div>
					</header>

					<div className="aimp-card__body">
						<div className="aimp-imgsz-card" data-testid="aimp-imgsz-card">
							<div className="aimp-imgsz-card__main">
								<div>
									<span className="aimp-imgsz-card__label">
										Kích thước ảnh đầu vào (imgsz)
									</span>
									<p className="aimp-imgsz-card__sub">
										Tự động cố định theo mô hình đang chọn
									</p>
								</div>
								<span className="aimp-imgsz-card__value">
									{targetImgsz ? `${targetImgsz} × ${targetImgsz} px` : "—"}
								</span>
							</div>
							{imgszInfo.changed && imgszInfo.note && (
								<p className="aim-switch__note">{imgszInfo.note}</p>
							)}
						</div>

						<div className="aimp-sliders">
							{tunableParams.map((spec) => {
								const raw = edited[spec.key] ?? "";
								const min =
									spec.minValue !== null && spec.minValue !== undefined
										? Number(spec.minValue)
										: 0;
								const max =
									spec.maxValue !== null && spec.maxValue !== undefined
										? Number(spec.maxValue)
										: 1;
								const numeric = Number(String(raw).replace(",", "."));
								const sliderVal = Number.isFinite(numeric)
									? Math.min(max, Math.max(min, numeric))
									: min;
								const step = spec.dataType === "INTEGER" ? 1 : 0.01;
								const hints = sensitivityRangeLabels(spec.key);
								const labelText = aiDisplayText(spec.label || spec.key);
								const tooltipText = spec.tooltip
									? aiDisplayText(spec.tooltip)
									: "";
								const hasError = Boolean(fieldErrors[spec.key]);

								return (
									<div
										key={spec.key}
										className={`aimp-slider-box ${hasError ? "aimp-slider-box--error" : ""}`}
									>
										<div className="aimp-slider-box__top">
											<label
												htmlFor={`aimp-num-${spec.key}`}
												className="aimp-slider-box__label"
											>
												<span>{labelText}</span>
												{tooltipText && (
													<span
														className="syscfg-help-wrapper"
														data-tooltip={tooltipText}
														tabIndex={0}
														role="img"
														aria-label={tooltipText}
													>
														<HelpCircle
															size={14}
															className="syscfg-help-icon"
														/>
													</span>
												)}
											</label>

											<div className="aimp-slider-box__input-wrap">
												<input
													id={`aimp-num-${spec.key}`}
													name={spec.key}
													type="number"
													min={min}
													max={max}
													step="any"
													disabled={!canManage || spec.editable === false}
													value={raw}
													onChange={(e) =>
														onChangeParam?.(spec.key, e.target.value)
													}
													className="aimp-slider-box__number"
													aria-invalid={hasError}
												/>
												{spec.unit && (
													<span className="aimp-slider-box__unit">
														{spec.unit}
													</span>
												)}
											</div>
										</div>

										<input
											type="range"
											min={min}
											max={max}
											step={step}
											value={sliderVal}
											disabled={!canManage || spec.editable === false}
											onChange={(e) =>
												onChangeParam?.(spec.key, e.target.value)
											}
											aria-label={`Thanh kéo ${labelText}`}
											className="aimp-range"
										/>

										<div className="aimp-slider-box__scale">
											<span>{hints.left}</span>
											<span className="aimp-slider-box__bounds">
												{min} – {max}
											</span>
											<span>{hints.right}</span>
										</div>

										{hasError && (
											<p className="aip-field__error">
												{fieldErrors[spec.key]}
											</p>
										)}
									</div>
								);
							})}
						</div>
						{showPicker && (
							<div className="aimp-sliders">
								<h4 className="aimp-card__title">Độ nhạy theo lớp đang phát hiện ({detected.length})</h4>
								<div className="aimp-class-levels">
									{detected.map((row) => (
										<ClassSensitivity key={row.className} row={row} spec={spec}
											onChange={onChangeMinConf} error={Object.hasOwn(classErrors, row.className) ? classErrors[row.className] : null} />
									))}
								</div>
							</div>
						)}
					</div>
				</section>
			</div>

			{canManage && (
				<div className="aimp-action-bar">
					<div className="aimp-action-bar__hint">
						<ShieldAlert size={15} />
						<span>
							{isDirty
								? "Có thay đổi chưa kích hoạt — bấm Lưu để tạo phiên bản mới."
								: "Đang sử dụng cấu hình của phiên bản hiện tại."}
						</span>
					</div>
					<div className="aimp-action-bar__btns">
						<Button
							variant="secondary"
							icon={<RotateCcw size={14} />}
							disabled={!isDirty}
							onClick={onReset}
						>
							Hoàn tác
						</Button>
						<Button
							variant="primary"
							icon={<Save size={14} />}
							disabled={!isDirty || saveBlocked}
							onClick={onSave}
						>
							Lưu &amp; kích hoạt
						</Button>
					</div>
				</div>
			)}
		</div>
	);
}
