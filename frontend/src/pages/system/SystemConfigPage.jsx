import React, { useState, useEffect, useRef } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import {
	Save,
	RotateCcw,
	History,
	CheckCircle2,
	AlertCircle,
	Clock,
	Shield,
	Bell,
	SlidersHorizontal,
	Info,
	HelpCircle,
	Cpu,
	UserPlus,
	Search,
	X,
} from "lucide-react";
import {
	getSystemConfigs,
	updateSystemConfig,
	getSystemConfigHistory,
} from "../../services/systemConfigService";
import {
	Button,
	Input,
	Card,
	Modal,
	PageHeader,
	ReasonTextarea,
	LoadingState,
	EmptyState,
	ErrorState,
} from "../../components/ui";
import { formatDateTime } from "../../utils/formatDateTime";
import { maskEmail } from "../../utils/auditLabels";
import "../../styles/SystemConfigPage.css";
import { useReasonLimits } from "../../hooks/useReasonLimits";
import { useAuth } from "../../context/AuthContext";
import AiProfileSection from "../../components/aiProfile/AiProfileSection";
import { AI_MODELS_TAB, canOpenAiModelsTab, maxUploadMbFromConfigs, modelPollLimitFromConfigs } from "../../utils/aiModelHelpers";

/** Thứ tự ưu tiên các tab cấu hình (V165). */
const CONFIG_GROUP_ORDER = [
	"AI_CONFIG",
	"INCIDENT",
	"GUARD",
	"ACCESS_AND_EVENT",
	"GUEST",
	"NOTIFICATION",
	"ACCOUNT",
];

/** Nhóm con trong một tab cấu hình theo tiền tố hoặc khoá (V165). */
const CONFIG_SUBGROUPS = {
	AI_CONFIG: [
		{
			title: "Nhận diện & Ngoài giờ",
			keys: [
				"AI_AFTER_HOUR_START",
				"AI_AFTER_HOUR_END",
				"AI_NIGHT_ALLOWED_ACCESS_SOURCES",
			],
		},
		{
			title: "Cảnh báo & Gộp sự cố",
			keys: [
				"AI_UNKNOWN_ALERT_COOLDOWN_SECONDS",
				"AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS",
				"AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS",
				"INCIDENT_DEDUP_WINDOW_MINUTES",
			],
		},
		{
			title: "Nghi ngờ người nấp",
			prefixes: ["AI_TAILGATING_", "SUSPICION_"],
		},
		{
			title: "Ghi hình & Luồng xem",
			prefixes: [
				"RECORDING_RETENTION_",
				"EVIDENCE_RETENTION_",
				"INCIDENT_RECORDING_",
				"RECORDING_STREAM_",
				"ANNOTATED_STREAM_",
			],
		},
	],
	INCIDENT: [
		{
			title: "Điều phối & Mức độ",
			prefixes: ["DISPATCH_", "INCIDENT_SEVERITY_"],
		},
		{
			title: "Leo thang & Tiếp nhận",
			keys: [
				"INCIDENT_ESCALATE_FM_MINUTES",
				"INCIDENT_ESCALATION_CHECK_SECONDS",
				"INCIDENT_CLAIM_MAX_CONCURRENT",
			],
		},
		{
			title: "Nhật ký, Lưu trữ & Báo cáo",
			prefixes: [
				"ENTRY_LOG_",
				"INCIDENT_IMAGE_",
				"INCIDENT_DEAD_LETTER_",
				"REPORT_MAX_RANGE_",
			],
		},
	],
	GUARD: [
		{ title: "Ca trực bảo vệ", prefixes: ["GUARD_SHIFT_"] },
		{ title: "Vào khu vực xử lý sự cố", prefixes: ["GUARD_INCIDENT_"] },
		{ title: "Bản đồ tuần tra", prefixes: ["WALKING_SPEED_", "FLOOR_CHANGE_"] },
	],
	ACCESS_AND_EVENT: [
		{ title: "Đơn xin vào khu vực", prefixes: ["ACCESS_REQUEST_"] },
		{ title: "Mức truy cập mặc định", prefixes: ["ACCESS_LEVEL_"] },
		{ title: "Chế độ sự kiện", prefixes: ["EVENT_MODE_"] },
	],
	GUEST: [
		{
			title: "Quy định đăng ký",
			keys: [
				"GUEST_HOST_MIN_LEVEL",
				"GUEST_MAX_PER_VISIT",
				"GUEST_VISIT_MAX_HOURS",
				"GUEST_MAX_ADVANCE_DAYS",
			],
		},
		{
			title: "Ảnh & Mục đích",
			keys: [
				"GUEST_PHOTO_MAX_KB",
				"GUEST_PHOTO_URL_TTL_SECONDS",
				"GUEST_PHOTO_REMINDER_MINUTES_BEFORE",
				"GUEST_PURPOSE_MIN_LENGTH",
				"GUEST_PURPOSE_MAX_LENGTH",
			],
		},
		{
			title: "Lưu trữ & Chấp thuận",
			keys: [
				"GUEST_FACE_RETENTION_HOURS",
				"GUEST_RECORD_RETENTION_DAYS",
				"GUEST_CONSENT_NOTICE_VERSION",
			],
		},
	],
	ACCOUNT: [
		{ title: "Đăng nhập & Chống dò mật khẩu", prefixes: ["LOGIN_"] },
		{
			title: "Mật khẩu & Lý do thao tác",
			prefixes: ["PASSWORD_", "REASON_"],
		},
		{
			title: "Tài khoản & Tra cứu",
			prefixes: [
				"USER_",
				"DELETED_USER_",
				"SECURITY_MEMBER_LOOKUP_",
			],
		},
	],
};

