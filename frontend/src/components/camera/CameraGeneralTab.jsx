import React, { useMemo, useState, useEffect } from "react";
import { useNavigate } from "react-router-dom";
import {
	MapPin,
	Save,
	Loader2,
	ExternalLink,
	Pencil,
	X,
	CheckCircle2,
	AlertCircle,
	ShieldCheck,
} from "lucide-react";
import { getLevelConfig } from "../../utils/areaHelpers";
import { formatLocation } from "../../utils/formatLocation";
import {
	resolveCameraTypeConfig,
} from "../../utils/campusCameraHelpers";

export default function CameraGeneralTab({
	camera,
	generalForm,
	setGeneralForm,
	availableAreas = [],
	saving,
	onSubmit,
	isAdmin = true,
	showAreaExternalLink = false,
	mapPlacement = null,
	isPickingLocationOnMap = false,
	onPickLocationOnMap = null,
	isEditing: controlledIsEditing,
	onEditingChange = null,
	onCancelEdit = null,
	hasUpdatedPinInEdit = false,
	onEditScopeChange = null,
}) {
	const navigate = useNavigate();
	const [internalIsEditing, setInternalIsEditing] = useState(false);

	const isEditing =
		controlledIsEditing !== undefined ? controlledIsEditing : internalIsEditing;

	const setEditing = (next) => {
		if (controlledIsEditing === undefined) {
			setInternalIsEditing(next);
		}
		onEditingChange?.(next);
	};

	const canChangeLocationScope = Boolean(onPickLocationOnMap);

	// Tự động trở về Read Mode khi đổi sang camera khác
	useEffect(() => {
		setInternalIsEditing(false);
	}, [camera?.id]);

	const activeCameraType =
		generalForm.cameraType ||
		camera?.cameraType ||
		(camera?.assignedArea?.areaLevel === "PUBLIC"
			? "PUBLIC_AREA"
			: "RESTRICTED_AREA");
	const typeConfig = resolveCameraTypeConfig(activeCameraType);
	const isCorridorType = activeCameraType === "CORRIDOR";

	const originalCameraType =
		camera?.cameraType ||
		(camera?.assignedArea?.areaLevel === "PUBLIC"
			? "PUBLIC_AREA"
			: "RESTRICTED_AREA");
	const originalAreaId = String(
		camera?.areaId ||
			camera?.assignedArea?.id ||
			camera?.assignedAreas?.[0]?.id ||
			"",
	);
	const hasLocationScopeChanged =
		activeCameraType !== originalCameraType ||
		(!isCorridorType && String(generalForm.areaId || "") !== originalAreaId);
	const requiresNewPinOnMap =
		Boolean(onPickLocationOnMap) &&
		hasLocationScopeChanged &&
		!hasUpdatedPinInEdit;

	const selectedArea = useMemo(() => {
		if (isCorridorType) return null;
		return (
			availableAreas.find((a) => String(a.id) === String(generalForm.areaId)) ||
			camera?.assignedArea ||
			camera?.assignedAreas?.[0] ||
			null
		);
	}, [availableAreas, generalForm.areaId, camera, isCorridorType]);

	const selectedLevelCfg = selectedArea
		? getLevelConfig(selectedArea.areaLevel || selectedArea.areaAccessLevel)
		: null;

	const resolvedBuilding =
		selectedArea?.building ||
		mapPlacement?.building ||
		camera?.mapBuilding ||
		camera?.building ||
		generalForm.mapBuilding ||
		null;
	const resolvedFloorOrder =
		mapPlacement?.floorOrder ??
		camera?.mapFloorOrder ??
		generalForm.mapFloorOrder ??
		null;
	const resolvedFloorLabel =
		selectedArea?.floor ||
		camera?.floor ||
		(resolvedFloorOrder != null && Number.isFinite(Number(resolvedFloorOrder))
			? Number(resolvedFloorOrder) === 0
				? "Tầng Trệt"
				: `Tầng ${Number(resolvedFloorOrder)}`
			: null);

	const areaLocationSubtitle = formatLocation(
		resolvedBuilding,
		resolvedFloorLabel,
	);

	const handleStartEdit = () => {
		setEditing(true);
	};

	const handleCancel = () => {
		if (camera) {
			const fallbackAreaId =
				camera.areaId ||
				camera.assignedArea?.id ||
				camera.assignedAreas?.[0]?.id ||
				"";
			setGeneralForm({
				name: camera.name || "",
				cameraType:
					camera.cameraType ||
					(camera.assignedArea?.areaLevel === "PUBLIC"
						? "PUBLIC_AREA"
						: "RESTRICTED_AREA"),
				areaId: fallbackAreaId,
				mapBuilding: camera.mapBuilding || "",
				mapFloorOrder: camera.mapFloorOrder ?? 0,
			});
		}
		onCancelEdit?.();
		setEditing(false);
	};

	const handleFormSubmit = async (e) => {
		if (requiresNewPinOnMap || (!isCorridorType && !generalForm.areaId)) {
			e.preventDefault();
			onPickLocationOnMap?.();
			return;
		}
		const res = await onSubmit?.(e);
		if (res !== false) {
			setEditing(false);
		}
	};

	// 1. CHẾ ĐỘ XEM (READ MODE) — Tinh gọn, rõ ràng, chống thao tác nhầm
	if (!isEditing) {
		return (
			<div className="cam-general-read">
				<div className="cam-general-read__top">
					<span className="cam-general-read__section-title">
						Thông tin vị trí
					</span>
					{isAdmin && (
						<button
							type="button"
							className="cam-general-read__edit-btn"
							onClick={handleStartEdit}
						>
							<Pencil size={13} />
							<span>Chỉnh sửa</span>
						</button>
					)}
				</div>

				<div className="cam-general-read__list">
					<div className="cam-general-read__item">
						<span className="cam-general-read__label">Mã camera</span>
						<div className="cam-general-read__value-row">
							<span className="cam-general-read__code-pill">
								{camera?.cameraCode || "—"}
							</span>
						</div>
					</div>

					<div className="cam-general-read__item">
						<span className="cam-general-read__label">Chế độ AI</span>
						<div className="cam-general-read__value-row">
							<span
								className={`cam-type-badge cam-type-badge--${activeCameraType.toLowerCase()}`}
							>
								<ShieldCheck size={13} />
								<span>{typeConfig.badgeLabel}</span>
							</span>
						</div>
					</div>

					<div className="cam-general-read__item">
						<span className="cam-general-read__label">
							{isCorridorType ? "Vị trí hành lang" : "Khu vực phụ trách"}
						</span>
						{isCorridorType ? (
							<div className="cam-general-read__area-box">
								<div className="cam-general-read__area-main">
									<span className="cam-general-read__value-primary">
										Hành lang chung
									</span>
								</div>
								{areaLocationSubtitle && (
									<span className="cam-general-read__subtext">
										{areaLocationSubtitle}
									</span>
								)}
							</div>
						) : selectedArea ? (
							<div className="cam-general-read__area-box">
								<div className="cam-general-read__area-main">
									<span className="cam-general-read__value-primary">
										{selectedArea.name}
									</span>
									{selectedLevelCfg && (
										<span
											className={`level-badge ${selectedLevelCfg.badgeClass || ""}`}
										>
											{selectedLevelCfg.badgeLabel || selectedLevelCfg.name}
										</span>
									)}
								</div>
								{areaLocationSubtitle && (
									<span className="cam-general-read__subtext">
										{areaLocationSubtitle}
									</span>
								)}
								{showAreaExternalLink && (
									<button
										type="button"
										onClick={() => navigate("/admin/areas")}
										className="cam-general-read__link-btn"
									>
										<ExternalLink size={12} />
										<span>Đến danh sách khu vực</span>
									</button>
								)}
							</div>
						) : (
							<span className="cam-general-read__subtext">
								Chưa gán khu vực
							</span>
						)}
					</div>

					{(onPickLocationOnMap || mapPlacement) && (
						<div className="cam-general-read__item">
							<span className="cam-general-read__label">
								Vị trí trên bản đồ 2D
							</span>
							{mapPlacement ? (
								<div className="cam-general-read__pin-status cam-general-read__pin-status--ok">
									<CheckCircle2 size={14} />
									<span>
										Đã ghim vị trí (
										{areaLocationSubtitle ||
											mapPlacement.building ||
											"Khuôn viên"}
										)
									</span>
								</div>
							) : (
								<div className="cam-general-read__pin-status cam-general-read__pin-status--warn">
									<AlertCircle size={14} />
									<span>Chưa ghim trên bản đồ</span>
								</div>
							)}
						</div>
					)}
				</div>
			</div>
		);
	}

	// 2. CHẾ ĐỘ CHỈNH SỬA (EDIT MODE)
	return (
		<form
			onSubmit={handleFormSubmit}
			className="tab-form"
		>
			<div className="cam-general-edit__top">
				<span className="cam-general-read__section-title">
					Chỉnh sửa vị trí
				</span>
			</div>

			<div className="cam-edit-summary-grid">
				<div className="cam-edit-summary-cell">
					<span className="cam-edit-summary-cell__label">Mã camera</span>
					<span className="cam-general-read__code-pill">
						{camera?.cameraCode || "—"}
					</span>
				</div>
				<div className="cam-edit-summary-cell">
					<span className="cam-edit-summary-cell__label">Chế độ AI</span>
					<div className="cam-general-read__value-row">
						<span
							className={`cam-type-badge cam-type-badge--${activeCameraType.toLowerCase()}`}
						>
							<ShieldCheck size={13} />
							<span>{typeConfig.badgeLabel}</span>
						</span>
					</div>
				</div>
			</div>

			<div className="form-grid">
				<div className="form-group col-span-2">
					<label>{isCorridorType ? "Vị trí hành lang" : "Khu vực & Vị trí ghim"}</label>
					<div className="cam-edit-location-card">
						<div className="cam-edit-location-card__head">
							<span className="cam-edit-location-card__title">
								{isCorridorType
									? "Hành lang chung"
									: selectedArea
										? selectedArea.name
										: "Chưa chọn phòng phụ trách"}
							</span>
							{!isCorridorType && selectedLevelCfg && (
								<span
									className={`level-badge ${selectedLevelCfg.badgeClass || ""}`}
								>
									{selectedLevelCfg.badgeLabel || selectedLevelCfg.name}
								</span>
							)}
						</div>

						<div className="cam-edit-location-card__sub">
							<MapPin size={13} />
							<span>
								{areaLocationSubtitle ||
									(isCorridorType
										? "Nhấp sàn hành lang trên bản đồ 2D để chọn tầng"
										: canChangeLocationScope
											? "Nhấp vào phòng trên bản đồ 2D để chọn khu vực và đặt ghim"
											: "Mở camera trên Bản đồ 2D để chọn lại khu vực")}
							</span>
						</div>

						{showAreaExternalLink && !isCorridorType && (
							<div>
								<button
									type="button"
									onClick={() => navigate("/admin/areas")}
									className="cam-general-read__link-btn"
								>
									<ExternalLink size={12} />
									<span>Đến danh sách khu vực</span>
								</button>
							</div>
						)}

						{!canChangeLocationScope && isAdmin && (
							<div
								className="cam-map-card__hint"
								style={{ color: "#b45309" }}
							>
								Mở camera trên <strong>Bản đồ 2D</strong> để đổi khu vực hoặc loại vị trí.
							</div>
						)}

						{onPickLocationOnMap && isAdmin && (
							<div className="cam-edit-location-card__footer">
								<button
									type="button"
									className={`cam-pick-3d-btn cam-map-card__pick-btn ${isPickingLocationOnMap ? "cam-pick-3d-btn--active" : ""}`}
									onClick={onPickLocationOnMap}
								>
									<MapPin size={14} />
									<span>
										{isPickingLocationOnMap
											? "Đang chờ chọn trên bản đồ 2D..."
											: "Đổi vị trí trên bản đồ"}
									</span>
								</button>

								{requiresNewPinOnMap ? (
									<p
										className="cam-map-card__empty"
										style={{ color: "#b45309", fontWeight: 500, margin: 0 }}
									>
										Cần đặt ghim mới trên bản đồ 2D trước khi lưu.
									</p>
								) : hasLocationScopeChanged && hasUpdatedPinInEdit ? (
									<div
										className="cam-map-card__hint"
										style={{ color: "#15803d", fontWeight: 500 }}
									>
										Đã cập nhật ghim mới — bấm <strong>Lưu thông tin</strong> để hoàn tất.
									</div>
								) : !mapPlacement ? (
									<p className="cam-map-card__empty" style={{ margin: 0 }}>
										Chưa đặt ghim trên bản đồ.
									</p>
								) : (
									<div className="cam-map-card__hint">
										Kéo icon trên bản đồ để dời vị trí.
									</div>
								)}
							</div>
						)}
					</div>
				</div>
			</div>

			{isAdmin && (
				<div className="form-actions cam-general-edit__actions">
					<button
						type="button"
						className="btn-cancel-edit"
						onClick={handleCancel}
						disabled={saving}
					>
						<X size={15} />
						<span>Hủy</span>
					</button>
					<button
						type="submit"
						className="btn-save"
						disabled={saving || requiresNewPinOnMap}
						title={
							requiresNewPinOnMap
								? "Vui lòng chọn lại vị trí ghim trên bản đồ cho khu vực mới"
								: undefined
						}
					>
						{saving ? (
							<Loader2
								className="animate-spin"
								size={16}
							/>
						) : (
							<Save size={16} />
						)}
						<span>Lưu thông tin</span>
					</button>
				</div>
			)}
		</form>
	);
}
