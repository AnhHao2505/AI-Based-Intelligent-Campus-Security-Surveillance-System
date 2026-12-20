import React from "react";
import { AlertCircle, Shuffle } from "lucide-react";
import { Button, Modal } from "../ui";
import { PARAM_GROUP_TITLES, aiDisplayText, formatParamValue } from "../../utils/aiProfileHelpers";
import AiClassPicker from "./AiClassPicker";
import { classConfidenceSpec } from "../../utils/aiModelUiHelpers";
import { imgszChange, modelLabel } from "../../utils/aiModelHelpers";
import "../../styles/AiProfile.css";

const IMGSZ_KEY = "imgsz";

/**
 * Bước ghép tham số khi chọn model khác (trước dialog lưu):
 * - Nhóm A (nhận diện danh tính: ngưỡng mặt, grace, hold, dấu đỏ...): tự giữ, chỉ hiển thị.
 * - Nhóm B (phát hiện người: conf...): checkbox "Giữ giá trị cũ" (mặc định tích); bỏ tích thì nhập giá trị mới.
 *   imgsz hiển thị theo model mới (chỉ đọc), khác model cũ thì có ghi chú.
 * - Nhóm C: người cố định "Xét quyền ra vào", chọn hành động và độ nhạy cho từng lớp còn lại.
 *   Model mới không có person → chặn (nút Tiếp tục bị khoá, báo rõ lý do).
 */
export default function AiModelSwitchDialog({
	isOpen,
	activeModel,
	newModel,
	params = [],
	edited = {},
	keepB = {},
	draft = { rows: [], removed: [], blocked: false, blockMessage: null },
	errors = {},
	onToggleKeep,
	onChangeValue,
	onChangeAction,
	onChangeMinConf,
	onContinue,
	onClose,
}) {
	const groupA = params.filter((p) => p.groupCode !== "B");
	const groupB = params.filter((p) => p.groupCode === "B" && p.key !== IMGSZ_KEY && p.editable !== false);
	const imgsz = imgszChange(activeModel?.imgsz, newModel?.imgsz);
	const paramErrors = errors.params || {};
	const classErrors = errors.classes || {};
	const shownClasses = new Set(draft.rows.map((row) => row.className));
	const generalErrors = [...new Set([
		errors.general,
		...Object.entries(classErrors).filter(([name]) => !shownClasses.has(name)).map(([, message]) => message),
	].filter(Boolean))];

	return (
		<Modal
			isOpen={isOpen}
			onClose={onClose}
			title="Đổi mô hình: ghép tham số"
			icon={Shuffle}
			size="lg"
			footer={
				<>
					<Button variant="secondary" onClick={onClose}>
						Huỷ
					</Button>
					<Button variant="primary" onClick={onContinue} disabled={draft.blocked}>
						Tiếp tục
					</Button>
				</>
			}
		>
			<div className="aip-dialog" data-testid="aim-switch-dialog">
				<p className="aip-dialog__intro">
					Mô hình đang dùng <strong>{modelLabel(activeModel?.name, activeModel?.sha256, activeModel?.name === newModel?.name)}</strong>, mô hình mới{" "}
					<strong>{modelLabel(newModel?.name, newModel?.sha256, activeModel?.name === newModel?.name)}</strong>.
				</p>

				{draft.blocked && (
					<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aim-switch-blocked">
						<AlertCircle size={18} className="syscfg-alert__icon" />
						<span className="syscfg-alert__text">{draft.blockMessage}</span>
					</div>
				)}

				{groupA.length > 0 && <section className="aim-switch__section" data-testid="aim-switch-group-a">
					<h4 className="aim-switch__title">Nhóm A · {PARAM_GROUP_TITLES.A}: tự giữ nguyên</h4>
					<table className="aip-change-table">
						<thead>
							<tr>
								<th>Tham số</th>
								<th>Giá trị</th>
							</tr>
						</thead>
						<tbody>
							{groupA.map((p) => (
								<tr key={p.key}>
									<td>{aiDisplayText(p.label || p.key)}</td>
									<td>{formatParamValue(edited[p.key] ?? p.value, p.unit)}</td>
								</tr>
							))}
						</tbody>
					</table>
				</section>}

				<section className="aim-switch__section" data-testid="aim-switch-group-b">
					<h4 className="aim-switch__title">Nhóm B · {PARAM_GROUP_TITLES.B}</h4>
					<table className="aip-change-table">
						<thead>
							<tr>
								<th>Tham số</th>
								<th>Giá trị</th>
							</tr>
						</thead>
						<tbody>
							{groupB.map((p) => {
								const keep = keepB[p.key] !== false;
								return (
									<tr key={p.key}>
										<td>{aiDisplayText(p.label || p.key)}</td>
										<td>
											<div className="aim-switch__value-cell">
												<label className="aip-badges">
													<input
														type="checkbox"
														name={`keep-${p.key}`}
														checked={keep}
														onChange={(e) => onToggleKeep?.(p.key, e.target.checked)}
													/>
													<span>Giữ giá trị cũ ({formatParamValue(p.value, p.unit)})</span>
												</label>
												{!keep && (
													<input
														type="number"
														name={`switch-${p.key}`}
														className="aim-switch__number"
														value={edited[p.key] ?? ""}
														min={p.minValue ?? undefined}
														max={p.maxValue ?? undefined}
														step={p.dataType === "INTEGER" ? 1 : "any"}
														aria-label={aiDisplayText(p.label || p.key)}
														onChange={(e) => onChangeValue?.(p.key, e.target.value)}
													/>
												)}
											</div>
											{paramErrors[p.key] && <p className="aip-field__error">{paramErrors[p.key]}</p>}
										</td>
									</tr>
								);
							})}
							<tr data-testid="aim-switch-imgsz">
								<td>Kích thước ảnh đầu vào</td>
								<td>
									<span>{imgsz.value ? `${imgsz.value} px` : "—"} · chỉ đọc, theo mô hình mới</span>
									{imgsz.note && <p className="aim-switch__note">{imgsz.note}</p>}
								</td>
							</tr>
						</tbody>
					</table>
				</section>

				<section className="aim-switch__section" data-testid="aim-switch-group-c">
					<h4 className="aim-switch__title">Nhóm C · Hành động theo lớp của mô hình mới</h4>
					<AiClassPicker modal rows={draft.rows} spec={classConfidenceSpec(params, edited)}
						classErrors={classErrors} onChangeAction={onChangeAction} onChangeMinConf={onChangeMinConf} />
					<div className="aim-muted" data-testid="aim-switch-class-note">
						Danh sách lớp được đọc từ <code>names</code> trong tệp mô hình. Lớp mới mặc định là “Bỏ qua”.
						Các lớp đã bật ở mô hình cũ giữ hành động và độ nhạy theo tên lớp.
					</div>
					{draft.removed.length > 0 && (
						<p className="aim-muted">Lớp không còn trong mô hình mới (bỏ chính sách): {draft.removed.join(", ")}</p>
					)}
				</section>

				{generalErrors.length > 0 && (
					<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aim-switch-error">
						<AlertCircle size={18} className="syscfg-alert__icon" />
						<ul className="syscfg-alert__text">
							{generalErrors.map((message) => <li key={message}>{message}</li>)}
						</ul>
					</div>
				)}
			</div>
		</Modal>
	);
}
