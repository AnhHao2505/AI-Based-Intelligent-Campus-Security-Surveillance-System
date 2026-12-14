import React from "react";
import {
	AlertCircle,
	Clock,
	HelpCircle,
	History,
	Info,
	RotateCcw,
	Save,
} from "lucide-react";
import { Button, Card, Input } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import {
	normalizeCsvForOptions,
	parseCsvValues,
} from "../../utils/systemConfigHelpers";
import "../../styles/SystemConfigPage.css";

/**
 * Thẻ hiển thị & chỉnh sửa một khóa SystemConfiguration.
 */
export default function SystemConfigItemCard({
	cfg,
	value,
	saving = false,
	onValueChange,
	onResetValue,
	onOpenSave,
	onOpenHistory,
}) {
	const currentValue = value ?? cfg.configValue;
	const hasOptions = Array.isArray(cfg.options) && cfg.options.length > 0;
	const isMultiSelectOptions = hasOptions && Boolean(cfg.multiSelect);
	const isSingleSelectEnum = hasOptions && !isMultiSelectOptions;
	const selectedOptionSet = isMultiSelectOptions
		? new Set(parseCsvValues(currentValue))
		: null;
	const isModified = isMultiSelectOptions
		? normalizeCsvForOptions(currentValue, cfg.options) !==
			normalizeCsvForOptions(cfg.configValue, cfg.options)
		: String(currentValue) !== String(cfg.configValue);
	const isOptionEmpty = isMultiSelectOptions && selectedOptionSet.size === 0;
	const formatUpdatedAt = (ts) => (ts ? formatDateTime(ts) : "Chưa cập nhật");

	return (
		<Card
			padding="md"
			className={`syscfg-item-card ${isMultiSelectOptions ? "syscfg-item-card--wide" : ""}`}
		>
			<div className="syscfg-item">
				<div className="syscfg-item__top">
					<div className="syscfg-item__meta">
						<h3
							className="syscfg-item__description"
							id={`syscfg-desc-${cfg.configKey}`}
						>
							<span>{cfg.description}</span>
							{cfg.tooltip && (
								<span
									className="syscfg-help-wrapper"
									data-tooltip={cfg.tooltip}
									tabIndex={0}
									role="img"
									aria-label={cfg.tooltip}
								>
									<HelpCircle size={14} className="syscfg-help-icon" />
								</span>
							)}
						</h3>
					</div>

					<Button
						variant="ghost"
						size="sm"
						icon={<History size={14} />}
						onClick={() => onOpenHistory(cfg)}
						title="Xem lịch sử thay đổi tham số này"
					>
						Lịch sử
					</Button>
				</div>

				<div
					className={`syscfg-item__control-row ${isMultiSelectOptions ? "syscfg-item__control-row--stacked" : ""}`}
				>
					{cfg.dataType === "BOOLEAN" ? (
						<div className="syscfg-toggle-wrapper">
							<button
								type="button"
								className={`syscfg-toggle ${currentValue === "true" ? "syscfg-toggle--active" : ""}`}
								onClick={() =>
									onValueChange(
										cfg.configKey,
										currentValue === "true" ? "false" : "true",
									)
								}
								disabled={!cfg.editable}
								role="switch"
								aria-checked={currentValue === "true"}
								aria-labelledby={`syscfg-desc-${cfg.configKey}`}
								title={
									currentValue === "true"
										? "Đang bật, bấm để tắt"
										: "Đang tắt, bấm để bật"
								}
							>
								<span className="syscfg-toggle__switch" />
							</button>
							<span className="syscfg-toggle__label">
								{currentValue === "true" ? "Đang bật" : "Đang tắt"}
							</span>
						</div>
					) : isSingleSelectEnum ? (
						<div className="syscfg-input-wrapper">
							<select
								value={currentValue}
								onChange={(e) => onValueChange(cfg.configKey, e.target.value)}
								disabled={!cfg.editable}
								aria-labelledby={`syscfg-desc-${cfg.configKey}`}
								className="syscfg-select"
							>
								{cfg.options.map((opt) => (
									<option key={opt.value} value={opt.value}>
										{opt.label}
									</option>
								))}
							</select>
						</div>
					) : isMultiSelectOptions ? (
						<div
							className="syscfg-options-wrapper"
							role="group"
							aria-labelledby={`syscfg-desc-${cfg.configKey}`}
						>
							<div className="syscfg-options-grid">
								{cfg.options.map((opt) => {
									const isChecked = selectedOptionSet.has(opt.value);
									return (
										<label
											key={opt.value}
											className={`syscfg-option-item ${isChecked ? "syscfg-option-item--checked" : ""} ${!cfg.editable ? "syscfg-option-item--disabled" : ""}`}
										>
											<input
												type="checkbox"
												className="syscfg-option-item__checkbox"
												checked={isChecked}
												disabled={!cfg.editable}
												onChange={(e) => {
													const next = new Set(selectedOptionSet);
													if (e.target.checked) next.add(opt.value);
													else next.delete(opt.value);
													const nextCsv = cfg.options
														.map((o) => o.value)
														.filter((v) => next.has(v))
														.join(",");
													onValueChange(cfg.configKey, nextCsv);
												}}
											/>
											<span className="syscfg-option-item__content">
												<span className="syscfg-option-item__label">
													{opt.label}
												</span>
												{opt.description && (
													<span className="syscfg-option-item__desc">
														{opt.description}
													</span>
												)}
											</span>
										</label>
									);
								})}
							</div>
							{isOptionEmpty && (
								<div className="syscfg-options-error">
									<AlertCircle size={13} />
									<span>Phải chọn ít nhất 1 lựa chọn.</span>
								</div>
							)}
						</div>
					) : (
						<div className="syscfg-input-wrapper">
							<Input
								type={
									cfg.unit === "HH:mm"
										? "time"
										: cfg.dataType === "INTEGER" || cfg.dataType === "DECIMAL"
											? "number"
											: "text"
								}
								value={currentValue}
								onChange={(e) => onValueChange(cfg.configKey, e.target.value)}
								disabled={!cfg.editable}
								min={cfg.minValue}
								max={cfg.maxValue}
								step={cfg.dataType === "INTEGER" ? 1 : "any"}
								aria-labelledby={`syscfg-desc-${cfg.configKey}`}
								className="syscfg-field-input"
							/>
							{cfg.unit && (
								<span className="syscfg-input-unit">{cfg.unit}</span>
							)}
						</div>
					)}

					<div className="syscfg-item__actions">
						{isModified && (
							<Button
								variant="secondary"
								size="sm"
								icon={<RotateCcw size={14} />}
								onClick={() => onResetValue(cfg.configKey, cfg.configValue)}
								disabled={saving}
								title="Khôi phục giá trị ban đầu"
							>
								Hoàn tác
							</Button>
						)}

						<Button
							variant="primary"
							size="sm"
							icon={<Save size={14} />}
							loading={saving}
							disabled={
								!isModified || isOptionEmpty || saving || !cfg.editable
							}
							onClick={() => onOpenSave(cfg)}
						>
							Lưu
						</Button>
					</div>
				</div>

				{(cfg.minValue != null || cfg.maxValue != null) && (
					<div className="syscfg-item__hint">
						<Info size={12} />
						<span>
							Giới hạn cho phép:{" "}
							{cfg.minValue != null ? `tối thiểu ${cfg.minValue}` : ""}
							{cfg.minValue != null && cfg.maxValue != null ? " — " : ""}
							{cfg.maxValue != null ? `tối đa ${cfg.maxValue}` : ""}{" "}
							{cfg.unit || ""}
						</span>
					</div>
				)}

				<div className="syscfg-item__footer">
					<div className="syscfg-item__audit-text">
						<Clock size={12} />
						<span>
							Cập nhật lần cuối: {formatUpdatedAt(cfg.updatedAt)}
							{cfg.updatedByName && (
								<>
									{" "}
									bởi <strong>{cfg.updatedByName}</strong>
								</>
							)}
						</span>
					</div>
				</div>
			</div>
		</Card>
	);
}
