import React, { useState, useEffect, useCallback, useMemo, useRef } from "react";
import {
	Users,
	UserPlus,
	CalendarPlus,
	UserX,
	AlertCircle,
	X,
} from "lucide-react";
import { toast } from "sonner";
import Modal from "../ui/Modal";
import Button from "../ui/Button";
import ReasonTextarea from "../ui/ReasonTextarea";
import { LoadingState, EmptyState, ErrorState } from "../ui";
import UserSearchCombobox from "../user/UserSearchCombobox";
import {
	getAssignedPersonnel,
	assignPersonnel,
	revokeAssignedPersonnel,
} from "../../services/areaService";
import { searchUsers } from "../../services/userService";
import { ROLE_LABELS } from "../../constants/roles";
import {
	formatToOffsetDateTime,
	formatDisplayDateTime,
} from "../../utils/areaHelpers";
import "../../styles/AreaAssignedPersonnelModal.css";
import { useReasonLimits } from "../../hooks/useReasonLimits";
import { getAfterHoursWindow } from "../../services/systemConfigService";

const STATUS_FILTERS = [
	{ key: "ALL", label: "Tất cả" },
	{ key: "ACTIVE", label: "Đang hiệu lực" },
	{ key: "UPCOMING", label: "Sắp hiệu lực" },
	{ key: "EXPIRED", label: "Hết hạn" },
	{ key: "REVOKED", label: "Đã thu hồi" },
];

const pad2 = (n) => String(n).padStart(2, "0");

// Giá trị cho input datetime-local theo giờ máy (tới phút); roundUp = còn giây thì lấy phút kế tiếp
const toDateTimeLocal = (value, roundUp = false) => {
	const d = new Date(value);
	const hasSeconds = d.getSeconds() > 0 || d.getMilliseconds() > 0;
	d.setSeconds(0, 0);
	if (roundUp && hasSeconds) d.setMinutes(d.getMinutes() + 1);
	return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}T${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
};

