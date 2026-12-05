import { useState, useEffect, useCallback, useRef } from "react";
import { useSearchParams } from "react-router-dom";
import {
	Users,
	UserPlus,
	Search,
	X,
	Trash2,
	UserX,
	UserCheck,
	ChevronLeft,
	ChevronRight,
	AlertCircle,
	CheckCircle2,
	RotateCw,
	RotateCcw,
	Camera,
	Upload,
	Download,
	FileText,
	Layers,
	Eye,
	History,
	HelpCircle,
} from "lucide-react";
import {
	getUsers,
	getNextStaffCode,
	createStaffAccount,
	downloadNormalUserTemplate,
	downloadStaffUserTemplate,
	bulkImportNormalUsers,
	bulkImportStaffUsers,
	toggleUserActive,
	deleteUser,
	getImportBatches,
	getImportBatchDetails,
	deleteImportBatch,
	restoreImportBatch,
} from "../../services/userService";
import { getSystemConfigs } from "../../services/systemConfigService";
import { ROLES, ROLE_LABELS } from "../../constants/roles";
import { useAuth } from "../../context/AuthContext";
import "../../styles/ManageAccountPage.css";
import PageHeader from "../../components/ui/PageHeader";
import { LoadingState, EmptyState, ErrorState, Select } from "../../components/ui";
import { formatDateTime, formatTime } from "../../utils/formatDateTime";
import {
	readFaceImageMaxKb,
	validateFaceImageSize,
	faceImageLimitText,
} from "../../utils/accountFaceImage";
import { mapCreateAccountError } from "../../utils/createAccountErrors";
import {
	buildStaffUserCode,
	getStaffCodePrefix,
	sanitizeStaffCodeSuffix,
	validateStaffCodeSuffix,
} from "../../utils/staffCodeHelpers";
import useDialogA11y from "../../hooks/useDialogA11y";
import AccountAuditLogTab from "./AccountAuditLogTab";
import {
	NORMAL_USER_INITIAL_LEVELS,
	describeInitialLevel,
	pickInitialLevel,
} from "../../constants/accessLevels";

const DEFAULT_PAGE_SIZE = 10;

// System account roles eligible for creation
const SYSTEM_STAFF_ROLES = [ROLES.FACILITY_MANAGER, ROLES.GUARD];

// BR-AL-33: cấp mặc định theo role đọc từ cấu hình ACCESS_LEVEL_DEFAULT_<ROLE>, không viết cứng số
const CREATABLE_ROLES = [ROLES.NORMAL_USER, ...SYSTEM_STAFF_ROLES];
const parseLevel = (raw) => {
	const n = parseInt(raw, 10);
	return Number.isFinite(n) ? n : null;
};

// UI-11: cùng quy tắc backend StaffAccountCreateRequest (fullName 3–100, userCode 1–50 ^[a-zA-Z0-9_-]+$, email ≤ 255)
const USER_CODE_PATTERN = /^[a-zA-Z0-9_-]+$/;
const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const validateCreateField = (field, rawValue, isNormal) => {
	const value = (rawValue || "").trim();
	if (field === "fullName") {
		if (!value) return "Họ và tên là bắt buộc";
		if (value.length < 3 || value.length > 100)
			return "Họ và tên phải có độ dài từ 3 đến 100 ký tự";
	}
	if (field === "userCode") {
		if (!isNormal) {
			return validateStaffCodeSuffix(rawValue);
		}
		if (!value) return "Mã người dùng là bắt buộc";
		if (value.length > 50) return "Mã người dùng tối đa 50 ký tự";
		if (!USER_CODE_PATTERN.test(value))
			return "Mã người dùng chỉ chứa chữ cái, chữ số, dấu gạch ngang hoặc gạch dưới";
	}
	if (field === "email") {
		if (!value) return "Email là bắt buộc";
		if (value.length > 255) return "Email không được vượt quá 255 ký tự";
		if (!EMAIL_PATTERN.test(value)) return "Định dạng email không hợp lệ";
	}
	return null;
};

