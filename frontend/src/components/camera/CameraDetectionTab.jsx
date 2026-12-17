import React, { useCallback, useEffect, useMemo, useState } from "react";
import { Loader2, RotateCcw, Save, Sun, Moon, ShieldAlert } from "lucide-react";
import { Link } from "react-router-dom";
import { getActiveAiProfile } from "../../services/aiProfileService";
import { effectiveAnimalPolicy } from "../../utils/aiModelHelpers";
import { toast } from "sonner";
import {
	fetchDetectionSettings,
	updateDetectionSettings,
} from "../../services/cameraService";
import {
	DETECTION_ALERTS,
	alertInactiveReason,
	alertPeriodsText,
} from "../../utils/detectionStatus";
import "../../styles/CameraDetectionTab.css";

/** Các trường gửi lên API (khớp CameraDetectionSettingsRequest). */
const FIELDS = [
	"aiEnabled",
	"dayEnabled",
	"nightEnabled",
	"unknownAlertEnabled",
	"unauthorizedAlertEnabled",
	"intrusionAlertEnabled",
	"suspiciousMotionEnabled",
	"tailgatingAlertEnabled",
	"animalAlertEnabled",
	"disguisedAlertEnabled",
	"livenessMode",
];

const LIVENESS_OPTIONS = [
	{
		value: "OFF",
		label: "Tắt",
		hint: "Không kiểm tra khuôn mặt thật hay giả. Ảnh in hoặc màn hình có mặt người vẫn có thể được nhận danh tính.",
	},
	{
		value: "ENFORCE",
		label: "Bật",
		hint: "",
	},
];

// Backend trước V186 không trả aiEnabled: coi như đang chạy AI
const pick = (s) =>
	s
		? {
				...Object.fromEntries(FIELDS.map((k) => [k, s[k]])),
				aiEnabled: s.aiEnabled ?? true,
			}
		: null;

function Toggle({ checked, disabled, onChange, label }) {
	return (
		<button
			type="button"
			role="switch"
			aria-checked={checked}
			aria-label={label}
			disabled={disabled}
			className={`cdt-switch ${checked ? "cdt-switch--on" : ""}`}
			onClick={() => onChange(!checked)}
		>
			<span className="cdt-switch__knob" />
		</button>
	);
}

/**
 * V178: tab "Cài đặt phát hiện" của một camera. ADMIN sửa; FACILITY_MANAGER chỉ xem.
 * AI làm gì do cài đặt này quyết định, không còn suy từ loại camera / cấp khu vực.
 */
