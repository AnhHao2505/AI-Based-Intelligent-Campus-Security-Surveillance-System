import React, { useEffect, useMemo, useState } from "react";
import { Link, Navigate, useSearchParams } from "react-router-dom";
import {
	AlertCircle,
	AlertTriangle,
	ArrowRight,
	Bell,
	CalendarClock,
	CheckCircle2,
	Cpu,
	Search,
	Settings,
	ShieldCheck,
	UserCheck,
	Users,
	Video,
	X,
} from "lucide-react";
import { ErrorState, LoadingState, PageHeader } from "../../components/ui";
import SystemConfigItemCard from "../../components/system/SystemConfigItemCard";
import SystemConfigModals from "../../components/system/SystemConfigModals";
import useSystemConfigEditor from "../../hooks/useSystemConfigEditor";
import { formatDateTime } from "../../utils/formatDateTime";
import {
	CONFIG_GROUP_ORDER,
	describeNightAdjustment,
	matchesConfigSearch,
	normalizeSearchText,
} from "../../utils/systemConfigHelpers";
import "../../styles/SystemConfigPage.css";

const CONFIG_GROUP_META = {
	AI_CONFIG: { title: "AI & Nhận diện", Icon: Cpu },
	CAMERA_RECORDING: { title: "Camera & Ghi hình", Icon: Video },
	INCIDENT: { title: "Sự cố an ninh", Icon: AlertTriangle },
	GUARD: { title: "Ca trực & Bảo vệ", Icon: UserCheck },
	ACCESS_AND_EVENT: { title: "Đơn ra vào & Sự kiện", Icon: CalendarClock },
	GUEST: { title: "Khách tham quan", Icon: Users },
	NOTIFICATION: { title: "Thông báo", Icon: Bell },
	ACCOUNT: { title: "Tài khoản & Bảo mật", Icon: ShieldCheck },
};

const getGroupTitle = (group) =>
	CONFIG_GROUP_META[group]?.title || group || "Khác";

const getGroupIcon = (group) => {
	const Icon = CONFIG_GROUP_META[group]?.Icon || Settings;
	return <Icon size={18} className="syscfg-group-icon" />;
};

/**
 * Trang Cấu hình hệ thống: quản lý 62 tham số nghiệp vụ chia theo 8 tab.
 * Khối quản lý model AI & cấu hình vận hành mô hình đã tách riêng sang /admin/ai-models.
 */