/** Bộ lọc mục con của AI Profile trong tab AI & Camera (phần hiển thị trong AiProfileSection). */
const AI_PROFILE_FILTERS = [
	{ id: "AIP_A", title: "Nhận diện danh tính", parts: ["params:A"] },
	{ id: "AIP_B", title: "Phát hiện người", parts: ["params:B"] },
	{ id: "AIP_RUNTIME", title: "Trạng thái áp dụng", parts: ["runtime"] },
	{ id: "AIP_HISTORY", title: "Lịch sử version", parts: ["history"] },
];
const SUBGROUP_ALL = "ALL";

/** EV-N8: một dòng kết quả "khu · tên: giờ cũ → mới / đã huỷ / đã tắt". */
function describeNightAdjustment(a) {
	const head = `${a.areaName}${a.title ? ` · ${a.title}` : ""}: ${a.startAt ? formatDateTime(a.startAt) : "?"} → ${formatDateTime(a.oldEndAt)}`;
	if (a.outcome === "TRIMMED")
		return `${head} — giờ kết thúc mới ${formatDateTime(a.newEndAt)}`;
	if (a.outcome === "CANCELLED") return `${head} — đã huỷ lịch`;
	return `${head} — đã tắt sự kiện đang mở`;
}

/** Tách chuỗi CSV cấu hình thành mảng mã đã trim, bỏ rỗng. */
function parseCsvValues(raw) {
	return String(raw || "")
		.split(",")
		.map((item) => item.trim())
		.filter(Boolean);
}

/** Chuẩn hoá chuỗi CSV theo đúng thứ tự danh sách options do Backend cung cấp. */
function normalizeCsvForOptions(raw, options) {
	if (!Array.isArray(options) || options.length === 0) {
		return String(raw ?? "");
	}
	const selected = new Set(parseCsvValues(raw));
	return options
		.map((opt) => opt.value)
		.filter((val) => selected.has(val))
		.join(",");
}

/** Hiển thị giá trị dạng nhãn tiếng Việt (dựa theo options từ Backend) ở modal xác nhận & bảng lịch sử. */
function formatConfigDisplayValue(raw, options) {
	if (!Array.isArray(options) || options.length === 0) {
		return raw;
	}
	const tokens = parseCsvValues(raw);
	if (tokens.length === 0) return "(trống)";
	const labelMap = new Map(options.map((opt) => [opt.value, opt.label]));
	return tokens.map((token) => labelMap.get(token) || token).join(", ");
}

/** Chuẩn hoá chuỗi tìm kiếm: chữ thường, bỏ dấu tiếng Việt. */
function normalizeSearchText(value) {
	return String(value || "")
		.toLowerCase()
		.replace(/đ/g, "d")
		.normalize("NFD")
		.replace(/[\u0300-\u036f]/g, "");
}

/** Kiểm tra một tham số cấu hình có khớp từ khoá tìm kiếm không. */
function matchesConfigSearch(cfg, normalizedQuery) {
	if (!normalizedQuery) return true;
	const optionLabels = Array.isArray(cfg.options)
		? cfg.options.map((opt) => `${opt.label || ""} ${opt.value || ""}`).join(" ")
		: "";
	const haystack = normalizeSearchText(
		`${cfg.configKey || ""} ${cfg.description || ""} ${cfg.tooltip || ""} ${optionLabels}`,
	);
	return haystack.includes(normalizedQuery);
}