export default function CameraDetectionTab({ camera, isAdmin = false }) {
	const [server, setServer] = useState(null);
	const [form, setForm] = useState(null);
	const [loading, setLoading] = useState(true);
	const [loadError, setLoadError] = useState("");
	const [saving, setSaving] = useState(false);
	const [animalPolicy, setAnimalPolicy] = useState(null);

	const load = useCallback(async () => {
		if (!camera?.id) return;
		setLoading(true);
		setLoadError("");
		try {
			const [data, policy] = await Promise.all([
				fetchDetectionSettings(camera.id),
				getActiveAiProfile().then(effectiveAnimalPolicy).catch(() => null),
			]);
			setAnimalPolicy(policy);
			setServer(data);
			setForm(pick(data));
		} catch (e) {
			setLoadError(e.message || "Không tải được cài đặt phát hiện");
		} finally {
			setLoading(false);
		}
	}, [camera?.id]);

	useEffect(() => {
		load();
	}, [load]);

	const dirty = useMemo(
		() => Boolean(form && server) && FIELDS.some((k) => form[k] !== server[k]),
		[form, server],
	);
	const aiOff = Boolean(form) && !form.aiEnabled;
	const noPeriod = form && !aiOff && !form.dayEnabled && !form.nightEnabled;
	const readOnly = !isAdmin;
	// "Chạy AI" tắt: các mục còn lại giữ giá trị nhưng khoá, không có tác dụng cho tới khi bật lại
	const locked = readOnly || aiOff;

	const set = (key, value) => setForm((prev) => ({ ...prev, [key]: value }));

	const handleSave = async () => {
		if (!dirty || noPeriod) return;
		setSaving(true);
		try {
			const data = await updateDetectionSettings(camera.id, form);
			setServer(data);
			setForm(pick(data));
			toast.success(
				"Đã lưu cài đặt phát hiện. Camera đang chạy sẽ áp dụng ngay.",
			);
		} catch (e) {
			toast.error(e.message || "Lưu cài đặt phát hiện thất bại");
		} finally {
			setSaving(false);
		}
	};

	if (loading) {
		return (
			<div className="cdt-state">
				<Loader2
					size={18}
					className="animate-spin"
				/>{" "}
				Đang tải cài đặt phát hiện...
			</div>
		);
	}
	if (loadError) {
		return (
			<div className="cdt-state cdt-state--error">
				{loadError}{" "}
				<button
					type="button"
					className="cdt-link"
					onClick={load}
				>
					Thử lại
				</button>
			</div>
		);
	}
	if (!form) return null;

	// Khung "ban đêm" = AI_AFTER_HOUR_START..END; "ban ngày" là phần còn lại
	const night = `${server.nightStart}–${server.nightEnd}`;
	const day = `${server.nightEnd}–${server.nightStart}`;

	return (
		<div
			className="tab-form cdt"
			data-testid="camera-detection-tab"
		>
			{!server.saved && (
				<p className="cdt-note">
					Camera chưa có cài đặt riêng: đang dùng mặc định theo loại camera. Lưu
					để tạo cài đặt riêng cho camera này.
				</p>
			)}

			<section
				className="cdt-group"
				aria-labelledby="cdt-group-operate"
			>
				<header className="cdt-group__head">
					<h3
						id="cdt-group-operate"
						className="cdt-group__title"
					>
						Hoạt động
					</h3>
					<p className="cdt-group__desc">
						AI của camera có chạy không và chạy vào lúc nào.
					</p>
				</header>

				<div className="cdt-section">
					<label
						className={`cdt-row cdt-row--master ${form.aiEnabled ? "" : "cdt-row--muted"}`}
					>
						<span className="cdt-row__text">
							<strong>Chạy AI</strong>
							<small>
								Tắt thì camera chỉ còn xem trực tiếp và ghi hình, AI không phân
								tích và không phát cảnh báo ở mọi khung giờ. Các cài đặt khác
								được giữ nguyên.
							</small>
						</span>
						<Toggle
							label="Chạy AI"
							checked={form.aiEnabled}
							disabled={readOnly}
							onChange={(v) => set("aiEnabled", v)}
						/>
					</label>
				</div>

				<div className={`cdt-section ${aiOff ? "cdt-section--off" : ""}`}>
					<h4 className="cdt-section__title">Khung giờ chạy</h4>
					<div className="cdt-period">
						<label
							className={`cdt-period__card ${form.dayEnabled ? "cdt-period__card--on" : ""}`}
						>
							<Sun size={18} />
							<span className="cdt-period__text">
								<strong>Ban ngày</strong>
								<small>{day}</small>
							</span>
							<Toggle
								label="Chạy AI ban ngày"
								checked={form.dayEnabled}
								disabled={locked}
								onChange={(v) => set("dayEnabled", v)}
							/>
						</label>
						<label
							className={`cdt-period__card ${form.nightEnabled ? "cdt-period__card--on" : ""}`}
						>
							<Moon size={18} />
							<span className="cdt-period__text">
								<strong>Ban đêm</strong>
								<small>{night}</small>
							</span>
							<Toggle
								label="Chạy AI ban đêm"
								checked={form.nightEnabled}
								disabled={locked}
								onChange={(v) => set("nightEnabled", v)}
							/>
						</label>
					</div>
					<p className="cdt-hint">
						Ban đêm là khung ngoài giờ trong Cấu hình hệ thống, ban ngày là phần
						còn lại. Ngoài khung được bật, AI của camera tạm nghỉ.
					</p>
					{noPeriod && (
						<p
							className="cdt-error"
							role="alert"
						>
							Phải bật ít nhất một khung giờ. Muốn camera không chạy AI thì tắt
							"Chạy AI" ở trên.
						</p>
					)}
				</div>
			</section>

			<section
				className="cdt-group"
				aria-labelledby="cdt-group-alert"
			>
				<header className="cdt-group__head">
					<h3
						id="cdt-group-alert"
						className="cdt-group__title"
					>
						Cảnh báo
					</h3>
					<p className="cdt-group__desc">
						Khi AI đang chạy, loại nào được phát thành cảnh báo. Mỗi công tắc
						ghi rõ áp dụng vào khung giờ nào.
					</p>
					{aiOff && (
						<p className="cdt-group__notice">
							Đang tắt "Chạy AI" nên các mục dưới đây tạm không có tác dụng.
						</p>
					)}
				</header>

				<div className={`cdt-section ${aiOff ? "cdt-section--off" : ""}`}>
					<h4 className="cdt-section__title">Loại cảnh báo</h4>
					<ul className="cdt-list">
						{DETECTION_ALERTS.map((t) => {
							const disguised = t.key === "disguisedAlertEnabled";
							const dependsOnAnimals = t.key === "animalAlertEnabled" || disguised;
							const blocked = dependsOnAnimals && animalPolicy?.status === "inactive";
							const inactive = blocked
								? "Không hiệu lực"
								: aiOff ? null : alertInactiveReason(t, form);
							return (
								<li
									key={t.key}
									className={`cdt-row ${inactive ? "cdt-row--muted" : ""}`}
								>
									<span className="cdt-row__text">
										<span className="cdt-row__title-line">
											<strong>{t.label}</strong>
											<span className="cdt-row__scope">
												{alertPeriodsText(t.periods)}
											</span>
											{inactive && (
												<span className="cdt-row__dep-badge">{inactive}</span>
											)}
										</span>
										<small>{t.hint}</small>
										{blocked && (
											<small>
												{disguised && "Chỉ phần hóa trang toàn thân dạng động vật bị ảnh hưởng. Người che mặt vẫn được xét theo cài đặt đã lưu. "}
												{animalPolicy.reason} Đổi tại{" "}
												<Link className="cdt-link" to="/admin/ai-models">Quản lý model AI</Link>.
											</small>
										)}
										{dependsOnAnimals && animalPolicy?.status === "partial" && (
											<small>Chỉ một số loài động vật được cảnh báo</small>
										)}
									</span>
									<Toggle
										label={t.label}
										checked={!blocked && form[t.key]}
										disabled={locked || blocked}
										onChange={(v) => set(t.key, v)}
									/>
								</li>
							);
						})}
					</ul>
				</div>

				<div className={`cdt-section ${aiOff ? "cdt-section--off" : ""}`}>
					<h4 className="cdt-section__title">
						<ShieldAlert size={15} /> Chống giả mạo danh tính
					</h4>
					<div
						className="cdt-segment"
						role="radiogroup"
						aria-label="Chế độ chống giả mạo"
					>
						{LIVENESS_OPTIONS.map((o) => (
							<button
								key={o.value}
								type="button"
								role="radio"
								aria-checked={form.livenessMode === o.value}
								disabled={locked}
								className={`cdt-segment__btn ${form.livenessMode === o.value ? "cdt-segment__btn--on" : ""}`}
								onClick={() => set("livenessMode", o.value)}
							>
								{o.label}
							</button>
						))}
					</div>
					<p className="cdt-hint">
						{LIVENESS_OPTIONS.find((o) => o.value === form.livenessMode)?.hint}
					</p>
				</div>
			</section>

			<div className={`cdt-footer ${dirty ? "cdt-footer--sticky" : ""}`}>
				<span className="cdt-meta">
					{server.saved && server.updatedAt
						? `Sửa lần cuối ${new Date(server.updatedAt).toLocaleString("vi-VN")}${server.updatedByName ? ` bởi ${server.updatedByName}` : ""}`
						: ""}
				</span>
				{isAdmin ? (
					<div className="form-actions">
						<button
							type="button"
							className="btn-cancel-edit"
							disabled={!dirty || saving}
							onClick={() => setForm(pick(server))}
						>
							<RotateCcw size={14} /> Hoàn tác
						</button>
						<button
							type="button"
							className="btn-save"
							disabled={!dirty || saving || noPeriod}
							onClick={handleSave}
						>
							{saving ? (
								<Loader2
									size={14}
									className="animate-spin"
								/>
							) : (
								<Save size={14} />
							)}
							Lưu
						</button>
					</div>
				) : (
					<span className="cdt-meta">Chỉ quản trị viên được sửa.</span>
				)}
			</div>
		</div>
	);
}
