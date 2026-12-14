import { useCallback, useEffect, useRef, useState } from "react";
import {
	getSystemConfigs,
	updateSystemConfig,
	getSystemConfigHistory,
} from "../services/systemConfigService";
import { useReasonLimits } from "./useReasonLimits";
import {
	normalizeCsvForOptions,
	parseCsvValues,
} from "../utils/systemConfigHelpers";

/**
 * Quản lý tải, chỉnh sửa, xác nhận lưu (kèm lý do) và xem lịch sử cho System Configurations.
 */
export default function useSystemConfigEditor({ autoLoad = true, onLoaded = null } = {}) {
	const reasonLimits = useReasonLimits();
	const [configs, setConfigs] = useState([]);
	const [editedValues, setEditedValues] = useState({});
	const [loading, setLoading] = useState(autoLoad);
	const [savingKey, setSavingKey] = useState(null);
	const [errorMsg, setErrorMsg] = useState(null);
	const [loadError, setLoadError] = useState(null);
	const [successMsg, setSuccessMsg] = useState(null);
	const [nightAdjustments, setNightAdjustments] = useState(null);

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
	const onLoadedRef = useRef(onLoaded);
	onLoadedRef.current = onLoaded;

	const fetchConfigs = useCallback(async () => {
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
			onLoadedRef.current?.(list);
		} catch (err) {
			console.error("Lỗi khi tải cấu hình hệ thống:", err);
			setLoadError(
				err.message ||
					"Không thể kết nối đến máy chủ để lấy cấu hình hệ thống.",
			);
		} finally {
			setLoading(false);
		}
	}, []);

	useEffect(() => {
		if (autoLoad) fetchConfigs();
	}, [autoLoad, fetchConfigs]);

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
			const otherKey =
				key === "AI_AFTER_HOUR_START"
					? "AI_AFTER_HOUR_END"
					: "AI_AFTER_HOUR_START";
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
			const otherKey =
				key === "AI_AFTER_HOUR_START"
					? "AI_AFTER_HOUR_END"
					: "AI_AFTER_HOUR_START";
			const otherVal = editedValues[otherKey];
			if (value && otherVal && value.trim() === otherVal.trim()) {
				setConfirmError(
					"Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau!",
				);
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

	return {
		configs,
		editedValues,
		loading,
		loadError,
		savingKey,
		successMsg,
		errorMsg,
		nightAdjustments,
		reasonLimits,
		confirmModalConfig,
		confirmReason,
		confirmReasonError,
		confirmError,
		confirmReasonRef,
		setConfirmReason,
		setConfirmReasonError,
		closeConfirmModal: () => setConfirmModalConfig(null),
		historyModalOpen,
		historyConfigKey,
		historyConfigName,
		historyConfigOptions,
		historyLogs,
		historyLoading,
		historyError,
		closeHistoryModal: () => setHistoryModalOpen(false),
		fetchConfigs,
		handleValueChange,
		handleResetValue,
		handleOpenSaveModal,
		handleConfirmSave,
		handleOpenHistory,
	};
}