export default function AreaAssignedPersonnelModal({
	isOpen,
	onClose,
	area,
	isFacilityManager,
}) {
	const reasonLimits = useReasonLimits();
	const [allPersonnel, setAllPersonnel] = useState([]);
	const [loading, setLoading] = useState(false);
	const [statusFilter, setStatusFilter] = useState("ALL");

	// Form Thêm State
	const [showAddForm, setShowAddForm] = useState(false);
	const [selectedUser, setSelectedUser] = useState(null);
	const [validFromInput, setValidFromInput] = useState("");
	const [validToInput, setValidToInput] = useState("");
	const [isIndefinite, setIsIndefinite] = useState(false);
	// Ô "Hết giờ hành chính": giờ đóng cửa lấy từ cấu hình AI_AFTER_HOUR_START (không viết cứng ở FE)
	const [closingTime, setClosingTime] = useState(null);

	useEffect(() => {
		if (!isIndefinite || closingTime) return;
		let cancelled = false;
		getAfterHoursWindow()
			.then((nightCfg) => {
				if (!cancelled && nightCfg?.start) setClosingTime(String(nightCfg.start).trim());
			})
			.catch((err) => console.error("Không đọc được giờ đóng cửa (AI_AFTER_HOUR_START):", err));
		return () => {
			cancelled = true;
		};
	}, [isIndefinite, closingTime]);

	// Dòng chữ dưới ô "Hết giờ hành chính": giờ hết hạn = giờ đóng cửa của ngày bắt đầu (giờ Việt Nam), cùng cách tính với backend
	const closingTimeHint = useMemo(() => {
		if (!closingTime) return null;
		const zone = "Asia/Ho_Chi_Minh";
		const now = new Date();
		const picked = validFromInput ? new Date(validFromInput) : now;
		const start = Number.isNaN(picked.getTime()) || picked < now ? now : picked;
		const dayOf = (d) => d.toLocaleDateString("en-CA", { timeZone: zone });
		const hhmm = start.toLocaleTimeString("en-GB", { timeZone: zone, hour: "2-digit", minute: "2-digit", hour12: false });
		const dayLabel =
			dayOf(start) === dayOf(now)
				? "hôm nay"
				: `ngày ${start.toLocaleDateString("vi-VN", { timeZone: zone })}`;
		if (hhmm >= closingTime) {
			return `Đã qua giờ đóng cửa (${closingTime}) của ${dayLabel}; hãy chọn thời điểm kết thúc cụ thể.`;
		}
		return `Quyền hết hạn lúc ${closingTime} ${dayLabel}`;
	}, [closingTime, validFromInput]);
	const [noteInput, setNoteInput] = useState("");
	const [addReasonInput, setAddReasonInput] = useState("");
	const [addReasonError, setAddReasonError] = useState("");
	const [addFormError, setAddFormError] = useState("");
	const addReasonRef = useRef(null);
	const [submittingAdd, setSubmittingAdd] = useState(false);

	// Modal Thu Hồi State
	const [revokeItem, setRevokeItem] = useState(null);
	const [revokeReason, setRevokeReason] = useState("");
	const [revokeReasonError, setRevokeReasonError] = useState("");
	const [revokeFormError, setRevokeFormError] = useState("");
	const revokeReasonRef = useRef(null);
	const [submittingRevoke, setSubmittingRevoke] = useState(false);

	const [loadError, setLoadError] = useState(null);

	// Load danh sách nhân sự đã gán
	const loadData = useCallback(async () => {
		if (!area?.id) return;
		setLoading(true);
		setLoadError(null);
		try {
			const data = await getAssignedPersonnel(area.id, null);
			setAllPersonnel(Array.isArray(data) ? data : []);
		} catch (err) {
			console.error("Lỗi khi tải danh sách nhân sự gán:", err);
			setAllPersonnel([]);
			setLoadError(err?.message || "Không thể tải danh sách nhân sự gán");
		} finally {
			setLoading(false);
		}
	}, [area?.id]);

	useEffect(() => {
		if (isOpen && area?.id) {
			loadData();
			setShowAddForm(false);
			setSelectedUser(null);
			setValidFromInput("");
			setValidToInput("");
			setIsIndefinite(false);
			setNoteInput("");
			setAddReasonInput("");
			setAddReasonError("");
			setAddFormError("");
			setRevokeItem(null);
			setRevokeReason("");
			setRevokeReasonError("");
			setRevokeFormError("");
		}
	}, [isOpen, area?.id, loadData]);

	// annotateUser: user có bản ghi ACTIVE → "Đang được gán"; UPCOMING → "Sắp hiệu lực"; còn lại → null
	const annotateUser = useCallback(
		(user) => {
			if (!user?.id) return null;
			const userRecords = allPersonnel.filter((p) => p.user?.id === user.id);
			if (userRecords.some((p) => p.status === "ACTIVE")) {
				return "Đang được gán";
			}
			if (userRecords.some((p) => p.status === "UPCOMING")) {
				return "Sắp hiệu lực";
			}
			return null;
		},
		[allPersonnel],
	);

	// Filter list by status tab
	const displayedList = useMemo(() => {
		if (statusFilter === "ALL") return allPersonnel;
		return allPersonnel.filter((p) => p.status === statusFilter);
	}, [allPersonnel, statusFilter]);

	if (!area) return null;

	// Xử lý Gán nhân sự mới
	const handleCreateAssignment = async (e) => {
		e?.preventDefault();
		setAddFormError("");
		if (!selectedUser) {
			setAddFormError("Vui lòng chọn người dùng cần gán");
			return;
		}
		// BR-AP-28 (fix/start-time-buffer): được chọn thời điểm bắt đầu đã qua; backend lưu validFrom = max(giờ chọn, giờ cấp)
		const trimmedAddReason = addReasonInput.trim();
		if (!reasonLimits.isValid(trimmedAddReason)) {
			setAddReasonError(reasonLimits.error(trimmedAddReason));
			addReasonRef.current?.focus();
			return;
		}

		setSubmittingAdd(true);
		try {
			const payload = {
				userId: selectedUser.id,
				validFrom: validFromInput
					? formatToOffsetDateTime(validFromInput)
					: null,
				validTo:
					isIndefinite || !validToInput
						? null
						: formatToOffsetDateTime(validToInput),
				// Lucas 05/11: tick "Hết giờ hành chính" -> backend tính validTo = giờ đóng cửa của ngày bắt đầu
				untilClosingTime: isIndefinite,
				note: noteInput.trim() || null,
				reason: trimmedAddReason,
			};

			await assignPersonnel(area.id, payload);
			toast.success(
				`Đã gán thành công người dùng ${selectedUser.fullName} vào ${area.name}`,
			);
			setShowAddForm(false);
			setSelectedUser(null);
			setValidFromInput("");
			setValidToInput("");
			setIsIndefinite(false);
			setNoteInput("");
			setAddReasonInput("");
			setAddReasonError("");
			setAddFormError("");
			loadData();
		} catch (err) {
			console.error("Lỗi khi gán nhân sự:", err);
			// Hiển thị nguyên văn thông báo backend (vd. ERR_AP_004 trùng thời gian, ERR_AP_011 BR-AP-06 tự gán, ERR_AP_002 / ERR_AP_003 thời điểm kết thúc)
			setAddFormError(err?.message || "Không thể gán nhân sự vào khu vực");
		} finally {
			setSubmittingAdd(false);
		}
	};

	// E-3: cấp tiếp = gán đợt mới. Mở form Gán điền sẵn người dùng, bắt đầu = max(hạn cũ, hiện tại)
	// (hạn cũ đã qua thì để trống = bây giờ lúc gửi). Không có sửa thời hạn bản ghi cũ.
	const handleOpenNextGrant = async (item) => {
		const oldEnd = new Date(item.validTo);
		setShowAddForm(true);
		setSelectedUser(item.user);
		setValidFromInput(oldEnd > new Date() ? toDateTimeLocal(oldEnd, true) : "");
		setValidToInput("");
		setIsIndefinite(false);
		setNoteInput("");
		setAddReasonInput("");
		setAddReasonError("");
		// Bản ghi AP không kèm cấp truy cập của người dùng -> tra lại để ô người dùng hiện đúng cấp
		try {
			const data = await searchUsers(item.user?.userCode, 0, 20);
			const match = (data?.content || []).find((u) => u.id === item.user?.id);
			if (match) setSelectedUser((cur) => (cur?.id === match.id ? match : cur));
		} catch (err) {
			console.error("Lỗi khi tải thông tin người dùng để gán đợt tiếp:", err);
		}
	};

	// Mở modal thu hồi
	const handleOpenRevoke = (item) => {
		setRevokeItem(item);
		setRevokeReason("");
		setRevokeReasonError("");
		setRevokeFormError("");
	};

	// Xác nhận thu hồi
	const handleConfirmRevoke = async (e) => {
		e?.preventDefault();
		if (!revokeItem) return;
		setRevokeFormError("");
		const trimmedRevokeReason = revokeReason.trim();
		if (!reasonLimits.isValid(trimmedRevokeReason)) {
			setRevokeReasonError(reasonLimits.error(trimmedRevokeReason));
			revokeReasonRef.current?.focus();
			return;
		}

		setSubmittingRevoke(true);
		try {
			await revokeAssignedPersonnel(area.id, revokeItem.id, {
				reason: trimmedRevokeReason,
			});
			toast.success(`Đã thu hồi quyền vào khu vực của ${revokeItem.user?.fullName}`);
			setRevokeItem(null);
			loadData();
		} catch (err) {
			console.error("Lỗi khi thu hồi quyền:", err);
			setRevokeFormError(err?.message || "Không thể thu hồi quyền gán");
		} finally {
			setSubmittingRevoke(false);
		}
	};

	// Status Badge Component
	const renderStatusBadge = (status) => {
		switch (status) {
			case "ACTIVE":
				return <span className="ap-badge ap-badge--active">Đang hiệu lực</span>;
			case "UPCOMING":
				return (
					<span className="ap-badge ap-badge--upcoming">Sắp hiệu lực</span>
				);
			case "EXPIRED":
				return <span className="ap-badge ap-badge--expired">Hết hạn</span>;
			case "REVOKED":
				return <span className="ap-badge ap-badge--revoked">Đã thu hồi</span>;
			default:
				return <span className="ap-badge">{status}</span>;
		}
	};

	const selectedUserAnnotation = selectedUser ? annotateUser(selectedUser) : null;

	const mainFooter = (
		<div className="ap-modal__footer">
			<span className="ap-modal__count">
				Hiển thị: <strong>{displayedList.length}</strong> /{" "}
				<strong>{allPersonnel.length}</strong> bản ghi
			</span>
			<Button
				variant="secondary"
				onClick={onClose}
				type="button"
			>
				Đóng
			</Button>
		</div>
	);

	return (
		<>
			<Modal
				isOpen={isOpen}
				onClose={onClose}
				title="Nhân viên chỉ định"
				subtitle={`Quản lý danh sách người được đặc cách vào khu vực: ${area.name}`}
				icon={Users}
				iconVariant="brand"
				size="xl"
				footer={mainFooter}
			>
				<div className="ap-modal-content">
					{/* Top Bar: Filters + Add Button */}
					<div className="ap-top-bar">
						<div className="ap-filter-tabs">
							{STATUS_FILTERS.map((f) => (
								<button
									key={f.key}
									type="button"
									className={`ap-filter-tab ${statusFilter === f.key ? "is-active" : ""}`}
									onClick={() => setStatusFilter(f.key)}
								>
									{f.label}
								</button>
							))}
						</div>

						{isFacilityManager && (
							<Button
								variant={showAddForm ? "secondary" : "primary"}
								size="sm"
								icon={showAddForm ? X : UserPlus}
								onClick={() => setShowAddForm(!showAddForm)}
							>
								{showAddForm ? "Đóng form gán" : "+ Gán nhân sự"}
							</Button>
						)}
					</div>

					{/* Form Thêm Nhân Sự (Facility Manager) */}
					{isFacilityManager && showAddForm && (
						<form
							onSubmit={handleCreateAssignment}
							className="ap-add-form"
						>
							<div className="ap-add-form__header">
								<UserPlus
									size={16}
									className="ap-add-form__icon"
								/>
								<span className="ap-add-form__title">
									Gán người dùng vào khu vực
								</span>
							</div>

							{addFormError && (
								<div
									className="ap-revoke-warning"
									role="alert"
									style={{ marginBottom: "10px", background: "var(--theme-danger-soft, #fef2f2)", borderColor: "var(--theme-danger-border, #fecaca)", color: "var(--theme-danger-text, #dc2626)" }}
								>
									<AlertCircle size={16} className="shrink-0" />
									<div className="ap-revoke-warning__text">{addFormError}</div>
								</div>
							)}

							<div className="ap-add-form__grid">
								{/* User Search Combobox */}
								<div className="ap-form-group ap-form-group--full">
									<label className="ap-form-label">
										Người dùng <span className="ap-form-required">*</span>
									</label>
									<UserSearchCombobox
										onSelect={(u) => setSelectedUser(u)}
										selectedUser={selectedUser}
										onClear={() => setSelectedUser(null)}
										annotateUser={annotateUser}
										placeholder="Tìm theo tên hoặc mã người dùng (tối thiểu 2 ký tự)..."
									/>
									{selectedUserAnnotation && (
										<div className="ap-selected-user-hint">
											<AlertCircle
												size={14}
												className="ap-selected-user-hint__icon"
											/>
											<span>
												Người này đã có quyền tại khu vực. Chỉ gán được nếu khung
												thời gian mới không trùng.
											</span>
										</div>
									)}
								</div>

								{/* Valid From */}
								<div className="ap-form-group">
									<label className="ap-form-label">
										Hiệu lực từ{" "}
										<span className="ap-form-hint">(Bỏ trống = bây giờ)</span>
									</label>
									<input
										type="datetime-local"
										className="ap-form-input"
										value={validFromInput}
										onChange={(e) => setValidFromInput(e.target.value)}
									/>
									<div className="ap-form-hint">Nếu chọn thời điểm đã qua, quyền có hiệu lực từ lúc cấp.</div>
								</div>

								{/* Valid To */}
								<div className="ap-form-group">
									<label className="ap-form-label">Hiệu lực đến</label>
									<input
										type="datetime-local"
										className="ap-form-input"
										value={validToInput}
										onChange={(e) => {
											setValidToInput(e.target.value);
											if (e.target.value) setIsIndefinite(false);
										}}
										disabled={isIndefinite}
									/>
									<label className="ap-form-checkbox-inline">
										<input
											type="checkbox"
											checked={isIndefinite}
											onChange={(e) => {
												setIsIndefinite(e.target.checked);
												if (e.target.checked) setValidToInput("");
											}}
										/>
										<span>Hết giờ hành chính</span>
									</label>
									{isIndefinite && closingTimeHint && (
										<div className="ap-form-hint">{closingTimeHint}</div>
									)}
								</div>

								{/* Note */}
								<div className="ap-form-group ap-form-group--full">
									<label className="ap-form-label">Ghi chú (tùy chọn)</label>
									<input
										type="text"
										className="ap-form-input"
										placeholder="Ví dụ: Hiệu trưởng, Cán bộ phụ trách phòng thí nghiệm..."
										value={noteInput}
										onChange={(e) => setNoteInput(e.target.value)}
										maxLength={1000}
									/>
								</div>

								{/* Lý do bắt buộc, độ dài theo cấu hình (useReasonLimits) */}
								<div className="ap-form-group ap-form-group--full">
									<ReasonTextarea
										ref={addReasonRef}
										label="Lý do gán"
										required
										value={addReasonInput}
										onChange={(e) => {
											const val = e.target.value;
											setAddReasonInput(val);
											if (addReasonError && reasonLimits.isValid(val)) {
												setAddReasonError("");
											}
										}}
										minLength={reasonLimits.min}
										maxLength={reasonLimits.max}
										placeholder={`Nhập lý do phân quyền chỉ định (tối thiểu ${reasonLimits.min} ký tự, tối đa ${reasonLimits.max} ký tự)...`}
										rows={3}
										error={addReasonError}
									/>
								</div>
							</div>

							<div className="ap-add-form__actions">
								<Button
									type="button"
									variant="secondary"
									size="sm"
									onClick={() => setShowAddForm(false)}
									disabled={submittingAdd}
								>
									Huỷ
								</Button>
								<Button
									type="submit"
									variant="primary"
									size="sm"
									loading={submittingAdd}
									disabled={!selectedUser}
								>
									Xác nhận gán
								</Button>
							</div>
						</form>
					)}

					{/* Table List */}
					<div className="ap-table-container">
						{loading ? (
							<LoadingState size="sm" text="Đang tải danh sách nhân sự..." />
						) : loadError ? (
							<ErrorState size="sm" message={loadError} onRetry={loadData} />
						) : displayedList.length === 0 ? (
							<EmptyState
								size="sm"
								icon={Users}
								title="Không có nhân sự nào trong danh mục này"
								description={
									statusFilter === "ALL"
										? "Khu vực này hiện chưa có nhân sự nào được gán cố định."
										: "Không có bản ghi nào với trạng thái đã chọn."
								}
							/>
						) : (
							<table className="ap-table">
								<thead>
									<tr>
										<th>Mã số</th>
										<th>Họ và tên</th>
										<th>Vai trò</th>
										<th>Hiệu lực</th>
										<th>Trạng thái</th>
										<th>Người cấp</th>
										<th>Ghi chú</th>
										{isFacilityManager && (
											<th
												className="ap-th--sticky-actions"
												style={{ textAlign: "center" }}
											>
												Thao tác
											</th>
										)}
									</tr>
								</thead>
								<tbody>
									{displayedList.map((item) => {
										const isRevoked = item.status === "REVOKED";
										// BR-AP-30: chỉ thu hồi AP Đang hiệu lực / Sắp hiệu lực; Gán đợt tiếp cho AP có hạn Đang hiệu lực / Hết hạn
										const canRevoke = item.status === "ACTIVE" || item.status === "UPCOMING";
										const canNextGrant =
											Boolean(item.validTo) &&
											(item.status === "ACTIVE" || item.status === "EXPIRED");

										return (
											<tr
												key={item.id}
												className={isRevoked ? "ap-row--revoked" : ""}
											>
												<td className="ap-cell--code">
													{item.user?.userCode || "—"}
												</td>
												<td className="ap-cell--name">
													{item.user?.fullName || "—"}
												</td>
												<td>
													<span
														className={`ap-role-pill role--${item.user?.role}`}
													>
														{ROLE_LABELS[item.user?.role] ||
															item.user?.role ||
															"—"}
													</span>
												</td>
												<td className="ap-cell--validity">
													<div className="ap-validity-row">
														<span className="ap-validity-label">Từ:</span>
														<span className="ap-validity-val">
															{formatDisplayDateTime(
																item.validFrom || item.createdAt,
															)}
														</span>
													</div>
													<div className="ap-validity-row">
														<span className="ap-validity-label">Đến:</span>
														<span className="ap-validity-val">
															{item.validTo ? (
																formatDisplayDateTime(item.validTo)
															) : (
																<span className="ap-text--indefinite">
																	Không thời hạn
																</span>
															)}
														</span>
													</div>
												</td>
												<td>{renderStatusBadge(item.status)}</td>
												<td
													className="ap-cell--creator"
													title={item.createdBy || "—"}
												>
													{item.createdBy || "—"}
												</td>
												<td
													className="ap-cell--note"
													title={
														isRevoked
															? `Lý do thu hồi: ${item.revokeReason || "—"}`
															: (item.note || "—")
													}
												>
													{isRevoked ? (
														<span className="ap-revoke-note">
															Thu hồi: {item.revokeReason}
														</span>
													) : (
														item.note || "—"
													)}
												</td>

												{/* Actions for FM */}
												{isFacilityManager && (
													<td
														className="ap-cell--sticky-actions"
														style={{ textAlign: "center" }}
													>
														{canNextGrant || canRevoke ? (
															<div className="ap-actions">
																{canNextGrant && (
																	<button
																		type="button"
																		className="ap-action-btn ap-action-btn--next"
																		onClick={() => handleOpenNextGrant(item)}
																		title="Gán đợt tiếp"
																	>
																		<CalendarPlus size={14} />
																	</button>
																)}
																{canRevoke && (
																	<button
																		type="button"
																		className="ap-action-btn ap-action-btn--revoke"
																		onClick={() => handleOpenRevoke(item)}
																		title="Thu hồi quyền gán"
																	>
																		<UserX size={14} />
																	</button>
																)}
															</div>
														) : (
															<span className="ap-action-disabled">—</span>
														)}
													</td>
												)}
											</tr>
										);
									})}
								</tbody>
							</table>
						)}
					</div>
				</div>
			</Modal>

			{/* Modal Con: Thu hồi quyền (Bắt buộc nhập lý do) */}
			{revokeItem && (
				<Modal
					isOpen={Boolean(revokeItem)}
					onClose={() => setRevokeItem(null)}
					title="Thu hồi quyền chỉ định vào khu vực"
					subtitle={`Thu hồi quyền của: ${revokeItem.user?.fullName} (${revokeItem.user?.userCode})`}
					icon={UserX}
					iconVariant="danger"
					size="sm"
					footer={
						<div className="ap-modal__footer">
							<Button
								variant="secondary"
								onClick={() => setRevokeItem(null)}
								disabled={submittingRevoke}
							>
								Huỷ
							</Button>
							<Button
								variant="danger"
								onClick={handleConfirmRevoke}
								loading={submittingRevoke}
							>
								Xác nhận thu hồi
							</Button>
						</div>
					}
				>
					<div className="ap-revoke-form">
						<div className="ap-revoke-warning">
							<AlertCircle
								size={18}
								className="ap-revoke-warning__icon"
							/>
							<div className="ap-revoke-warning__text">
								Hành động này sẽ <strong>thu hồi quyền cố định</strong> của
								người dùng tại khu vực này. Người dùng sẽ không thể vào khu vực
								trừ khi được cấp quyền lại hoặc có đơn được duyệt.
							</div>
						</div>

						<div
							className="ap-form-group"
							style={{ marginTop: "12px" }}
						>
							<ReasonTextarea
								ref={revokeReasonRef}
								label="Lý do thu hồi"
								required
								value={revokeReason}
								onChange={(e) => {
									const val = e.target.value;
									setRevokeReason(val);
									if (revokeReasonError && reasonLimits.isValid(val)) {
										setRevokeReasonError("");
									}
								}}
								minLength={reasonLimits.min}
								maxLength={reasonLimits.max}
								placeholder={`Nhập lý do thu hồi (tối thiểu ${reasonLimits.min} ký tự, tối đa ${reasonLimits.max} ký tự)...`}
								rows={3}
								error={revokeReasonError}
							/>
						</div>
						{revokeFormError && (
							<div
								className="ap-revoke-warning"
								role="alert"
								style={{ marginTop: "10px", background: "var(--theme-danger-soft, #fef2f2)", borderColor: "var(--theme-danger-border, #fecaca)", color: "var(--theme-danger-text, #dc2626)" }}
							>
								<AlertCircle size={16} className="shrink-0" />
								<div className="ap-revoke-warning__text">{revokeFormError}</div>
							</div>
						)}
					</div>
				</Modal>
			)}
		</>
	);
}
