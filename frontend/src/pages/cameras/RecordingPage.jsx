import React, {
	useState,
	useEffect,
	useMemo,
	useCallback,
	useRef,
} from "react";
import { useSearchParams } from "react-router-dom";
import {
	Video,
	Search,
	Filter,
	Calendar,
	Play,
	Download,
	AlertTriangle,
	CheckCircle2,
	HardDrive,
	LayoutGrid,
	List,
	X,
	ShieldAlert,
	Film,
	Camera,
	RotateCcw,
	RefreshCw,
	FolderOpen,
	ChevronLeft,
	ChevronRight,
} from "lucide-react";
import PageHeader from "../../components/ui/PageHeader";
import Button from "../../components/ui/Button";
import Pagination from "../../components/ui/Pagination";
import {
	RECORDING_TIME_RANGES,
	EVENT_TYPE_OPTIONS,
	SECURITY_SEVERITY_LEVELS,
	fetchDiskRecordings,
	withRecordingStreamToken,
} from "../../services/recordingService";
import { useAuthorizedImage } from "../../hooks/useAuthorizedImage";
import { toast } from "sonner";
import "../../styles/RecordingPage.css";

const PAGE_SIZE = 12;
const PLAYBACK_SPEEDS = [1, 1.5, 2, 4];

function formatLocalYyyyMmDd(date) {
	const year = date.getFullYear();
	const month = String(date.getMonth() + 1).padStart(2, "0");
	const day = String(date.getDate()).padStart(2, "0");
	return `${year}-${month}-${day}`;
}

function getCameraDisplayTitle(rec) {
	if (rec?.areaName && rec.areaName !== rec.cameraId) {
		return rec.areaName;
	}
	if (rec?.cameraName && rec.cameraName !== rec.cameraId) {
		return rec.cameraName;
	}
	return rec?.building || rec?.cameraId || "Camera";
}

function formatRecordingLocation(rec) {
	const parts = [];
	if (rec?.building) parts.push(rec.building);
	if (rec?.floor) parts.push(rec.floor);
	return parts.length > 0 ? parts.join(" • ") : "Chưa gán vị trí";
}

function useVideoFirstFrameFallback(videoUrl, shouldFallback) {
	const [signedUrl, setSignedUrl] = useState(null);
	const [videoError, setVideoError] = useState(false);

	useEffect(() => {
		setVideoError(false);
		if (!shouldFallback || !videoUrl) {
			setSignedUrl(null);
			return undefined;
		}
		let cancelled = false;
		withRecordingStreamToken(videoUrl)
			.then((tokenUrl) => {
				if (!cancelled && tokenUrl) {
					setSignedUrl(tokenUrl.includes("#") ? tokenUrl : `${tokenUrl}#t=0.1`);
				}
			})
			.catch(() => {
				if (!cancelled) setVideoError(true);
			});
		return () => {
			cancelled = true;
		};
	}, [videoUrl, shouldFallback]);

	return { signedUrl, videoError, setVideoError };
}

function RecordingThumbnail({ recording, isSecurity }) {
	const { url, loading, error } = useAuthorizedImage(recording.thumbnailUrl);
	const [imgError, setImgError] = useState(false);
	const needsFallback = !loading && (Boolean(error) || imgError || !url);
	const { signedUrl, videoError, setVideoError } = useVideoFirstFrameFallback(
		recording.videoUrl,
		needsFallback,
	);

	if (url && !imgError) {
		return (
			<img
				src={url}
				alt={`Ảnh thu nhỏ ${recording.cameraId}`}
				className="recording-card__thumb"
				onError={() => setImgError(true)}
			/>
		);
	}

	if (needsFallback && signedUrl && !videoError) {
		return (
			<video
				src={signedUrl}
				preload="metadata"
				muted
				playsInline
				className="recording-card__thumb"
				style={{ objectFit: "cover", pointerEvents: "none" }}
				onLoadedData={(e) => {
					try {
						if (e.currentTarget.currentTime === 0) {
							e.currentTarget.currentTime = 0.1;
						}
					} catch {
						// Ignore seek errors on unbuffered streams
					}
				}}
				onError={() => setVideoError(true)}
			/>
		);
	}

	return (
		<div
			className="recording-card__thumb"
			style={{
				display: "flex",
				flexDirection: "column",
				alignItems: "center",
				justifyContent: "center",
				background: isSecurity
					? "radial-gradient(circle at center, rgba(220,38,38,0.22) 0%, #090d16 100%)"
					: "radial-gradient(circle at center, rgba(243,112,33,0.16) 0%, #090d16 100%)",
				color: isSecurity ? "#fca5a5" : "#fb923c",
				gap: "6px",
				userSelect: "none",
			}}
		>
			{isSecurity ? <ShieldAlert size={30} /> : <Film size={30} />}
			<span
				style={{
					fontSize: "11px",
					fontWeight: 700,
					letterSpacing: "0.06em",
					opacity: 0.9,
				}}
			>
				{recording.cameraId}
			</span>
		</div>
	);
}

