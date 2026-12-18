import React, { useId } from "react";
import { AlertCircle, ShieldCheck } from "lucide-react";
import { Button, Modal } from "../ui";

/**
 * Dialog xác nhận dùng chung cho "Lưu thành version mới" và "Rollback":
 * (tuỳ chọn) bảng thay đổi Tham số | Hiện tại | Mới, ô Lý do. Không có ô mật khẩu: xác nhận bằng lý do.
 * Giới hạn độ dài lý do KHÔNG viết cứng ở đây: câu lỗi (errors.reason) do người gọi truyền vào (luật ở utils/reasonRules.js
 * hoặc câu lỗi của backend), hiển thị dưới ô Lý do. submitDisabled khoá nút xác nhận khi lý do chưa hợp lệ.
 */
export default function AiProfileConfirmDialog({
	isOpen,
	title,
	intro,
	rows = null,
	reason,
	submitDisabled = false,
	errors = {},
	submitting = false,
	submitLabel = "Xác nhận",
	onChangeReason,
	onSubmit,
	onClose,
}) {
	const reasonId = useId();
	const reasonErrorId = `${reasonId}-error`;
	return (
		<Modal
			isOpen={isOpen}
			onClose={submitting ? undefined : onClose}
			title={title}
			icon={ShieldCheck}
			size="lg"
			initialFocus="field"
			footer={
				<>
					<Button variant="secondary" onClick={onClose} disabled={submitting}>
						Huỷ
					</Button>
					<Button variant="primary" onClick={onSubmit} loading={submitting} disabled={submitDisabled}>
						{submitLabel}
					</Button>
				</>
			}
		>
			<form
				className="aip-dialog"
				data-testid="aip-confirm-dialog"
				onSubmit={(e) => {
					e.preventDefault();
					if (submitDisabled) return;
					onSubmit?.();
				}}
			>
				{intro && <p className="aip-dialog__intro">{intro}</p>}

				{rows && (
					<table className="aip-change-table" data-testid="aip-change-table">
						<thead>
							<tr>
								<th>Tham số</th>
								<th>Hiện tại</th>
								<th>Mới</th>
							</tr>
						</thead>
						<tbody>
							{rows.map((row) => (
								<tr key={row.key}>
									<td>{row.label}</td>
									<td>{row.current}</td>
									<td className="aip-change-table__new">{row.next}</td>
								</tr>
							))}
						</tbody>
					</table>
				)}

				<div className={`aip-field ${errors.reason ? "aip-field--error" : ""}`}>
					<label htmlFor={reasonId} className="aip-field__label">
						Lý do <span className="aip-field__required">*</span>
					</label>
					<textarea
						id={reasonId}
						className="aip-textarea"
						rows={3}
						value={reason}
						onChange={(e) => onChangeReason(e.target.value)}
						aria-invalid={Boolean(errors.reason)}
						aria-describedby={errors.reason ? reasonErrorId : undefined}
						disabled={submitting}
					/>
					{errors.reason && (
						<p id={reasonErrorId} className="aip-field__error" data-testid="aip-reason-error">
							{errors.reason}
						</p>
					)}
				</div>

				{errors.general && (
					<div className="syscfg-alert syscfg-alert--error" role="alert" data-testid="aip-dialog-error">
						<AlertCircle size={18} className="syscfg-alert__icon" />
						<span className="syscfg-alert__text">{errors.general}</span>
					</div>
				)}
			</form>
		</Modal>
	);
}
