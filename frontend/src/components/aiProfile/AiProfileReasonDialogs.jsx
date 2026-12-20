import React from "react";
import AiProfileConfirmDialog from "./AiProfileConfirmDialog";
import { isSwitchReasonValid, switchReasonError } from "../../utils/reasonRules";

/**
 * Lưu phiên bản mới (có thể kèm đổi mô hình) và khôi phục phiên bản dùng cùng quy tắc lý do.
 * Nút xác nhận khoá khi
 * lý do chưa hợp lệ (ký tự + độ dài theo cấu hình), lỗi hiện dưới ô lý do; lỗi từ backend (dialog.errors.reason) được ưu tiên.
 * Tách riêng khỏi AiProfileSection để phần truyền props này kiểm được bằng render tĩnh.
 *
 * @param {{rows: Array}|null} saveDialog bảng thay đổi; null = hộp thoại lưu đóng
 * @param {{versionNo: number}|null} rollbackTarget version cần khôi phục; null = hộp thoại rollback đóng
 * @param {boolean} modelChanged lưu kèm đổi model (chỉ đổi lời dẫn)
 * @param {{reason: string, errors: Object, submitting: boolean}} dialog trạng thái ô lý do dùng chung
 * @param {{min: number, max: number, loaded: boolean}} reasonLimits kết quả useReasonLimits()
 */
export default function AiProfileReasonDialogs({
	saveDialog,
	rollbackTarget,
	modelChanged,
	dialog,
	reasonLimits,
	onChangeReason,
	onSubmitSave,
	onSubmitRollback,
	onClose,
}) {
	const stateFor = (subject) => ({
		submitDisabled: !isSwitchReasonValid(dialog.reason, reasonLimits),
		errors: { ...dialog.errors, reason: dialog.errors.reason || switchReasonError(dialog.reason, reasonLimits, subject) },
	});
	const save = stateFor("Lý do thay đổi");
	const rollback = stateFor("Lý do khôi phục");

	return (
		<>
			<AiProfileConfirmDialog
				isOpen={Boolean(saveDialog)}
				title="Lưu thành phiên bản mới"
				intro={
					modelChanged
						? "Xác nhận đổi mô hình và các thay đổi dưới đây sẽ được kích hoạt thành phiên bản mới và gửi tới thiết bị biên."
						: "Xác nhận các thay đổi cấu hình dưới đây sẽ được kích hoạt thành phiên bản mới và gửi tới thiết bị biên."
				}
				rows={saveDialog?.rows || []}
				reason={dialog.reason}
				submitDisabled={save.submitDisabled}
				errors={save.errors}
				submitting={dialog.submitting}
				submitLabel="Lưu & kích hoạt"
				onChangeReason={onChangeReason}
				onSubmit={onSubmitSave}
				onClose={onClose}
			/>

			<AiProfileConfirmDialog
				isOpen={Boolean(rollbackTarget)}
				title={rollbackTarget ? `Khôi phục phiên bản ${rollbackTarget.versionNo}` : "Khôi phục phiên bản này"}
				intro="Hệ thống sẽ tạo một phiên bản mới từ cấu hình này."
				reason={dialog.reason}
				submitDisabled={rollback.submitDisabled}
				errors={rollback.errors}
				submitting={dialog.submitting}
				submitLabel="Khôi phục phiên bản này"
				onChangeReason={onChangeReason}
				onSubmit={onSubmitRollback}
				onClose={onClose}
			/>
		</>
	);
}
