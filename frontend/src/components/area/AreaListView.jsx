import React, { useState, useMemo, useEffect, useRef } from "react";
import { useNavigate } from "react-router-dom";
import {
	Users,
	Pencil,
	Ban,
	Layers,
	Archive,
	Search,
	X,
	RotateCcw,
	AlertCircle,
	ChevronDown,
	ChevronRight,
} from "lucide-react";
import { LoadingState, EmptyState, ErrorState } from "../ui";
import { getLevelConfig } from "../../utils/areaHelpers";
import { formatLocation } from "../../utils/formatLocation";
import { toggleCollapsedSectionMap } from "../../utils/campusCameraHelpers";

const formatEventUntil = (openUntil) => {
	if (!openUntil) return "";
	const d = new Date(openUntil);
	const timeStr = d.toLocaleTimeString("vi-VN", {
		hour: "2-digit",
		minute: "2-digit",
	});
	const today = new Date();
	const isToday =
		d.getDate() === today.getDate() &&
		d.getMonth() === today.getMonth() &&
		d.getFullYear() === today.getFullYear();
	return isToday
		? timeStr
		: `${timeStr} (${d.toLocaleDateString("vi-VN", { day: "2-digit", month: "2-digit" })})`;
};

const TYPE_PRIORITY = {
	HIGHLY_CONFIDENTIAL: 1,
	CONFIDENTIAL: 2,
	PUBLIC: 3,
};

const LEVEL_SECTIONS = [
	{
		key: "LEVEL_3",
		levelNumber: 3,
		title: "CẤP 3 · BẢO MẬT CAO",
		badgeLabel: "Cấp 3",
		dotColor: "#e11d48",
		filter: (a) =>
			a.areaAccessLevel === 3 || a.areaLevel === "HIGHLY_CONFIDENTIAL",
	},
	{
		key: "LEVEL_2",
		levelNumber: 2,
		title: "CẤP 2 · BẢO MẬT",
		badgeLabel: "Cấp 2",
		dotColor: "#f59e0b",
		filter: (a) => a.areaAccessLevel === 2 || a.areaLevel === "CONFIDENTIAL",
	},
	{
		key: "LEVEL_1",
		levelNumber: 1,
		title: "CẤP 1 · CÔNG KHAI",
		badgeLabel: "Cấp 1",
		dotColor: "#10b981",
		filter: (a) => a.areaAccessLevel === 1 || a.areaLevel === "PUBLIC",
	},
];