export default function SystemConfigPage() {
	const [searchParams, setSearchParams] = useSearchParams();
	const tabParam = searchParams.get("tab");
	const aiProfileVersionParam = searchParams.get("aiProfileVersion");

	const editor = useSystemConfigEditor();
	const [searchQuery, setSearchQuery] = useState("");
	const [activeTab, setActiveTab] = useState(() =>
		CONFIG_GROUP_ORDER.includes(tabParam) ? tabParam : CONFIG_GROUP_ORDER[0],
	);

	// Đồng bộ tab khi điều hướng bằng URL (?tab=AI_CONFIG, ?tab=CAMERA_RECORDING...)
	useEffect(() => {
		if (tabParam && CONFIG_GROUP_ORDER.includes(tabParam)) {
			setActiveTab(tabParam);
		}
	}, [tabParam]);

	// Loại bỏ nhóm AI_MODEL khỏi Cấu hình hệ thống (nhóm này thuộc trang Quản lý model AI).
	const systemConfigs = useMemo(
		() =>
			(editor.configs || []).filter((cfg) => cfg.configGroup !== "AI_MODEL"),
		[editor.configs],
	);

	const groupedConfigs = useMemo(() => {
		const groups = new Map(CONFIG_GROUP_ORDER.map((group) => [group, []]));
		systemConfigs.forEach((cfg) => {
			const groupKey = cfg.configGroup || "OTHER";
			if (!groups.has(groupKey)) groups.set(groupKey, []);
			groups.get(groupKey).push(cfg);
		});
		for (const items of groups.values()) {
			items.sort((a, b) => (a.displayOrder ?? 0) - (b.displayOrder ?? 0));
		}
		return groups;
	}, [systemConfigs]);

	const visibleGroupKeys = useMemo(
		() =>
			Array.from(groupedConfigs.keys()).filter(
				(group) =>
					CONFIG_GROUP_ORDER.includes(group) ||
					(groupedConfigs.get(group)?.length || 0) > 0,
			),
		[groupedConfigs],
	);

	const normalizedQuery = useMemo(
		() => normalizeSearchText(searchQuery.trim()),
		[searchQuery],
	);

	const isSearching = normalizedQuery.length > 0;

	const displayedGroups = useMemo(() => {
		if (isSearching) {
			return visibleGroupKeys
				.map((group) => ({
					group,
					items: (groupedConfigs.get(group) || []).filter((cfg) =>
						matchesConfigSearch(cfg, normalizedQuery),
					),
				}))
				.filter((entry) => entry.items.length > 0);
		}
		const targetGroup = visibleGroupKeys.includes(activeTab)
			? activeTab
			: visibleGroupKeys[0];
		if (!targetGroup) return [];
		return [{ group: targetGroup, items: groupedConfigs.get(targetGroup) || [] }];
	}, [isSearching, visibleGroupKeys, groupedConfigs, normalizedQuery, activeTab]);

	const totalMatching = useMemo(
		() => displayedGroups.reduce((sum, entry) => sum + entry.items.length, 0),
		[displayedGroups],
	);

	// Tương thích liên kết cũ (?tab=ai-models hoặc ?aiProfileVersion=N) -> chuyển sang /admin/ai-models?version=N.
	if (tabParam === "ai-models" || aiProfileVersionParam) {
		const nextQuery = aiProfileVersionParam
			? `?version=${encodeURIComponent(aiProfileVersionParam)}`
			: "";
		return <Navigate to={`/admin/ai-models${nextQuery}`} replace />;
	}

	const handleSelectTab = (group) => {
		setActiveTab(group);
		setSearchParams(
			(prev) => {
				const next = new URLSearchParams(prev);
				next.set("tab", group);
				return next;
			},
			{ replace: true },
		);
	};

	return (
		<div className="syscfg-container">
			<PageHeader
				title="Cấu hình hệ thống"
				description="Quản lý ngưỡng nghiệp vụ nhận diện, camera, xử lý sự cố, ca trực, khách tham quan và bảo mật hệ thống."
			/>

			{editor.successMsg && (
				<div className="syscfg-alert syscfg-alert--success" role="status">
					<CheckCircle2 size={18} className="syscfg-alert__icon" />
					<div className="syscfg-alert__text">
						<span>{editor.successMsg}</span>
						{Array.isArray(editor.nightAdjustments) &&
							editor.nightAdjustments.length > 0 && (
								<ul className="syscfg-adjust-list">
									{editor.nightAdjustments.map((item, idx) => (
										<li key={`${item.areaName || "area"}-${idx}`}>
											{describeNightAdjustment(item, formatDateTime)}
										</li>
									))}
								</ul>
							)}
					</div>
				</div>
			)}

			{editor.errorMsg && (
				<div className="syscfg-alert syscfg-alert--error" role="alert">
					<AlertCircle size={18} className="syscfg-alert__icon" />
					<span className="syscfg-alert__text">{editor.errorMsg}</span>
				</div>
			)}

			{editor.loading ? (
				<LoadingState message="Đang tải cấu hình hệ thống..." />
			) : editor.loadError ? (
				<ErrorState message={editor.loadError} onRetry={editor.fetchConfigs} />
			) : (
				<>
					<div className="syscfg-search-bar">
						<div className="syscfg-search-input-wrap">
							<Search size={16} className="syscfg-search-icon" />
							<input
								type="text"
								className="syscfg-search-input"
								placeholder="Tìm theo tên tham số, mô tả hoặc mã cấu hình..."
								value={searchQuery}
								onChange={(e) => setSearchQuery(e.target.value)}
								aria-label="Tìm kiếm cấu hình hệ thống"
							/>
							{searchQuery && (
								<button
									type="button"
									className="syscfg-search-clear"
									onClick={() => setSearchQuery("")}
									aria-label="Xoá từ khoá tìm kiếm"
								>
									<X size={14} />
								</button>
							)}
						</div>
						{isSearching && (
							<span className="syscfg-search-count">
								Tìm thấy <strong>{totalMatching}</strong> tham số phù hợp
							</span>
						)}
					</div>

					{!isSearching && (
						<nav
							className="syscfg-tabs-nav"
							aria-label="Nhóm cấu hình hệ thống"
							role="tablist"
						>
							{visibleGroupKeys.map((group) => {
								const items = groupedConfigs.get(group) || [];
								const isActive = group === activeTab;
								return (
									<button
										key={group}
										type="button"
										role="tab"
										aria-selected={isActive}
										className={`syscfg-tab-btn ${isActive ? "syscfg-tab-btn--active" : ""} ${items.length === 0 ? "syscfg-tab-btn--empty" : ""}`}
										onClick={() => handleSelectTab(group)}
									>
										{getGroupIcon(group)}
										<span>{getGroupTitle(group)}</span>
										<span className="syscfg-tab-badge">{items.length}</span>
									</button>
								);
							})}
						</nav>
					)}

					{!isSearching && activeTab === "AI_CONFIG" && (
						<div className="syscfg-ai-banner">
							<div className="syscfg-ai-banner__text">
								<Cpu size={18} />
								<span>
									Quản lý tệp mô hình (.onnx/.pt), ngưỡng phát hiện của mô hình và
									cấu hình vận hành mô hình được đặt tại trang{" "}
									<strong>Quản lý model AI</strong>.
								</span>
							</div>
							<Link to="/admin/ai-models" className="syscfg-ai-banner__link">
								<span>Mở Quản lý model AI</span>
								<ArrowRight size={14} />
							</Link>
						</div>
					)}

					{isSearching && displayedGroups.length === 0 ? (
						<div className="syscfg-empty-search">
							<Search size={28} />
							<p>Không tìm thấy tham số cấu hình nào khớp với "{searchQuery}".</p>
						</div>
					) : (
						<div className="syscfg-groups">
							{displayedGroups.map(({ group, items }) => (
								<section
									key={group}
									className="syscfg-group-section"
									aria-labelledby={`syscfg-group-${group}`}
								>
									<header className="syscfg-group-header">
										<div className="syscfg-group-header__left">
											{getGroupIcon(group)}
											<h2
												className="syscfg-group-header__title"
												id={`syscfg-group-${group}`}
											>
												{getGroupTitle(group)}
											</h2>
										</div>
										<span className="syscfg-tab-badge">{items.length} mục</span>
									</header>

									<div className="syscfg-items-grid">
										{items.map((cfg) => (
											<SystemConfigItemCard
												key={cfg.configKey}
												cfg={cfg}
												value={editor.editedValues[cfg.configKey]}
												saving={editor.savingKey === cfg.configKey}
												onValueChange={editor.handleValueChange}
												onResetValue={editor.handleResetValue}
												onOpenSave={editor.handleOpenSaveModal}
												onOpenHistory={editor.handleOpenHistory}
											/>
										))}
									</div>
								</section>
							))}
						</div>
					)}
				</>
			)}

			<SystemConfigModals editor={editor} />
		</div>
	);
}
