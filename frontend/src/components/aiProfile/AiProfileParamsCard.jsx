import React from "react";
import { AlertCircle, HelpCircle, Info, RotateCcw, Save } from "lucide-react";
import { Button, Card, Input } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { aiDisplayText, describeActiveProfile, groupParams, timingBudget } from "../../utils/aiProfileHelpers";
import "../../styles/SystemConfigPage.css";
import "../../styles/AiProfile.css";

/** Thẻ trên cùng: "Đang chạy v{N} · model ... · kích hoạt bởi {người} lúc {giờ}". */
export function AiProfileActiveCard({ active }) {
	const info = describeActiveProfile(active);
	if (!info) return null;
	return (
		<div className="aip-active-card" data-testid="aip-active-card">
			<strong className="aip-active-card__version">Đang chạy v{info.versionNo}</strong>
			<span className="aip-active-card__sep">·</span>
			<span>Mô hình {info.modelText}</span>
			<span className="aip-active-card__sep">·</span>
			<span>
				kích hoạt bởi {info.byText}
				{info.activatedAt ? ` lúc ${formatDateTime(info.activatedAt)}` : ""}
			</span>
		</div>
	);
}

/**
 * Form tham số nhận diện theo param specs của GET /api/ai-profile/active.
 * canManage=false (FACILITY_MANAGER): form chỉ đọc, không có nút lưu.
 */
export function AiProfileParamsForm({
	active,
	edited,
	errors = {},
	canManage,
	dirty,
	saving = false,
	alert = null,
	onChange,
	onReset,
	onSave,
	onReload,
	groupCodes = null,
}) {
	// groupCodes: chỉ hiện các nhóm này (bộ lọc mục con của trang Cấu hình); null = tất cả. Chỉ ẩn ô mục tiêu, giữ giá trị trong profile.
	const budget = timingBudget(active?.params, edited);
	const groups = groupParams(active?.params?.filter((p) => p.key !== "alert_target_seconds"))
		.filter((g) => !groupCodes || groupCodes.includes(g.code));
	return (
		<div className="aip-form" data-testid="aip-params-form">
			<p className="aip-form__note">
				Các tham số này được lưu theo phiên bản; mỗi lần lưu cần xác nhận mật khẩu.
			</p>

			{alert && (
				<div
					className={`syscfg-alert ${alert.kind === "info" ? "" : "syscfg-alert--error"}`}
					role="alert"
					data-testid="aip-form-alert"
				>
					<AlertCircle size={18} className="syscfg-alert__icon" />
					<span className="syscfg-alert__text">{alert.message}</span>
					{alert.kind === "conflict" && (
						<Button variant="outline" size="sm" icon={<RotateCcw size={14} />} onClick={onReload}>
							Tải lại
						</Button>
					)}
				</div>
			)}

			{groups.map((group) => (
				<section key={group.code} className="aip-form__group">
					<h3 className="aip-form__group-title">{group.title}</h3>
					<div className="syscfg-items-grid">
						{group.items.map((p) => {
							const readOnly = !canManage || p.editable === false;
							const hasMin = p.minValue !== null && p.minValue !== undefined;
							const hasMax = p.maxValue !== null && p.maxValue !== undefined;
							return (
								<Card key={p.key} padding="md" className="syscfg-item-card">
									<div className="syscfg-item">
										<div className="syscfg-item__top">
											<h4 className="syscfg-item__description" id={`aip-label-${p.key}`}>
												<span>{aiDisplayText(p.label)}</span>
												{p.tooltip && (
													<span
														className="syscfg-help-wrapper"
														data-tooltip={aiDisplayText(p.tooltip)}
														tabIndex={0}
														role="img"
														aria-label={aiDisplayText(p.tooltip)}
													>
														<HelpCircle size={14} className="syscfg-help-icon" />
													</span>
												)}
											</h4>
											{p.editable === false && (
												<span className="syscfg-item__type-tag">Chỉ đọc</span>
											)}
										</div>
										<div className="syscfg-item__control-row">
											<div className="syscfg-input-wrapper">
												<Input
													type="number"
													name={p.key}
													value={edited[p.key] ?? ""}
													onChange={(e) => onChange(p.key, e.target.value)}
													disabled={readOnly}
													readOnly={readOnly}
													min={hasMin ? p.minValue : undefined}
													max={hasMax ? p.maxValue : undefined}
													step={p.dataType === "INTEGER" ? 1 : "any"}
													error={errors[p.key]}
													aria-labelledby={`aip-label-${p.key}`}
													className="syscfg-field-input"
												/>
												{p.unit && <span className="syscfg-input-unit">{p.unit}</span>}
											</div>
										</div>
										{(hasMin || hasMax) && !readOnly && (
											<div className="syscfg-item__hint">
												<Info size={12} />
												<span>
													Giới hạn cho phép:{" "}
													{hasMin ? `tối thiểu ${p.minValue}` : ""}
													{hasMin && hasMax ? " — " : ""}
													{hasMax ? `tối đa ${p.maxValue}` : ""} {p.unit || ""}
												</span>
											</div>
										)}
									</div>
								</Card>
							);
						})}
					</div>
					{group.code === "A" && budget && (
						<div aria-live="polite">
							<p>Tổng ba thời gian chờ: {budget.sum} giây. Giới hạn của cấu hình: {budget.limit} giây.</p>
							{budget.blocksSave && (
								<p className="aip-error-text" role="alert">
									Tổng thời gian chờ vượt giới hạn. Vui lòng giảm một hoặc nhiều thời gian chờ trước khi lưu.
								</p>
							)}
						</div>
					)}
				</section>
			))}

			{canManage && (
				<div className="aip-form__actions">
					{dirty && (
						<Button variant="secondary" icon={<RotateCcw size={14} />} onClick={onReset} disabled={saving}>
							Hoàn tác
						</Button>
					)}
					<Button
						variant="primary"
						icon={<Save size={14} />}
						onClick={onSave}
						loading={saving}
						disabled={!dirty || saving || budget?.blocksSave}
					>
						Lưu thành phiên bản mới
					</Button>
				</div>
			)}
		</div>
	);
}