export default function SystemConfigPage() {
	const navigate = useNavigate();
	const { user } = useAuth();
	const [searchParams, setSearchParams] = useSearchParams();
	// ?aiProfileVersion=N (liên kết từ chi tiết sự cố): mở sẵn chi tiết version AI Profile đó
	const initialAiProfileVersion = Number.parseInt(searchParams.get("aiProfileVersion") ?? "", 10);
	const canSeeAiModelsTab = canOpenAiModelsTab(user?.role, AI_MODELS_TAB);
	const requestedTab = searchParams.get("tab");
	const aiModelsOpen = canOpenAiModelsTab(user?.role, requestedTab) ||
		(canSeeAiModelsTab && !requestedTab && !Number.isNaN(initialAiProfileVersion));
	const changeAiModelsTab = (open) => {
		const next = new URLSearchParams(searchParams);
		if (open) next.set("tab", AI_MODELS_TAB);
		else {
			next.delete("tab");
			next.delete("aiProfileVersion");
		}
		setSearchParams(next);
	};

	useEffect(() => {
		if (requestedTab !== AI_MODELS_TAB || canSeeAiModelsTab) return;
		const next = new URLSearchParams(searchParams);
		next.delete("tab");
		setSearchParams(next, { replace: true });
	}, [requestedTab, canSeeAiModelsTab, searchParams, setSearchParams]);
	const reasonLimits = useReasonLimits();
	const [configs, setConfigs] = useState([]);
	const [editedValues, setEditedValues] = useState({});
	const [loading, setLoading] = useState(true);
	const [savingKey, setSavingKey] = useState(null);
	const [errorMsg, setErrorMsg] = useState(null);
	const [loadError, setLoadError] = useState(null);
	const [successMsg, setSuccessMsg] = useState(null);
	const [nightAdjustments, setNightAdjustments] = useState(null);

	// Tab state: active groupKey (no 'ALL' tab)
	const [activeTab, setActiveTab] = useState("");
	// Bộ lọc mục con trong tab đang mở (SUBGROUP_ALL, id AI_PROFILE_FILTERS, hoặc tiêu đề nhóm con)
	const [activeSubgroup, setActiveSubgroup] = useState(SUBGROUP_ALL);
	const [searchQuery, setSearchQuery] = useState("");

	// History modal state
	const [historyModalOpen, setHistoryModalOpen] = useState(false);
	const [historyConfigKey, setHistoryConfigKey] = useState("");
	const [historyConfigName, setHistoryConfigName] = useState("");
	const [historyConfigOptions, setHistoryConfigOptions] = useState(null);
	const [historyLogs, setHistoryLogs] = useState([]);
	const [historyLoading, setHistoryLoading] = useState(false);
	const [historyError, setHistoryError] = useState(null);

	// Confirm reason modal state
	const [confirmModalConfig, setConfirmModalConfig] = useState(null);
	const [confirmReason, setConfirmReason] = useState("");
	const [confirmReasonError, setConfirmReasonError] = useState("");
	const [confirmError, setConfirmError] = useState(null);
	const confirmReasonRef = useRef(null);

	useEffect(() => {
		fetchConfigs();
	}, []);

	const fetchConfigs = async () => {
		setLoading(true);
		setErrorMsg(null);
		setLoadError(null);
		try {
			const data = await getSystemConfigs();
			const list = data || [];
			setConfigs(list);

			const initialMap = {};
			list.forEach((c) => {
				initialMap[c.configKey] = c.configValue;
			});
			setEditedValues(initialMap);

			// Automatically select first available group tab following priority order
			const groupedKeys = Array.from(
				new Set(list.map((c) => c.configGroup || "OTHER")),
			).sort((a, b) => {
				const ia = CONFIG_GROUP_ORDER.indexOf(a);
				const ib = CONFIG_GROUP_ORDER.indexOf(b);
				if (ia !== -1 && ib !== -1) return ia - ib;
				if (ia !== -1) return -1;
				if (ib !== -1) return 1;
				return a.localeCompare(b);
			});
			if (groupedKeys.length > 0) {
				setActiveTab((prev) =>
					groupedKeys.includes(prev) ? prev : groupedKeys[0],
				);
			}
		} catch (err) {
			console.error("Lỗi khi tải cấu hình hệ thống:", err);
			setLoadError(
				err.message ||
					"Không thể kết nối đến máy chủ để lấy cấu hình hệ thống.",
			);
		} finally {
			setLoading(false);
		}
	};

	const handleValueChange = (key, val) => {
		setEditedValues((prev) => ({
			...prev,
			[key]: val,
		}));
		setErrorMsg(null);
		setSuccessMsg(null);
	};

	const handleResetValue = (key, originalValue) => {
		setEditedValues((prev) => ({
			...prev,
			[key]: originalValue,
		}));
	};

	const handleOpenSaveModal = (config) => {
		const key = config.configKey;
		const value = editedValues[key];
		if (Array.isArray(config.options) && config.options.length > 0) {
			if (parseCsvValues(value).length === 0) {
				setErrorMsg("Vui lòng chọn ít nhất 1 lựa chọn trước khi lưu.");
				return;
			}
		}
		if (key === "AI_AFTER_HOUR_START" || key === "AI_AFTER_HOUR_END") {
			const otherKey = key === "AI_AFTER_HOUR_START" ? "AI_AFTER_HOUR_END" : "AI_AFTER_HOUR_START";
			const otherVal = editedValues[otherKey];
			if (value && otherVal && value.trim() === otherVal.trim()) {
				setErrorMsg("Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau!");
				return;
			}
		}
		setConfirmModalConfig(config);
		setConfirmReason("");
		setConfirmReasonError("");
		setConfirmError(null);
	};

	const handleConfirmSave = async () => {
		if (!confirmModalConfig) return;
		const key = confirmModalConfig.configKey;
		const rawValue = editedValues[key];
		const hasOptions =
			Array.isArray(confirmModalConfig.options) &&
			confirmModalConfig.options.length > 0;
		const value = hasOptions
			? normalizeCsvForOptions(rawValue, confirmModalConfig.options)
			: rawValue;
		const trimmedReason = confirmReason.trim();

		if (hasOptions && parseCsvValues(value).length === 0) {
			setConfirmError("Vui lòng chọn ít nhất 1 lựa chọn.");
			return;
		}

		if (key === "AI_AFTER_HOUR_START" || key === "AI_AFTER_HOUR_END") {
			const otherKey = key === "AI_AFTER_HOUR_START" ? "AI_AFTER_HOUR_END" : "AI_AFTER_HOUR_START";
			const otherVal = editedValues[otherKey];
			if (value && otherVal && value.trim() === otherVal.trim()) {
				setConfirmError("Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau!");
				return;
			}
		}

		if (!reasonLimits.isValid(trimmedReason)) {
			setConfirmReasonError(reasonLimits.error(trimmedReason));
			confirmReasonRef.current?.focus();
			return;
		}

		setSavingKey(key);
		setConfirmError(null);
		setConfirmReasonError("");
		setErrorMsg(null);
		setSuccessMsg(null);
		setNightAdjustments(null);

		try {
			const updated = await updateSystemConfig(key, value, trimmedReason);
			setSuccessMsg(
				`Cập nhật cấu hình "${confirmModalConfig.description || key}" thành công!`,
			);
			// EV-N8: chỉ có khi lưu AI_AFTER_HOUR_START / AI_AFTER_HOUR_END
			setNightAdjustments(
				Array.isArray(updated?.eventAdjustments)
					? updated.eventAdjustments
					: null,
			);

			setConfigs((prev) =>
				prev.map((c) => (c.configKey === key ? updated : c)),
			);
			setEditedValues((prev) => ({
				...prev,
				[key]: updated.configValue,
			}));
			setConfirmModalConfig(null);
		} catch (err) {
			console.error("Lỗi khi cập nhật cấu hình:", err);
			const msg =
				err.message ||
				"Cập nhật cấu hình thất bại. Vui lòng kiểm tra lại giá trị.";
			setConfirmError(msg);
			setErrorMsg(msg);
		} finally {
			setSavingKey(null);
		}
	};

	const handleOpenHistory = async (config) => {
		setHistoryConfigKey(config.configKey);
		setHistoryConfigName(config.description || config.configKey);
		setHistoryConfigOptions(
			Array.isArray(config.options) && config.options.length > 0
				? config.options
				: null,
		);
		setHistoryModalOpen(true);
		setHistoryLoading(true);
		setHistoryError(null);

		try {
			const res = await getSystemConfigHistory(config.configKey, {
				page: 0,
				size: 20,
			});
			setHistoryLogs(res?.content || []);
		} catch (err) {
			console.error("Lỗi tải lịch sử cấu hình:", err);
			setHistoryLogs([]);
			setHistoryError(err.message || "Không tải được nhật ký thay đổi.");
		} finally {
			setHistoryLoading(false);
		}
	};

	// Định dạng chung HH:mm dd/MM/yyyy (utils/formatDateTime)
	const formatUpdatedAt = (ts) => (ts ? formatDateTime(ts) : "Chưa cập nhật");

	// Group configurations by configGroup in priority order
	const rawGroupedConfigs = configs.reduce((acc, cfg) => {
		const group = cfg.configGroup || "OTHER";
		if (!acc[group]) acc[group] = [];
		acc[group].push(cfg);
		return acc;
	}, {});

	const orderedGroupKeys = Object.keys(rawGroupedConfigs).sort((a, b) => {
		const ia = CONFIG_GROUP_ORDER.indexOf(a);
		const ib = CONFIG_GROUP_ORDER.indexOf(b);
		if (ia !== -1 && ib !== -1) return ia - ib;
		if (ia !== -1) return -1;
		if (ib !== -1) return 1;
		return a.localeCompare(b);
	});

	const groupedConfigs = orderedGroupKeys.reduce((acc, key) => {
		acc[key] = rawGroupedConfigs[key];
		return acc;
	}, {});

	const normalizedSearch = normalizeSearchText(searchQuery.trim());
	const filteredGroupedConfigs = Object.entries(groupedConfigs).reduce(
		(acc, [groupKey, items]) => {
			acc[groupKey] = normalizedSearch
				? items.filter((cfg) => matchesConfigSearch(cfg, normalizedSearch))
				: items;
			return acc;
		},
		{},
	);
	const totalMatches = Object.values(filteredGroupedConfigs).reduce(
		(sum, items) => sum + items.length,
		0,
	);
	const effectiveTab =
		normalizedSearch && !(filteredGroupedConfigs[activeTab]?.length > 0)
			? Object.keys(groupedConfigs).find(
					(groupKey) => filteredGroupedConfigs[groupKey]?.length > 0,
				) || activeTab
			: activeTab;

	// Nhóm khai báo trước đứng trước; khoá không khớp danh sách/tiền tố nào vào nhóm "Khác" ở cuối.
	const splitIntoSubgroups = (groupKey, items) => {
		const subgroups = CONFIG_SUBGROUPS[groupKey];
		if (!subgroups) return [{ title: null, items }];
		const buckets = subgroups.map((sub) => ({ title: sub.title, items: [] }));
		const others = { title: "Khác", items: [] };
		items.forEach((cfg) => {
			const index = subgroups.findIndex((sub) =>
				(sub.keys && sub.keys.includes(cfg.configKey)) ||
				(sub.prefixes &&
					sub.prefixes.some((prefix) => cfg.configKey.startsWith(prefix))),
			);
			(index >= 0 ? buckets[index] : others).items.push(cfg);
		});
		return [...buckets, others].filter((bucket) => bucket.items.length > 0);
	};

	// Bộ lọc mục con của tab đang mở: các phần AI Profile (tab AI & Camera) + các nhóm con cấu hình hệ thống
	const subgroupFilters = [
		...(effectiveTab === "AI_CONFIG" && !canSeeAiModelsTab
			? AI_PROFILE_FILTERS.map((f) => ({ ...f, group: "AI Profile", count: null }))
			: []),
		...splitIntoSubgroups(effectiveTab, groupedConfigs[effectiveTab] || [])
			.filter((sub) => sub.title)
			.map((sub) => ({ id: sub.title, title: sub.title, count: sub.items.length })),
	];
	const currentSubgroup = subgroupFilters.some((f) => f.id === activeSubgroup)
		? activeSubgroup
		: SUBGROUP_ALL;
	const selectedAiProfileFilter = AI_PROFILE_FILTERS.find((f) => f.id === currentSubgroup);
	// null = hiện đủ AI Profile; false = ẩn (đang lọc một nhóm cấu hình hệ thống); mảng = chỉ các phần đó
	const aiProfileParts =
		currentSubgroup === SUBGROUP_ALL ? null : selectedAiProfileFilter ? selectedAiProfileFilter.parts : false;

	const getGroupTitle = (groupKey) => {
		switch (groupKey) {
			case "AI_CONFIG":
				return "AI & Camera";
			case "INCIDENT":
				return "Sự cố & Điều phối";
			case "GUARD":
				return "Bảo vệ & Tuần tra";
			case "ACCESS_AND_EVENT":
				return "Truy cập & Sự kiện";
			case "GUEST":
				return "Khách ghé thăm";
			case "NOTIFICATION":
				return "Thông báo";
			case "ACCOUNT":
				return "Tài khoản & Bảo mật";
			case "ACCESS_REQUEST":
				return "Yêu cầu vào khu vực";
			case "ACCESS_LEVEL":
				return "Mức truy cập";
			case "SECURITY":
				return "An ninh";
			case "GUARD_SCHEDULE":
				return "Lịch trực bảo vệ";
			default:
				return groupKey;
		}
	};

	const getGroupIcon = (groupKey) => {
		switch (groupKey) {
			case "AI_CONFIG":
				return (
					<Cpu
						size={18}
						className="syscfg-group-icon"
					/>
				);
			case "INCIDENT":
				return (
					<AlertCircle
						size={18}
						className="syscfg-group-icon"
					/>
				);
			case "GUARD":
			case "GUARD_SCHEDULE":
				return (
					<Clock
						size={18}
						className="syscfg-group-icon"
					/>
				);
			case "ACCESS_AND_EVENT":
			case "ACCESS_REQUEST":
				return (
					<Shield
						size={18}
						className="syscfg-group-icon"
					/>
				);
			case "GUEST":
				return (
					<UserPlus
						size={18}
						className="syscfg-group-icon"
					/>
				);
			case "NOTIFICATION":
				return (
					<Bell
						size={18}
						className="syscfg-group-icon"
					/>
				);
			default:
				return (
					<SlidersHorizontal
						size={18}
						className="syscfg-group-icon"
					/>
				);
		}
	};

	return (
		<div className="syscfg-container">
			{/* Header */}
			<PageHeader
				title="Cấu hình hệ thống"
				description="Quản lý các tham số nghiệp vụ toàn trường. Mọi thay đổi sẽ có hiệu lực ngay lập tức mà không cần khởi động lại hệ thống."
				actions={
					// PR-AUDIT (F5): mở tab Nhật ký màn Quản lý tài khoản, lọc sẵn nhóm Cấu hình (mọi khoá, kèm IP)
					<Button
						variant="outline"
						icon={History}
						onClick={() =>
							navigate("/admin/accounts?tab=LOG&group=SYSTEM_CONFIG")
						}
					>
						Xem nhật ký thay đổi
					</Button>
				}
			/>

			{/* Notifications / Alerts */}
			{successMsg && (
				<div className="syscfg-alert syscfg-alert--success">
					<CheckCircle2
						size={18}
						className="syscfg-alert__icon"
					/>
					<span className="syscfg-alert__text">{successMsg}</span>
				</div>
			)}

			{/* EV-N8: lưu giờ ban đêm -> các lịch / sự kiện hệ thống đã cắt / huỷ / tắt */}
			{nightAdjustments && (
				<div
					className="syscfg-alert"
					role="status"
				>
					<Info
						size={18}
						className="syscfg-alert__icon"
					/>
					<div className="syscfg-alert__text">
						{nightAdjustments.length === 0 ? (
							"Không có lịch hoặc sự kiện nào bị ảnh hưởng bởi khung ban đêm mới."
						) : (
							<>
								<strong>
									Hệ thống đã điều chỉnh {nightAdjustments.length} lịch / sự
									kiện theo khung ban đêm mới:
								</strong>
								<ul className="syscfg-adjust-list">
									{nightAdjustments.map((a) => (
										<li key={`${a.target}-${a.targetId}`}>
											{describeNightAdjustment(a)}
										</li>
									))}
								</ul>
							</>
						)}
					</div>
				</div>
			)}

			{errorMsg && (
				<div className="syscfg-alert syscfg-alert--error">
					<AlertCircle
						size={18}
						className="syscfg-alert__icon"
					/>
					<span className="syscfg-alert__text">{errorMsg}</span>
				</div>
			)}

			{/* Main Content */}
			{loading ? (
				<LoadingState text="Đang tải cấu hình hệ thống..." />
			) : loadError ? (
				<ErrorState
					message={loadError}
					onRetry={fetchConfigs}
				/>
			) : configs.length === 0 && !canSeeAiModelsTab ? (
				<EmptyState title="Chưa có tham số cấu hình nào" />
			) : (
				<>
					{/* Search Bar */}
					<div className={aiModelsOpen ? "syscfg-search-bar syscfg-search-bar--hidden" : "syscfg-search-bar"}>
						<div className="syscfg-search-input-wrap">
							<Search size={16} className="syscfg-search-icon" aria-hidden="true" />
							<input
								type="text"
								className="syscfg-search-input"
								placeholder="Tìm tham số theo tên, mã cấu hình hoặc mô tả..."
								aria-label="Tìm kiếm tham số cấu hình"
								value={searchQuery}
								onChange={(e) => setSearchQuery(e.target.value)}
							/>
							{searchQuery && (
								<button
									type="button"
									className="syscfg-search-clear"
									aria-label="Xoá từ khoá tìm kiếm"
									onClick={() => setSearchQuery("")}
								>
									<X size={15} />
								</button>
							)}
						</div>
						{normalizedSearch && (
							<span className="syscfg-search-count">
								Tìm thấy <strong>{totalMatches}</strong> tham số
							</span>
						)}
					</div>

					{/* Tabs Navigation (No 'ALL' tab) */}
					<div className="syscfg-tabs-nav">
						{Object.entries(groupedConfigs).map(([groupKey]) => {
							const count = filteredGroupedConfigs[groupKey]?.length ?? 0;
							const isEmptyMatch = Boolean(normalizedSearch) && count === 0;
							return (
								<button
									key={groupKey}
									type="button"
									className={`syscfg-tab-btn ${!aiModelsOpen && effectiveTab === groupKey ? "syscfg-tab-btn--active" : ""} ${isEmptyMatch ? "syscfg-tab-btn--empty" : ""}`}
									onClick={() => {
										if (aiModelsOpen) changeAiModelsTab(false);
										setActiveTab(groupKey);
										setActiveSubgroup(SUBGROUP_ALL);
									}}
								>
									{getGroupIcon(groupKey)}
									<span>{getGroupTitle(groupKey)}</span>
									<span className="syscfg-tab-badge">{count}</span>
								</button>
							);
						})}
						{canSeeAiModelsTab && (
							<button
								type="button"
								className={`syscfg-tab-btn ${aiModelsOpen ? "syscfg-tab-btn--active" : ""}`}
								aria-pressed={aiModelsOpen}
								onClick={() => changeAiModelsTab(true)}
							>
								{getGroupIcon("AI_CONFIG")}
								<span>AI Models &amp; Versions</span>
							</button>
						)}
					</div>

					{aiModelsOpen && (
						<AiProfileSection
							role={user?.role}
							modelsTab
							maxUploadMb={maxUploadMbFromConfigs(configs)}
							modelPollLimit={modelPollLimitFromConfigs(configs)}
							initialVersionNo={Number.isNaN(initialAiProfileVersion) ? null : initialAiProfileVersion}
						/>
					)}

					{/* Lọc nhanh theo mục con của tab đang mở (ẩn khi đang tìm kiếm: kết quả tìm luôn hiện đủ) */}
					{!aiModelsOpen && !normalizedSearch && subgroupFilters.length > 1 && (
						<div
							className="syscfg-subnav"
							role="toolbar"
							aria-label="Lọc theo mục con"
						>
							{[{ id: SUBGROUP_ALL, title: "Tất cả", count: null }, ...subgroupFilters].map(
								(f) => (
									<button
										key={f.id}
										type="button"
										className={`syscfg-subnav__chip ${currentSubgroup === f.id ? "syscfg-subnav__chip--active" : ""}`}
										aria-pressed={currentSubgroup === f.id}
										onClick={() => setActiveSubgroup(f.id)}
									>
										{f.group && (
											<span className="syscfg-subnav__tag">{f.group}</span>
										)}
										{f.title}
										{f.count != null && (
											<span className="syscfg-subnav__count">{f.count}</span>
										)}
									</button>
								),
							)}
						</div>
					)}

					{aiModelsOpen ? null : normalizedSearch && totalMatches === 0 ? (
						<EmptyState
							icon={Search}
							title="Không tìm thấy tham số phù hợp"
							description="Thử từ khoá khác hoặc xoá ô tìm kiếm để xem toàn bộ cấu hình."
						/>
					) : (
					<div className="syscfg-groups">
						{Object.entries(filteredGroupedConfigs)
							.filter(([groupKey]) => effectiveTab === groupKey)
							.map(([groupKey, groupItems]) => (
								<section
									key={groupKey}
									className="syscfg-group-section"
								>
									{/* V90/V155: luật mức độ và chính sách phân phối là bảng nhiều dòng -> màn riêng */}
									{groupKey === "SECURITY" && (
										<div
											className="syscfg-alert"
											style={{
												background: "var(--theme-info-bg)",
												border: "1px solid var(--theme-info-border)",
												color: "var(--theme-info-text)",
											}}
										>
											<Info
												size={18}
												className="syscfg-alert__icon"
											/>
											<span className="syscfg-alert__text">
												Luật mức độ sự cố và chính sách phân phối theo mức được
												quản lý ở{" "}
												<Link
													to="/admin/incident-policies"
													style={{
														color: "var(--theme-info-text)",
														fontWeight: 600,
													}}
												>
													màn Chính sách sự cố
												</Link>
												.
											</span>
										</div>
									)}
									{/* G4 P1: AI Profile có version (tham số nhận diện, trạng thái áp dụng, lịch sử) nằm trước các khoá vận hành */}
									{!canSeeAiModelsTab && groupKey === "AI_CONFIG" && !normalizedSearch && aiProfileParts !== false && (
										<AiProfileSection
											parts={aiProfileParts}
											role={user?.role}
											initialVersionNo={
												Number.isNaN(initialAiProfileVersion)
													? null
													: initialAiProfileVersion
											}
										/>
									)}
									{splitIntoSubgroups(groupKey, groupItems)
										.filter((sub) => normalizedSearch || currentSubgroup === SUBGROUP_ALL || sub.title === currentSubgroup)
										.map((sub) => (
										<div
											key={sub.title || "all"}
											className="syscfg-group-section"
										>
											{sub.title && (
												<div className="syscfg-group-header">
													<h2 className="syscfg-group-header__title">
														{sub.title} ({sub.items.length})
													</h2>
												</div>
											)}
											<div className="syscfg-items-grid">
												{sub.items.map((cfg) => {
													const currentValue =
														editedValues[cfg.configKey] ?? cfg.configValue;
													const hasOptions =
														Array.isArray(cfg.options) && cfg.options.length > 0;
													const isMultiSelectOptions =
														hasOptions && Boolean(cfg.multiSelect);
													const isSingleSelectEnum =
														hasOptions && !isMultiSelectOptions;
													const selectedOptionSet = isMultiSelectOptions
														? new Set(parseCsvValues(currentValue))
														: null;
													const isModified = isMultiSelectOptions
														? normalizeCsvForOptions(currentValue, cfg.options) !==
															normalizeCsvForOptions(cfg.configValue, cfg.options)
														: String(currentValue) !== String(cfg.configValue);
													const isOptionEmpty =
														isMultiSelectOptions && selectedOptionSet.size === 0;
													const isSaving = savingKey === cfg.configKey;

													return (
														<Card
															key={cfg.configKey}
															padding="md"
															className={`syscfg-item-card ${isMultiSelectOptions ? "syscfg-item-card--wide" : ""}`}
														>
															<div className="syscfg-item">
																{/* Top: Description and Help Tooltip */}
																<div className="syscfg-item__top">
																	<div className="syscfg-item__meta">
																		<h3
																			className="syscfg-item__description"
																			id={`syscfg-desc-${cfg.configKey}`}
																		>
																			<span>{cfg.description}</span>
																			{cfg.tooltip && (
																				<span
																					className="syscfg-help-wrapper"
																					data-tooltip={cfg.tooltip}
																					tabIndex={0}
																					role="img"
																					aria-label={cfg.tooltip}
																				>
																					<HelpCircle
																						size={14}
																						className="syscfg-help-icon"
																					/>
																				</span>
																			)}
																		</h3>
																	</div>

																	<Button
																		variant="ghost"
																		size="sm"
																		icon={<History size={14} />}
																		onClick={() => handleOpenHistory(cfg)}
																		title="Xem lịch sử thay đổi tham số này"
																	>
																		Lịch sử
																	</Button>
																</div>

																{/* Middle: Input control based on data type / options metadata */}
																<div
																	className={`syscfg-item__control-row ${isMultiSelectOptions ? "syscfg-item__control-row--stacked" : ""}`}
																>
																	{cfg.dataType === "BOOLEAN" ? (
																		<div className="syscfg-toggle-wrapper">
																			<button
																				type="button"
																				className={`syscfg-toggle ${currentValue === "true" ? "syscfg-toggle--active" : ""}`}
																				onClick={() =>
																					handleValueChange(
																						cfg.configKey,
																						currentValue === "true"
																							? "false"
																							: "true",
																					)
																				}
																				disabled={!cfg.editable}
																				role="switch"
																				aria-checked={currentValue === "true"}
																				aria-labelledby={`syscfg-desc-${cfg.configKey}`}
																				title={
																					currentValue === "true"
																						? "Đang cho phép, bấm để cấm"
																						: "Đang cấm, bấm để cho phép"
																				}
																			>
																				<span className="syscfg-toggle__switch" />
																			</button>
																			<span className="syscfg-toggle__label">
																				{currentValue === "true"
																					? "Cho phép"
																					: "Không cho phép (Cấm)"}
																			</span>
																		</div>
																	) : isSingleSelectEnum ? (
																		<div className="syscfg-input-wrapper">
																			<select
																				value={currentValue}
																				onChange={(e) =>
																					handleValueChange(
																						cfg.configKey,
																						e.target.value,
																					)
																				}
																				disabled={!cfg.editable}
																				aria-labelledby={`syscfg-desc-${cfg.configKey}`}
																				className="syscfg-select"
																			>
																				{cfg.options.map((opt) => (
																					<option key={opt.value} value={opt.value}>
																						{opt.label}
																					</option>
																				))}
																			</select>
																		</div>
																	) : isMultiSelectOptions ? (
																		<div
																			className="syscfg-options-wrapper"
																			role="group"
																			aria-labelledby={`syscfg-desc-${cfg.configKey}`}
																		>
																			<div className="syscfg-options-grid">
																				{cfg.options.map((opt) => {
																					const isChecked = selectedOptionSet.has(
																						opt.value,
																					);
																					return (
																						<label
																							key={opt.value}
																							className={`syscfg-option-item ${isChecked ? "syscfg-option-item--checked" : ""} ${!cfg.editable ? "syscfg-option-item--disabled" : ""}`}
																						>
																							<input
																								type="checkbox"
																								className="syscfg-option-item__checkbox"
																								checked={isChecked}
																								disabled={!cfg.editable}
																								onChange={(e) => {
																									const next = new Set(
																										selectedOptionSet,
																									);
																									if (e.target.checked) {
																										next.add(opt.value);
																									} else {
																										next.delete(opt.value);
																									}
																									const nextCsv = cfg.options
																										.map((o) => o.value)
																										.filter((v) => next.has(v))
																										.join(",");
																									handleValueChange(
																										cfg.configKey,
																										nextCsv,
																									);
																								}}
																							/>
																							<span className="syscfg-option-item__content">
																								<span className="syscfg-option-item__label">
																									{opt.label}
																								</span>
																								{opt.description && (
																									<span className="syscfg-option-item__desc">
																										{opt.description}
																									</span>
																								)}
																							</span>
																						</label>
																					);
																				})}
																			</div>
																			{isOptionEmpty && (
																				<div className="syscfg-options-error">
																					<AlertCircle size={13} />
																					<span>
																						Phải chọn ít nhất 1 lựa chọn.
																					</span>
																				</div>
																			)}
																		</div>
																	) : (
																		<div className="syscfg-input-wrapper">
																			<Input
																				type={
																					cfg.unit === "HH:mm"
																						? "time"
																						: cfg.dataType === "INTEGER" ||
																							  cfg.dataType === "DECIMAL"
																							? "number"
																							: "text"
																				}
																				value={currentValue}
																				onChange={(e) =>
																					handleValueChange(
																						cfg.configKey,
																						e.target.value,
																					)
																				}
																				disabled={!cfg.editable}
																				min={cfg.minValue}
																				max={cfg.maxValue}
																				aria-labelledby={`syscfg-desc-${cfg.configKey}`}
																				className="syscfg-field-input"
																			/>
																			{cfg.unit && (
																				<span className="syscfg-input-unit">
																					{cfg.unit}
																				</span>
																			)}
																		</div>
																	)}

																	{/* Action Buttons */}
																	<div className="syscfg-item__actions">
																		{isModified && (
																			<Button
																				variant="secondary"
																				size="sm"
																				icon={<RotateCcw size={14} />}
																				onClick={() =>
																					handleResetValue(
																						cfg.configKey,
																						cfg.configValue,
																					)
																				}
																				disabled={isSaving}
																				title="Khôi phục giá trị ban đầu"
																			>
																				Hoàn tác
																			</Button>
																		)}

																		<Button
																			variant="primary"
																			size="sm"
																			icon={<Save size={14} />}
																			loading={isSaving}
																			disabled={
																				!isModified ||
																				isOptionEmpty ||
																				isSaving ||
																				!cfg.editable
																			}
																			onClick={() => handleOpenSaveModal(cfg)}
																		>
																			Lưu
																		</Button>
																	</div>
																</div>

																{/* Rules Hint: Min / Max constraints */}
																{(cfg.minValue != null ||
																	cfg.maxValue != null) && (
																	<div className="syscfg-item__hint">
																		<Info size={12} />
																		<span>
																			Giới hạn cho phép:{" "}
																			{cfg.minValue != null
																				? `tối thiểu ${cfg.minValue}`
																				: ""}
																			{cfg.minValue != null &&
																			cfg.maxValue != null
																				? " — "
																				: ""}
																			{cfg.maxValue != null
																				? `tối đa ${cfg.maxValue}`
																				: ""}{" "}
																			{cfg.unit || ""}
																		</span>
																	</div>
																)}

																{/* Footer: Last updated info */}
																<div className="syscfg-item__footer">
																	<div className="syscfg-item__audit-text">
																		<Clock size={12} />
																		<span>
																			Cập nhật lần cuối:{" "}
																			{formatUpdatedAt(cfg.updatedAt)}
																			{cfg.updatedByName && (
																				<>
																					{" "}
																					bởi{" "}
																					<strong>{cfg.updatedByName}</strong>
																				</>
																			)}
																		</span>
																	</div>
																</div>
															</div>
														</Card>
													);
												})}
											</div>
										</div>
									))}
								</section>
							))}
					</div>
					)}
				</>
			)}

			{/* Audit Change Log Modal */}
			<Modal
				isOpen={historyModalOpen}
				onClose={() => setHistoryModalOpen(false)}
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
						<Clock
							size={32}
							className="syscfg-modal-empty__icon"
						/>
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

			{/* Modal Nhập lý do khi cập nhật cấu hình */}
			{confirmModalConfig && (
				<Modal
					isOpen={Boolean(confirmModalConfig)}
					onClose={() => setConfirmModalConfig(null)}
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
								onClick={() => setConfirmModalConfig(null)}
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
					<div
						style={{ display: "flex", flexDirection: "column", gap: "14px" }}
					>
						{confirmError && (
							<div className="syscfg-alert syscfg-alert--error">
								<AlertCircle
									size={18}
									className="syscfg-alert__icon"
								/>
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
								<strong>Tham số:</strong> {confirmModalConfig.configKey}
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
		</div>
	);
}
