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
	maxUploadMbFromConfigs,
	modelPollLimitFromConfigs,
} from "../../utils/aiModelHelpers";
import "../../styles/SystemConfigPage.css";
import "../../styles/AiModelManagementPage.css";

/** Khóa thuộc khối Cấu hình vận hành mô hình (đọc từ nhóm AI_MODEL trên Backend). */
export const AI_MODEL_OPS_GROUP = "AI_MODEL";

/**
 * Trang Quản lý model AI: tách riêng khỏi Cấu hình hệ thống.
 * Gồm: tệp mô hình (.onnx/.pt), tham số của mô hình, trạng thái áp dụng trên camera,
 * lịch sử phiên bản và khối "Cấu hình vận hành mô hình" (chỉ ADMIN).
 */
export default function AiModelManagementPage() {
	const { user } = useAuth();
	const [searchParams] = useSearchParams();
	const isAdmin = canManageAiProfile(user?.role);

	const initialAiProfileVersion = Number.parseInt(
		searchParams.get("aiProfileVersion") ?? "",
		10,
	);

	// Chỉ ADMIN được quyền đọc/sửa 4 khóa cấu hình vận hành mô hình qua /api/system-configurations.
	const editor = useSystemConfigEditor({ autoLoad: isAdmin });

	const modelOpsConfigs = useMemo(
		() =>
			(editor.configs || [])
				.filter((cfg) => cfg.configGroup === AI_MODEL_OPS_GROUP)
				.sort((a, b) => (a.displayOrder ?? 0) - (b.displayOrder ?? 0)),
		[editor.configs],
	);

	return (
		<div className="aimp-page">
			<PageHeader
				title="Quản lý model AI"
				description="Quản lý tệp mô hình nhận diện, ngưỡng phát hiện của mô hình, trạng thái đồng bộ trên camera và cấu hình vận hành mô hình."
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
			/>

			{isAdmin && (
				<section
					className="aimp-ops-section"
					aria-labelledby="aimp-ops-heading"
				>
					<div className="aimp-ops-header">
						<div className="aimp-ops-title-wrap">
							<span className="aimp-ops-icon" aria-hidden="true">
								<Settings size={18} />
							</span>
							<div>
								<h2 className="aimp-ops-title" id="aimp-ops-heading">
									Cấu hình vận hành mô hình
								</h2>
								<p className="aimp-ops-subtitle">
									Giới hạn dung lượng tải lên, thời gian xử lý chuyển đổi và thời gian chờ áp dụng mô hình xuống thiết bị.
								</p>
							</div>
						</div>
						{!editor.loading && (
							<span className="aimp-ops-count">
								{modelOpsConfigs.length} tham số
							</span>
						)}
					</div>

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
						<LoadingState text="Đang tải cấu hình vận hành mô hình..." />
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

					<SystemConfigModals editor={editor} />
				</section>
			)}
		</div>
	);
}
