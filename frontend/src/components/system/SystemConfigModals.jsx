import React from "react";
import { AlertCircle, Clock } from "lucide-react";
import { Button, ErrorState, Modal, ReasonTextarea } from "../ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { maskEmail } from "../../utils/auditLabels";
import { formatConfigDisplayValue } from "../../utils/systemConfigHelpers";
import "../../styles/SystemConfigPage.css";

/**
 * Hai modal dùng chung: Nhật ký thay đổi cấu hình và Xác nhận cập nhật kèm lý do.
 */
export default function SystemConfigModals({ editor }) {
	const {
		editedValues,
		savingKey,
		reasonLimits,
		confirmModalConfig,
		confirmReason,
		confirmReasonError,
		confirmError,
		confirmReasonRef,
		setConfirmReason,
		setConfirmReasonError,
		closeConfirmModal,
		handleConfirmSave,
		historyModalOpen,
		historyConfigKey,
		historyConfigName,
		historyConfigOptions,
		historyLogs,
		historyLoading,
		historyError,
		closeHistoryModal,
		handleOpenHistory,
	} = editor;

	return (
		<>
			<Modal
				isOpen={historyModalOpen}
				onClose={closeHistoryModal}
				title="Nhật ký thay đổi cấu hình"
				closeOnBackdrop
				subtitle={historyConfigName}
				size="lg"
			>
				{historyLoading ? (
					<div className="syscfg-modal-loading">
						<div className="syscfg-spinner" />
						<p>Đang tải nhật ký thay đổi...</p>
					</div>
				) : historyError ? (
					<ErrorState
						size="sm"
						message={historyError}
						onRetry={() =>
							handleOpenHistory({
								configKey: historyConfigKey,
								description: historyConfigName,
								options: historyConfigOptions,
							})
						}
					/>
				) : historyLogs.length === 0 ? (
					<div className="syscfg-modal-empty">
						<Clock size={32} className="syscfg-modal-empty__icon" />
						<p className="syscfg-modal-empty__text">
							Chưa có lượt thay đổi nào được ghi nhận cho tham số này.
						</p>
					</div>
				) : (
					<div className="syscfg-history-list">
						<table className="syscfg-history-table">
							<thead>
								<tr>
									<th className="ui-col-time">Thời gian</th>
									<th>Người thực hiện</th>
									<th>Giá trị cũ</th>
									<th>Giá trị mới</th>
									<th>Lý do</th>
								</tr>
							</thead>
							<tbody>
								{historyLogs.map((log) => (
									<tr key={log.id}>
										<td className="syscfg-history-time">
											{formatDateTime(log.changedAt)}
										</td>
										<td>
											<div className="syscfg-history-user">
												<strong>{log.changedByName || "Quản trị viên"}</strong>
												{log.changedByEmail && (
													<span className="syscfg-history-email">
														{maskEmail(log.changedByEmail)}
													</span>
												)}
											</div>
										</td>
										<td>
											<span className="syscfg-val-badge syscfg-val-badge--old">
												{log.oldValue != null
													? formatConfigDisplayValue(
															log.oldValue,
															historyConfigOptions,
														)
													: "(trống)"}
											</span>
										</td>
										<td>
											<span className="syscfg-val-badge syscfg-val-badge--new">
												{formatConfigDisplayValue(
													log.newValue,
													historyConfigOptions,
												)}
											</span>
										</td>
										<td>
											<span
												style={{
													fontSize: "12.5px",
													color: "var(--theme-text-primary)",
												}}
											>
												{log.reason || "—"}
											</span>
										</td>
									</tr>
								))}
							</tbody>
						</table>
					</div>
				)}
			</Modal>

			{confirmModalConfig && (
				<Modal
					isOpen={Boolean(confirmModalConfig)}
					onClose={closeConfirmModal}
					title="Xác nhận cập nhật cấu hình"
					subtitle={
						confirmModalConfig.description || confirmModalConfig.configKey
					}
					size="md"
					footer={
						<div
							style={{
								display: "flex",
								justifyContent: "flex-end",
								gap: "8px",
							}}
						>
							<Button
								variant="secondary"
								onClick={closeConfirmModal}
								disabled={savingKey != null}
							>
								Huỷ
							</Button>
							<Button
								variant="primary"
								onClick={handleConfirmSave}
								loading={savingKey === confirmModalConfig.configKey}
							>
								Xác nhận lưu
							</Button>
						</div>
					}
				>
					<div style={{ display: "flex", flexDirection: "column", gap: "14px" }}>
						{confirmError && (
							<div className="syscfg-alert syscfg-alert--error">
								<AlertCircle size={18} className="syscfg-alert__icon" />
								<span className="syscfg-alert__text">{confirmError}</span>
							</div>
						)}
						<div
							style={{
								background: "var(--theme-bg-page)",
								padding: "12px",
								borderRadius: "4px",
								fontSize: "13.5px",
								border: "1px solid var(--theme-border)",
							}}
						>
							<div>
								<strong>Tham số:</strong>{" "}
								{confirmModalConfig.description || confirmModalConfig.configKey}
							</div>
							<div style={{ marginTop: "4px" }}>
								<strong>Giá trị hiện tại:</strong>{" "}
								{formatConfigDisplayValue(
									confirmModalConfig.configValue,
									confirmModalConfig.options,
								)}
							</div>
							<div style={{ marginTop: "4px" }}>
								<strong>Giá trị mới:</strong>{" "}
								{formatConfigDisplayValue(
									editedValues[confirmModalConfig.configKey],
									confirmModalConfig.options,
								)}
							</div>
						</div>
						<div>
							<ReasonTextarea
								ref={confirmReasonRef}
								label="Lý do thay đổi cấu hình"
								required
								value={confirmReason}
								onChange={(e) => {
									const val = e.target.value;
									setConfirmReason(val);
									if (confirmReasonError && reasonLimits.isValid(val)) {
										setConfirmReasonError("");
									}
								}}
								minLength={reasonLimits.min}
								maxLength={reasonLimits.max}
								placeholder={`Nhập lý do thay đổi cấu hình (tối thiểu ${reasonLimits.min} ký tự, tối đa ${reasonLimits.max} ký tự)...`}
								rows={3}
								error={confirmReasonError}
							/>
						</div>
					</div>
				</Modal>
			)}
		</>
	);
}