function RecordingTableThumbnail({ recording, onClick, label }) {
	const { url, loading, error } = useAuthorizedImage(recording.thumbnailUrl);
	const [imgError, setImgError] = useState(false);
	const isSecurity = recording.eventType === "SECURITY_EVENT";
	const needsFallback = !loading && (Boolean(error) || imgError || !url);
	const { signedUrl, videoError, setVideoError } = useVideoFirstFrameFallback(
		recording.videoUrl,
		needsFallback,
	);

	return (
		<button
			type="button"
			className="recording-table-thumb-btn"
			onClick={onClick}
			aria-label={label}
			title="Phát video"
		>
			{url && !imgError ? (
				<img
					src={url}
					alt={recording.filename || recording.cameraId}
					className="recording-table-thumb"
					onError={() => setImgError(true)}
				/>
			) : needsFallback && signedUrl && !videoError ? (
				<video
					src={signedUrl}
					preload="metadata"
					muted
					playsInline
					className="recording-table-thumb"
					style={{ objectFit: "cover", pointerEvents: "none" }}
					onError={() => setVideoError(true)}
				/>
			) : (
				<span
					style={{
						display: "flex",
						alignItems: "center",
						justifyContent: "center",
						width: "100%",
						height: "100%",
						background: isSecurity
							? "rgba(220,38,38,0.18)"
							: "rgba(243,112,33,0.16)",
						color: isSecurity ? "#fca5a5" : "#fb923c",
					}}
				>
					<Play
						size={15}
						fill="currentColor"
					/>
				</span>
			)}
		</button>
	);
}