export default function ManageAccountPage() {
	const { user: currentUser } = useAuth();

	// Tab State: 'NORMAL' (default) | 'SYSTEM' | 'LOG' (PR-AUDIT: nhật ký, chỉ ADMIN)
	// ?tab=LOG&group=SYSTEM_CONFIG: mở thẳng tab Nhật ký lọc nhóm (liên kết từ màn Cấu hình hệ thống)
	const [searchParams] = useSearchParams();
	const isAdmin = currentUser?.role === ROLES.ADMIN;
	const [activeTab, setActiveTab] = useState(() =>
		searchParams.get("tab") === "LOG" && currentUser?.role === ROLES.ADMIN ? "LOG" : "NORMAL",
	);
	const [logInitialGroups] = useState(() => {
		const group = searchParams.get("group");
		return group ? [group] : [];
	});
	// F3: tài khoản được chọn bằng nút "Xem nhật ký"
	const [logSubjectUser, setLogSubjectUser] = useState(null);

	// Count Summary for Tab Badges (Populated automatically by getUsers)
	const [counts, setCounts] = useState({ normalCount: 0, systemCount: 0 });

	// List & Pagination State
	const [users, setUsers] = useState([]);
	const [totalElements, setTotalElements] = useState(0);
	const [totalPages, setTotalPages] = useState(1);
	const [currentPage, setCurrentPage] = useState(0);
	const [searchKeyword, setSearchKeyword] = useState("");
	const [debouncedKeyword, setDebouncedKeyword] = useState("");
	const [statusFilter, setStatusFilter] = useState("");
	const [loading, setLoading] = useState(true);
	const [error, setError] = useState(null);

	// Modals State: 'create' | 'delete' | 'disable' | 'activate' | null
	const [modalType, setModalType] = useState(null);
	const [selectedUser, setSelectedUser] = useState(null);
	const [isSubmitting, setIsSubmitting] = useState(false);
	const [formErrors, setFormErrors] = useState({});

	// Create Staff Account Form State
	const [createForm, setCreateForm] = useState({
		fullName: "",
		userCode: "",
		staffCodeSuffix: "",
		email: "",
		role: ROLES.GUARD,
	});
	const [staffCodeSuggestions, setStaffCodeSuggestions] = useState({
		[ROLES.FACILITY_MANAGER]: null,
		[ROLES.GUARD]: null,
	});
	const hasEditedStaffSuffixRef = useRef(false);
	const [frontFile, setFrontFile] = useState(null);
	const [frontPreview, setFrontPreview] = useState(null);
	// BR-AL-33: { defaults: { ROLE: cấp }, guestHostMinLevel } đọc mỗi lần mở form tạo; null = chưa đọc / lỗi
	const [levelConfig, setLevelConfig] = useState(null);
	const [levelConfigError, setLevelConfigError] = useState(false);

	// Bulk Import Normal User Form State
	const [bulkZipFile, setBulkZipFile] = useState(null);
	const [bulkImportResult, setBulkImportResult] = useState(null);
	const [bulkFilter, setBulkFilter] = useState("ALL");
	const [showBulkConfirmModal, setShowBulkConfirmModal] = useState(false);
	const [showBulkGuideModal, setShowBulkGuideModal] = useState(false);
	// UI-19: số dòng tối đa đọc từ cấu hình USER_BULK_IMPORT_MAX_ROWS mỗi lần mở modal (null = chưa đọc được)
	const [bulkMaxRows, setBulkMaxRows] = useState(null);
	// V140: dung lượng tối đa ảnh khuôn mặt (USER_FACE_IMAGE_MAX_KB), đọc cùng lần với cấu hình khác khi mở popup tạo /
	// nạp theo lô. null = chưa đọc được -> không chặn ở trình duyệt, backend tự kiểm
	const [faceImageMaxKb, setFaceImageMaxKb] = useState(null);

	// Batch Management State
	const [showBatchListModal, setShowBatchListModal] = useState(false);
	const [batches, setBatches] = useState([]);
	const [batchPage, setBatchPage] = useState(0);
	const [batchTotalPages, setBatchTotalPages] = useState(0);
	const [batchTotalElements, setBatchTotalElements] = useState(0);
	const [isBatchesLoading, setIsBatchesLoading] = useState(false);

	// Batch Details Modal State
	const [selectedBatchId, setSelectedBatchId] = useState(null);
	const [batchDetails, setBatchDetails] = useState([]);
	const [isBatchDetailsLoading, setIsBatchDetailsLoading] = useState(false);
	const [showBatchDetailsModal, setShowBatchDetailsModal] = useState(false);

	// Batch Action Confirmation States
	const [batchToDelete, setBatchToDelete] = useState(null);
	const [batchesError, setBatchesError] = useState(null);
	const [batchDetailsError, setBatchDetailsError] = useState(null);
	const [isDeletingBatch, setIsDeletingBatch] = useState(false);
	const [batchToRestore, setBatchToRestore] = useState(null);
	const [isRestoringBatch, setIsRestoringBatch] = useState(false);
	const [restoreResult, setRestoreResult] = useState(null);

	const fetchBatches = async (page = 0) => {
		setIsBatchesLoading(true);
		setBatchesError(null);
		try {
			const res = await getImportBatches(page, 10);
			setBatches(res?.content || []);
			setBatchTotalPages(res?.totalPages || 0);
			setBatchTotalElements(res?.totalElements || 0);
			setBatchPage(res?.number || 0);
		} catch (err) {
			console.error("Error fetching import batches:", err);
			setBatchesError(err.message || "Không thể tải danh sách lô import");
		} finally {
			setIsBatchesLoading(false);
		}
	};

	const handleOpenBatchesModal = () => {
		setShowBatchListModal(true);
		fetchBatches(0);
	};

	const handleViewBatchDetails = async (batchId) => {
		setSelectedBatchId(batchId);
		setShowBatchDetailsModal(true);
		setIsBatchDetailsLoading(true);
		setBatchDetailsError(null);
		// Xoá dữ liệu lô trước để không hiện nhầm chi tiết của lô đã xem lần trước khi tải lỗi
		setBatchDetails([]);
		try {
			const details = await getImportBatchDetails(batchId);
			setBatchDetails(details || []);
		} catch (err) {
			console.error("Error fetching batch details:", err);
			setBatchDetailsError(err.message || "Không thể tải chi tiết lô");
		} finally {
			setIsBatchDetailsLoading(false);
		}
	};

	const handleConfirmDeleteBatch = (batch) => {
		setBatchToDelete(batch);
	};

	const handleExecuteDeleteBatch = async () => {
		if (!batchToDelete) return;
		setIsDeletingBatch(true);
		try {
			const res = await deleteImportBatch(batchToDelete.importBatchId);
			showToast(
				res?.message || `Đã gỡ ${res?.deletedCount || 0} tài khoản trong lô`,
				"success",
			);
			setBatchToDelete(null);
			await fetchBatches(batchPage);
			fetchUsers();
		} catch (err) {
			console.error("Error deleting import batch:", err);
			showToast(err.message || "Lỗi khi gỡ lô tài khoản", "error");
		} finally {
			setIsDeletingBatch(false);
		}
	};

	const handleConfirmRestoreBatch = (batch) => {
		setBatchToRestore(batch);
	};

	const handleExecuteRestoreBatch = async () => {
		if (!batchToRestore) return;
		setIsRestoringBatch(true);
		try {
			const res = await restoreImportBatch(batchToRestore.importBatchId);
			setBatchToRestore(null);
			if (res?.skippedCount > 0) {
				setRestoreResult(res);
				showToast(
					`Đã khôi phục ${res.restoredCount} tài khoản, bỏ qua ${res.skippedCount} tài khoản do xung đột`,
					"warning",
				);
			} else {
				showToast(
					`Đã khôi phục thành công ${res.restoredCount} tài khoản`,
					"success",
				);
			}
			await fetchBatches(batchPage);
			fetchUsers();
		} catch (err) {
			console.error("Error restoring import batch:", err);
			showToast(err.message || "Lỗi khi khôi phục lô tài khoản", "error");
		} finally {
			setIsRestoringBatch(false);
		}
	};

	const handleOpenBulkImport = () => {
		setBulkZipFile(null);
		setBulkImportResult(null);
		setBulkFilter("ALL");
		setFormErrors({});
		setShowBulkConfirmModal(false);
		setShowBulkGuideModal(false);
		setModalType("bulkImport");
		setBulkMaxRows(null);
		setFaceImageMaxKb(null);
		loadBulkMaxRows();
	};

	// USER_BULK_IMPORT_MAX_ROWS và USER_FACE_IMAGE_MAX_KB (V140) cho hướng dẫn nạp theo lô
	const loadBulkMaxRows = async () => {
		try {
			const list = await getSystemConfigs();
			const cfg = (list || []).find(
				(c) => c.configKey === "USER_BULK_IMPORT_MAX_ROWS",
			);
			const n = cfg ? parseInt(cfg.configValue, 10) : NaN;
			setBulkMaxRows(Number.isFinite(n) && n > 0 ? n : null);
			setFaceImageMaxKb(readFaceImageMaxKb(list));
		} catch (err) {
			console.error(
				"Không đọc được cấu hình số dòng tối đa khi nạp theo lô:",
				err,
			);
			setBulkMaxRows(null);
			setFaceImageMaxKb(null);
		}
	};

	// Không viết cứng con số: chưa đọc được cấu hình thì chỉ nêu là theo cấu hình hệ thống
	const bulkMaxRowsText = bulkMaxRows
		? `tối đa ${bulkMaxRows} dòng`
		: "số dòng tối đa theo cấu hình hệ thống";

	const handleZipFileChange = (e) => {
		const file = e.target.files?.[0];
		if (!file) return;

		if (!file.name.toLowerCase().endsWith(".zip")) {
			setFormErrors((prev) => ({
				...prev,
				bulkZip: "Vui lòng chọn file nén định dạng .zip",
			}));
			return;
		}

		if (file.size > 500 * 1024 * 1024) {
			setFormErrors((prev) => ({
				...prev,
				bulkZip: "Kích thước file vượt quá giới hạn tối đa 500MB",
			}));
			return;
		}

		setBulkZipFile(file);
		setFormErrors((prev) => ({ ...prev, bulkZip: null }));
	};

	const handleDownloadTemplate = async () => {
		try {
			if (activeTab === "NORMAL") {
				await downloadNormalUserTemplate();
			} else {
				await downloadStaffUserTemplate();
			}
		} catch (err) {
			showToast(err.message || "Không thể tải file mẫu", "error");
		}
	};

	const handleSubmitBulkImport = (e) => {
		e.preventDefault();
		if (!bulkZipFile) {
			setFormErrors({ bulkZip: "Vui lòng chọn file .zip chứa dữ liệu" });
			return;
		}
		setFormErrors({});
		setShowBulkConfirmModal(true);
	};

	const handleExecuteBulkImport = async () => {
		if (!bulkZipFile) return;

		setIsSubmitting(true);
		setFormErrors({});

		try {
			const res =
				activeTab === "NORMAL"
					? await bulkImportNormalUsers(bulkZipFile)
					: await bulkImportStaffUsers(bulkZipFile);
			setBulkImportResult(res);
			setShowBulkConfirmModal(false);
			showToast(
				`Đã nạp thành công ${res.successCount}/${res.totalRows} tài khoản`,
				"success",
			);
			fetchUsers();
		} catch (err) {
			console.error("Error in bulk import:", err);
			setFormErrors({
				general: err.message || "Lỗi khi nạp danh sách từ file ZIP",
			});
			setShowBulkConfirmModal(false);
		} finally {
			setIsSubmitting(false);
		}
	};

	// Toast State
	const [toast, setToast] = useState(null);
	const toastTimeoutRef = useRef(null);

	const showToast = useCallback((message, type = "success") => {
		if (toastTimeoutRef.current) clearTimeout(toastTimeoutRef.current);
		setToast({ message, type });
		toastTimeoutRef.current = setTimeout(() => {
			setToast(null);
		}, 4000);
	}, []);

	// Debounce search input (400ms)
	useEffect(() => {
		const timer = setTimeout(() => {
			setDebouncedKeyword(searchKeyword.trim());
			setCurrentPage(0);
		}, 400);
		return () => clearTimeout(timer);
	}, [searchKeyword]);

	// Fetch Users (Returns both user list page and merged counts)
	const fetchUsers = useCallback(async () => {
		setLoading(true);
		setError(null);
		try {
			const isLogTab = activeTab === "LOG";
			const params = {
				keyword: isLogTab ? "" : debouncedKeyword,
				// Tab Nhật ký không có danh sách tài khoản: chỉ lấy số đếm cho badge của 2 tab kia
				accountType: isLogTab ? "NORMAL" : activeTab,
				page: isLogTab ? 0 : currentPage,
				size: isLogTab ? 1 : DEFAULT_PAGE_SIZE,
				sort: "createdAt,desc",
			};
			if (activeTab === "NORMAL" && statusFilter !== "") {
				params.isActive = statusFilter;
			}

			const data = await getUsers(params);

			const pageObj = data?.users || data;
			setUsers(isLogTab ? [] : pageObj?.content || []);
			setTotalElements(pageObj?.totalElements || 0);
			setTotalPages(pageObj?.totalPages || 1);

			if (data?.normalCount !== undefined && data?.systemCount !== undefined) {
				setCounts({
					normalCount: data.normalCount,
					systemCount: data.systemCount,
				});
			}
		} catch (err) {
			console.error("Error loading users:", err);
			setError(err.message || "Không thể tải danh sách tài khoản");
		} finally {
			setLoading(false);
		}
	}, [debouncedKeyword, activeTab, currentPage, statusFilter]);

	useEffect(() => {
		fetchUsers();
	}, [fetchUsers]);

	// Tab switching handler
	const handleTabChange = (tab) => {
		if (tab === activeTab) return;
		if (tab !== "LOG") setLogSubjectUser(null);
		setActiveTab(tab);
		setCurrentPage(0);
		setStatusFilter("");
		setSearchKeyword("");
		setDebouncedKeyword("");
	};

	// Close Modal
	const closeModal = useCallback(() => {
		if (isSubmitting) return;
		setModalType(null);
		setSelectedUser(null);
		setFormErrors({});
		setFrontFile(null);
		setShowBulkConfirmModal(false);
		setShowBulkGuideModal(false);
		if (frontPreview) URL.revokeObjectURL(frontPreview);
		setFrontPreview(null);
	}, [isSubmitting, frontPreview]);

	// Popup: Esc đóng (popup trên cùng), focus ô nhập đầu tiên, giữ Tab trong popup, trả focus khi đóng
	const accountModalRef = useRef(null);
	const bulkConfirmRef = useRef(null);
	const bulkGuideRef = useRef(null);
	const batchListRef = useRef(null);
	const batchDetailsRef = useRef(null);
	const batchDeleteRef = useRef(null);
	const batchRestoreRef = useRef(null);
	const restoreResultRef = useRef(null);
	const dialogFocus = { initialFocus: "field" };
	useDialogA11y(accountModalRef, Boolean(modalType), closeModal, dialogFocus);
	useDialogA11y(
		bulkConfirmRef,
		showBulkConfirmModal && Boolean(bulkZipFile),
		() => !isSubmitting && setShowBulkConfirmModal(false),
		dialogFocus,
	);
	useDialogA11y(
		bulkGuideRef,
		showBulkGuideModal,
		() => setShowBulkGuideModal(false),
	);
	useDialogA11y(batchListRef, showBatchListModal, () => setShowBatchListModal(false), dialogFocus);
	useDialogA11y(batchDetailsRef, showBatchDetailsModal, () => setShowBatchDetailsModal(false), dialogFocus);
	useDialogA11y(
		batchDeleteRef,
		Boolean(batchToDelete),
		() => !isDeletingBatch && setBatchToDelete(null),
		dialogFocus,
	);
	useDialogA11y(
		batchRestoreRef,
		Boolean(batchToRestore),
		() => !isRestoringBatch && setBatchToRestore(null),
		dialogFocus,
	);
	useDialogA11y(
		restoreResultRef,
		Boolean(restoreResult && restoreResult.skippedCount > 0),
		() => setRestoreResult(null),
		dialogFocus,
	);

	// BR-AL-33: cấp mặc định theo role (ACCESS_LEVEL_DEFAULT_*) và ngưỡng mời khách (GUEST_HOST_MIN_LEVEL);
	// V140: cùng lần đọc lấy luôn USER_FACE_IMAGE_MAX_KB cho ô ảnh khuôn mặt
	const loadLevelConfig = async () => {
		setLevelConfig(null);
		setLevelConfigError(false);
		setFaceImageMaxKb(null);
		try {
			const list = await getSystemConfigs();
			setFaceImageMaxKb(readFaceImageMaxKb(list));
			const valueOf = (key) =>
				parseLevel((list || []).find((c) => c.configKey === key)?.configValue);
			const defaults = {};
			for (const role of CREATABLE_ROLES) {
				defaults[role] = valueOf(`ACCESS_LEVEL_DEFAULT_${role}`);
			}
			// V136: cấu hình ngoài 1–2 (dữ liệu cũ) -> chọn sẵn cấp thấp nhất như backend, không để ô kẹt ở placeholder
			const normalPick = pickInitialLevel(defaults[ROLES.NORMAL_USER]);
			if (normalPick.invalid) {
				console.warn(
					"ACCESS_LEVEL_DEFAULT_NORMAL_USER ngoài khoảng cho phép, chọn sẵn cấp",
					normalPick.level,
				);
			}
			setLevelConfig({
				defaults,
				guestHostMinLevel: valueOf("GUEST_HOST_MIN_LEVEL"),
				normalPick,
			});
			setCreateForm((prev) =>
				prev.accessLevel === ""
					? { ...prev, accessLevel: String(normalPick.level) }
					: prev,
			);
		} catch (err) {
			console.error("Không đọc được cấu hình cấp truy cập mặc định:", err);
			setLevelConfigError(true);
			setFaceImageMaxKb(null);
		}
	};

	const fallbackStaffCodeSuggestion = (role) => {
		const prefix = getStaffCodePrefix(role);
		const pattern = new RegExp(`^${prefix}-?(\\d+)$`, "i");
		let maxNum = 0;
		for (const u of users || []) {
			const m = pattern.exec((u?.userCode || "").trim());
			if (!m) continue;
			const num = parseInt(m[1], 10);
			if (Number.isFinite(num) && num >= 1 && num <= 999 && num > maxNum) {
				maxNum = num;
			}
		}
		const next = maxNum < 999 ? maxNum + 1 : 999;
		return String(next).padStart(3, "0");
	};

	const loadStaffCodeSuggestions = async () => {
		const results = await Promise.allSettled(
			SYSTEM_STAFF_ROLES.map((role) => getNextStaffCode(role)),
		);
		const nextMap = {};
		SYSTEM_STAFF_ROLES.forEach((role, idx) => {
			const res = results[idx];
			nextMap[role] =
				res.status === "fulfilled" && res.value?.suggestedNumber
					? res.value.suggestedNumber
					: fallbackStaffCodeSuggestion(role);
		});

		setStaffCodeSuggestions((prev) => ({ ...prev, ...nextMap }));
		if (!hasEditedStaffSuffixRef.current) {
			setCreateForm((prev) => {
				const suggested = nextMap[prev.role];
				if (!suggested) return prev;
				return { ...prev, staffCodeSuffix: suggested };
			});
		}
	};

	// Open Create Modal
	const handleOpenCreate = () => {
		const isNormal = activeTab === "NORMAL";
		hasEditedStaffSuffixRef.current = false;
		setCreateForm({
			fullName: "",
			userCode: "",
			staffCodeSuffix: "",
			email: "",
			role: isNormal ? "NORMAL_USER" : ROLES.GUARD,
			accessLevel: "",
		});
		setStaffCodeSuggestions({
			[ROLES.FACILITY_MANAGER]: null,
			[ROLES.GUARD]: null,
		});
		setFrontFile(null);
		setFrontPreview(null);
		setFormErrors({});
		setModalType("create");
		loadLevelConfig();
		if (!isNormal) {
			loadStaffCodeSuggestions();
		}
	};

	const handleCreateRoleChange = (newRole) => {
		hasEditedStaffSuffixRef.current = false;
		const cachedSuffix = staffCodeSuggestions[newRole];
		setCreateForm((prev) => ({
			...prev,
			role: newRole,
			staffCodeSuffix: cachedSuffix || "",
		}));
		if (formErrors.userCode) {
			setFormErrors((prev) => ({ ...prev, userCode: null }));
		}
		if (!cachedSuffix) {
			getNextStaffCode(newRole)
				.then((res) => {
					if (!res?.suggestedNumber) return;
					setStaffCodeSuggestions((prev) => ({
						...prev,
						[newRole]: res.suggestedNumber,
					}));
					if (!hasEditedStaffSuffixRef.current) {
						setCreateForm((prev) =>
							prev.role === newRole
								? { ...prev, staffCodeSuffix: res.suggestedNumber }
								: prev,
						);
					}
				})
				.catch((err) => {
					console.error("Không đọc được gợi ý mã cán bộ:", err);
					const fallback = fallbackStaffCodeSuggestion(newRole);
					setStaffCodeSuggestions((prev) => ({ ...prev, [newRole]: fallback }));
					if (!hasEditedStaffSuffixRef.current) {
						setCreateForm((prev) =>
							prev.role === newRole
								? { ...prev, staffCodeSuffix: fallback }
								: prev,
						);
					}
				});
		}
	};

	// Handle Image File Input Change
	const handleImageChange = (e) => {
		const file = e.target.files?.[0];
		if (!file) return;

		if (!file.type.startsWith("image/")) {
			setFormErrors((prev) => ({
				...prev,
				faceImage: "Vui lòng chọn file hình ảnh (JPG, PNG...)",
			}));
			return;
		}

		// V140: giới hạn theo USER_FACE_IMAGE_MAX_KB; chưa đọc được cấu hình thì không chặn (backend kiểm)
		const sizeError = validateFaceImageSize(file, faceImageMaxKb);
		if (sizeError) {
			setFormErrors((prev) => ({
				...prev,
				faceImage: sizeError,
			}));
			return;
		}

		setFrontFile(file);
		setFrontPreview(URL.createObjectURL(file));
		setFormErrors((prev) => ({ ...prev, faceImage: null }));
	};

	// Open Toggle Modal (Disable or Activate)
	const handleOpenToggle = (user) => {
		setSelectedUser(user);
		setModalType(user.isActive ? "disable" : "activate");
	};

	// Open Delete Modal
	const handleOpenDelete = (user) => {
		setSelectedUser(user);
		setModalType("delete");
	};

	// Submit Create Account (NORMAL_USER or Staff Account)
	const handleSubmitCreate = async (e) => {
		e.preventDefault();
		const isNormal = activeTab === "NORMAL";
		const errors = {};

		for (const field of ["fullName", "email"]) {
			const fieldError = validateCreateField(
				field,
				createForm[field],
				isNormal,
			);
			if (fieldError) errors[field] = fieldError;
		}
		const userCodeError = validateCreateField(
			"userCode",
			isNormal ? createForm.userCode : createForm.staffCodeSuffix,
			isNormal,
		);
		if (userCodeError) errors.userCode = userCodeError;

		if (!frontFile) {
			errors.faceImage =
				"Vui lòng tải lên ảnh chân dung chính diện để đăng ký khuôn mặt";
		} else {
			// V140: kiểm lại lúc gửi (cấu hình có thể đọc xong sau khi đã chọn ảnh)
			const sizeError = validateFaceImageSize(frontFile, faceImageMaxKb);
			if (sizeError) errors.faceImage = sizeError;
		}

		if (Object.keys(errors).length > 0) {
			setFormErrors(errors);
			return;
		}

		setIsSubmitting(true);
		setFormErrors({});

		try {
			const submittedUserCode = isNormal
				? createForm.userCode.trim()
				: buildStaffUserCode(createForm.role, createForm.staffCodeSuffix);
			await createStaffAccount({
				fullName: createForm.fullName.trim(),
				userCode: submittedUserCode,
				email: createForm.email.trim(),
				role: isNormal ? "NORMAL_USER" : createForm.role,
				// BR-AL-33: chỉ người dùng thường gửi cấp; để trống thì backend dùng ACCESS_LEVEL_DEFAULT_NORMAL_USER
				accessLevel:
					isNormal && createForm.accessLevel !== ""
						? Number(createForm.accessLevel)
						: undefined,
				faceImage: frontFile,
			});
			showToast(
				isNormal
					? "Tạo tài khoản người dùng thành công! Mật khẩu khởi tạo đã được gửi đến email."
					: "Tạo tài khoản cán bộ thành công! Mật khẩu khởi tạo đã được gửi đến email.",
				"success",
			);
			closeModal();
			fetchUsers();
		} catch (err) {
			console.error("Error creating account:", err);
			const fallbackMessage =
				isNormal
					? "Không thể tạo tài khoản người dùng"
					: "Không thể tạo tài khoản cán bộ";
			// B1: gán ô theo errorCode / data (ERR_AC_014, ERR_FACE_xxx, trùng mã / email, lỗi @Valid), không so chữ;
			// 500 và lỗi không nhận ra -> vùng lỗi chung của popup
			setFormErrors(mapCreateAccountError(err, fallbackMessage));
		} finally {
			setIsSubmitting(false);
		}
	};

	// Confirm Toggle Active Status
	const handleConfirmToggle = async () => {
		if (!selectedUser) return;
		setIsSubmitting(true);
		try {
			await toggleUserActive(selectedUser.id);
			const newStatus = !selectedUser.isActive;
			showToast(
				newStatus
					? `Đã kích hoạt tài khoản ${selectedUser.fullName}`
					: `Đã vô hiệu hóa tài khoản ${selectedUser.fullName}`,
				"success",
			);
			closeModal();
			fetchUsers();
		} catch (err) {
			console.error("Error toggling user status:", err);
			showToast(
				err.message || "Không thể thay đổi trạng thái tài khoản",
				"error",
			);
		} finally {
			setIsSubmitting(false);
		}
	};

	// Confirm Delete User
	const handleConfirmDelete = async () => {
		if (!selectedUser) return;
		setIsSubmitting(true);
		try {
			await deleteUser(selectedUser.id);
			showToast(`Đã xóa tài khoản ${selectedUser.fullName}`, "success");
			closeModal();
			fetchUsers();
		} catch (err) {
			console.error("Error deleting user:", err);
			showToast(err.message || "Không thể xóa tài khoản", "error");
		} finally {
			setIsSubmitting(false);
		}
	};

	// Pagination bounds
	const startItem =
		totalElements === 0 ? 0 : currentPage * DEFAULT_PAGE_SIZE + 1;
	const endItem = Math.min(
		(currentPage + 1) * DEFAULT_PAGE_SIZE,
		totalElements,
	);

	return (
		<div className="account-page">
			{/* Toast Notification */}
			{toast && (
				<div className="account-toast-container">
					<div className={`account-toast account-toast--${toast.type}`}>
						<div className="account-toast__icon">
							{toast.type === "success" ? (
								<CheckCircle2 size={20} />
							) : (
								<AlertCircle size={20} />
							)}
						</div>
						<span className="account-toast__message">{toast.message}</span>
						<button
							type="button"
							className="account-toast__close"
							onClick={() => setToast(null)}
							aria-label="Đóng thông báo"
						>
							<X size={16} />
						</button>
					</div>
				</div>
			)}

			{/* Page Header */}
			<PageHeader
				title="Quản lý tài khoản"
				actions={
					<>
						{activeTab === "NORMAL" && (
							<div className="account-toolbar__actions">
								<button
									type="button"
									id="btn-manage-batches-normal"
									className="account-toolbar__secondary-btn"
									onClick={handleOpenBatchesModal}
									title="Xem lịch sử và quản lý gỡ/khôi phục các lô nạp"
								>
									<Layers size={18} />
									<span>Quản lý lô nạp</span>
								</button>
								<button
									type="button"
									id="btn-bulk-import-normal"
									className="account-toolbar__secondary-btn"
									onClick={handleOpenBulkImport}
								>
									<Upload size={18} />
									<span>Nạp hàng loạt (.zip)</span>
								</button>
								<button
									type="button"
									id="btn-create-normal-account"
									className="account-header__create-btn"
									onClick={handleOpenCreate}
								>
									<UserPlus size={18} />
									<span>Tạo tài khoản</span>
								</button>
							</div>
						)}

						{activeTab === "SYSTEM" && (
							<div className="account-toolbar__actions">
								<button
									type="button"
									id="btn-manage-batches-staff"
									className="account-toolbar__secondary-btn"
									onClick={handleOpenBatchesModal}
									title="Xem lịch sử và quản lý gỡ/khôi phục các lô nạp"
								>
									<Layers size={18} />
									<span>Quản lý lô nạp</span>
								</button>
								<button
									type="button"
									id="btn-bulk-import-staff"
									className="account-toolbar__secondary-btn"
									onClick={handleOpenBulkImport}
								>
									<Upload size={18} />
									<span>Nạp hàng loạt (.zip)</span>
								</button>
								<button
									type="button"
									id="btn-create-account"
									className="account-header__create-btn"
									onClick={handleOpenCreate}
								>
									<UserPlus size={18} />
									<span>Tạo tài khoản</span>
								</button>
							</div>
						)}
					</>
				}
			/>

			{/* Tab Navigation (Người dùng thường / ) */}
			<nav
				className="account-tabs"
				aria-label="Phân nhóm tài khoản"
			>
				<button
					type="button"
					className={`account-tab-btn ${activeTab === "NORMAL" ? "account-tab-btn--active" : ""}`}
					onClick={() => handleTabChange("NORMAL")}
				>
					<span>Người dùng thường</span>
					<span className="account-tab-badge">
						{counts.normalCount.toLocaleString("vi-VN")}
					</span>
				</button>

				<button
					type="button"
					className={`account-tab-btn ${activeTab === "SYSTEM" ? "account-tab-btn--active" : ""}`}
					onClick={() => handleTabChange("SYSTEM")}
				>
					<span>Tài khoản cán bộ</span>
					<span className="account-tab-badge">
						{counts.systemCount.toLocaleString("vi-VN")}
					</span>
				</button>

				{isAdmin && (
					<button
						type="button"
						className={`account-tab-btn ${activeTab === "LOG" ? "account-tab-btn--active" : ""}`}
						onClick={() => handleTabChange("LOG")}
					>
						<History size={15} />
						<span>Nhật ký</span>
					</button>
				)}
			</nav>

			{activeTab === "LOG" && (
				<AccountAuditLogTab
					subjectUser={logSubjectUser}
					onClearSubjectUser={() => setLogSubjectUser(null)}
					initialGroups={logInitialGroups}
				/>
			)}

			{activeTab !== "LOG" && (
			<>

			{/* Search & Toolbar */}
			<div className="account-toolbar">
				<div className="account-search-wrapper">
					<Search
						size={18}
						className="account-search__icon"
					/>
					<input
						type="text"
						id="input-search-account"
						className="account-search__input"
						placeholder="Tìm theo mã định danh, họ tên hoặc email..."
						aria-label="Tìm tài khoản theo mã định danh, họ tên hoặc email"
						value={searchKeyword}
						onChange={(e) => setSearchKeyword(e.target.value)}
					/>
					{searchKeyword && (
						<button
							type="button"
							className="account-search__clear-btn"
							onClick={() => setSearchKeyword("")}
							title="Xóa tìm kiếm"
							aria-label="Xóa tìm kiếm"
						>
							<X size={16} />
						</button>
					)}
				</div>

				{activeTab === "NORMAL" && (
					<Select
						className="ui-select-group--filter"
						value={statusFilter}
						onChange={(e) => {
							setStatusFilter(e.target.value);
							setCurrentPage(0);
						}}
						aria-label="Lọc trạng thái người dùng thường"
						options={[
							{ value: "", label: "Trạng thái: Tất cả" },
							{ value: "true", label: "Đang hoạt động" },
							{ value: "false", label: "Đã vô hiệu hóa" },
						]}
					/>
				)}
			</div>

			{/* Table Card */}
			<div className="account-table-card">
				<div className="account-table-container">
					<table className="account-table">
						<thead>
							<tr>
								<th>Mã định danh</th>
								<th>Họ và tên</th>
								<th>Email</th>
								{activeTab === "SYSTEM" && <th>Quyền</th>}
								<th>Cấp truy cập</th>
								<th>Trạng thái</th>
								<th className="account-col-actions" style={{ textAlign: "center" }}>Thao tác</th>
							</tr>
						</thead>
						<tbody>
							{loading ? (
								Array.from({ length: 6 }).map((_, idx) => (
									<tr
										key={idx}
										className="account-skeleton-row"
									>
										<td>
											<div
												className="account-skeleton-block"
												style={{ width: "80px" }}
											/>
										</td>
										<td>
											<div
												className="account-skeleton-block"
												style={{ width: "160px" }}
											/>
										</td>
										<td>
											<div
												className="account-skeleton-block"
												style={{ width: "190px" }}
											/>
										</td>
										{activeTab === "SYSTEM" && (
											<td>
												<div
													className="account-skeleton-block"
													style={{ width: "100px", borderRadius: "9999px" }}
												/>
											</td>
										)}
										<td>
											<div
												className="account-skeleton-block"
												style={{ width: "50px" }}
											/>
										</td>
										<td>
											<div
												className="account-skeleton-block"
												style={{ width: "90px", borderRadius: "9999px" }}
											/>
										</td>
										<td style={{ textAlign: "center" }}>
											<div
												className="account-skeleton-block"
												style={{ width: "80px", margin: "0 auto" }}
											/>
										</td>
									</tr>
								))
							) : error ? (
								<tr>
									<td colSpan={activeTab === "NORMAL" ? 6 : 7}>
										<div className="account-empty-state">
											<div className="account-empty-state__icon">
												<AlertCircle size={28} />
											</div>
											<h3 className="account-empty-state__title">
												Không thể tải danh sách tài khoản.
											</h3>
											<p className="account-empty-state__desc">{error}</p>
											<button
												type="button"
												className="account-empty-state__btn"
												onClick={fetchUsers}
											>
												<RotateCw size={14} />
												<span>Thử lại</span>
											</button>
										</div>
									</td>
								</tr>
							) : users.length === 0 ? (
								<tr>
									<td colSpan={activeTab === "NORMAL" ? 6 : 7}>
										<div className="account-empty-state">
											<div className="account-empty-state__icon">
												<Users size={28} />
											</div>
											<h3 className="account-empty-state__title">
												{debouncedKeyword || statusFilter !== ""
													? "Không tìm thấy tài khoản phù hợp"
													: activeTab === "NORMAL"
														? "Chưa có người dùng thường"
														: "Chưa có tài khoản cán bộ"}
											</h3>
											<p className="account-empty-state__desc">
												{debouncedKeyword || statusFilter !== ""
													? "Không có kết quả nào khớp với bộ lọc hiện tại. Thử kiểm tra lại từ khóa hoặc xóa bộ lọc."
													: activeTab === "NORMAL"
														? "Người dùng thường sẽ được tự động đồng bộ khi tương tác với hệ\u00A0thống."
														: "Hệ thống hiện chưa có tài khoản cán bộ nào. Hãy nhấn nút bên dưới để tạo tài khoản đầu tiên."}
											</p>
											{activeTab === "SYSTEM" && !debouncedKeyword && (
												<button
													type="button"
													className="account-empty-state__btn"
													onClick={handleOpenCreate}
												>
													<UserPlus size={14} />
													<span>Thêm tài khoản cán bộ</span>
												</button>
											)}
										</div>
									</td>
								</tr>
							) : (
								users.map((item) => {
									const isSelf =
										currentUser?.email &&
										item.email?.toLowerCase() ===
											currentUser.email?.toLowerCase();
									const toggleLabel = isSelf
										? "Không thể tự thay đổi trạng thái của chính mình"
										: item.isActive
											? "Vô hiệu hóa tài khoản"
											: "Kích hoạt tài khoản";
									const deleteLabel = isSelf
										? "Không thể tự xóa tài khoản của chính mình"
										: "Xóa tài khoản";

									return (
										<tr key={item.id}>
											<td
												className="account-cell--code"
												title={item.userCode}
											>
												{item.userCode}
											</td>

											<td
												className="account-cell--name"
												title={item.fullName}
											>
												{item.fullName}
											</td>

											<td
												className="account-cell--email"
												title={item.email}
											>
												{item.email}
											</td>

											{activeTab === "SYSTEM" && (
												<td>
													<span
														className={`account-badge account-badge--role-${item.role}`}
													>
														{ROLE_LABELS[item.role] || item.role}
													</span>
												</td>
											)}

											{/* BR-AL-33: chỉ đọc; đổi cấp sau khi tạo do FM ở trang Cấp truy cập */}
											<td className="account-cell--level">
												{item.accessLevel != null ? `Cấp ${item.accessLevel}` : "—"}
											</td>

											<td>
												<span
													className={`account-badge ${
														item.isActive && item.loginLockedUntil
															? "account-badge--locked"
															: item.isActive
															? "account-badge--active"
															: "account-badge--inactive"
													}`}
												>
													<span className="account-badge__dot" />
													<span>
														{/* LT-03: BE chỉ trả loginLockedUntil khi tài khoản đang bị khoá đăng nhập tạm */}
														{item.isActive && item.loginLockedUntil
															? `Đang khoá đăng nhập đến ${formatTime(item.loginLockedUntil)}`
															: item.isActive
															? "Đang hoạt động"
															: "Đã vô hiệu hóa"}
													</span>
												</span>
											</td>

											<td className="account-col-actions" style={{ textAlign: "center" }}>
												<div
													className="account-actions"
													style={{ justifyContent: "center" }}
												>
													<button
														type="button"
														className={`account-action-btn ${
															item.isActive
																? "account-action-btn--toggle-disable"
																: "account-action-btn--toggle-activate"
														}`}
														title={toggleLabel}
														aria-label={toggleLabel}
														disabled={isSelf}
														onClick={() => handleOpenToggle(item)}
													>
														{item.isActive ? (
															<UserX size={15} />
														) : (
															<UserCheck size={15} />
														)}
													</button>

													<button
														type="button"
														className="account-action-btn account-action-btn--delete"
														title={deleteLabel}
														aria-label={deleteLabel}
														disabled={isSelf}
														onClick={() => handleOpenDelete(item)}
													>
														<Trash2 size={15} />
													</button>

													{isAdmin && (
														<button
															type="button"
															className="account-action-btn"
															title="Xem nhật ký"
															aria-label={`Xem nhật ký của ${item.userCode}`}
															onClick={() => {
																setLogSubjectUser({
																	id: item.id,
																	userCode: item.userCode,
																	fullName: item.fullName,
																});
																setActiveTab("LOG");
															}}
														>
															<History size={15} />
														</button>
													)}
												</div>
											</td>
										</tr>
									);
								})
							)}
						</tbody>
					</table>
				</div>

				{/* Pagination Footer */}
				{!loading && totalElements > 0 && (
					<div className="account-pagination">
						<span className="account-pagination__info">
							Hiển thị {startItem}–{endItem} trên tổng số{" "}
							{totalElements.toLocaleString("vi-VN")}{" "}
							{activeTab === "NORMAL" ? "người dùng" : "tài khoản"}
						</span>
						<div className="account-pagination__buttons">
							<button
								type="button"
								className="account-page-btn"
								disabled={currentPage === 0}
								onClick={() => setCurrentPage((p) => Math.max(0, p - 1))}
								title="Trang trước"
								aria-label="Trang trước"
							>
								<ChevronLeft size={16} />
							</button>

							{Array.from({ length: totalPages }).map((_, i) => (
								<button
									key={i}
									type="button"
									className={`account-page-btn ${currentPage === i ? "account-page-btn--active" : ""}`}
									onClick={() => setCurrentPage(i)}
								>
									{i + 1}
								</button>
							))}

							<button
								type="button"
								className="account-page-btn"
								disabled={currentPage >= totalPages - 1}
								onClick={() =>
									setCurrentPage((p) => Math.min(totalPages - 1, p + 1))
								}
								title="Trang tiếp theo"
								aria-label="Trang tiếp theo"
							>
								<ChevronRight size={16} />
							</button>
						</div>
					</div>
				)}
			</div>
			</>
			)}

			{/* ====================================================================
          CREATE STAFF ACCOUNT MODAL (MF1.1 Manual Creation with Face Image)
          ==================================================================== */}
			{modalType === "create" && (
				// Popup có form nhập liệu → không đóng khi bấm ra ngoài, chỉ đóng bằng X / Huỷ / Esc.
				<div className="account-modal-backdrop">
					<div
						className="account-modal"
						role="dialog"
						aria-modal="true"
						ref={accountModalRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-create"
						style={{ maxWidth: "520px" }}
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--primary">
									<UserPlus size={18} />
								</div>
								<h2 id="account-modal-title-create" className="account-modal__title">
									{activeTab === "NORMAL"
										? "Tạo tài khoản người dùng"
										: "Tạo tài khoản cán bộ"}
								</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								title="Đóng"
								// Giữ focus ở ô đang nhập: blur báo lỗi làm modal giãn ra, nút có thể trượt khỏi con trỏ trước khi nhả chuột
								onMouseDown={(e) => e.preventDefault()}
								onClick={closeModal}
								disabled={isSubmitting}
								aria-label="Đóng"
							>
								<X size={18} />
							</button>
						</div>

						<form onSubmit={handleSubmitCreate}>
							<div className="account-modal__body">
								{formErrors.general && (
									<div
										style={{
											padding: "10px 14px",
											borderRadius: "3px",
											backgroundColor: "var(--theme-danger-bg)",
											color: "var(--theme-danger)",
											fontSize: "0.8125rem",
											border: "1px solid var(--theme-danger-border)",
										}}
									>
										{formErrors.general}
									</div>
								)}

								<div className="account-form-group">
									<label
										className="account-form-label"
										htmlFor="account-create-full-name"
									>
										<span>
											Họ và tên
											<span className="account-form-label__required">*</span>
										</span>
									</label>
									<input
										id="account-create-full-name"
										type="text"
										className={`account-form-input ${formErrors.fullName ? "account-form-input--error" : ""}`}
										placeholder="Ví dụ: Nguyễn Văn An"
										value={createForm.fullName}
										onChange={(e) => {
											setCreateForm({
												...createForm,
												fullName: e.target.value,
											});
											if (formErrors.fullName) {
												setFormErrors((prev) => ({
													...prev,
													fullName: validateCreateField(
														"fullName",
														e.target.value,
														activeTab === "NORMAL",
													),
												}));
											}
										}}
										onBlur={(e) => {
											setFormErrors((prev) => ({
												...prev,
												fullName: validateCreateField(
													"fullName",
													e.target.value,
													activeTab === "NORMAL",
												),
											}));
										}}
										disabled={isSubmitting}
										autoFocus
									/>
									{formErrors.fullName && (
										<span className="account-form-error">
											{formErrors.fullName}
										</span>
									)}
								</div>

								{activeTab === "NORMAL" ? (
									<>
										<div className="account-form-group">
											<label
												className="account-form-label"
												htmlFor="account-create-user-code"
											>
												<span>
													Mã người dùng
													<span className="account-form-label__required">*</span>
												</span>
											</label>
											<input
												id="account-create-user-code"
												type="text"
												className={`account-form-input ${formErrors.userCode ? "account-form-input--error" : ""}`}
												placeholder="Ví dụ: SV001, GV001..."
												value={createForm.userCode}
												onChange={(e) => {
													setCreateForm({
														...createForm,
														userCode: e.target.value,
													});
													if (formErrors.userCode) {
														setFormErrors((prev) => ({
															...prev,
															userCode: validateCreateField(
																"userCode",
																e.target.value,
																true,
															),
														}));
													}
												}}
												onBlur={(e) => {
													setFormErrors((prev) => ({
														...prev,
														userCode: validateCreateField(
															"userCode",
															e.target.value,
															true,
														),
													}));
												}}
												disabled={isSubmitting}
											/>
											{formErrors.userCode && (
												<span className="account-form-error">
													{formErrors.userCode}
												</span>
											)}
										</div>

										<div className="account-form-group">
											<label
												className="account-form-label"
												htmlFor="account-create-email"
											>
												<span>
													Email liên hệ
													<span className="account-form-label__required">*</span>
												</span>
											</label>
											<input
												id="account-create-email"
												type="email"
												className={`account-form-input ${formErrors.email ? "account-form-input--error" : ""}`}
												placeholder="Ví dụ: staff@fpt.edu.vn"
												value={createForm.email}
												onChange={(e) => {
													setCreateForm({ ...createForm, email: e.target.value });
													if (formErrors.email) {
														setFormErrors((prev) => ({
															...prev,
															email: validateCreateField(
																"email",
																e.target.value,
																true,
															),
														}));
													}
												}}
												onBlur={(e) => {
													setFormErrors((prev) => ({
														...prev,
														email: validateCreateField(
															"email",
															e.target.value,
															true,
														),
													}));
												}}
												disabled={isSubmitting}
											/>
											{formErrors.email && (
												<span className="account-form-error">
													{formErrors.email}
												</span>
											)}
										</div>
									</>
								) : (
									<>
										<div className="account-form-group">
											<label
												className="account-form-label"
												htmlFor="account-create-email"
											>
												<span>
													Email liên hệ
													<span className="account-form-label__required">*</span>
												</span>
											</label>
											<input
												id="account-create-email"
												type="email"
												className={`account-form-input ${formErrors.email ? "account-form-input--error" : ""}`}
												placeholder="Ví dụ: staff@fpt.edu.vn"
												value={createForm.email}
												onChange={(e) => {
													setCreateForm({ ...createForm, email: e.target.value });
													if (formErrors.email) {
														setFormErrors((prev) => ({
															...prev,
															email: validateCreateField(
																"email",
																e.target.value,
																false,
															),
														}));
													}
												}}
												onBlur={(e) => {
													setFormErrors((prev) => ({
														...prev,
														email: validateCreateField(
															"email",
															e.target.value,
															false,
														),
													}));
												}}
												disabled={isSubmitting}
											/>
											{formErrors.email && (
												<span className="account-form-error">
													{formErrors.email}
												</span>
											)}
										</div>

										<div className="account-form-group">
											<label
												className="account-form-label"
												htmlFor="account-create-role"
											>
												<span>
													Quyền hạn
													<span className="account-form-label__required">*</span>
												</span>
											</label>
											<Select
												id="account-create-role"
												value={createForm.role}
												onChange={(e) => handleCreateRoleChange(e.target.value)}
												disabled={isSubmitting}
												options={SYSTEM_STAFF_ROLES.map((r) => ({ value: r, label: ROLE_LABELS[r] || r }))}
											/>
											{/* BR-AL-33: tài khoản hệ thống không chọn cấp; hiện cấp theo ACCESS_LEVEL_DEFAULT_<ROLE> */}
											<p className="account-form-readonly" aria-live="polite">
												Cấp truy cập:{" "}
												<strong>
													{levelConfig?.defaults?.[createForm.role] ?? "—"}
												</strong>
												<span className="account-form-note">
													{levelConfigError
														? " (không đọc được cấu hình, hệ thống vẫn gán theo cấu hình mặc định)"
														: " (theo cấu hình mặc định của vai trò)"}
												</span>
											</p>
										</div>

										<div className="account-form-group">
											<label
												className="account-form-label"
												htmlFor="account-create-user-code"
											>
												<span>
													Mã cán bộ/nhân viên
													<span className="account-form-label__required">*</span>
												</span>
											</label>
											<div
												className={`account-code-input-group ${formErrors.userCode ? "account-code-input-group--error" : ""} ${isSubmitting ? "account-code-input-group--disabled" : ""}`}
											>
												<span
													className="account-code-prefix"
													aria-label={`Tiền tố cố định ${getStaffCodePrefix(createForm.role)}`}
												>
													{getStaffCodePrefix(createForm.role)}
												</span>
												<input
													id="account-create-user-code"
													type="text"
													inputMode="numeric"
													maxLength={3}
													className="account-code-suffix-input"
													placeholder={staffCodeSuggestions[createForm.role] || "001"}
													value={createForm.staffCodeSuffix}
													onChange={(e) => {
														hasEditedStaffSuffixRef.current = true;
														const digits = sanitizeStaffCodeSuffix(e.target.value);
														setCreateForm((prev) => ({
															...prev,
															staffCodeSuffix: digits,
														}));
														if (formErrors.userCode) {
															setFormErrors((prev) => ({
																...prev,
																userCode: validateCreateField("userCode", digits, false),
															}));
														}
													}}
													onBlur={(e) => {
														const digits = sanitizeStaffCodeSuffix(e.target.value);
														setFormErrors((prev) => ({
															...prev,
															userCode: validateCreateField("userCode", digits, false),
														}));
													}}
													disabled={isSubmitting}
												/>
											</div>
											{formErrors.userCode && (
												<span className="account-form-error">
													{formErrors.userCode}
												</span>
											)}
										</div>
									</>
								)}

								{activeTab === "NORMAL" && (
									<div className="account-form-group">
										<label
											className="account-form-label"
											htmlFor="account-create-access-level"
										>
											<span>
												Cấp truy cập ban đầu
												<span className="account-form-label__required">*</span>
											</span>
										</label>
										<Select
											id="account-create-access-level"
											value={createForm.accessLevel}
											onChange={(e) => {
												setCreateForm({ ...createForm, accessLevel: e.target.value });
												if (formErrors.accessLevel) {
													setFormErrors((prev) => ({ ...prev, accessLevel: null }));
												}
											}}
											disabled={isSubmitting}
											placeholder={
												levelConfigError
													? "Theo cấu hình mặc định"
													: levelConfig
														? "Chọn cấp"
														: "Đang tải cấp mặc định..."
											}
											options={NORMAL_USER_INITIAL_LEVELS.map((lv) => ({
												value: String(lv),
												label: `Cấp ${lv}`,
											}))}
											error={formErrors.accessLevel || undefined}
										/>
										{levelConfig?.normalPick?.invalid && (
											<span className="account-form-note" role="status">
												Cấu hình cấp mặc định
												{levelConfig.normalPick.configured !== null
													? ` hiện là ${levelConfig.normalPick.configured}`
													: ""}{" "}
												không hợp lệ (chỉ được {NORMAL_USER_INITIAL_LEVELS.join(" hoặc ")}); đã chọn sẵn
												cấp {levelConfig.normalPick.level}. Hãy sửa lại ở Cấu hình hệ thống.
											</span>
										)}
										<ul className="account-level-desc">
											{NORMAL_USER_INITIAL_LEVELS.map((lv) => (
												<li key={lv}>
													<strong>Cấp {lv}:</strong>{" "}
													{describeInitialLevel(lv, levelConfig?.guestHostMinLevel ?? null)}
												</li>
											))}
										</ul>
										<span className="account-form-note">
											Sau khi tạo, chỉ Quản lý cơ sở vật chất đổi được cấp (trang Cấp truy cập).
										</span>
									</div>
								)}

								{/* Face Image Upload Section */}
								<div className="account-form-group">
									<label className="account-form-label">
										<span>
											Ảnh chân dung chính diện (Đăng ký khuôn mặt)
											<span className="account-form-label__required">*</span>
										</span>
									</label>

									{frontPreview ? (
										<div
											style={{
												position: "relative",
												textAlign: "center",
												margin: "8px 0",
											}}
										>
											<img
												src={frontPreview}
												alt="Khuôn mặt chính diện"
												style={{
													width: "120px",
													height: "140px",
													objectFit: "cover",
													borderRadius: "4px",
													border: "2px solid var(--theme-primary)",
												}}
											/>
											<div style={{ marginTop: "6px" }}>
												<label
													htmlFor="input-staff-face"
													style={{
														cursor: "pointer",
														color: "var(--theme-primary)",
														fontSize: "0.8125rem",
														fontWeight: 500,
													}}
												>
													Chọn ảnh khác
												</label>
											</div>
										</div>
									) : (
										<label
											htmlFor="input-staff-face"
											style={{
												display: "flex",
												flexDirection: "column",
												alignItems: "center",
												justifyContent: "center",
												padding: "20px",
												border: "2px dashed var(--theme-border-hover)",
												borderRadius: "4px",
												cursor: "pointer",
												backgroundColor: "var(--theme-bg-page)",
												marginTop: "4px",
											}}
										>
											<Camera
												size={32}
												style={{ color: "var(--theme-text-muted)" }}
											/>
											<span
												style={{
													fontSize: "0.875rem",
													marginTop: "8px",
													color: "var(--theme-text-secondary)",
												}}
											>
												Tải lên ảnh chân dung chính diện
											</span>
											<span
												style={{
													fontSize: "0.75rem",
													color: "var(--theme-text-disabled)",
													marginTop: "2px",
												}}
											>
												Hỗ trợ định dạng JPG, PNG
												{faceImageMaxKb ? `, ${faceImageLimitText(faceImageMaxKb)}` : "..."}
											</span>
										</label>
									)}
									<input
										id="input-staff-face"
										type="file"
										accept="image/*"
										onChange={handleImageChange}
										style={{ display: "none" }}
										disabled={isSubmitting}
									/>
									{formErrors.faceImage && (
										<span className="account-form-error">
											{formErrors.faceImage}
										</span>
									)}
								</div>
							</div>

							<div className="account-modal__footer">
								<button
									type="button"
									className="account-modal-btn account-modal-btn--secondary"
									onMouseDown={(e) => e.preventDefault()}
									onClick={closeModal}
									disabled={isSubmitting}
								>
									Huỷ
								</button>
								<button
									type="submit"
									className="account-modal-btn account-modal-btn--primary"
									disabled={isSubmitting}
								>
									{isSubmitting && (
										<RotateCw
											size={14}
											className="spin"
										/>
									)}
									<span>
										{isSubmitting
											? "Đang khởi tạo tài khoản..."
											: "Khởi tạo tài khoản"}
									</span>
								</button>
							</div>
						</form>
					</div>
				</div>
			)}

			{/* Disable / Activate / Delete Modals */}
			{modalType === "disable" && selectedUser && (
				<div className="account-modal-backdrop">
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={accountModalRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-disable"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--warning">
									<UserX size={18} />
								</div>
								<h2 id="account-modal-title-disable" className="account-modal__title">Vô hiệu hóa tài khoản</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								<X size={18} />
							</button>
						</div>
						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn vô hiệu hóa tài khoản này? Người dùng sẽ
								không thể đăng nhập cho đến khi được kích hoạt lại. Các đơn truy cập
								đang chờ hoặc đã duyệt của người này sẽ bị huỷ và mọi quyền chỉ định
								vào khu vực sẽ bị thu hồi; kích hoạt lại <strong>không</strong> khôi
								phục các quyền này.
							</p>
							<div className="account-confirm-user-info">
								<span className="account-confirm-user-name">
									{selectedUser.fullName}
								</span>
								<span className="account-confirm-user-code">
									Mã: {selectedUser.userCode} • Email: {selectedUser.email}
								</span>
							</div>
						</div>
						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--warning"
								onClick={handleConfirmToggle}
								disabled={isSubmitting}
							>
								{isSubmitting && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>{isSubmitting ? "Đang xử lý..." : "Vô hiệu hóa"}</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{modalType === "activate" && selectedUser && (
				<div className="account-modal-backdrop">
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={accountModalRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-activate"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--success">
									<UserCheck size={18} />
								</div>
								<h2 id="account-modal-title-activate" className="account-modal__title">Kích hoạt tài khoản</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								<X size={18} />
							</button>
						</div>
						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn kích hoạt lại tài khoản này? Người dùng sẽ
								có thể đăng nhập vào hệ thống bình thường.
							</p>
							<div className="account-confirm-user-info">
								<span className="account-confirm-user-name">
									{selectedUser.fullName}
								</span>
								<span className="account-confirm-user-code">
									Mã: {selectedUser.userCode} • Email: {selectedUser.email}
								</span>
							</div>
						</div>
						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--primary"
								onClick={handleConfirmToggle}
								disabled={isSubmitting}
							>
								{isSubmitting && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>{isSubmitting ? "Đang xử lý..." : "Kích hoạt"}</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{modalType === "delete" && selectedUser && (
				<div className="account-modal-backdrop">
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={accountModalRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-delete"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--danger">
									<Trash2 size={18} />
								</div>
								<h2 id="account-modal-title-delete" className="account-modal__title">Xóa tài khoản</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								<X size={18} />
							</button>
						</div>
						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn xóa tài khoản này? Tài khoản sẽ bị loại bỏ
								khỏi danh sách quản lý. Các đơn truy cập đang chờ hoặc đã duyệt của
								người này sẽ bị huỷ và mọi quyền chỉ định vào khu vực sẽ bị thu hồi;
								khôi phục tài khoản <strong>không</strong> khôi phục các quyền này.
							</p>
							<div className="account-confirm-user-info">
								<span className="account-confirm-user-name">
									{selectedUser.fullName}
								</span>
								<span className="account-confirm-user-code">
									Mã: {selectedUser.userCode} • Email: {selectedUser.email}
								</span>
							</div>
						</div>
						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--danger"
								onClick={handleConfirmDelete}
								disabled={isSubmitting}
							>
								{isSubmitting && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>{isSubmitting ? "Đang xóa..." : "Xóa tài khoản"}</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{/* Confirmation Modal Before Bulk Import Upload */}
			{showBulkConfirmModal && bulkZipFile && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1100 }}
				>
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={bulkConfirmRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-bulk-confirm"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--warning">
									<AlertCircle size={18} />
								</div>
								<h2 id="account-modal-title-bulk-confirm" className="account-modal__title">Xác nhận nạp danh sách</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setShowBulkConfirmModal(false)}
								disabled={isSubmitting}
							>
								<X size={18} />
							</button>
						</div>
						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn tiến hành nạp danh sách tài khoản từ file
								này?
							</p>
							<div
								className="account-confirm-user-info"
								style={{ textAlign: "left" }}
							>
								<div
									style={{
										fontWeight: 600,
										marginBottom: "6px",
										color: "var(--theme-text-primary)",
									}}
								>
									File được chọn:{" "}
									<span style={{ color: "var(--theme-primary)" }}>
										{bulkZipFile.name}
									</span>
								</div>
								<ul
									style={{
										margin: 0,
										paddingLeft: "18px",
										fontSize: "0.8125rem",
										color: "var(--theme-text-muted)",
										lineHeight: "1.5",
									}}
								>
									<li>
										Tài khoản sẽ được tạo <strong>NGAY</strong> khi xử lý xong
										(không có bước xem trước).
									</li>
									<li>Thao tác không hoàn tác được từ giao diện.</li>
								</ul>
							</div>
						</div>
						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={() => setShowBulkConfirmModal(false)}
								disabled={isSubmitting}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--primary"
								onClick={handleExecuteBulkImport}
								disabled={isSubmitting}
							>
								{isSubmitting && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>{isSubmitting ? "Đang nạp..." : "Xác nhận nạp"}</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{/* Bulk Import Guide Modal */}
			{showBulkGuideModal && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1100 }}
				>
					<div
						className="account-modal account-modal--guide"
						role="dialog"
						aria-modal="true"
						ref={bulkGuideRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-bulk-guide"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--primary">
									<HelpCircle size={18} />
								</div>
								<h2 id="account-modal-title-bulk-guide" className="account-modal__title">
									{activeTab === "NORMAL"
										? "Hướng dẫn nạp danh sách người dùng"
										: "Hướng dẫn nạp danh sách cán bộ"}
								</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setShowBulkGuideModal(false)}
							>
								<X size={18} />
							</button>
						</div>

						<div className="account-modal__body">
							<ol className="account-guide-steps">
								<li className="account-guide-step">
									<span className="account-guide-step__num">1</span>
									<div className="account-guide-step__content">
										<div className="account-guide-step__title">
											Điền danh sách vào file Excel mẫu
										</div>
										<p className="account-guide-step__desc">
											Tải file mẫu <code>metadata.xlsx</code>, mỗi người nhập 1&nbsp;dòng ({bulkMaxRowsText}). Hỗ trợ gõ tiếng Việt trực tiếp trên&nbsp;Excel.
										</p>
										{activeTab === "NORMAL" ? (
											<ul className="account-guide-list">
												<li>
													<strong>user_code:</strong> Mã người dùng (vd: <code>SV001</code>,&nbsp;<code>GV001</code>)
												</li>
												<li>
													<strong>full_name:</strong> Họ và tên
												</li>
												<li>
													<strong>email:</strong> Email liên hệ
												</li>
											</ul>
										) : (
											<ul className="account-guide-list">
												<li>
													<strong>role:</strong> Chọn <code>FACILITY_MANAGER</code> (Quản lý CSVC) hoặc <code>GUARD</code> (Bảo&nbsp;vệ)
												</li>
												<li>
													<strong>user_code:</strong> Viết liền <code>FM</code> + 3 chữ số (vd: <code>FM001</code>) hoặc <code>SO</code> + 3 chữ số (vd:&nbsp;<code>SO001</code>)
												</li>
												<li>
													<strong>full_name &amp; email:</strong> Họ và tên, email liên&nbsp;hệ
												</li>
											</ul>
										)}
									</div>
								</li>

								<li className="account-guide-step">
									<span className="account-guide-step__num">2</span>
									<div className="account-guide-step__content">
										<div className="account-guide-step__title">
											Chuẩn bị thư mục ảnh chân dung
										</div>
										<p className="account-guide-step__desc">
											Tạo thư mục <code>images</code> cạnh file Excel. Mỗi người 1 ảnh chính diện ({faceImageLimitText(faceImageMaxKb)}), đặt tên file trùng với mã <code>user_code</code> (vd:{" "}
											{activeTab === "NORMAL" ? (
												<>
													<code>SV001.jpg</code>,&nbsp;<code>GV001.png</code>
												</>
											) : (
												<>
													<code>SO001.jpg</code>,&nbsp;<code>FM001.png</code>
												</>
											)}
											).
										</p>
									</div>
								</li>

								<li className="account-guide-step">
									<span className="account-guide-step__num">3</span>
									<div className="account-guide-step__content">
										<div className="account-guide-step__title">
											Nén thành file .zip và tải lên
										</div>
										<p className="account-guide-step__desc">
											Chọn cả file <code>metadata.xlsx</code> và thư mục <code>images</code> rồi nén thành 1&nbsp;file&nbsp;<code>.zip</code>:
										</p>
										<pre className="account-guide-tree">
											{activeTab === "NORMAL"
												? `danh-sach.zip\n├── metadata.xlsx\n└── images/\n    ├── SV001.jpg\n    └── GV001.jpg`
												: `danh-sach.zip\n├── metadata.xlsx\n└── images/\n    ├── SO001.jpg\n    └── FM001.jpg`}
										</pre>
									</div>
								</li>
							</ol>
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--primary"
								onClick={() => setShowBulkGuideModal(false)}
							>
								Đã hiểu
							</button>
						</div>
					</div>
				</div>
			)}

			{/* ====================================================================
          BULK IMPORT NORMAL USERS MODAL (MF1.2 Import .zip)
          ==================================================================== */}
			{modalType === "bulkImport" && (
				// Popup có form nhập liệu → không đóng khi bấm ra ngoài, chỉ đóng bằng X / Huỷ / Esc.
				<div className="account-modal-backdrop">
					<div
						className="account-modal"
						role="dialog"
						aria-modal="true"
						ref={accountModalRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-bulk-import"
						style={{ maxWidth: bulkImportResult ? "760px" : "520px" }}
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--primary">
									<Upload size={18} />
								</div>
								<h2 id="account-modal-title-bulk-import" className="account-modal__title">
									{bulkImportResult
										? "Kết quả nạp danh sách"
										: activeTab === "NORMAL"
											? "Nạp hàng loạt tài khoản người dùng (.zip)"
											: "Nạp hàng loạt tài khoản cán bộ (.zip)"}
								</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={closeModal}
								disabled={isSubmitting}
							>
								<X size={18} />
							</button>
						</div>

						{!bulkImportResult ? (
							<form onSubmit={handleSubmitBulkImport}>
								<div className="account-modal__body">
									{formErrors.general && (
										<div
											style={{
												padding: "10px 14px",
												borderRadius: "3px",
												backgroundColor: "var(--theme-danger-bg)",
												color: "var(--theme-danger)",
												fontSize: "0.8125rem",
												border: "1px solid var(--theme-danger-border)",
											}}
										>
											{formErrors.general}
										</div>
									)}

									<div className="account-bulk-template-box">
										<div className="account-bulk-template-info">
											<FileText
												size={20}
												className="account-bulk-template-icon"
											/>
											<div>
												<div className="account-bulk-template-title">
													Chuẩn bị file mẫu &amp; ảnh chân dung
												</div>
												<div className="account-bulk-template-desc">
													{activeTab === "NORMAL"
														? "Điền danh sách vào file Excel mẫu, đặt ảnh vào thư mục images/ rồi nén thành\u00A0.zip."
														: "Điền file Excel mẫu (mã FM001 / SO001), đặt ảnh vào thư mục images/ rồi nén\u00A0.zip."}
												</div>
											</div>
										</div>
										<div className="account-bulk-template-actions">
											<button
												type="button"
												className="account-bulk-guide-btn"
												onClick={() => setShowBulkGuideModal(true)}
											>
												<HelpCircle size={14} />
												<span>Hướng dẫn</span>
											</button>
											<button
												type="button"
												className="account-bulk-download-btn"
												onClick={handleDownloadTemplate}
											>
												<Download size={14} />
												<span>Tải file mẫu</span>
											</button>
										</div>
									</div>

									<div className="account-form-group">
										<label className="account-form-label">
											<span>
												Chọn file ZIP dữ liệu
												<span className="account-form-label__required">*</span>
											</span>
										</label>
										<label
											htmlFor="input-bulk-zip"
											style={{
												display: "flex",
												flexDirection: "column",
												alignItems: "center",
												justifyContent: "center",
												padding: "24px",
												border: bulkZipFile
													? "2px solid var(--theme-primary)"
													: "2px dashed var(--theme-border-hover)",
												borderRadius: "4px",
												cursor: "pointer",
												backgroundColor: bulkZipFile
													? "var(--theme-primary-light)"
													: "var(--theme-bg-page)",
												marginTop: "4px",
											}}
										>
											<Upload
												size={32}
												style={{ color: bulkZipFile ? "var(--theme-primary)" : "var(--theme-text-muted)" }}
											/>
											<span
												style={{
													fontSize: "0.875rem",
													marginTop: "8px",
													fontWeight: 500,
													color: bulkZipFile ? "var(--theme-info-text)" : "var(--theme-text-secondary)",
												}}
											>
												{bulkZipFile
													? bulkZipFile.name
													: "Tải lên file ZIP dữ liệu"}
											</span>
											<span
												style={{
													fontSize: "0.75rem",
													color: "var(--theme-text-disabled)",
													marginTop: "2px",
												}}
											>
												{bulkZipFile
													? `${(bulkZipFile.size / (1024 * 1024)).toFixed(2)} MB`
													: "Định dạng .zip, dung lượng tối đa 500MB"}
											</span>
										</label>
										<input
											id="input-bulk-zip"
											type="file"
											accept=".zip"
											onChange={handleZipFileChange}
											style={{ display: "none" }}
											disabled={isSubmitting}
										/>
										{formErrors.bulkZip && (
											<span className="account-form-error">
												{formErrors.bulkZip}
											</span>
										)}
									</div>
								</div>

								<div className="account-modal__footer">
									<button
										type="button"
										className="account-modal-btn account-modal-btn--secondary"
										onClick={closeModal}
										disabled={isSubmitting}
									>
										Huỷ
									</button>
									<button
										type="submit"
										className="account-modal-btn account-modal-btn--primary"
										disabled={isSubmitting || !bulkZipFile}
									>
										{isSubmitting && (
											<RotateCw
												size={14}
												className="spin"
											/>
										)}
										<span>
											{isSubmitting
												? "Đang xử lý nạp dữ liệu..."
												: "Tải lên & Nạp dữ liệu"}
										</span>
									</button>
								</div>
							</form>
						) : (
							<div>
								<div className="account-modal__body">
									{/* Summary Banner */}
									<div className="account-bulk-summary-bar">
										<div className="account-bulk-summary-item">
											<span className="account-bulk-summary-label">
												Tổng số bản ghi:
											</span>
											<span className="account-bulk-summary-value">
												{bulkImportResult.totalRows}
											</span>
										</div>
										<div className="account-bulk-summary-item account-bulk-summary-item--success">
											<span className="account-bulk-summary-label">
												Thành công:
											</span>
											<span className="account-bulk-summary-value">
												{bulkImportResult.successCount}
											</span>
										</div>
										<div className="account-bulk-summary-item account-bulk-summary-item--failed">
											<span className="account-bulk-summary-label">
												Thất bại:
											</span>
											<span className="account-bulk-summary-value">
												{bulkImportResult.failureCount}
											</span>
										</div>
									</div>

									{bulkImportResult.importBatchId && (
										<div
											style={{
												fontFamily: "monospace",
												fontSize: "0.8125rem",
												color: "var(--theme-text-muted)",
												marginBottom: "12px",
											}}
										>
											Mã lô import: {bulkImportResult.importBatchId}
										</div>
									)}

									{/* Filter Pills */}
									<div className="account-bulk-filter-pills">
										<button
											type="button"
											className={`account-bulk-pill ${bulkFilter === "ALL" ? "account-bulk-pill--active" : ""}`}
											onClick={() => setBulkFilter("ALL")}
										>
											Tất cả ({bulkImportResult.results?.length || 0})
										</button>
										<button
											type="button"
											className={`account-bulk-pill ${bulkFilter === "SUCCESS" ? "account-bulk-pill--active" : ""}`}
											onClick={() => setBulkFilter("SUCCESS")}
										>
											Thành công ({bulkImportResult.successCount})
										</button>
										<button
											type="button"
											className={`account-bulk-pill ${bulkFilter === "FAILED" ? "account-bulk-pill--active" : ""}`}
											onClick={() => setBulkFilter("FAILED")}
										>
											Thất bại ({bulkImportResult.failureCount})
										</button>
									</div>

									{/* Results Table */}
									<div className="account-bulk-table-wrapper">
										<table className="account-table account-bulk-result-table">
											<thead>
												<tr>
													<th style={{ width: "60px" }}>Dòng</th>
													<th>{activeTab === "NORMAL" ? "Mã ND" : "Mã NV"}</th>
													<th>Họ và tên</th>
													<th>Email</th>
													{activeTab === "SYSTEM" && (
														<th style={{ width: "130px" }}>Quyền</th>
													)}
													<th style={{ width: "110px" }}>Trạng thái</th>
													<th style={{ width: "120px" }}>Mã lỗi</th>
													<th>Chi tiết lỗi</th>
												</tr>
											</thead>
											<tbody>
												{(bulkImportResult.results || [])
													.filter((r) => {
														if (bulkFilter === "SUCCESS")
															return r.status === "SUCCESS";
														if (bulkFilter === "FAILED")
															return r.status === "FAILED";
														return true;
													})
													.map((r, idx) => (
														<tr key={idx}>
															<td>{r.rowIndex}</td>
															<td>{r.userCode || "-"}</td>
															<td>{r.fullName || "-"}</td>
															<td>{r.email || "-"}</td>
															{activeTab === "SYSTEM" && (
																<td>
																	<span
																		style={{
																			fontWeight: 500,
																			fontSize: "0.8125rem",
																		}}
																	>
																		{r.role
																			? ROLE_LABELS[r.role] || r.role
																			: "-"}
																	</span>
																</td>
															)}
															<td>
																<span
																	className={`account-badge ${
																		r.status === "SUCCESS"
																			? "account-badge--active"
																			: "account-badge--inactive"
																	}`}
																>
																	{r.status === "SUCCESS"
																		? "Thành công"
																		: "Thất bại"}
																</span>
															</td>
															<td className="account-bulk-code-cell">
																{r.status === "SUCCESS"
																	? ""
																	: r.errorCode || "-"}
															</td>
															<td
																className="account-bulk-error-cell"
																title={r.errorMessage}
															>
																{r.errorMessage || "-"}
															</td>
														</tr>
													))}
											</tbody>
										</table>
									</div>
								</div>

								<div className="account-modal__footer">
									<button
										type="button"
										className="account-modal-btn account-modal-btn--primary"
										onClick={closeModal}
									>
										Hoàn tất
									</button>
								</div>
							</div>
						)}
					</div>
				</div>
			)}

			{/* ====================================================================
          BATCH MANAGEMENT MODAL (Lịch sử & Quản lý lô nạp)
          ==================================================================== */}
			{showBatchListModal && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1050 }}
				>
					<div
						className="account-modal account-modal--batches"
						role="dialog"
						aria-modal="true"
						ref={batchListRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-batch-list"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--primary">
									<Layers size={18} />
								</div>
								<h2 id="account-modal-title-batch-list" className="account-modal__title">
									Lịch sử & Quản lý lô nạp
								</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setShowBatchListModal(false)}
							>
								<X size={18} />
							</button>
						</div>

						<div
							className="account-modal__body"
							style={{
								padding: "16px 24px",
								maxHeight: "65vh",
								overflowY: "auto",
							}}
						>
							{isBatchesLoading ? (
								<LoadingState
									size="sm"
									text="Đang tải danh sách lô import..."
								/>
							) : batchesError ? (
								<ErrorState
									size="sm"
									message={batchesError}
									onRetry={() => fetchBatches(batchPage)}
								/>
							) : batches.length === 0 ? (
								<EmptyState
									size="sm"
									icon={Layers}
									title="Chưa có lô nạp nào trong hệ thống"
									description="Các tài khoản được nạp qua file ZIP sẽ tự động nhóm theo từng lô tại đây."
								/>
							) : (
								<>
									<div className="account-bulk-table-wrap">
										<table className="account-bulk-table">
											<thead>
												<tr>
													<th style={{ width: "220px" }}>Mã lô (Batch ID)</th>
													<th style={{ width: "150px" }}>Thời gian nạp</th>
													<th style={{ width: "170px" }}>
														Trạng thái tài khoản
													</th>
													<th style={{ width: "180px", textAlign: "right" }}>
														Thao tác
													</th>
												</tr>
											</thead>
											<tbody>
												{batches.map((batch) => {
													const isAllDeleted =
														batch.activeCount === 0 && batch.deletedCount > 0;
													return (
														<tr key={batch.importBatchId}>
															<td>
																<code
																	className="account-batch-code"
																	title={batch.importBatchId}
																>
																	{batch.importBatchId}
																</code>
															</td>
															<td
																style={{
																	fontSize: "0.8125rem",
																	color: "var(--theme-text-secondary)",
																}}
															>
																{formatDateTime(batch.createdAt)}
															</td>
															<td>
																{isAllDeleted ? (
																	<span
																		className="account-badge account-badge--inactive"
																		style={{
																			background: "var(--theme-danger-bg)",
																			color: "var(--theme-danger-text)",
																		}}
																	>
																		Đã gỡ ({batch.deletedCount})
																	</span>
																) : (
																	<div
																		style={{
																			display: "flex",
																			gap: "4px",
																			flexWrap: "wrap",
																		}}
																	>
																		<span className="account-badge account-badge--active">
																			{batch.activeCount} hoạt động
																		</span>
																		{batch.deletedCount > 0 && (
																			<span className="account-badge account-badge--inactive">
																				{batch.deletedCount} đã gỡ
																			</span>
																		)}
																	</div>
																)}
															</td>
															<td>
																<div
																	style={{
																		display: "flex",
																		gap: "6px",
																		justifyContent: "flex-end",
																	}}
																>
																	<button
																		type="button"
																		className="account-modal-btn account-modal-btn--secondary"
																		style={{
																			padding: "5px 10px",
																			fontSize: "0.75rem",
																			height: "auto",
																		}}
																		onClick={() =>
																			handleViewBatchDetails(
																				batch.importBatchId,
																			)
																		}
																		title="Xem chi tiết các tài khoản trong lô"
																	>
																		<Eye
																			size={13}
																			style={{ marginRight: "4px" }}
																		/>
																		Chi tiết
																	</button>

																	{batch.activeCount > 0 && (
																		<button
																			type="button"
																			className="account-modal-btn account-modal-btn--danger"
																			style={{
																				padding: "5px 10px",
																				fontSize: "0.75rem",
																				height: "auto",
																			}}
																			onClick={() =>
																				handleConfirmDeleteBatch(batch)
																			}
																			title="Gỡ tất cả tài khoản đang hoạt động trong lô này"
																		>
																			<Trash2
																				size={13}
																				style={{ marginRight: "4px" }}
																			/>
																			Gỡ lô
																		</button>
																	)}

																	{batch.deletedCount > 0 && (
																		<button
																			type="button"
																			className="account-modal-btn account-modal-btn--primary"
																			style={{
																				padding: "5px 10px",
																				fontSize: "0.75rem",
																				height: "auto",
																			}}
																			onClick={() =>
																				handleConfirmRestoreBatch(batch)
																			}
																			title="Khôi phục các tài khoản đã bị gỡ trong lô này"
																		>
																			<RotateCcw
																				size={13}
																				style={{ marginRight: "4px" }}
																			/>
																			Khôi phục
																		</button>
																	)}
																</div>
															</td>
														</tr>
													);
												})}
											</tbody>
										</table>
									</div>

									{batchTotalPages > 1 && (
										<div
											className="account-pagination"
											style={{
												marginTop: "16px",
												borderTop: "none",
												padding: 0,
											}}
										>
											<span
												className="account-pagination__info"
												style={{ fontSize: "0.8125rem" }}
											>
												Trang {batchPage + 1} / {batchTotalPages} (
												{batchTotalElements} lô)
											</span>
											<div className="account-pagination__controls">
												<button
													type="button"
													className="account-pagination__btn"
													onClick={() => fetchBatches(batchPage - 1)}
													disabled={batchPage === 0 || isBatchesLoading}
												>
													<ChevronLeft size={16} />
												</button>
												<button
													type="button"
													className="account-pagination__btn"
													onClick={() => fetchBatches(batchPage + 1)}
													disabled={
														batchPage >= batchTotalPages - 1 || isBatchesLoading
													}
												>
													<ChevronRight size={16} />
												</button>
											</div>
										</div>
									)}
								</>
							)}
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={() => setShowBatchListModal(false)}
							>
								Đóng
							</button>
						</div>
					</div>
				</div>
			)}

			{/* ====================================================================
          BATCH DETAILS MODAL (Xem chi tiết tài khoản thuộc lô)
          ==================================================================== */}
			{showBatchDetailsModal && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1100 }}
				>
					<div
						className="account-modal account-modal--batch-details"
						role="dialog"
						aria-modal="true"
						ref={batchDetailsRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-batch-details"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--primary">
									<Eye size={18} />
								</div>
								<div>
									<h2 id="account-modal-title-batch-details" className="account-modal__title">
										Chi tiết lô tài khoản
									</h2>
									<div
										style={{
											fontSize: "0.75rem",
											color: "var(--theme-text-muted)",
											fontFamily: "monospace",
										}}
									>
										{selectedBatchId}
									</div>
								</div>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setShowBatchDetailsModal(false)}
							>
								<X size={18} />
							</button>
						</div>

						<div
							className="account-modal__body"
							style={{
								padding: "16px 24px",
								maxHeight: "60vh",
								overflowY: "auto",
							}}
						>
							{isBatchDetailsLoading ? (
								<LoadingState
									size="sm"
									text="Đang tải chi tiết tài khoản..."
								/>
							) : batchDetailsError ? (
								<ErrorState
									size="sm"
									message={batchDetailsError}
									onRetry={() => handleViewBatchDetails(selectedBatchId)}
								/>
							) : batchDetails.length === 0 ? (
								<EmptyState
									size="sm"
									title="Không có tài khoản nào trong lô này"
								/>
							) : (
								<div className="account-bulk-table-wrap">
									<table className="account-bulk-table">
										<thead>
											<tr>
												<th style={{ width: "110px" }}>Mã người dùng</th>
												<th>Họ và tên</th>
												<th>Email</th>
												<th style={{ width: "130px" }}>Vai trò</th>
												<th style={{ width: "120px" }}>Trạng thái</th>
											</tr>
										</thead>
										<tbody>
											{batchDetails.map((u) => (
												<tr key={u.id}>
													<td style={{ fontWeight: 600 }}>{u.userCode}</td>
													<td>{u.fullName}</td>
													<td style={{ fontSize: "0.8125rem" }}>{u.email}</td>
													<td style={{ fontSize: "0.8125rem" }}>
														{ROLE_LABELS[u.role] || u.role}
													</td>
													<td>
														{u.deletedAt ? (
															<span
																className="account-badge account-badge--inactive"
																style={{
																	background: "var(--theme-danger-bg)",
																	color: "var(--theme-danger-text)",
																}}
															>
																Đã gỡ
															</span>
														) : u.isActive ? (
															<span className="account-badge account-badge--active">
																Hoạt động
															</span>
														) : (
															<span className="account-badge account-badge--inactive">
																Vô hiệu hóa
															</span>
														)}
													</td>
												</tr>
											))}
										</tbody>
									</table>
								</div>
							)}
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={() => setShowBatchDetailsModal(false)}
							>
								Đóng
							</button>
						</div>
					</div>
				</div>
			)}

			{/* ====================================================================
          BATCH DELETE CONFIRMATION MODAL
          ==================================================================== */}
			{batchToDelete && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1200 }}
				>
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={batchDeleteRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-batch-delete"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--danger">
									<Trash2 size={18} />
								</div>
								<h2 id="account-modal-title-batch-delete" className="account-modal__title">
									Xác nhận gỡ lô tài khoản
								</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setBatchToDelete(null)}
								disabled={isDeletingBatch}
							>
								<X size={18} />
							</button>
						</div>

						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn gỡ lô tài khoản này?
							</p>
							<div
								className="account-confirm-user-info"
								style={{ textAlign: "left" }}
							>
								<div style={{ marginBottom: "6px" }}>
									<strong>Mã lô:</strong>{" "}
									<code className="account-batch-code">
										{batchToDelete.importBatchId}
									</code>
								</div>
								<div style={{ marginBottom: "8px" }}>
									<strong>Số tài khoản sẽ bị gỡ:</strong>{" "}
									<span
										style={{
											color: "var(--theme-danger-text)",
											fontWeight: 600,
										}}
									>
										{batchToDelete.activeCount} tài khoản
									</span>
								</div>
								<div
									style={{
										padding: "8px 12px",
										background: "var(--theme-primary-light)",
										borderRadius: "3px",
										fontSize: "0.8125rem",
										color: "var(--theme-info-text)",
										lineHeight: "1.4",
									}}
								>
									ℹ️ Thao tác này chỉ xóa mềm (soft-delete). Bạn{" "}
									<strong>hoàn toàn có thể khôi phục lại</strong> các tài khoản
									này sau đó từ danh sách lô.
								</div>
							</div>
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={() => setBatchToDelete(null)}
								disabled={isDeletingBatch}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--danger"
								onClick={handleExecuteDeleteBatch}
								disabled={isDeletingBatch}
							>
								{isDeletingBatch && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>{isDeletingBatch ? "Đang gỡ..." : "Xác nhận gỡ lô"}</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{/* ====================================================================
          BATCH RESTORE CONFIRMATION MODAL
          ==================================================================== */}
			{batchToRestore && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1200 }}
				>
					<div
						className="account-modal account-modal--confirm"
						role="dialog"
						aria-modal="true"
						ref={batchRestoreRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-batch-restore"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--warning">
									<RotateCcw size={18} />
								</div>
								<h2 id="account-modal-title-batch-restore" className="account-modal__title">Khôi phục lô tài khoản</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setBatchToRestore(null)}
								disabled={isRestoringBatch}
							>
								<X size={18} />
							</button>
						</div>

						<div className="account-modal__body">
							<p className="account-confirm-text">
								Bạn có chắc chắn muốn khôi phục các tài khoản đã bị gỡ trong lô
								này?
							</p>
							<div
								className="account-confirm-user-info"
								style={{ textAlign: "left" }}
							>
								<div style={{ marginBottom: "6px" }}>
									<strong>Mã lô:</strong>{" "}
									<code className="account-batch-code">
										{batchToRestore.importBatchId}
									</code>
								</div>
								<div style={{ marginBottom: "8px" }}>
									<strong>Số tài khoản cần khôi phục:</strong>{" "}
									<span
										style={{ color: "var(--theme-primary)", fontWeight: 600 }}
									>
										{batchToRestore.deletedCount} tài khoản
									</span>
								</div>
								<div
									style={{
										padding: "8px 12px",
										background: "var(--theme-warning-bg)",
										borderRadius: "3px",
										fontSize: "0.8125rem",
										color: "var(--theme-warning-text)",
										lineHeight: "1.4",
									}}
								>
									⚠️ Nếu có tài khoản trùng mã người dùng hoặc email với tài
									khoản đang hoạt động khác, hệ thống sẽ tự động bỏ qua và thông
									báo chi tiết.
								</div>
							</div>
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--secondary"
								onClick={() => setBatchToRestore(null)}
								disabled={isRestoringBatch}
							>
								Huỷ
							</button>
							<button
								type="button"
								className="account-modal-btn account-modal-btn--primary"
								onClick={handleExecuteRestoreBatch}
								disabled={isRestoringBatch}
							>
								{isRestoringBatch && (
									<RotateCw
										size={14}
										className="spin"
									/>
								)}
								<span>
									{isRestoringBatch ? "Đang khôi phục..." : "Khôi phục lô"}
								</span>
							</button>
						</div>
					</div>
				</div>
			)}

			{/* ====================================================================
          BATCH RESTORE RESULT MODAL (Hiển thị chi tiết các hàng bị bỏ qua)
          ==================================================================== */}
			{restoreResult && restoreResult.skippedCount > 0 && (
				<div
					className="account-modal-backdrop"
					style={{ zIndex: 1250 }}
				>
					<div
						className="account-modal account-modal--restore-result"
						role="dialog"
						aria-modal="true"
						ref={restoreResultRef}
						tabIndex={-1}
						aria-labelledby="account-modal-title-restore-result"
					>
						<div className="account-modal__header">
							<div className="account-modal__title-wrap">
								<div className="account-modal__icon-badge account-modal__icon-badge--warning">
									<AlertCircle size={18} />
								</div>
								<h2 id="account-modal-title-restore-result" className="account-modal__title">Kết quả khôi phục lô</h2>
							</div>
							<button
								type="button"
								className="account-modal__close-btn"
								aria-label="Đóng"
								title="Đóng"
								onClick={() => setRestoreResult(null)}
							>
								<X size={18} />
							</button>
						</div>

						<div
							className="account-modal__body"
							style={{ padding: "16px 24px" }}
						>
							<div style={{ marginBottom: "14px", fontSize: "0.875rem" }}>
								Đã khôi phục thành công{" "}
								<strong style={{ color: "var(--theme-success)" }}>
									{restoreResult.restoredCount}
								</strong>{" "}
								tài khoản. Có{" "}
								<strong style={{ color: "var(--theme-danger)" }}>
									{restoreResult.skippedCount}
								</strong>{" "}
								tài khoản bị bỏ qua do xung đột định danh:
							</div>
							<div
								className="account-bulk-table-wrap"
								style={{ maxHeight: "250px", overflowY: "auto" }}
							>
								<table className="account-bulk-table">
									<thead>
										<tr>
											<th style={{ width: "110px" }}>Mã người dùng</th>
											<th>Email</th>
											<th>Lý do bỏ qua</th>
										</tr>
									</thead>
									<tbody>
										{restoreResult.skippedUsers.map((item, idx) => (
											<tr key={idx}>
												<td style={{ fontWeight: 600 }}>{item.userCode}</td>
												<td style={{ fontSize: "0.8125rem" }}>{item.email}</td>
												<td
													style={{
														fontSize: "0.8125rem",
														color: "var(--theme-danger-text)",
													}}
												>
													{item.reason}
												</td>
											</tr>
										))}
									</tbody>
								</table>
							</div>
						</div>

						<div className="account-modal__footer">
							<button
								type="button"
								className="account-modal-btn account-modal-btn--primary"
								onClick={() => setRestoreResult(null)}
							>
								Đã hiểu
							</button>
						</div>
					</div>
				</div>
			)}
		</div>
	);
}
