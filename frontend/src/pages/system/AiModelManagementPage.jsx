import React, { useMemo } from "react";
import { Link, useSearchParams } from "react-router-dom";
import {
	AlertCircle,
	CheckCircle2,
	Settings,
	SlidersHorizontal,
} from "lucide-react";
import { LoadingState, PageHeader } from "../../components/ui";
import AiProfileSection from "../../components/aiProfile/AiProfileSection";
import SystemConfigItemCard from "../../components/system/SystemConfigItemCard";
import SystemConfigModals from "../../components/system/SystemConfigModals";
import useSystemConfigEditor from "../../hooks/useSystemConfigEditor";
import { useAuth } from "../../context/AuthContext";
import { canManageAiProfile } from "../../utils/aiProfileHelpers";
import {
	MAX_UPLOAD_CONFIG_KEY,
	maxUploadMbFromConfigs,
	modelPollLimitFromConfigs,
} from "../../utils/aiModelHelpers";
import { AI_MODEL_OPS_GROUP } from "../../utils/aiModelUiHelpers";
import "../../styles/SystemConfigPage.css";
import "../../styles/AiModelManagementPage.css";

/**
 * Trang Quản lý model AI (tách riêng khỏi Cấu hình hệ thống):
 * Gồm Hero Status Strip + 3 tab nội bộ (Mô hình & Độ nhạy, Kho mô hình & Thiết bị biên, Vận hành & Lịch sử).
 */
export default function AiModelManagementPage() {
	const { user } = useAuth();
	const [searchParams] = useSearchParams();
	const isAdmin = canManageAiProfile(user?.role);

	const initialAiProfileVersion = Number.parseInt(
		searchParams.get("version") ?? searchParams.get("aiProfileVersion") ?? "",
		10,
	);

	const editor = useSystemConfigEditor({ autoLoad: isAdmin });

	const modelOpsConfigs = useMemo(
		() =>
			(editor.configs || [])
				.filter((cfg) => cfg.configGroup === AI_MODEL_OPS_GROUP)
				.map((cfg) => cfg.configKey === MAX_UPLOAD_CONFIG_KEY && cfg.tooltip
					? { ...cfg, tooltip: cfg.tooltip.replace(/\.onnx hoặc \.pt/g, ".onnx") }
					: cfg)
				.sort((a, b) => (a.displayOrder ?? 0) - (b.displayOrder ?? 0)),
		[editor.configs],
	);

	const opsSlot = isAdmin ? (
		<section
			className="aimp-card"
			aria-labelledby="aimp-ops-heading"
			data-testid="aimp-ops-block"
		>
			<header className="aimp-card__header">
				<div className="aimp-card__title-wrap">
					<Settings size={17} className="aimp-card__icon" />
					<div>
						<h3 className="aimp-card__title" id="aimp-ops-heading">
							Cấu hình vận hành mô hình
						</h3>
						<p className="aimp-ops-subtitle">
							Giới hạn tải tệp, thời gian chuyển đổi và thời gian chờ thiết bị áp dụng mô hình mới.
						</p>
					</div>
				</div>
				{!editor.loading && (
					<span className="aimp-ops-count">{modelOpsConfigs.length} tham số</span>
				)}
			</header>

			{editor.successMsg && (
				<div className="syscfg-alert syscfg-alert--success">
					<CheckCircle2 size={18} className="syscfg-alert__icon" />
					<span className="syscfg-alert__text">{editor.successMsg}</span>
				</div>
			)}

			{editor.errorMsg && (
				<div className="syscfg-alert syscfg-alert--error">
					<AlertCircle size={18} className="syscfg-alert__icon" />
					<span className="syscfg-alert__text">{editor.errorMsg}</span>
				</div>
			)}

			{editor.loading ? (
				<LoadingState message="Đang tải cấu hình vận hành mô hình..." />
			) : editor.loadError ? (
				<div className="syscfg-alert syscfg-alert--error">
					<AlertCircle size={18} className="syscfg-alert__icon" />
					<span className="syscfg-alert__text">{editor.loadError}</span>
				</div>
			) : (
				<div className="syscfg-items-grid">
					{modelOpsConfigs.map((cfg) => (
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
			)}
		</section>
	) : null;

	return (
		<div className="aimp-page">
			<PageHeader
				title="Quản lý model AI"
				description="Chọn mô hình nhận diện, phân loại hành động theo đối tượng, theo dõi thiết bị biên và cấu hình vận hành."
				actions={
					isAdmin ? (
						<Link
							to="/admin/system-configurations?tab=AI_CONFIG"
							className="aimp-nav-chip"
						>
							<SlidersHorizontal size={15} />
							<span>Cấu hình AI &amp; Nhận diện</span>
						</Link>
					) : null
				}
			/>

			<AiProfileSection
				role={user?.role}
				modelsTab
				maxUploadMb={maxUploadMbFromConfigs(editor.configs)}
				modelPollLimit={modelPollLimitFromConfigs(editor.configs)}
				initialVersionNo={
					Number.isNaN(initialAiProfileVersion)
						? null
						: initialAiProfileVersion
				}
				opsSlot={opsSlot}
			/>

			{isAdmin && <SystemConfigModals editor={editor} />}
		</div>
	);
}