export default function RecordingPage() {
	const [searchParams] = useSearchParams();
	const initialCameraId = searchParams.get("cameraId") || "";
	const rawInitialDate = searchParams.get("date") || "";
	const initialDate = /^\d{4}-\d{2}-\d{2}$/.test(rawInitialDate) ? rawInitialDate : "";

	const [recordings, setRecordings] = useState([]);
	const [knownCameras, setKnownCameras] = useState(() => new Map());
	const [loading, setLoading] = useState(true);
	const [error, setError] = useState(null);

	// Filters state
	const [timeRange, setTimeRange] = useState(initialDate ? "custom" : "all");
	const [customFromDate, setCustomFromDate] = useState(initialDate);
	const [customToDate, setCustomToDate] = useState(initialDate);
	const [customFromTime, setCustomFromTime] = useState("00:00");
	const [customToTime, setCustomToTime] = useState("23:59");

	const [selectedCameraId, setSelectedCameraId] = useState(initialCameraId);
	const [selectedEventType, setSelectedEventType] = useState("");
	const [onlyLiveRecording, setOnlyLiveRecording] = useState(false);
	const [searchKeyword, setSearchKeyword] = useState("");
	const [debouncedSearch, setDebouncedSearch] = useState("");

	// View mode & pagination
	const [viewMode, setViewMode] = useState("grid");
	const [currentPage, setCurrentPage] = useState(0);

	// Selected video for modal player
	const [activeVideo, setActiveVideo] = useState(null);
	const [videoError, setVideoError] = useState(false);
	const [, setMeasuredDurationText] = useState(null);
	const [playbackSpeed, setPlaybackSpeed] = useState(1);
	const videoRef = useRef(null);
	const requestSeqRef = useRef(0);

	// Debounce searchKeyword 300ms để không chớp loading mỗi phím gõ
	useEffect(() => {
		const timer = setTimeout(() => {
			setDebouncedSearch(searchKeyword.trim());
		}, 300);
		return () => clearTimeout(timer);
	}, [searchKeyword]);

	const dateRangeError = useMemo(() => {
		if (timeRange !== "custom" || !customFromDate || !customToDate) return "";
		if (customFromDate > customToDate) {
			return "Ngày bắt đầu không được lớn hơn ngày kết thúc.";
		}
		if (customFromDate === customToDate && customFromTime > customToTime) {
			return "Giờ bắt đầu không được lớn hơn giờ kết thúc trong cùng ngày.";
		}
		return "";
	}, [timeRange, customFromDate, customToDate, customFromTime, customToTime]);

	const backendDateRange = useMemo(() => {
		if (dateRangeError) return { fromDate: "", toDate: "" };
		const now = new Date();
		const todayStr = formatLocalYyyyMmDd(now);
		if (timeRange === "today") {
			return { fromDate: todayStr, toDate: todayStr };
		}
		if (timeRange === "last_24h") {
			const yesterday = new Date(now.getTime() - 24 * 60 * 60 * 1000);
			return { fromDate: formatLocalYyyyMmDd(yesterday), toDate: todayStr };
		}
		if (timeRange === "last_7d") {
			const weekAgo = new Date(now.getTime() - 7 * 24 * 60 * 60 * 1000);
			return { fromDate: formatLocalYyyyMmDd(weekAgo), toDate: todayStr };
		}
		if (timeRange === "custom") {
			return { fromDate: customFromDate || "", toDate: customToDate || "" };
		}
		return { fromDate: "", toDate: "" };
	}, [timeRange, customFromDate, customToDate, dateRangeError]);

	const loadRecordings = useCallback(async () => {
		if (dateRangeError) return;
		const seq = ++requestSeqRef.current;
		try {
			setLoading(true);
			setError(null);
			const data = await fetchDiskRecordings({
				cameraId: selectedCameraId,
				search: debouncedSearch,
				fromDate: backendDateRange.fromDate,
				toDate: backendDateRange.toDate,
			});
			if (seq !== requestSeqRef.current) return;
			setRecordings(data);
			if (data.length > 0) {
				setKnownCameras((prev) => {
					const next = new Map(prev);
					data.forEach((rec) => {
						if (!rec.cameraId) return;
						const title = getCameraDisplayTitle(rec);
						const label =
							title !== rec.cameraId
								? `${rec.cameraId} — ${title}`
								: rec.cameraId;
						next.set(rec.cameraId, label);
					});
					return next;
				});
			}
		} catch (err) {
			if (seq !== requestSeqRef.current) return;
			console.error("Lỗi khi tải danh sách video ghi hình:", err);
			setError(err.message || "Không thể kết nối đến máy chủ lưu trữ video.");
		} finally {
			if (seq === requestSeqRef.current) {
				setLoading(false);
			}
		}
	}, [
		selectedCameraId,
		debouncedSearch,
		backendDateRange.fromDate,
		backendDateRange.toDate,
		dateRangeError,
	]);

	useEffect(() => {
		loadRecordings();
	}, [loadRecordings]);

	const cameraOptions = useMemo(() => {
		return Array.from(knownCameras.entries())
			.sort(([a], [b]) => a.localeCompare(b))
			.map(([value, label]) => ({ value, label }));
	}, [knownCameras]);

	const filteredRecordings = useMemo(() => {
		return recordings.filter((item) => {
			if (selectedCameraId && item.cameraId !== selectedCameraId) {
				return false;
			}
			if (selectedEventType && item.eventType !== selectedEventType) {
				return false;
			}
			if (onlyLiveRecording && item.status !== "RECORDING") {
				return false;
			}
			if (searchKeyword.trim()) {
				const kw = searchKeyword.toLowerCase().trim();
				const matches =
					item.cameraId?.toLowerCase().includes(kw) ||
					item.cameraName?.toLowerCase().includes(kw) ||
					item.areaName?.toLowerCase().includes(kw) ||
					item.building?.toLowerCase().includes(kw) ||
					item.filename?.toLowerCase().includes(kw) ||
					(item.notes && item.notes.toLowerCase().includes(kw));
				if (!matches) return false;
			}
			if (!item.startTime) return true;
			const itemDate = new Date(item.startTime);
			const now = new Date();
			if (timeRange === "today") {
				const isSameDay =
					itemDate.getFullYear() === now.getFullYear() &&
					itemDate.getMonth() === now.getMonth() &&
					itemDate.getDate() === now.getDate();
				if (!isSameDay) return false;
			} else if (timeRange === "last_24h") {
				const diffMs = now.getTime() - itemDate.getTime();
				if (diffMs < 0 || diffMs > 24 * 60 * 60 * 1000) return false;
			} else if (timeRange === "last_7d") {
				const diffMs = now.getTime() - itemDate.getTime();
				if (diffMs < 0 || diffMs > 7 * 24 * 60 * 60 * 1000) return false;
			} else if (timeRange === "custom" && !dateRangeError) {
				if (customFromDate && customFromTime) {
					const fromDt = new Date(`${customFromDate}T${customFromTime}:00`);
					if (itemDate < fromDt) return false;
				}
				if (customToDate && customToTime) {
					const toDt = new Date(`${customToDate}T${customToTime}:59`);
					if (itemDate > toDt) return false;
				}
			}
			return true;
		});
	}, [
		recordings,
		selectedCameraId,
		selectedEventType,
		onlyLiveRecording,
		searchKeyword,
		timeRange,
		customFromDate,
		customToDate,
		customFromTime,
		customToTime,
		dateRangeError,
	]);

	const totalPages = Math.max(
		1,
		Math.ceil(filteredRecordings.length / PAGE_SIZE),
	);

	const paginatedRecordings = useMemo(() => {
		const start = currentPage * PAGE_SIZE;
		return filteredRecordings.slice(start, start + PAGE_SIZE);
	}, [filteredRecordings, currentPage]);

	useEffect(() => {
		setCurrentPage(0);
	}, [
		selectedCameraId,
		selectedEventType,
		onlyLiveRecording,
		searchKeyword,
		timeRange,
		customFromDate,
		customToDate,
		customFromTime,
		customToTime,
	]);

	// BE-03: URL video cần token ngắn hạn -> xin token rồi mới phát
	const handleOpenVideo = useCallback(async (recording) => {
		setVideoError(false);
		setMeasuredDurationText(null);
		setPlaybackSpeed(1);
		try {
			const signedVideoUrl = await withRecordingStreamToken(recording.videoUrl);
			setActiveVideo({
				...recording,
				rawVideoUrl: recording.rawVideoUrl || recording.videoUrl,
				videoUrl: signedVideoUrl,
			});
		} catch (err) {
			toast.error(err.message || "Không lấy được liên kết xem video");
		}
	}, []);

	const handleRetryVideo = async () => {
		if (!activeVideo) return;
		await handleOpenVideo({
			...activeVideo,
			videoUrl: activeVideo.rawVideoUrl || activeVideo.videoUrl,
		});
	};

	const handleDownload = async (recording) => {
		const popup = window.open("", "_blank");
		try {
			const signedUrl = await withRecordingStreamToken(
				recording.downloadUrl || recording.videoUrl,
			);
			if (popup) {
				popup.location.href = signedUrl;
			} else {
				window.location.assign(signedUrl);
			}
		} catch (err) {
			popup?.close();
			toast.error(err.message || "Không lấy được liên kết tải video");
		}
	};

	const activeVideoIndex = useMemo(() => {
		if (!activeVideo) return -1;
		return filteredRecordings.findIndex((r) => r.id === activeVideo.id);
	}, [activeVideo, filteredRecordings]);

	const handlePrevVideo = useCallback(() => {
		if (activeVideoIndex > 0) {
			handleOpenVideo(filteredRecordings[activeVideoIndex - 1]);
		}
	}, [activeVideoIndex, filteredRecordings, handleOpenVideo]);

	const handleNextVideo = useCallback(() => {
		if (
			activeVideoIndex >= 0 &&
			activeVideoIndex < filteredRecordings.length - 1
		) {
			handleOpenVideo(filteredRecordings[activeVideoIndex + 1]);
		}
	}, [activeVideoIndex, filteredRecordings, handleOpenVideo]);

	// Keyboard shortcuts (Esc to close, ArrowLeft/ArrowRight to switch clip) & body scroll lock
	useEffect(() => {
		if (!activeVideo) return undefined;
		const prevOverflow = document.body.style.overflow;
		document.body.style.overflow = "hidden";

		const onKeyDown = (e) => {
			if (e.key === "Escape") {
				e.preventDefault();
				setActiveVideo(null);
			} else if (e.key === "ArrowLeft") {
				e.preventDefault();
				handlePrevVideo();
			} else if (e.key === "ArrowRight") {
				e.preventDefault();
				handleNextVideo();
			}
		};
		window.addEventListener("keydown", onKeyDown);
		return () => {
			document.body.style.overflow = prevOverflow;
			window.removeEventListener("keydown", onKeyDown);
		};
	}, [activeVideo, handlePrevVideo, handleNextVideo]);

	// Sync playbackRate onto <video> element
	useEffect(() => {
		if (videoRef.current) {
			videoRef.current.playbackRate = playbackSpeed;
		}
	}, [playbackSpeed, activeVideo]);

	const hasActiveFilters = Boolean(
		timeRange !== "all" ||
		selectedCameraId ||
		selectedEventType ||
		onlyLiveRecording ||
		searchKeyword.trim(),
	);

	const totalVideos = filteredRecordings.length;
	const securityEventsCount = filteredRecordings.filter(
		(r) => r.eventType === "SECURITY_EVENT",
	).length;
	const normalRecordingsCount = filteredRecordings.filter(
		(r) => r.eventType === "NORMAL_RECORDING",
	).length;

	const totalSizeBytes = useMemo(() => {
		return filteredRecordings.reduce(
			(acc, curr) => acc + (curr.fileSizeBytes || 0),
			0,
		);
	}, [filteredRecordings]);

	const formattedTotalStorage = useMemo(() => {
		if (totalSizeBytes === 0) return "0 MB";
		const mb = totalSizeBytes / (1024 * 1024);
		if (mb >= 1024) {
			return `${(mb / 1024).toFixed(2)} GB`;
		}
		return `${mb.toFixed(2)} MB`;
	}, [totalSizeBytes]);

	const handleResetFilters = () => {
		setTimeRange("all");
		setSelectedCameraId("");
		setSelectedEventType("");
		setOnlyLiveRecording(false);
		setSearchKeyword("");
		setDebouncedSearch("");
		setCustomFromDate("");
		setCustomToDate("");
		setCustomFromTime("00:00");
		setCustomToTime("23:59");
	};

	const formatDisplayTime = (isoString) => {
		if (!isoString) return "—";
		const d = new Date(isoString);
		return `${d.toLocaleDateString("vi-VN")} ${d.toLocaleTimeString("vi-VN", {
			hour: "2-digit",
			minute: "2-digit",
			second: "2-digit",
		})}`;
	};

	return (
		<div className="recording-page">
			<PageHeader
				title="Kho lưu trữ video ghi hình"
				description="Tra cứu, phát lại và đối chiếu video ghi hình định kỳ cùng bằng chứng sự cố an ninh theo camera."
				actions={
					<Button
						variant="outline"
						size="md"
						onClick={loadRecordings}
						disabled={loading}
						title="Làm mới danh sách"
					>
						<RefreshCw
							size={15}
							style={{
								marginRight: "6px",
								animation: loading ? "spin 1s linear infinite" : "none",
							}}
						/>
						{loading ? "Đang tải..." : "Làm mới dữ liệu"}
					</Button>
				}
			/>

			{/* 4 Focused Telemetry Cards */}
			<div className="recording-stats-grid">
				{[
					{
						key: "all",
						label: "Tổng video phù hợp",
						value: totalVideos,
						icon: <Film size={20} />,
						iconClass: "recording-stat-card__icon--blue",
						active: selectedEventType === "" && !onlyLiveRecording,
						activeClass: "recording-stat-card--active-all",
						title: "Nhấn để hiển thị tất cả video",
						onClick: () => {
							setSelectedEventType("");
							setOnlyLiveRecording(false);
						},
					},
					{
						key: "incident",
						label: "Bằng chứng sự cố",
						value: securityEventsCount,
						icon: <ShieldAlert size={20} />,
						iconClass: "recording-stat-card__icon--red",
						valueClass: "recording-stat-card__value--danger",
						extraClass: "recording-stat-card--incident",
						active: selectedEventType === "SECURITY_EVENT",
						activeClass: "recording-stat-card--active",
						title: "Nhấn để lọc nhanh bằng chứng sự cố",
						onClick: () =>
							setSelectedEventType((prev) =>
								prev === "SECURITY_EVENT" ? "" : "SECURITY_EVENT",
							),
					},
					{
						key: "normal",
						label: "Video định kỳ",
						value: normalRecordingsCount,
						icon: <CheckCircle2 size={20} />,
						iconClass: "recording-stat-card__icon--green",
						active: selectedEventType === "NORMAL_RECORDING",
						activeClass: "recording-stat-card--active-normal",
						title: "Nhấn để lọc nhanh video định kỳ",
						onClick: () =>
							setSelectedEventType((prev) =>
								prev === "NORMAL_RECORDING" ? "" : "NORMAL_RECORDING",
							),
					},
				].map((card) => (
					<button
						key={card.key}
						type="button"
						className={`recording-stat-card recording-stat-card--interactive ${
							card.extraClass || ""
						} ${card.active ? card.activeClass : ""}`.trim()}
						onClick={card.onClick}
						aria-pressed={card.active}
						title={card.title}
					>
						<div className={`recording-stat-card__icon ${card.iconClass}`}>
							{card.icon}
						</div>
						<div className="recording-stat-card__content">
							<span
								className={`recording-stat-card__value ${card.valueClass || ""}`.trim()}
							>
								{card.value}
							</span>
							<span className="recording-stat-card__label">{card.label}</span>
						</div>
					</button>
				))}

				<div className="recording-stat-card">
					<div className="recording-stat-card__icon recording-stat-card__icon--orange">
						<HardDrive size={20} />
					</div>
					<div className="recording-stat-card__content">
						<span className="recording-stat-card__value">
							{formattedTotalStorage}
						</span>
						<span className="recording-stat-card__label">
							Tổng dung lượng lưu trữ
						</span>
					</div>
				</div>
			</div>

			{/* Multi-Parameter Filter Card */}
			<div className="recording-filter-card">
				<div className="recording-filter-bar">
					<div className="recording-filter-group">
						<label htmlFor="rec-filter-time">
							<Calendar size={14} /> Khoảng thời gian
						</label>
						<select
							id="rec-filter-time"
							value={timeRange}
							onChange={(e) => setTimeRange(e.target.value)}
						>
							{RECORDING_TIME_RANGES.map((option) => (
								<option
									key={option.value}
									value={option.value}
								>
									{option.label}
								</option>
							))}
						</select>
					</div>

					<div className="recording-filter-group">
						<label htmlFor="rec-filter-camera">
							<Camera size={14} /> Camera
						</label>
						<select
							id="rec-filter-camera"
							value={selectedCameraId}
							onChange={(e) => setSelectedCameraId(e.target.value)}
						>
							<option value="">Tất cả camera</option>
							{cameraOptions.map((cam) => (
								<option
									key={cam.value}
									value={cam.value}
								>
									{cam.label}
								</option>
							))}
						</select>
					</div>

					<div className="recording-filter-group">
						<label htmlFor="rec-filter-type">
							<Filter size={14} /> Phân loại
						</label>
						<select
							id="rec-filter-type"
							value={selectedEventType}
							onChange={(e) => setSelectedEventType(e.target.value)}
						>
							{EVENT_TYPE_OPTIONS.map((opt) => (
								<option
									key={opt.value}
									value={opt.value}
								>
									{opt.label}
								</option>
							))}
						</select>
					</div>

					<div className="recording-filter-group recording-filter-group--search">
						<label htmlFor="rec-filter-search">
							<Search size={14} /> Tìm kiếm
						</label>
						<input
							id="rec-filter-search"
							type="text"
							placeholder="Nhập mã camera, khu vực, tên tệp..."
							value={searchKeyword}
							onChange={(e) => setSearchKeyword(e.target.value)}
						/>
					</div>

					<div className="recording-filter-reset-wrap">
						<Button
							variant="outline"
							size="md"
							onClick={handleResetFilters}
							disabled={!hasActiveFilters}
							title="Đặt lại bộ lọc"
						>
							<RotateCcw
								size={15}
								style={{ marginRight: "6px" }}
							/>{" "}
							Đặt lại bộ lọc
						</Button>
					</div>
				</div>

				{timeRange === "custom" && (
					<div className="recording-custom-time-row">
						<div className="recording-custom-time-group">
							<label htmlFor="rec-from-date">Từ ngày:</label>
							<input
								id="rec-from-date"
								type="date"
								value={customFromDate}
								onChange={(e) => setCustomFromDate(e.target.value)}
							/>
							<label htmlFor="rec-from-time">Giờ:</label>
							<input
								id="rec-from-time"
								type="time"
								value={customFromTime}
								onChange={(e) => setCustomFromTime(e.target.value)}
							/>
						</div>

						<div className="recording-custom-time-group">
							<label htmlFor="rec-to-date">Đến ngày:</label>
							<input
								id="rec-to-date"
								type="date"
								value={customToDate}
								onChange={(e) => setCustomToDate(e.target.value)}
							/>
							<label htmlFor="rec-to-time">Giờ:</label>
							<input
								id="rec-to-time"
								type="time"
								value={customToTime}
								onChange={(e) => setCustomToTime(e.target.value)}
							/>
						</div>
					</div>
				)}

				{dateRangeError && (
					<div
						className="recording-date-error"
						role="alert"
					>
						<AlertTriangle size={15} />
						<span>{dateRangeError}</span>
					</div>
				)}
			</div>

			{/* Results Toolbar + Quick Filter Pills */}
			<div className="recording-results-header">
				<div className="recording-results-left">
					<div className="recording-results-count">
						Tìm thấy <strong>{filteredRecordings.length}</strong> video ghi hình
					</div>

					<div
						className="recording-quick-pills"
						role="group"
						aria-label="Lọc nhanh"
					>
						<button
							type="button"
							className={`recording-quick-pill ${
								selectedEventType === "" && !onlyLiveRecording
									? "recording-quick-pill--active"
									: ""
							}`}
							onClick={() => {
								setSelectedEventType("");
								setOnlyLiveRecording(false);
							}}
						>
							Tất cả
						</button>
						<button
							type="button"
							className={`recording-quick-pill ${
								selectedEventType === "SECURITY_EVENT"
									? "recording-quick-pill--active"
									: ""
							}`}
							onClick={() =>
								setSelectedEventType((prev) =>
									prev === "SECURITY_EVENT" ? "" : "SECURITY_EVENT",
								)
							}
						>
							<ShieldAlert size={13} /> Bằng chứng sự cố
						</button>
						<button
							type="button"
							className={`recording-quick-pill ${
								onlyLiveRecording ? "recording-quick-pill--active" : ""
							}`}
							onClick={() => setOnlyLiveRecording((prev) => !prev)}
						>
							<Video size={13} /> Đang ghi hình
						</button>
					</div>
				</div>

				<div
					className="recording-view-mode-toggle"
					role="group"
					aria-label="Chế độ hiển thị"
				>
					<button
						type="button"
						className={`recording-view-btn ${viewMode === "grid" ? "recording-view-btn--active" : ""}`}
						onClick={() => setViewMode("grid")}
						aria-label="Hiển thị dạng lưới"
						aria-pressed={viewMode === "grid"}
						title="Dạng lưới"
					>
						<LayoutGrid size={16} />
					</button>
					<button
						type="button"
						className={`recording-view-btn ${viewMode === "table" ? "recording-view-btn--active" : ""}`}
						onClick={() => setViewMode("table")}
						aria-label="Hiển thị dạng bảng"
						aria-pressed={viewMode === "table"}
						title="Dạng bảng"
					>
						<List size={16} />
					</button>
				</div>
			</div>

			{/* Main Content Area */}
			{loading ? (
				<div className="recording-state-panel">
					<RefreshCw
						size={34}
						style={{
							color: "var(--theme-primary, #f37021)",
							marginBottom: "12px",
							animation: "spin 1s linear infinite",
						}}
					/>
					<h3 className="recording-state-panel__title">
						Đang tải danh sách video ghi hình...
					</h3>
					<p
						className="recording-state-panel__desc"
						style={{ marginBottom: 0 }}
					>
						Đang truy xuất dữ liệu từ kho lưu trữ video...
					</p>
				</div>
			) : error ? (
				<div className="recording-state-panel recording-state-panel--error">
					<AlertTriangle
						size={36}
						style={{
							color: "var(--theme-danger, #ef4444)",
							marginBottom: "10px",
						}}
					/>
					<h3
						className="recording-state-panel__title"
						style={{ color: "var(--theme-danger-text, #991b1b)" }}
					>
						Lỗi truy xuất kho video
					</h3>
					<p className="recording-state-panel__desc">{error}</p>
					<Button
						variant="primary"
						size="md"
						onClick={loadRecordings}
					>
						<RefreshCw
							size={14}
							style={{ marginRight: "6px" }}
						/>{" "}
						Thử lại
					</Button>
				</div>
			) : filteredRecordings.length === 0 ? (
				<div className="recording-state-panel">
					<FolderOpen
						size={40}
						style={{ color: "var(--theme-text-muted)", marginBottom: "12px" }}
					/>
					<h3 className="recording-state-panel__title">
						{hasActiveFilters
							? "Không tìm thấy video khớp bộ lọc hiện tại"
							: "Chưa có video ghi hình nào trong kho lưu trữ"}
					</h3>
					<p className="recording-state-panel__desc">
						{hasActiveFilters
							? "Thử thay đổi khoảng thời gian, camera hoặc đặt lại bộ lọc để xem toàn bộ video."
							: "Các đoạn video định kỳ và bằng chứng sự cố từ camera sẽ tự động xuất hiện tại đây."}
					</p>
					{hasActiveFilters ? (
						<Button
							variant="primary"
							size="md"
							onClick={handleResetFilters}
						>
							<RotateCcw
								size={14}
								style={{ marginRight: "6px" }}
							/>{" "}
							Đặt lại bộ lọc
						</Button>
					) : (
						<Button
							variant="outline"
							size="md"
							onClick={loadRecordings}
						>
							<RefreshCw
								size={14}
								style={{ marginRight: "6px" }}
							/>{" "}
							Tải lại danh sách
						</Button>
					)}
				</div>
			) : viewMode === "grid" ? (
				<>
					<div className="recording-grid">
						{paginatedRecordings.map((recording) => {
							const isSecurity = recording.eventType === "SECURITY_EVENT";
							const sevInfo = recording.severity
								? SECURITY_SEVERITY_LEVELS[recording.severity]
								: null;
							const camTitle = getCameraDisplayTitle(recording);
							const locLabel = formatRecordingLocation(recording);

							return (
								<div
									key={recording.id}
									className={`recording-card ${isSecurity ? "recording-card--incident" : ""}`}
								>
									<button
										type="button"
										className="recording-card__media"
										onClick={() => handleOpenVideo(recording)}
										aria-label={`Phát video ${recording.cameraId} lúc ${formatDisplayTime(recording.startTime)}`}
									>
										<RecordingThumbnail
											recording={recording}
											isSecurity={isSecurity}
										/>
										<div className="recording-card__play-overlay">
											<div className="recording-play-icon-circle">
												<Play
													size={20}
													fill="currentColor"
													style={{ marginLeft: "2px" }}
												/>
											</div>
										</div>

										<span
											className={`recording-card__event-badge ${
												isSecurity
													? "recording-badge--security"
													: "recording-badge--normal"
											}`}
										>
											{isSecurity ? (
												<>
													<ShieldAlert size={12} /> Bằng chứng sự cố
												</>
											) : (
												<>
													<Video size={12} /> Video định kỳ
												</>
											)}
										</span>

										{isSecurity && sevInfo && (
											<span className="recording-card__severity-badge">
												Mức {sevInfo.label}
											</span>
										)}

										{recording.status === "RECORDING" && (
											<span className="recording-card__live-badge">
												<span className="recording-live-pulse-dot" /> Đang ghi
												hình
											</span>
										)}
									</button>

									<div className="recording-card__body">
										<div className="recording-card__cam-info">
											<div>
												<span className="recording-card__cam-code">
													{recording.cameraId}
												</span>
												<h4 className="recording-card__cam-name">{camTitle}</h4>
											</div>
										</div>

										<div className="recording-card__meta-list">
											<div className="recording-card__meta-item">
												<Calendar size={13} />
												<span>{formatDisplayTime(recording.startTime)}</span>
											</div>
											<div className="recording-card__meta-item">
												<HardDrive size={13} />
												<span>
													{locLabel} — {recording.fileSize}
												</span>
											</div>
										</div>

										<div className="recording-card__actions">
											<Button
												variant="primary"
												size="sm"
												onClick={() => handleOpenVideo(recording)}
											>
												<Play
													size={13}
													style={{ marginRight: "4px" }}
												/>{" "}
												Phát video
											</Button>

											<Button
												variant="outline"
												size="sm"
												onClick={() => handleDownload(recording)}
												aria-label={`Tải video ${recording.cameraId}`}
												title="Tải video xuống máy"
											>
												<Download size={13} />
											</Button>
										</div>
									</div>
								</div>
							);
						})}
					</div>
					<Pagination
						currentPage={currentPage}
						totalPages={totalPages}
						totalElements={filteredRecordings.length}
						pageSize={PAGE_SIZE}
						onPageChange={setCurrentPage}
						itemLabel="video"
					/>
				</>
			) : (
				/* Table View */
				<>
					<div className="recording-table-container">
						<table className="recording-table">
							<thead>
								<tr>
									<th>Xem trước</th>
									<th>Camera</th>
									<th>Phân loại</th>
									<th>Tên tệp video</th>
									<th>Thời gian bắt đầu</th>
									<th>Dung lượng</th>
									<th>Vị trí</th>
									<th style={{ textAlign: "right" }}>Thao tác</th>
								</tr>
							</thead>
							<tbody>
								{paginatedRecordings.map((recording) => {
									const isSecurity = recording.eventType === "SECURITY_EVENT";
									const sevInfo = recording.severity
										? SECURITY_SEVERITY_LEVELS[recording.severity]
										: null;
									const camTitle = getCameraDisplayTitle(recording);
									const locLabel = formatRecordingLocation(recording);

									return (
										<tr key={recording.id}>
											<td>
												<RecordingTableThumbnail
													recording={recording}
													onClick={() => handleOpenVideo(recording)}
													label={`Phát video ${recording.cameraId}`}
												/>
											</td>
											<td>
												<span className="recording-table-cam-code">
													{recording.cameraId}
												</span>
												<div style={{ fontWeight: 600 }}>{camTitle}</div>
											</td>
											<td>
												<span
													className={`recording-table-type-badge ${
														isSecurity
															? "recording-table-type-badge--security"
															: "recording-table-type-badge--normal"
													}`}
												>
													{isSecurity ? (
														<ShieldAlert size={12} />
													) : (
														<Video size={12} />
													)}
													{isSecurity
														? sevInfo
															? `Sự cố (${sevInfo.label})`
															: "Bằng chứng sự cố"
														: "Video định kỳ"}
												</span>
											</td>
											<td>
												<span
													style={{
														fontSize: "12px",
														fontFamily: "monospace",
														color: "var(--theme-text-muted)",
													}}
												>
													{recording.filename}
												</span>
											</td>
											<td className="tabular-nums">
												{formatDisplayTime(recording.startTime)}
											</td>
											<td className="tabular-nums">{recording.fileSize}</td>
											<td>{locLabel}</td>
											<td style={{ textAlign: "right" }}>
												<div style={{ display: "inline-flex", gap: "6px" }}>
													<Button
														variant="primary"
														size="sm"
														onClick={() => handleOpenVideo(recording)}
														aria-label={`Phát video ${recording.cameraId}`}
														title="Phát video"
													>
														<Play size={12} />
													</Button>
													<Button
														variant="outline"
														size="sm"
														onClick={() => handleDownload(recording)}
														aria-label={`Tải video ${recording.cameraId}`}
														title="Tải xuống"
													>
														<Download size={12} />
													</Button>
												</div>
											</td>
										</tr>
									);
								})}
							</tbody>
						</table>
					</div>
					<Pagination
						currentPage={currentPage}
						totalPages={totalPages}
						totalElements={filteredRecordings.length}
						pageSize={PAGE_SIZE}
						onPageChange={setCurrentPage}
						itemLabel="video"
					/>
				</>
			)}

			{/* Video Playback Modal Player */}
			{activeVideo && (
				<div
					className="recording-player-modal-overlay"
					onClick={() => setActiveVideo(null)}
				>
					<div
						className="recording-player-modal"
						role="dialog"
						aria-modal="true"
						aria-labelledby="recording-modal-title"
						onClick={(e) => e.stopPropagation()}
					>
						<div className="recording-player-modal__header">
							<div className="recording-player-modal__title-group">
								<Video
									size={18}
									style={{
										color: "var(--theme-primary, #f37021)",
										flexShrink: 0,
									}}
								/>
								<div>
									<div
										id="recording-modal-title"
										className="recording-player-modal__title"
										style={{
											display: "flex",
											alignItems: "center",
											gap: "8px",
											flexWrap: "wrap",
										}}
									>
										<span>
											{getCameraDisplayTitle(activeVideo) !==
											activeVideo.cameraId
												? `[${activeVideo.cameraId}] ${getCameraDisplayTitle(activeVideo)}`
												: activeVideo.cameraId}
										</span>
										{activeVideo.status === "RECORDING" && (
											<span
												className="recording-card__live-badge"
												style={{
													position: "static",
													padding: "2px 6px",
													fontSize: "10px",
												}}
											>
												<span className="recording-live-pulse-dot" /> Đang ghi
												hình
											</span>
										)}
									</div>
									<div
										className="tabular-nums"
										style={{ fontSize: "12px", color: "#cbd5e1" }}
									>
										{formatDisplayTime(activeVideo.startTime)} (
										{activeVideo.fileSize})
									</div>
								</div>
							</div>

							<div className="recording-player-modal__header-controls">
								<div
									className="recording-speed-group"
									role="group"
									aria-label="Tốc độ phát"
								>
									{PLAYBACK_SPEEDS.map((spd) => (
										<button
											key={spd}
											type="button"
											className={`recording-speed-btn ${
												playbackSpeed === spd
													? "recording-speed-btn--active"
													: ""
											}`}
											onClick={() => setPlaybackSpeed(spd)}
											aria-pressed={playbackSpeed === spd}
										>
											{spd}x
										</button>
									))}
								</div>

								<button
									type="button"
									className="recording-player-modal__nav-btn"
									onClick={handlePrevVideo}
									disabled={activeVideoIndex <= 0}
									aria-label="Video trước (Phím mũi tên trái)"
									title="Video trước (←)"
								>
									<ChevronLeft size={16} />
								</button>
								<button
									type="button"
									className="recording-player-modal__nav-btn"
									onClick={handleNextVideo}
									disabled={
										activeVideoIndex < 0 ||
										activeVideoIndex >= filteredRecordings.length - 1
									}
									aria-label="Video tiếp theo (Phím mũi tên phải)"
									title="Video tiếp theo (→)"
								>
									<ChevronRight size={16} />
								</button>

								<button
									type="button"
									className="recording-player-modal__close"
									onClick={() => setActiveVideo(null)}
									aria-label="Đóng trình phát video (Esc)"
									title="Đóng (Esc)"
								>
									<X size={20} />
								</button>
							</div>
						</div>

						<div className="recording-player-modal__video-wrapper">
							{videoError ? (
								<div
									style={{
										display: "flex",
										flexDirection: "column",
										alignItems: "center",
										justifyContent: "center",
										height: "100%",
										padding: "24px",
										textAlign: "center",
										color: "#fca5a5",
										background:
											"radial-gradient(circle, rgba(239,68,68,0.15) 0%, rgba(0,0,0,0.95) 100%)",
									}}
								>
									<AlertTriangle
										size={40}
										style={{ marginBottom: "10px", color: "#ef4444" }}
									/>
									<div
										style={{
											fontSize: "16px",
											fontWeight: 600,
											color: "#fff",
											marginBottom: "6px",
										}}
									>
										Không thể phát trực tiếp video trên trình duyệt
									</div>
									<div
										style={{
											fontSize: "13px",
											color: "#cbd5e1",
											maxWidth: "480px",
											marginBottom: "16px",
											lineHeight: 1.5,
										}}
									>
										Liên kết phát có thể đã hết hạn, video đang trong quá trình
										ghi hình hoặc trình duyệt không giải mã được luồng này. Bạn
										có thể thử kết nối lại hoặc tải tệp MP4 về máy.
									</div>
									<div
										style={{
											display: "flex",
											gap: "10px",
											flexWrap: "wrap",
											justifyContent: "center",
										}}
									>
										<Button
											variant="outline"
											size="md"
											onClick={handleRetryVideo}
										>
											<RefreshCw
												size={14}
												style={{ marginRight: "6px" }}
											/>{" "}
											Thử phát lại
										</Button>
										<Button
											variant="primary"
											size="md"
											onClick={() => handleDownload(activeVideo)}
										>
											<Download
												size={15}
												style={{ marginRight: "6px" }}
											/>{" "}
											Tải tệp MP4 ({activeVideo.fileSize})
										</Button>
									</div>
								</div>
							) : (
								<video
									ref={videoRef}
									key={activeVideo.id || activeVideo.videoUrl}
									src={activeVideo.videoUrl}
									controls
									autoPlay
									preload="auto"
									type="video/mp4"
									className="recording-player-modal__video"
									onLoadedMetadata={(e) => {
										e.currentTarget.playbackRate = playbackSpeed;
										const sec = e.currentTarget?.duration;
										if (Number.isFinite(sec) && sec > 0) {
											const totalSec = Math.max(1, Math.round(sec));
											const m = String(Math.floor(totalSec / 60)).padStart(
												2,
												"0",
											);
											const s = String(totalSec % 60).padStart(2, "0");
											setMeasuredDurationText(
												activeVideo.status === "RECORDING"
													? `${m}:${s} (đang ghi)`
													: `${m}:${s} (${totalSec}s)`,
											);
										}
									}}
									onError={() => setVideoError(true)}
								>
									Trình duyệt không hỗ trợ phát thẻ video HTML5.
								</video>
							)}
						</div>

						<div className="recording-player-modal__footer">
							<div className="recording-player-modal__meta-grid">
								<div>
									<strong>Phân loại:</strong>{" "}
									{activeVideo.eventType === "SECURITY_EVENT"
										? "Bằng chứng sự cố an ninh"
										: "Video ghi hình định kỳ"}
								</div>
								<div>
									<strong>Vị trí:</strong>{" "}
									{formatRecordingLocation(activeVideo)}
								</div>
								<div>
									<strong>Tên tệp:</strong> {activeVideo.filename || "—"}
								</div>
							</div>

							<Button
								variant="primary"
								size="md"
								onClick={() => handleDownload(activeVideo)}
							>
								<Download
									size={14}
									style={{ marginRight: "6px" }}
								/>{" "}
								Tải xuống file MP4
							</Button>
						</div>
					</div>
				</div>
			)}
		</div>
	);
}