export default function AreaListView({
	floorAreas = [],
	selectedAreaId,
	isAdmin = false,
	isFacilityManager = false,
	onSelectArea,
	onOpenCreateModal,
	onOpenAssignedPersonnelModal,
	onOpenEditModal,
	onOpenDeactivateModal,
	onStartRebind3d,
	showDeactivated = false,
	onToggleShowDeactivated,
	deactivatedAreas = [],
	deactivatedLoading = false,
	deactivatedError = null,
	onFetchDeactivated,
	onOpenRestoreModal,
}) {
	const navigate = useNavigate();
	const [searchFilter, setSearchFilter] = useState("");
	const [selectedLevelFilter, setSelectedLevelFilter] = useState("ALL");
	const [collapsedSections, setCollapsedSections] = useState({});
	const sidebarContentRef = useRef(null);
	const prevSelectedAreaIdRef = useRef(selectedAreaId);
	const pendingScrollAreaIdRef = useRef(null);

	// Khi selectedAreaId thay đổi (ví dụ click phòng trên bản đồ), tự mở section tương ứng và đánh dấu cần cuộn tới
	useEffect(() => {
		if (selectedAreaId == null || showDeactivated) {
			prevSelectedAreaIdRef.current = selectedAreaId;
			pendingScrollAreaIdRef.current = null;
			return;
		}
		if (prevSelectedAreaIdRef.current === selectedAreaId) return;
		prevSelectedAreaIdRef.current = selectedAreaId;

		const targetArea = floorAreas.find((a) => a.id === selectedAreaId);
		if (!targetArea) return;

		pendingScrollAreaIdRef.current = selectedAreaId;

		if (selectedLevelFilter !== "ALL") {
			const matchesLevel = LEVEL_SECTIONS.some(
				(sec) => sec.levelNumber === selectedLevelFilter && sec.filter(targetArea),
			);
			if (!matchesLevel) {
				setSelectedLevelFilter("ALL");
			}
		}

		const matchedSection = LEVEL_SECTIONS.find((sec) => sec.filter(targetArea));
		const sectionKey = matchedSection ? matchedSection.key : "OTHER";
		setCollapsedSections((prev) =>
			prev[sectionKey] ? { ...prev, [sectionKey]: false } : prev,
		);
	}, [selectedAreaId, showDeactivated, floorAreas, selectedLevelFilter]);

	// Cuộn danh sách bên trái tới khu vực đang chọn sau khi section/filter đã cập nhật trong DOM
	useEffect(() => {
		const targetId = pendingScrollAreaIdRef.current;
		if (targetId == null || showDeactivated) return;

		const container = sidebarContentRef.current;
		if (!container) return;

		const selector = `[data-area-id="${CSS.escape(String(targetId))}"]`;
		const row = container.querySelector(selector);
		if (!row) {
			if (searchFilter.trim()) {
				pendingScrollAreaIdRef.current = null;
			}
			return;
		}

		pendingScrollAreaIdRef.current = null;
		const containerRect = container.getBoundingClientRect();
		const rowRect = row.getBoundingClientRect();
		const isVisible =
			rowRect.top >= containerRect.top && rowRect.bottom <= containerRect.bottom;
		if (!isVisible) {
			row.scrollIntoView({ behavior: "smooth", block: "center" });
		}
	}, [selectedAreaId, showDeactivated, collapsedSections, selectedLevelFilter, searchFilter, floorAreas]);

	// Đếm số lượng khu vực theo từng cấp độ bảo mật cho thanh pill bộ lọc
	const levelCounts = useMemo(() => {
		const counts = { ALL: floorAreas.length, 1: 0, 2: 0, 3: 0 };
		floorAreas.forEach((a) => {
			if (a.areaAccessLevel === 1 || a.areaLevel === "PUBLIC") counts[1]++;
			else if (a.areaAccessLevel === 2 || a.areaLevel === "CONFIDENTIAL")
				counts[2]++;
			else if (a.areaAccessLevel === 3 || a.areaLevel === "HIGHLY_CONFIDENTIAL")
				counts[3]++;
		});
		return counts;
	}, [floorAreas]);

	const displayedSections = useMemo(() => {
		if (selectedLevelFilter === "ALL") return LEVEL_SECTIONS;
		return LEVEL_SECTIONS.filter(
			(sec) => sec.levelNumber === selectedLevelFilter,
		);
	}, [selectedLevelFilter]);

	// Lọc danh sách khu vực hoạt động theo ô tìm kiếm
	const filteredActiveAreas = useMemo(() => {
		if (!searchFilter.trim()) return floorAreas;
		const q = searchFilter.toLowerCase().trim();
		return floorAreas.filter(
			(a) =>
				(a.name || "").toLowerCase().includes(q) ||
				(a.building || "").toLowerCase().includes(q) ||
				(a.floor || "").toLowerCase().includes(q),
		);
	}, [floorAreas, searchFilter]);

	// Lọc danh sách khu vực vô hiệu hóa theo ô tìm kiếm
	const filteredDeactivatedAreas = useMemo(() => {
		if (!searchFilter.trim()) return deactivatedAreas;
		const q = searchFilter.toLowerCase().trim();
		return deactivatedAreas.filter(
			(a) =>
				(a.name || "").toLowerCase().includes(q) ||
				(a.building || "").toLowerCase().includes(q) ||
				(a.floor || "").toLowerCase().includes(q),
		);
	}, [deactivatedAreas, searchFilter]);

	// Render một hàng khu vực theo chuẩn High-Density (tối giản, thanh thoát, không dùng card chiếm diện tích)
	const renderAreaRow = (area) => {
		const isSelected = selectedAreaId === area.id;
		const levelKey =
			area.areaLevel || area.level?.code || area.level || "PUBLIC";
		const levelConfig = getLevelConfig(levelKey);
		const locationStr = formatLocation(area.building, area.floor);
		const isUnpositioned =
			area.centerLatitude == null || area.centerLongitude == null;

		return (
			<div
				key={area.id}
				data-area-id={area.id}
				className={`zone-item-row ${isSelected ? "zone-item-row--selected" : ""}`}
			>
				<button
					type="button"
					className="zone-item-row__hit-area"
					aria-label={`Khu vực ${area.name}, ${levelConfig.name}`}
					aria-pressed={isSelected}
					onClick={() => onSelectArea(area.id)}
				/>
				{/* Bên trái: Tên khu vực và Vị trí tòa/tầng */}
				<div className="zone-item-row__info">
					<div className="zone-item-row__title-wrap">
						<span
							className="zone-item-row__title"
							title={area.name}
						>
							{area.name}
						</span>
						{isUnpositioned &&
							(isAdmin && onStartRebind3d ? (
								<button
									type="button"
									className="zone-card__pill-unpositioned"
									title="Chọn block 3D cho khu vực này"
									onClick={(e) => {
										e.stopPropagation();
										onStartRebind3d(area);
									}}
								>
									Chưa gắn block 3D
								</button>
							) : (
								<span className="zone-card__pill-unpositioned zone-card__pill-unpositioned--static">
									Chưa gắn block 3D
								</span>
							))}
						{area.eventActive && area.openUntil && (
							<span
								className="zone-card__pill-event"
								title={`Chế độ sự kiện đang mở đến ${formatEventUntil(area.openUntil)}`}
							>
								Sự kiện
							</span>
						)}
						{area.upcomingScheduleCount > 0 &&
							(isFacilityManager ? (
								<button
									type="button"
									className="zone-card__pill-schedule"
									title="Số lịch sự kiện đã đặt — bấm để xem ở Quản lý sự kiện"
									onClick={(e) => {
										e.stopPropagation();
										navigate(`/admin/events?areaId=${area.id}&status=SCHEDULED`);
									}}
								>
									{area.upcomingScheduleCount} lịch
								</button>
							) : (
								<span
									className="zone-card__pill-schedule"
									title="Số lịch sự kiện đã đặt"
								>
									{area.upcomingScheduleCount} lịch
								</span>
							))}
					</div>
					<div
						className="zone-item-row__location"
						title={locationStr || "Chưa gán tòa/tầng"}
					>
						{locationStr || "Chưa gán tòa/tầng"}
					</div>
				</div>

				{/* Bên phải: Nút thao tác nhanh */}
				<div className="zone-item-row__meta">
					<div
						className="zone-item-row__actions"
						onClick={(e) => e.stopPropagation()}
					>
						{/* Nút gán nhân sự: Dành cho Facility Manager ở khu vực Cấp 2 & Cấp 3 */}
						{isFacilityManager && levelKey !== "PUBLIC" && (
							<button
								type="button"
								className="zone-item-row__action-btn"
								onClick={(e) => {
									e.stopPropagation();
									onOpenAssignedPersonnelModal(area);
								}}
								title="Danh sách nhân sự chỉ định"
								aria-label={`Danh sách nhân sự chỉ định của ${area.name}`}
							>
								<Users size={13} />
							</button>
						)}

						{/* Nút Sửa & Vô hiệu hóa: Dành riêng cho ADMIN */}
						{isAdmin && (
							<>
								<button
									type="button"
									className="zone-item-row__action-btn"
									onClick={(e) => {
										e.stopPropagation();
										onSelectArea(area.id);
										onOpenEditModal(area);
									}}
									title="Sửa khu vực"
									aria-label={`Sửa khu vực ${area.name}`}
								>
									<Pencil size={13} />
								</button>
								<button
									type="button"
									className="zone-item-row__action-btn zone-item-row__action-btn--danger"
									onClick={(e) => {
										e.stopPropagation();
										onSelectArea(area.id);
										onOpenDeactivateModal(area);
									}}
									title="Vô hiệu hóa khu vực"
									aria-label={`Vô hiệu hóa khu vực ${area.name}`}
								>
									<Ban size={13} />
								</button>
							</>
						)}
					</div>
				</div>
			</div>
		);
	};

	return (
		<div className="zone-sidebar-wrapper">
			{/* 1. Header Sidebar: Tabs trạng thái (Admin) hoặc Tiêu đề (FM) */}
			<div className="zone-sidebar-header">
				{isAdmin && onToggleShowDeactivated ? (
					<div
						className="zone-sidebar-tabs"
						role="tablist"
						aria-label="Lọc trạng thái khu vực"
					>
						<button
							type="button"
							role="tab"
							aria-selected={!showDeactivated}
							className={`zone-sidebar-tab ${
								!showDeactivated ? "zone-sidebar-tab--active" : ""
							}`}
							onClick={() => onToggleShowDeactivated(false)}
						>
							<Layers size={13} />
							<span>Hoạt động</span>
							<span className="zone-sidebar-tab__badge">
								{floorAreas.length}
							</span>
						</button>
						<button
							type="button"
							role="tab"
							aria-selected={showDeactivated}
							className={`zone-sidebar-tab ${
								showDeactivated ? "zone-sidebar-tab--active" : ""
							}`}
							onClick={() => onToggleShowDeactivated(true)}
						>
							<Archive size={13} />
							<span>Vô hiệu hóa</span>
							{deactivatedAreas?.length > 0 && (
								<span className="zone-sidebar-tab__badge zone-sidebar-tab__badge--muted">
									{deactivatedAreas.length}
								</span>
							)}
						</button>
					</div>
				) : (
					<div className="zone-sidebar-title-simple">
						<div className="zone-sidebar-title-group">
							<Layers
								size={14}
								className="zone-sidebar-title-icon"
							/>
							<span className="zone-sidebar-title-text">Khu vực hoạt động</span>
						</div>
						<span className="zone-sidebar-tab__badge">{floorAreas.length}</span>
					</div>
				)}
			</div>

			{/* 3. Search / Quick Filter Bar */}
			<div className="zone-sidebar-search-box">
				<Search
					size={13}
					className="zone-sidebar-search-icon"
				/>
				<input
					type="text"
					className="zone-sidebar-search-input"
					placeholder="Lọc khu vực trong danh sách..."
					value={searchFilter}
					onChange={(e) => setSearchFilter(e.target.value)}
					aria-label="Lọc khu vực trong danh sách"
				/>
				{searchFilter && (
					<button
						type="button"
						className="zone-sidebar-search-clear"
						onClick={() => setSearchFilter("")}
						aria-label="Xóa bộ lọc"
					>
						<X size={12} />
					</button>
				)}
			</div>

			{/* 3. Dãy filter cấp độ (Cấp 3 -> Cấp 2 -> Cấp 1) */}
			{!showDeactivated && (
				<div
					className="zone-level-filter-bar"
					role="toolbar"
					aria-label="Lọc cấp độ an ninh"
				>
					<button
						type="button"
						className={`zone-level-pill ${
							selectedLevelFilter === "ALL" ? "zone-level-pill--active" : ""
						}`}
						onClick={() => setSelectedLevelFilter("ALL")}
					>
						<span className="zone-level-pill__label">Tất cả</span>
						<span className="zone-level-pill__count">{levelCounts.ALL}</span>
					</button>
					<button
						type="button"
						className={`zone-level-pill ${
							selectedLevelFilter === 3 ? "zone-level-pill--active" : ""
						}`}
						onClick={() =>
							setSelectedLevelFilter(selectedLevelFilter === 3 ? "ALL" : 3)
						}
					>
						<span
							className="zone-level-pill__dot"
							style={{ backgroundColor: "#e11d48" }}
						/>
						<span className="zone-level-pill__label">Cấp 3</span>
						<span className="zone-level-pill__count">{levelCounts[3]}</span>
					</button>
					<button
						type="button"
						className={`zone-level-pill ${
							selectedLevelFilter === 2 ? "zone-level-pill--active" : ""
						}`}
						onClick={() =>
							setSelectedLevelFilter(selectedLevelFilter === 2 ? "ALL" : 2)
						}
					>
						<span
							className="zone-level-pill__dot"
							style={{ backgroundColor: "#f59e0b" }}
						/>
						<span className="zone-level-pill__label">Cấp 2</span>
						<span className="zone-level-pill__count">{levelCounts[2]}</span>
					</button>
					<button
						type="button"
						className={`zone-level-pill ${
							selectedLevelFilter === 1 ? "zone-level-pill--active" : ""
						}`}
						onClick={() =>
							setSelectedLevelFilter(selectedLevelFilter === 1 ? "ALL" : 1)
						}
					>
						<span
							className="zone-level-pill__dot"
							style={{ backgroundColor: "#10b981" }}
						/>
						<span className="zone-level-pill__label">Cấp 1</span>
						<span className="zone-level-pill__count">{levelCounts[1]}</span>
					</button>
				</div>
			)}

			{/* 3. Nội dung danh sách: Đang hoạt động hoặc Đã vô hiệu hóa */}
			<div className="zone-sidebar-content" ref={sidebarContentRef}>
				{showDeactivated && isAdmin ? (
					/* Danh sách khu vực đã vô hiệu hóa */
					<div className="zone-deactivated-list">
						{deactivatedLoading && (
							<LoadingState
								size="sm"
								text="Đang tải danh sách..."
							/>
						)}
						{!deactivatedLoading && deactivatedError && (
							<ErrorState
								size="sm"
								message={deactivatedError}
								onRetry={onFetchDeactivated}
							/>
						)}
						{!deactivatedLoading &&
							!deactivatedError &&
							filteredDeactivatedAreas.length === 0 && (
								<EmptyState
									size="sm"
									title={
										searchFilter.trim()
											? "Không có khu vực vô hiệu hóa nào khớp từ khóa"
											: "Không có khu vực nào đã vô hiệu hóa"
									}
								/>
							)}
						{!deactivatedLoading &&
							!deactivatedError &&
							filteredDeactivatedAreas.length > 0 && (
								<div className="zone-deactivated-items">
									{filteredDeactivatedAreas.map((a) => {
										const levelConfig = getLevelConfig(
											a.areaLevel || a.level?.code || a.level || "PUBLIC",
										);
										return (
											<div
												key={a.id}
												className="zone-deactivated-item"
											>
												<div className="zone-deactivated-item__info">
													<div className="zone-deactivated-item__name">
														{a.name}
													</div>
													<div className="zone-deactivated-item__meta">
														{formatLocation(a.building, a.floor) || "—"} ·{" "}
														{levelConfig.name}
													</div>
												</div>
												<button
													type="button"
													className="zone-card-compact__action-btn"
													onClick={() => onOpenRestoreModal(a)}
													title="Khôi phục khu vực"
													aria-label={`Khôi phục khu vực ${a.name}`}
												>
													<RotateCcw size={13} />
												</button>
											</div>
										);
									})}
								</div>
							)}
					</div>
				) : (
					/* Danh sách khu vực đang hoạt động */
					<>
						{filteredActiveAreas.length === 0 ? (
							<div className="area-empty-state">
								<div className="area-empty-state__icon">
									<AlertCircle size={24} />
								</div>
								<div className="area-empty-state__title">
									{searchFilter.trim()
										? "Không tìm thấy khu vực khớp từ khóa"
										: "Chưa có khu vực nào phù hợp bộ lọc"}
								</div>
								{isAdmin && !searchFilter.trim() && (
									<button
										type="button"
										className="zone-toolbar__add-btn"
										style={{ marginTop: "10px" }}
										onClick={onOpenCreateModal}
									>
										<span>Cấu hình phòng đầu tiên</span>
									</button>
								)}
							</div>
						) : (
							<div className="area-level-sections-container">
								{displayedSections.map((section) => {
									const areasInSection = filteredActiveAreas
										.filter(section.filter)
										.sort((a, b) => {
											const typeA =
												a.areaLevel || a.level?.code || a.level || "";
											const typeB =
												b.areaLevel || b.level?.code || b.level || "";
											const prioA = TYPE_PRIORITY[typeA] ?? 99;
											const prioB = TYPE_PRIORITY[typeB] ?? 99;
											if (prioA !== prioB) return prioA - prioB;
											return (a.name || "").localeCompare(b.name || "", "vi");
										});

									if (areasInSection.length === 0) return null;
									const isCollapsed = Boolean(collapsedSections[section.key]);

									return (
										<section
											key={section.key}
											className="area-level-section"
										>
											<div className="area-level-section__header">
												<button
													type="button"
													className="area-level-section__toggle"
													aria-expanded={!isCollapsed}
													onClick={() =>
														setCollapsedSections((prev) =>
															toggleCollapsedSectionMap(prev, section.key),
														)
													}
												>
													<div className="area-level-section__title-group">
														<span
															className="area-level-section__dot"
															style={{ backgroundColor: section.dotColor }}
														/>
														<h2 className="area-level-section__title">
															{section.title}
														</h2>
														<span className="area-level-section__count">
															({areasInSection.length})
														</span>
													</div>
													<span className="area-level-section__chevron">
														{isCollapsed ? (
															<ChevronRight size={14} />
														) : (
															<ChevronDown size={14} />
														)}
													</span>
												</button>
											</div>

											{!isCollapsed && (
												<div className="area-compact-list">
													{areasInSection.map(renderAreaRow)}
												</div>
											)}
										</section>
									);
								})}

								{/* Fallback nếu có khu vực chưa xác định cấp độ */}
								{(() => {
									const otherAreas = filteredActiveAreas
										.filter((a) => !LEVEL_SECTIONS.some((sec) => sec.filter(a)))
										.sort((a, b) =>
											(a.name || "").localeCompare(b.name || "", "vi"),
										);

									if (otherAreas.length === 0) return null;
									const isOtherCollapsed = Boolean(collapsedSections.OTHER);

									return (
										<section className="area-level-section">
											<div className="area-level-section__header">
												<button
													type="button"
													className="area-level-section__toggle"
													aria-expanded={!isOtherCollapsed}
													onClick={() =>
														setCollapsedSections((prev) =>
															toggleCollapsedSectionMap(prev, "OTHER"),
														)
													}
												>
													<div className="area-level-section__title-group">
														<span
															className="area-level-section__dot"
															style={{ backgroundColor: "#94a3b8" }}
														/>
														<h2 className="area-level-section__title">
															Khu vực khác
														</h2>
														<span className="area-level-section__count">
															({otherAreas.length})
														</span>
													</div>
													<span className="area-level-section__chevron">
														{isOtherCollapsed ? (
															<ChevronRight size={14} />
														) : (
															<ChevronDown size={14} />
														)}
													</span>
												</button>
											</div>
											{!isOtherCollapsed && (
												<div className="area-compact-list">
													{otherAreas.map(renderAreaRow)}
												</div>
											)}
										</section>
									);
								})()}
							</div>
						)}
					</>
				)}
			</div>
		</div>
	);
}
