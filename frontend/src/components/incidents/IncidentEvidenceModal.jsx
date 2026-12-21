import { useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import {
	Camera as CameraIcon,
	Download,
	ExternalLink,
	Film,
	Loader2,
	Maximize2,
	ShieldAlert,
	VideoOff,
	X,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "../ui";
import AccessResultBadge from "../accessHistory/AccessResultBadge";
import WebRtcPlayer from "../video/WebRtcPlayer";
import EvidenceImage from "./EvidenceImage";
import {
	findMatchingRecording,
	formatEvidenceImageUrl,
	formatIncidentCameraDisplay,
	toLocalYyyyMmDd,
} from "../../utils/evidenceHelpers";
import { useAuthorizedImage } from "../../hooks/useAuthorizedImage";
import {
	fetchDiskRecordings,
	withRecordingStreamToken,
} from "../../services/recordingService";
import {
	filterIncidentExtraLines,
	parseIncidentNotes,
	placeholderUserCodeLabel,
} from "../../utils/accessHistoryHelpers";
import { formatDateTime } from "../../utils/formatDateTime";
import { aiProfileVersionPath, describeIncidentAiProfile } from "../../utils/aiProfileHelpers";
import { getAiProfileVersion } from "../../services/aiProfileService";
import "./IncidentEvidenceModal.css";

const STATUS_BADGE_META = {
	NEW: { label: "Chưa tiếp nhận", variant: "danger" },
	CLAIMED: { label: "Đang xử lý", variant: "warning" },
	RESOLVED_VERIFIED: { label: "Đã xác minh", variant: "success" },
	RESOLVED_DISMISSED: { label: "Đã bác bỏ", variant: "neutral" },
};

/**
 * Modal xem ảnh bằng chứng và video hiện trường sự cố (DVR + video lưu trữ)
 * dùng cho tab Tra cứu sự cố.
 */
export default function IncidentEvidenceModal({
	incident,
	initialTab = "image",
	canViewVideo = true,
	canOpenAiProfile = false,
	onClose,
}) {
	const navigate = useNavigate();
	const playerRef = useRef(null);
	// Tên model (vd. yolo26s) của version AI profile đã sinh ra sự cố; gắn với versionNo để không hiện nhầm khi đổi sự cố.
	const [aiProfileModel, setAiProfileModel] = useState({ versionNo: null, name: null });
	const incidentAiVersionNo = describeIncidentAiProfile(incident?.aiProfileVersion).versionNo;

	useEffect(() => {
		if (incidentAiVersionNo === null) return undefined;
		let cancelled = false;
		getAiProfileVersion(incidentAiVersionNo)
			.then((detail) => {
				if (cancelled) return;
				setAiProfileModel({
					versionNo: incidentAiVersionNo,
					name: detail?.version?.model?.name || null,
				});
			})
			.catch(() => {
				if (!cancelled) setAiProfileModel({ versionNo: incidentAiVersionNo, name: null });
			});
		return () => {
			cancelled = true;
		};
	}, [incidentAiVersionNo]);

	const imageCandidates = useMemo(() => {
		if (!incident) return [];
		const list = [];
		if (incident.imageUrl) {
			list.push({
				key: "ai",
				label: "Ảnh phát hiện AI",
				url: incident.imageUrl,
			});
		}
		if (
			incident.evidenceImageUrl &&
			incident.evidenceImageUrl !== incident.imageUrl
		) {
			list.push({
				key: "guard",
				label: "Ảnh xác minh",
				url: incident.evidenceImageUrl,
			});
		}
		return list;
	}, [incident]);

	const hasImage = imageCandidates.length > 0;
	const hasCameraVideo = canViewVideo && Boolean(incident?.cameraCode);

	const [activeTab, setActiveTab] = useState(() => {
		if (initialTab === "video" && hasCameraVideo) return "video";
		if (hasImage) return "image";
		return hasCameraVideo ? "video" : "image";
	});
	const [selectedImgKey, setSelectedImgKey] = useState("ai");
	const [isZoomed, setIsZoomed] = useState(false);

	// Video lưu trữ MP4 từ Kho lưu trữ ghi hình (fallback / bổ sung cho DVR 72h)
	const [videoSourceMode, setVideoSourceMode] = useState("dvr"); // "dvr" | "archive"
	const [matchedRecording, setMatchedRecording] = useState(null);
	const [archiveLookupDone, setArchiveLookupDone] = useState(false);
	const [archiveStreamUrl, setArchiveStreamUrl] = useState("");
	const [archiveLoading, setArchiveLoading] = useState(false);

	const detectedAtMs = useMemo(() => {
		if (!incident?.detectedAt) return null;
		const ms = new Date(incident.detectedAt).getTime();
		return Number.isFinite(ms) ? ms : null;
	}, [incident?.detectedAt]);

	const incidentDateStr = useMemo(
		() => toLocalYyyyMmDd(detectedAtMs),
		[detectedAtMs],
	);

	useEffect(() => {
		if (initialTab === "video" && hasCameraVideo) {
			setActiveTab("video");
		} else if (hasImage) {
			setActiveTab("image");
		} else if (hasCameraVideo) {
			setActiveTab("video");
		}
		setSelectedImgKey(imageCandidates[0]?.key || "ai");
		setIsZoomed(false);
		setVideoSourceMode("dvr");
		setMatchedRecording(null);
		setArchiveLookupDone(false);
		setArchiveStreamUrl("");
	}, [incident?.id, initialTab, hasImage, hasCameraVideo, imageCandidates]);

	// Phím ESC để đóng lightbox phóng to trước, sau đó mới đóng modal
	useEffect(() => {
		const onKeyDown = (e) => {
			if (e.key !== "Escape") return;
			if (isZoomed) {
				setIsZoomed(false);
			} else {
				onClose?.();
			}
		};
		window.addEventListener("keydown", onKeyDown);
		return () => window.removeEventListener("keydown", onKeyDown);
	}, [isZoomed, onClose]);

	// Tìm clip MP4 lưu trữ khớp thời điểm sự cố (nếu người dùng có quyền xem video)
	useEffect(() => {
		if (
			activeTab !== "video" ||
			!hasCameraVideo ||
			!incident?.cameraCode ||
			archiveLookupDone
		) {
			return undefined;
		}
		let cancelled = false;
		const lookup = async () => {
			try {
				const list = await fetchDiskRecordings({
					cameraId: incident.cameraCode,
					fromDate: incidentDateStr,
					toDate: incidentDateStr,
				});
				if (cancelled) return;
				const match = findMatchingRecording(list, detectedAtMs);
				setMatchedRecording(match);
			} catch {
				// DVR vẫn hoạt động độc lập nếu tra cứu kho ghi hình không trả về kết quả
			} finally {
				if (!cancelled) setArchiveLookupDone(true);
			}
		};
		lookup();
		return () => {
			cancelled = true;
		};
	}, [
		activeTab,
		hasCameraVideo,
		incident?.cameraCode,
		incidentDateStr,
		detectedAtMs,
		archiveLookupDone,
	]);

	// Xin stream-token ngắn hạn khi người dùng chuyển sang xem video lưu trữ MP4
	useEffect(() => {
		if (
			activeTab !== "video" ||
			videoSourceMode !== "archive" ||
			!matchedRecording?.videoUrl
		) {
			return undefined;
		}
		let cancelled = false;
		setArchiveLoading(true);
		withRecordingStreamToken(matchedRecording.videoUrl)
			.then((signed) => {
				if (!cancelled) setArchiveStreamUrl(signed);
			})
			.catch((err) => {
				if (!cancelled) {
					setArchiveStreamUrl("");
					toast.error(err?.message || "Không tải được liên kết video lưu trữ.");
				}
			})
			.finally(() => {
				if (!cancelled) setArchiveLoading(false);
			});
		return () => {
			cancelled = true;
		};
	}, [activeTab, videoSourceMode, matchedRecording?.videoUrl]);

	const activeImageCandidate =
		imageCandidates.find((c) => c.key === selectedImgKey) || imageCandidates[0];
	const formattedImageUrl = useMemo(
		() => formatEvidenceImageUrl(activeImageCandidate?.url),
		[activeImageCandidate?.url],
	);
	const { url: resolvedImageUrl } = useAuthorizedImage(formattedImageUrl);

	if (!incident) return null;

	const cleanCamCode = String(incident.cameraCode || "")
		.toLowerCase()
		.replace(/[^a-z0-9_-]/g, "")
		.trim();
	const cameraDisplay = formatIncidentCameraDisplay(
		incident.cameraName,
		incident.cameraCode,
	);
	const areaDisplay =
		incident.areaName ||
		(String(incident.cameraType || "").toUpperCase() === "CORRIDOR"
			? "Hành lang"
			: "") ||
		incident.building ||
		"—";
	const placeholderSubject = placeholderUserCodeLabel(incident.subjectUserCode);
	const isObjectIncident =
		String(incident.eventType || "").toUpperCase() === "SUSPICIOUS_MOVING_OBJECT";
	const subjectDisplay =
		!incident.subjectUserCode || placeholderSubject
			? incident.subjectFullName || placeholderSubject || (isObjectIncident ? "—" : "Người lạ")
			: incident.subjectFullName
				? `${incident.subjectUserCode} — ${incident.subjectFullName}`
				: incident.subjectUserCode;

	const aiProfile = describeIncidentAiProfile(incident.aiProfileVersion);
	const aiModelName =
		aiProfileModel.versionNo === aiProfile.versionNo ? aiProfileModel.name : null;
	const parsedNotes = parseIncidentNotes(incident.resolutionNotes);
	const visibleExtraLines = filterIncidentExtraLines(incident.eventType, parsedNotes.extraLines);
	const handlerName = incident.resolvedByName || incident.claimedByName;
	const handlerCode = incident.resolvedByName ? incident.resolvedByCode : incident.claimedByCode;
	const handlerDisplay = handlerName
		? handlerCode
			? `${handlerName} (${handlerCode})`
			: handlerName
		: null;
	const statusMeta = STATUS_BADGE_META[incident.status] || {
		label: incident.status || "—",
		variant: "neutral",
	};

	const mediaMtxHost =
		import.meta.env.VITE_MEDIAMTX_HOST ||
		(typeof window !== "undefined" && window.location.hostname
			? `${window.location.hostname}:8889`
			: "localhost:8889");

	const handleDownloadImage = () => {
		if (!resolvedImageUrl) {
			toast.info("Ảnh bằng chứng chưa sẵn sàng để tải xuống.");
			return;
		}
		const cam = incident.cameraCode || "camera";
		const link = document.createElement("a");
		link.href = resolvedImageUrl;
		link.download = `evidence-${cam}-${Date.now()}.jpg`;
		document.body.appendChild(link);
		link.click();
		document.body.removeChild(link);
	};

	const handleCaptureVideoFrame = () => {
		const snap = playerRef.current?.captureFrame?.();
		if (!snap?.base64) {
			toast.info("Chưa có khung hình video để chụp.");
			return;
		}
		const cam = incident.cameraCode || "camera";
		const link = document.createElement("a");
		link.href = snap.base64;
		link.download = `snapshot-${cam}-${Date.now()}.jpg`;
		document.body.appendChild(link);
		link.click();
		document.body.removeChild(link);
	};

	const handleDownloadArchiveVideo = async () => {
		if (!matchedRecording) return;
		const popup = window.open("", "_blank");
		try {
			const signedUrl = await withRecordingStreamToken(
				matchedRecording.downloadUrl || matchedRecording.videoUrl,
			);
			if (popup) {
				popup.location.href = signedUrl;
			} else {
				window.location.assign(signedUrl);
			}
		} catch (err) {
			popup?.close();
			toast.error(err?.message || "Không lấy được liên kết tải video.");
		}
	};

	const handleOpenArchivePage = () => {
		const params = new URLSearchParams();
		if (incident.cameraCode) params.set("cameraId", incident.cameraCode);
		if (incidentDateStr) params.set("date", incidentDateStr);
		const qs = params.toString();
		onClose?.();
		navigate(`/recordings${qs ? `?${qs}` : ""}`);
	};

	return (
		<>
			<div
				className="inc-evidence-modal-backdrop"
				onClick={() => onClose?.()}
			>
				<div
					className="inc-evidence-modal-content"
					role="dialog"
					aria-modal="true"
					aria-label="Bằng chứng sự cố an ninh"
					onClick={(e) => e.stopPropagation()}
				>
					<div className="inc-evidence-modal-header">
						<div className="inc-evidence-modal-title">
							<ShieldAlert size={18} style={{ color: "var(--theme-danger, #ef4444)" }} />
							<h4>BẰNG CHỨNG SỰ CỐ AN NINH</h4>
							<AccessResultBadge result={incident.eventType} />
							<Badge variant={statusMeta.variant}>{statusMeta.label}</Badge>
						</div>
						<button
							type="button"
							className="inc-evidence-close-btn"
							onClick={() => onClose?.()}
							title="Đóng (ESC)"
							aria-label="Đóng"
						>
							<X size={18} />
						</button>
					</div>

					<div className="inc-evidence-modal-body">
						<div className="inc-media-mode-toggle">
							<button
								type="button"
								className={`inc-media-tab-btn ${activeTab === "image" ? "active" : ""}`}
								disabled={!hasImage}
								onClick={() => setActiveTab("image")}
							>
								<CameraIcon size={14} />
								<span>Ảnh</span>
							</button>
							{hasCameraVideo && (
								<button
									type="button"
									className={`inc-media-tab-btn ${activeTab === "video" ? "active" : ""}`}
									onClick={() => setActiveTab("video")}
								>
									<Film size={14} />
									<span>Video</span>
								</button>
							)}
						</div>

						{activeTab === "image" ? (
							<>
								{imageCandidates.length > 1 && (
									<div className="inc-evidence-variant-bar">
										{imageCandidates.map((item) => (
											<button
												key={item.key}
												type="button"
												className={`inc-evidence-variant-pill ${
													activeImageCandidate?.key === item.key ? "active" : ""
												}`}
												onClick={() => setSelectedImgKey(item.key)}
											>
												{item.label}
											</button>
										))}
									</div>
								)}
								<div className="inc-evidence-image-container">
									{hasImage ? (
										<>
											<EvidenceImage
												key={activeImageCandidate?.url}
												src={activeImageCandidate?.url}
												alt="Ảnh bằng chứng sự cố an ninh"
												className="soc-evidence-full-img"
											/>
											{resolvedImageUrl && (
												<button
													type="button"
													className="inc-evidence-zoom-btn"
													onClick={() => setIsZoomed(true)}
													title="Phóng to ảnh"
													aria-label="Phóng to ảnh bằng chứng"
												>
													<Maximize2 size={16} />
												</button>
											)}
										</>
									) : (
										<div className="inc-evidence-empty-media">
											<CameraIcon size={24} />
											<span>Sự cố này chưa có ảnh chụp bằng chứng.</span>
										</div>
									)}
								</div>
							</>
						) : (
							<div className="inc-evidence-video-stack">
								{matchedRecording && (
									<div className="inc-video-source-bar">
										<div className="inc-video-source-pills">
											<button
												type="button"
												className={`inc-evidence-variant-pill ${
													videoSourceMode === "dvr" ? "active" : ""
												}`}
												onClick={() => setVideoSourceMode("dvr")}
											>
												DVR tại thời điểm sự cố
											</button>
											<button
												type="button"
												className={`inc-evidence-variant-pill ${
													videoSourceMode === "archive" ? "active" : ""
												}`}
												onClick={() => setVideoSourceMode("archive")}
											>
												Video lưu trữ (MP4)
											</button>
										</div>
										<span className="inc-video-source-meta">
											{matchedRecording.eventTypeName} •{" "}
											{formatDateTime(matchedRecording.startTime, true)}
										</span>
									</div>
								)}

								<div className="inc-evidence-video-container">
									{videoSourceMode === "archive" && matchedRecording ? (
										archiveLoading ? (
											<div className="inc-evidence-empty-media">
												<Loader2 size={24} className="animate-spin" />
												<span>Đang tải video lưu trữ...</span>
											</div>
										) : archiveStreamUrl ? (
											<video
												key={archiveStreamUrl}
												src={archiveStreamUrl}
												controls
												autoPlay
												playsInline
												className="inc-evidence-mp4-player"
											/>
										) : (
											<div className="inc-evidence-empty-media">
												<VideoOff size={24} />
												<span>Không phát được video lưu trữ MP4.</span>
											</div>
										)
									) : (
										<WebRtcPlayer
											ref={playerRef}
											key={`inc-dvr-${incident.id}-${cleanCamCode || incident.cameraCode || "cam"}`}
											streamPath={cleanCamCode}
											cameraCode={incident.cameraCode || ""}
											cameraName={cameraDisplay}
											displayLabel={areaDisplay !== "—" ? areaDisplay : ""}
											cameraSubLabel={incident.cameraCode || ""}
											enabled={Boolean(cleanCamCode || incident.cameraCode)}
											enableDvr={true}
											enableTrackingToggle={false}
											enableDvrToggle={false}
											alwaysShowDvr={true}
											showLiveTag={true}
											initialSeekTimeMs={detectedAtMs}
											host={mediaMtxHost}
											muted={false}
										/>
									)}
								</div>
							</div>
						)}

						<div className="inc-evidence-meta-panel">
							<div className="inc-evidence-meta-row">
								<span className="inc-evidence-meta-label">Camera:</span>
								<span className="inc-evidence-meta-val">{cameraDisplay}</span>
							</div>
							<div className="inc-evidence-meta-row">
								<span className="inc-evidence-meta-label">Khu vực:</span>
								<span className="inc-evidence-meta-val">{areaDisplay}</span>
							</div>
							<div className="inc-evidence-meta-row">
								<span className="inc-evidence-meta-label">Thời điểm:</span>
								<span className="inc-evidence-meta-val">
									{formatDateTime(incident.detectedAt, true)}
								</span>
							</div>
							<div className="inc-evidence-meta-row">
								<span className="inc-evidence-meta-label">Đối tượng:</span>
								<span className="inc-evidence-meta-val">{subjectDisplay}</span>
							</div>
							<div className="inc-evidence-meta-row">
								<span className="inc-evidence-meta-label">AI profile:</span>
								<span className="inc-evidence-meta-val">
									{aiProfile.text}
									{aiModelName && (
										<span className="inc-evidence-meta-model"> · {aiModelName}</span>
									)}
									{canOpenAiProfile && aiProfile.versionNo !== null && (
										<button
											type="button"
											className="inc-evidence-meta-link"
											title={`Xem chi tiết AI Profile ${aiProfile.text}`}
											onClick={() => navigate(aiProfileVersionPath(aiProfile.versionNo))}
										>
											Xem chi tiết
										</button>
									)}
								</span>
							</div>
							{(parsedNotes.reason ||
								visibleExtraLines.length > 0 ||
								handlerDisplay) && (
								<div className="inc-evidence-meta-row">
									<span className="inc-evidence-meta-label">Ghi chú:</span>
									<span className="inc-evidence-meta-val">
										{[
											parsedNotes.reason,
											...visibleExtraLines,
											handlerDisplay ? `Người xử lý: ${handlerDisplay}` : null,
										]
											.filter(Boolean)
											.join(" • ")}
									</span>
								</div>
							)}
						</div>
					</div>

					<div className="inc-evidence-modal-footer">
						<div className="inc-evidence-footer-left">
							{activeTab === "image" && hasImage && (
								<button
									type="button"
									className="inc-evidence-footer-btn"
									disabled={!resolvedImageUrl}
									onClick={handleDownloadImage}
									title="Tải ảnh bằng chứng"
								>
									<Download size={14} />
									<span>Tải ảnh</span>
								</button>
							)}
							{activeTab === "video" &&
								videoSourceMode === "dvr" &&
								hasCameraVideo && (
									<button
										type="button"
										className="inc-evidence-footer-btn"
										onClick={handleCaptureVideoFrame}
										title="Chụp và tải khung hình hiện tại từ video"
									>
										<CameraIcon size={14} />
										<span>Chụp khung hình</span>
									</button>
								)}
							{activeTab === "video" &&
								videoSourceMode === "archive" &&
								matchedRecording && (
									<button
										type="button"
										className="inc-evidence-footer-btn"
										onClick={handleDownloadArchiveVideo}
										title="Tải video lưu trữ"
									>
										<Download size={14} />
										<span>Tải video</span>
									</button>
								)}
						</div>

						<div className="inc-evidence-footer-right">
							{hasCameraVideo && (
								<button
									type="button"
									className="inc-evidence-footer-btn inc-evidence-footer-btn--archive"
									onClick={handleOpenArchivePage}
									title="Mở Kho lưu trữ ghi hình đã lọc theo camera và ngày xảy ra sự cố"
								>
									<ExternalLink size={14} />
									<span>Mở kho ghi hình</span>
								</button>
							)}
							<button
								type="button"
								className="inc-evidence-footer-btn"
								onClick={() => onClose?.()}
							>
								Đóng
							</button>
						</div>
					</div>
				</div>
			</div>

			{isZoomed && resolvedImageUrl && (
				<div
					className="inc-evidence-lightbox-backdrop"
					onClick={() => setIsZoomed(false)}
					role="dialog"
					aria-modal="true"
					aria-label="Xem phóng to ảnh bằng chứng"
				>
					<button
						type="button"
						className="inc-evidence-lightbox-close"
						onClick={() => setIsZoomed(false)}
						title="Thu nhỏ (ESC)"
						aria-label="Đóng xem phóng to"
					>
						<X size={20} />
					</button>
					<img
						src={resolvedImageUrl}
						alt="Ảnh bằng chứng phóng to"
						className="inc-evidence-lightbox-img"
						onClick={(e) => e.stopPropagation()}
					/>
				</div>
			)}
		</>
	);
}
