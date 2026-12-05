import React, {
	useEffect,
	useRef,
	useState,
	useImperativeHandle,
	forwardRef,
	useCallback,
	useMemo,
} from "react";
import {
	Play,
	Pause,
	RotateCcw,
	RotateCw,
	Radio,
	ShieldAlert,
	Flame,
	Info,
} from "lucide-react";
import {
	buildDirectDvrStreamUrl,
	buildDvrStreamUrl,
	fetchDirectDvrSegments,
	fetchDvrSegments,
	getAnnotatedStreamToken,
	toggleCloudRelay,
} from "../../services/cameraService";
import {
	computeDvrWindow,
	computeRecordedIntervalsPercent,
	formatClockTime,
	formatRelativeBehindLive,
	mapAlertsToScrubberMarkers,
	resolvePlaybackSeekTarget,
} from "../../utils/dvrTimeline";
import {
	formatWhepHttpError,
	hasDecodedVideoFrame,
	resolveWhepFailureTransition,
} from "../../utils/webrtcState";
import "../../styles/WebRtcPlayer.css";

const ENV_CLOUD_WHEP_BASE = import.meta.env.VITE_CLOUD_WHEP_BASE_URL || "";
const ENV_MEDIAMTX_WHEP_BASE =
	import.meta.env.VITE_MEDIAMTX_WHEP_BASE_URL || "";
const ENV_MEDIAMTX_PLAYBACK_BASE =
	import.meta.env.VITE_MEDIAMTX_PLAYBACK_URL || "";
const ENV_AI_STREAM_BASE = import.meta.env.VITE_AI_STREAM_BASE_URL || "";

/**
 * Suy ra URL MediaMTX Playback (:9996) cục bộ khi Backend chạy trên Cloud không gọi được về 127.0.0.1:9996.
 */
function resolveDirectPlaybackBase(hostProp) {
	if (ENV_MEDIAMTX_PLAYBACK_BASE) {
		return ENV_MEDIAMTX_PLAYBACK_BASE.trim().replace(/\/+$/, "");
	}
	const rawBase = (
		ENV_CLOUD_WHEP_BASE ||
		ENV_MEDIAMTX_WHEP_BASE ||
		hostProp ||
		"localhost:8889"
	)
		.trim()
		.replace(/\/+$/, "");
	if (!rawBase) return null;

	const withProto = /^https?:\/\//i.test(rawBase) ? rawBase : `http://${rawBase}`;
	try {
		const parsed = new URL(withProto);
		const isLoopback = /^(localhost|127\.0\.0\.1)$/i.test(parsed.hostname);
		if (!isLoopback && parsed.protocol === "https:") {
			return null;
		}
		parsed.port = "9996";
		parsed.pathname = "";
		parsed.search = "";
		parsed.hash = "";
		return parsed.toString().replace(/\/+$/, "");
	} catch {
		return null;
	}
}

/**
 * Chuẩn hóa URL WHEP hỗ trợ Dual-Endpoint (Local LAN HTTP hoặc Cloud HTTPS Relay không lỗi Mixed Content).
 */
function resolveWhepEndpoint(hostProp, streamPath) {
	const cleanPath = String(streamPath || "").replace(/^\/+|\/+$/g, "");
	if (!cleanPath) {
		return "";
	}
	const rawBase = (
		ENV_CLOUD_WHEP_BASE ||
		ENV_MEDIAMTX_WHEP_BASE ||
		hostProp ||
		"localhost:8889"
	)
		.trim()
		.replace(/\/+$/, "");

	if (rawBase.endsWith("/whep")) {
		return rawBase;
	}
	if (/^https?:\/\//i.test(rawBase)) {
		return `${rawBase}/${cleanPath}/whep`;
	}
	const isHttpsPage =
		typeof window !== "undefined" && window.location?.protocol === "https:";
	const isLoopback = /^(localhost|127\.0\.0\.1)(:\d+)?$/i.test(rawBase);
	const protocol = isHttpsPage && !isLoopback ? "https://" : "http://";
	return `${protocol}${rawBase}/${cleanPath}/whep`;
}

/**
 * URL luồng live-annotated của AI. Bắt buộc kèm token ngắn hạn do backend cấp
 * (POST /api/cameras/{cameraCode}/annotated-stream-token); AI từ chối nếu thiếu/sai token.
 */
function resolveAiStreamUrl(aiHostProp, cameraCode, streamToken) {
	const rawAi = (ENV_AI_STREAM_BASE || aiHostProp || "localhost:8000")
		.trim()
		.replace(/\/+$/, "");
	const base = /^https?:\/\//i.test(rawAi)
		? rawAi
		: typeof window !== "undefined" &&
			  window.location?.protocol === "https:" &&
			  !/^(localhost|127\.0\.0\.1)(:\d+)?$/i.test(rawAi)
			? `https://${rawAi}`
			: `http://${rawAi}`;
	return `${base}/api/v1/stream/live-annotated?camera_code=${encodeURIComponent(cameraCode)}&token=${encodeURIComponent(streamToken)}`;
}

/**
 * WebRtcPlayer: Trình phát luồng video YouTube-Live Style DVR Player (Live WebRTC WHEP + MediaMTX Playback fMP4).
 * Cho phép xem trực tiếp, kéo thanh tua xem lại bất kỳ thời điểm nào, và hiển thị chấm đỏ cảnh báo theo thời gian thực.
 */
const WebRtcPlayer = forwardRef(function WebRtcPlayer(
	{
		streamPath = "",
		cameraCode = "",
		cameraName = "",
		displayLabel = null,
		floorCode = "",
		cameraSubLabel = "",
		aiModeLabel = null,
		incidentCount = 0,
		incidentSeverityClass = "severity-warning",
		alwaysShowDvr = false,
		resolution = null,
		fps = null,
		isRecording = false,
		showLiveTag = false,
		showRecTag = false,
		host = "localhost:8889",
		aiHost = typeof window !== "undefined" && window.location.hostname
			? `${window.location.hostname}:8000`
			: "localhost:8000",
		enableTrackingToggle = true,
		enableDvrToggle = true,
		enableDvr = true,
		alerts = [],
		initialSeekTimeMs = null,
		focusedAlertId = null,
		compactScrubber = false,
		autoPlay = true,
		muted = true,
		enabled = true,
		onStatusChange = null,
		onToggleMaximize = null,
		onAlertMarkerClick = null,
	},
	ref,
) {
	const videoRef = useRef(null);
	const dvrVideoRef = useRef(null);
	const pcRef = useRef(null);
	const scrubberTrackRef = useRef(null);
	const sessionStartRef = useRef(Date.now());
	const dvrTokenRef = useRef({ token: null, expiresAt: 0 });
	const seekSeqRef = useRef(0);
	const lastAutoSeekMsRef = useRef(null);
	const scrubCleanupRef = useRef(null);
	const playbackNoticeTimerRef = useRef(null);

	useEffect(() => {
		return () => {
			if (scrubCleanupRef.current) {
				scrubCleanupRef.current();
				scrubCleanupRef.current = null;
			}
			if (playbackNoticeTimerRef.current) {
				clearTimeout(playbackNoticeTimerRef.current);
				playbackNoticeTimerRef.current = null;
			}
		};
	}, []);

	const initialIsPlayback =
		Number.isFinite(Number(initialSeekTimeMs)) && Number(initialSeekTimeMs) > 0;
	const [mode, setMode] = useState(initialIsPlayback ? "playback" : "live");
	const [showDvrBar, setShowDvrBar] = useState(
		Boolean(initialIsPlayback || (!enableDvrToggle && alwaysShowDvr)),
	);
	const [status, setStatus] = useState(enabled ? "connecting" : "offline");
	const [errorMsg, setErrorMsg] = useState("");
	const [showTracking, setShowTracking] = useState(false);
	const [trackingError, setTrackingError] = useState(false);
	const [streamToken, setStreamToken] = useState(null);
	const [tokenLoading, setTokenLoading] = useState(false);
	const [tokenRetryTrigger, setTokenRetryTrigger] = useState(0);

	// DVR Timeline state
	const [segments, setSegments] = useState([]);
	const [resolvedStreamPath, setResolvedStreamPath] = useState(null);
	const [clockOffsetMs, setClockOffsetMs] = useState(0);
	const [nowTickMs, setNowTickMs] = useState(() => Date.now());
	const [playbackRate, setPlaybackRate] = useState(1);
	const [isScrubbing, setIsScrubbing] = useState(false);
	const [scrubPreviewMs, setScrubPreviewMs] = useState(null);
	const [hoveredMarker, setHoveredMarker] = useState(null);
	const [playbackNotice, setPlaybackNotice] = useState("");
	const [dvrPlayback, setDvrPlayback] = useState({
		anchorMs: initialIsPlayback ? Number(initialSeekTimeMs) : 0,
		srcUrl: "",
		playheadSec: 0,
		isPaused: false,
		isBuffering: false,
		errorMsg: "",
		seq: 0,
	});

	const [connectAttempt, setConnectAttempt] = useState(0);
	const [isPortraitVideo, setIsPortraitVideo] = useState(false);
	const consecutiveFailuresRef = useRef(0);
	const hadLiveFrameRef = useRef(false);
	const directPlaybackBaseRef = useRef(null);

	const displayCamCode = String(cameraCode || streamPath || "")
		.trim()
		.toUpperCase();
	const displayCamName = cameraName || "Camera quan sát";

	useImperativeHandle(ref, () => ({
		captureFrame: () => {
			const activeEl =
				mode === "playback" ? dvrVideoRef.current : videoRef.current;
			if (!activeEl || activeEl.videoWidth === 0) return null;
			const w = activeEl.videoWidth || 1920;
			const h = activeEl.videoHeight || 1080;
			const canvas = document.createElement("canvas");
			canvas.width = w;
			canvas.height = h;
			const ctx = canvas.getContext("2d");
			ctx.drawImage(activeEl, 0, 0, w, h);
			try {
				return {
					base64: canvas.toDataURL("image/jpeg", 0.95),
					width: w,
					height: h,
				};
			} catch {
				return null;
			}
		},
		getVideoElement: () =>
			mode === "playback" ? dvrVideoRef.current : videoRef.current,
		getStatus: () => (mode === "playback" ? "playback" : status),
		isTrackingActive: () => showTracking,
		toggleTracking: (val) =>
			setShowTracking(val !== undefined ? val : (p) => !p),
		seekToTimestamp: (ms) => seekToTimestampRef.current?.(ms),
		jumpToLive: () => jumpToLiveRef.current?.(),
		togglePause: () => togglePlaybackPauseRef.current?.(),
		nudgeSeconds: (deltaSec) => nudgeSecondsRef.current?.(deltaSec),
	}));

	useEffect(() => {
		consecutiveFailuresRef.current = 0;
		hadLiveFrameRef.current = false;
		setConnectAttempt(0);
		setTrackingError(false);
		setStreamToken(null);
		dvrTokenRef.current = { token: null, expiresAt: 0 };
		directPlaybackBaseRef.current = null;
	}, [streamPath, host, cameraCode, enabled]);

	const ensureDvrToken = useCallback(async () => {
		if (!displayCamCode) {
			throw new Error("Thiếu mã camera để xác thực DVR stream");
		}
		const cached = dvrTokenRef.current;
		if (
			cached?.token &&
			Number(cached.expiresAt) * 1000 > Date.now() + 10_000
		) {
			return cached.token;
		}
		const res = await getAnnotatedStreamToken(displayCamCode);
		if (!res?.token) {
			throw new Error("Không thể cấp token xác thực DVR stream");
		}
		dvrTokenRef.current = {
			token: res.token,
			expiresAt: res.expiresAt || Math.floor(Date.now() / 1000) + 120,
		};
		return res.token;
	}, [displayCamCode]);

	const refreshDvrSegments = useCallback(async () => {
		if (!enabled || !enableDvr || !displayCamCode) return [];
		let backendHadSegments = false;
		try {
			const reqStartMs = Date.now();
			const data = await fetchDvrSegments(displayCamCode);
			const reqEndMs = Date.now();
			if (data && typeof data === "object") {
				if (Number.isFinite(data.serverNowMs)) {
					const rttMs = Math.max(0, reqEndMs - reqStartMs);
					if (rttMs < 5000) {
						setClockOffsetMs(data.serverNowMs - (reqStartMs + rttMs / 2));
					} else {
						setClockOffsetMs(data.serverNowMs - reqEndMs);
					}
				}
				if (data.streamPath) {
					setResolvedStreamPath(data.streamPath);
				}
				const list = Array.isArray(data.segments) ? data.segments : [];
				if (list.length > 0) {
					backendHadSegments = true;
					directPlaybackBaseRef.current = null;
					setSegments(list);
					return list;
				}
			}
		} catch {
			// Bỏ qua lỗi polling thoáng qua để thử fallback sang MediaMTX Playback cục bộ
		}

		if (!backendHadSegments) {
			const directBase = resolveDirectPlaybackBase(host);
			if (directBase) {
				try {
					const token = await ensureDvrToken();
					const directRes = await fetchDirectDvrSegments(
						directBase,
						streamPath || displayCamCode,
						token,
					);
					if (directRes.segments.length > 0) {
						directPlaybackBaseRef.current = directBase;
						if (directRes.streamPath) {
							setResolvedStreamPath(directRes.streamPath);
						}
						setSegments(directRes.segments);
						return directRes.segments;
					}
				} catch {
					// Bỏ qua lỗi nếu MediaMTX local chưa có đoạn ghi hoặc chưa bật
				}
			}
		}

		setSegments([]);
		return [];
	}, [displayCamCode, enabled, enableDvr, ensureDvrToken, host, streamPath]);

	// Poll danh sách DVR segments mỗi 10s
	useEffect(() => {
		if (!enabled || !enableDvr) return undefined;
		refreshDvrSegments();
		const id = setInterval(refreshDvrSegments, 10_000);
		return () => clearInterval(id);
	}, [enabled, enableDvr, refreshDvrSegments]);

	// Đồng hồ tick mỗi 1s để thanh scrubber LIVE tịnh tiến mượt theo thời gian thực (chỉ chạy khi luồng bật)
	useEffect(() => {
		if (!enabled) return undefined;
		const timer = setInterval(() => {
			setNowTickMs(Date.now());
		}, 1000);
		return () => clearInterval(timer);
	}, [enabled]);

	const liveNowMs = nowTickMs + clockOffsetMs;
	const liveClock = useMemo(() => formatClockTime(liveNowMs), [liveNowMs]);

	const showPlaybackNotice = useCallback((msg) => {
		setPlaybackNotice(msg || "");
		if (playbackNoticeTimerRef.current) {
			clearTimeout(playbackNoticeTimerRef.current);
		}
		if (msg) {
			playbackNoticeTimerRef.current = setTimeout(() => {
				playbackNoticeTimerRef.current = null;
				setPlaybackNotice("");
			}, 4500);
		}
	}, []);

	const jumpToLive = useCallback(() => {
		seekSeqRef.current += 1;
		setShowTracking(false);
		setMode("live");
		showPlaybackNotice("");
		setDvrPlayback({
			anchorMs: 0,
			srcUrl: "",
			playheadSec: 0,
			isPaused: false,
			isBuffering: false,
			errorMsg: "",
			seq: seekSeqRef.current,
		});
		if (dvrVideoRef.current) {
			try {
				dvrVideoRef.current.pause();
				dvrVideoRef.current.removeAttribute("src");
				dvrVideoRef.current.load();
			} catch {
				// ignore
			}
		}
	}, []);

	const seekToTimestamp = useCallback(
		async (requestedMs) => {
			if (!enableDvr || !Number.isFinite(requestedMs) || requestedMs <= 0)
				return;
			const seq = ++seekSeqRef.current;
			let currentLiveMs = Date.now() + clockOffsetMs;

			if (requestedMs >= currentLiveMs - 2500) {
				jumpToLive();
				return;
			}

			// Nếu state segments chưa có hoặc không phủ mốc vừa bấm, làm mới ngay từ Backend trước khi quyết định
			const hasDirectCoverage =
				Array.isArray(segments) &&
				segments.some(
					(s) =>
						Number.isFinite(s?.startMs) &&
						Number.isFinite(s?.endMs) &&
						requestedMs >= s.startMs &&
						requestedMs <= s.endMs,
				);
			let activeSegments = segments;
			if (!hasDirectCoverage) {
				const fresh = await refreshDvrSegments();
				if (seekSeqRef.current !== seq) return;
				if (Array.isArray(fresh) && fresh.length > 0) {
					activeSegments = fresh;
				}
				currentLiveMs = Date.now() + clockOffsetMs;
			}

			const resolution = resolvePlaybackSeekTarget({
				requestedMs,
				segments: activeSegments,
				liveNowMs: currentLiveMs,
			});

			if (resolution.action === "live") {
				jumpToLive();
				return;
			}

			if (resolution.action === "unavailable") {
				setShowTracking(false);
				setMode("playback");
				setDvrPlayback((prev) => ({
					...prev,
					anchorMs: requestedMs,
					srcUrl: "",
					playheadSec: 0,
					isPaused: true,
					isBuffering: false,
					errorMsg: resolution.reason,
					seq,
				}));
				return;
			}

			const effectiveRequestedMs = resolution.targetMs;
			if (resolution.snapped && resolution.notice) {
				showPlaybackNotice(resolution.notice);
			}

			// Kiểm tra nếu video xem lại đang mở đã buffer sẵn khoảng sought này -> tua nội bộ ngay tức thì
			const dvrEl = dvrVideoRef.current;
			if (
				mode === "playback" &&
				dvrEl &&
				dvrPlayback.srcUrl &&
				dvrPlayback.anchorMs > 0
			) {
				const offsetSec = (effectiveRequestedMs - dvrPlayback.anchorMs) / 1000;
				if (offsetSec >= 0 && dvrEl.seekable && dvrEl.seekable.length > 0) {
					for (let i = 0; i < dvrEl.seekable.length; i += 1) {
						if (
							offsetSec >= dvrEl.seekable.start(i) &&
							offsetSec <= dvrEl.seekable.end(i)
						) {
							dvrEl.currentTime = offsetSec;
							setDvrPlayback((prev) => ({
								...prev,
								playheadSec: offsetSec,
								isBuffering: false,
								errorMsg: "",
							}));
							if (dvrEl.paused) {
								dvrEl.play().catch(() => {});
							}
							return;
						}
					}
				}
			}

			setShowTracking(false);
			setMode("playback");
			setDvrPlayback((prev) => ({
				...prev,
				anchorMs: effectiveRequestedMs,
				playheadSec: 0,
				isPaused: false,
				isBuffering: true,
				errorMsg: "",
				seq,
			}));

			try {
				const token = await ensureDvrToken();
				if (seekSeqRef.current !== seq) return;
				const sliceDurationSec = Math.min(
					600,
					Math.max(
						30,
						Math.ceil((currentLiveMs - effectiveRequestedMs) / 1000) + 15,
					),
				);
				const directBase = directPlaybackBaseRef.current;
				const srcUrl = directBase
					? buildDirectDvrStreamUrl(directBase, {
							path:
								resolvedStreamPath ||
								String(streamPath || displayCamCode)
									.trim()
									.toLowerCase(),
							startMs: effectiveRequestedMs,
							durationSec: sliceDurationSec,
							token,
						})
					: buildDvrStreamUrl(displayCamCode, {
							startMs: effectiveRequestedMs,
							durationSec: sliceDurationSec,
							path: resolvedStreamPath,
							token,
						});
				setDvrPlayback({
					anchorMs: effectiveRequestedMs,
					srcUrl,
					playheadSec: 0,
					isPaused: false,
					isBuffering: true,
					errorMsg: "",
					seq,
				});
			} catch (err) {
				if (seekSeqRef.current !== seq) return;
				setDvrPlayback((prev) => ({
					...prev,
					isBuffering: false,
					errorMsg:
						err?.message || "Không thể mở đoạn phát lại, vui lòng thử lại.",
				}));
			}
		},
		[
			clockOffsetMs,
			displayCamCode,
			dvrPlayback.anchorMs,
			dvrPlayback.srcUrl,
			enableDvr,
			ensureDvrToken,
			jumpToLive,
			mode,
			refreshDvrSegments,
			resolvedStreamPath,
			segments,
			showPlaybackNotice,
		],
	);

	const seekToTimestampRef = useRef(seekToTimestamp);
	seekToTimestampRef.current = seekToTimestamp;
	const jumpToLiveRef = useRef(jumpToLive);
	jumpToLiveRef.current = jumpToLive;

	// Tự động mở đúng mốc thời gian khi component được mount với initialSeekTimeMs (VD: Modal Bằng chứng)
	useEffect(() => {
		const target = Number(initialSeekTimeMs);
		if (enabled && enableDvr && Number.isFinite(target) && target > 0) {
			if (lastAutoSeekMsRef.current !== target) {
				lastAutoSeekMsRef.current = target;
				seekToTimestamp(target);
			}
		}
		// eslint-disable-next-line react-hooks/exhaustive-deps
	}, [initialSeekTimeMs, displayCamCode, enabled, enableDvr]);

	// Tự động xin token xác thực ngắn hạn trước khi mở luồng Live-Annotated AI Tracking
	useEffect(() => {
		if (!showTracking) {
			setStreamToken(null);
			setTrackingError(false);
			return;
		}

		let isMounted = true;
		const targetCode = String(cameraCode || streamPath || "").trim();
		if (!targetCode) {
			setStreamToken(null);
			setTokenLoading(false);
			setTrackingError(true);
			return undefined;
		}
		setTokenLoading(true);
		setTrackingError(false);

		getAnnotatedStreamToken(targetCode)
			.then((res) => {
				if (!isMounted) return;
				if (res && res.token) {
					setStreamToken(res.token);
				} else {
					setTrackingError(true);
				}
			})
			.catch(() => {
				if (!isMounted) return;
				setTrackingError(true);
			})
			.finally(() => {
				if (isMounted) setTokenLoading(false);
			});

		return () => {
			isMounted = false;
		};
	}, [showTracking, cameraCode, streamPath, tokenRetryTrigger]);

	const handleToggleTracking = (e) => {
		if (e) e.stopPropagation();
		if (!enabled) return;
		if (mode === "playback") {
			jumpToLive();
		}
		setTrackingError(false);
		setShowTracking((prev) => !prev);
	};

	const handleToggleDvrBar = (e) => {
		if (e) e.stopPropagation();
		setShowDvrBar((prev) => {
			const next = !prev;
			if (!next && mode === "playback") {
				jumpToLive();
			}
			return next;
		});
	};

	// Tự động kích hoạt On-Demand Cloud Relay qua MQTT khi triển khai trên Cloud HTTPS
	useEffect(() => {
		if (!enabled || !ENV_CLOUD_WHEP_BASE || !displayCamCode) return undefined;
		toggleCloudRelay(displayCamCode, true).catch(() => {});
		return () => {
			toggleCloudRelay(displayCamCode, false).catch(() => {});
		};
	}, [displayCamCode, enabled]);

	// Kết nối WebRTC WHEP chỉ chạy khi đang ở chế độ LIVE
	useEffect(() => {
		const releaseVideoStream = () => {
			const videoEl = videoRef.current;
			if (!videoEl) return;
			const currentStream = videoEl.srcObject;
			if (currentStream && typeof currentStream.getTracks === "function") {
				currentStream.getTracks().forEach((track) => {
					try {
						track.onended = null;
						track.stop();
					} catch {
						// Bỏ qua nếu track đã giải phóng
					}
				});
			}
			videoEl.srcObject = null;
		};

		if (!enabled || mode !== "live") {
			releaseVideoStream();
			if (!enabled) {
				setStatus("offline");
				setErrorMsg("");
				if (onStatusChange) onStatusChange("offline");
			}
			return undefined;
		}

		let isMounted = true;
		let peerConnection = null;
		let activeTrack = null;
		let retryTimerId = null;
		let frameWatchdogTimerId = null;
		const abortController = new AbortController();

		const clearTimers = () => {
			if (retryTimerId) {
				clearTimeout(retryTimerId);
				retryTimerId = null;
			}
			if (frameWatchdogTimerId) {
				clearTimeout(frameWatchdogTimerId);
				frameWatchdogTimerId = null;
			}
		};

		const markLiveIfDecoded = () => {
			if (!isMounted) return false;
			if (!hasDecodedVideoFrame(videoRef.current)) return false;
			clearTimers();
			consecutiveFailuresRef.current = 0;
			hadLiveFrameRef.current = true;
			setErrorMsg("");
			setStatus("live");
			if (onStatusChange) onStatusChange("live");
			return true;
		};

		const scheduleReconnect = (reasonMessage) => {
			if (!isMounted || retryTimerId) return;
			clearTimers();
			const transition = resolveWhepFailureTransition({
				consecutiveFailures: consecutiveFailuresRef.current,
				hadLiveFrame: hadLiveFrameRef.current,
			});
			consecutiveFailuresRef.current = transition.nextFailures;
			setStatus(transition.status);
			setErrorMsg(reasonMessage || "Mất kết nối luồng video");
			if (onStatusChange) onStatusChange(transition.status);
			retryTimerId = setTimeout(() => {
				retryTimerId = null;
				if (isMounted) {
					setConnectAttempt((prev) => prev + 1);
				}
			}, transition.retryDelayMs);
		};

		async function startWebRTC() {
			if (consecutiveFailuresRef.current === 0 && !hadLiveFrameRef.current) {
				setStatus("connecting");
			}

			try {
				peerConnection = new RTCPeerConnection({
					iceServers: [
						{ urls: "stun:stun.l.google.com:19302" },
						{ urls: "stun:stun1.l.google.com:19302" },
					],
				});
				pcRef.current = peerConnection;

				peerConnection.addTransceiver("video", { direction: "recvonly" });

				peerConnection.ontrack = (event) => {
					if (!isMounted) return;
					if (event.track) {
						activeTrack = event.track;
						event.track.onended = () => {
							scheduleReconnect("Nguồn phát video từ camera vừa ngừng truyền");
						};
					}
					if (videoRef.current) {
						if (event.streams && event.streams[0]) {
							videoRef.current.srcObject = event.streams[0];
						} else if (event.track) {
							videoRef.current.srcObject = new MediaStream([event.track]);
						}
						const playPromise = videoRef.current.play();
						if (playPromise !== undefined) {
							playPromise
								.then(() => {
									markLiveIfDecoded();
								})
								.catch((e) => {
									console.debug("Tự động phát video đang chờ sẵn:", e);
								});
						}
					}
				};

				const startNoFrameWatchdog = () => {
					if (frameWatchdogTimerId || !isMounted) return;
					frameWatchdogTimerId = setTimeout(() => {
						frameWatchdogTimerId = null;
						if (!isMounted) return;
						if (!hasDecodedVideoFrame(videoRef.current)) {
							scheduleReconnect(
								"Đã kết nối WebRTC nhưng chưa giải mã được khung hình (kiểm tra codec H.264)",
							);
						} else {
							markLiveIfDecoded();
						}
					}, 5000);
				};

				peerConnection.onconnectionstatechange = () => {
					if (!isMounted) return;
					const state = peerConnection.connectionState;
					if (state === "connected") {
						if (!markLiveIfDecoded()) {
							startNoFrameWatchdog();
						}
					} else if (
						state === "disconnected" ||
						state === "failed" ||
						state === "closed"
					) {
						scheduleReconnect("Kết nối WebRTC tới MediaMTX bị gián đoạn");
					}
				};

				peerConnection.oniceconnectionstatechange = () => {
					if (!isMounted) return;
					if (peerConnection.iceConnectionState === "failed") {
						scheduleReconnect(
							"Không thể thiết lập kết nối mạng WebRTC (ICE failed)",
						);
					}
				};

				const offer = await peerConnection.createOffer();
				await peerConnection.setLocalDescription(offer);

				const targetCode = String(cameraCode || streamPath || "").trim();
				const effectiveStreamPath =
					streamPath || targetCode.toLowerCase().replace(/[^a-z0-9_-]/g, "");
				const baseWhepUrl = resolveWhepEndpoint(host, effectiveStreamPath);
				if (!targetCode || !baseWhepUrl) {
					throw new Error("Thiếu mã camera để kết nối luồng video");
				}
				const tokenRes = await getAnnotatedStreamToken(targetCode);
				if (!isMounted) return;
				if (!tokenRes || !tokenRes.token) {
					throw new Error("Không thể cấp token xác thực luồng WebRTC");
				}
				dvrTokenRef.current = {
					token: tokenRes.token,
					expiresAt: tokenRes.expiresAt || Math.floor(Date.now() / 1000) + 120,
				};

				const sep = baseWhepUrl.includes("?") ? "&" : "?";
				const whepUrl = `${baseWhepUrl}${sep}token=${encodeURIComponent(tokenRes.token)}`;
				const response = await fetch(whepUrl, {
					method: "POST",
					headers: {
						"Content-Type": "application/sdp",
					},
					body: offer.sdp,
					signal: abortController.signal,
				});

				if (!response.ok) {
					const errText = await response.text().catch(() => "");
					throw new Error(formatWhepHttpError(response.status, errText));
				}

				const answerSdp = await response.text();
				if (!isMounted) return;
				await peerConnection.setRemoteDescription({
					type: "answer",
					sdp: answerSdp,
				});
			} catch (err) {
				if (err?.name === "AbortError" || !isMounted) return;
				scheduleReconnect(err?.message || "Mất kết nối luồng video");
			}
		}

		startWebRTC();

		return () => {
			isMounted = false;
			clearTimers();
			abortController.abort();
			if (activeTrack) {
				activeTrack.onended = null;
				activeTrack = null;
			}
			if (peerConnection) {
				peerConnection.ontrack = null;
				peerConnection.onconnectionstatechange = null;
				peerConnection.oniceconnectionstatechange = null;
				peerConnection.close();
				if (pcRef.current === peerConnection) {
					pcRef.current = null;
				}
			}
			releaseVideoStream();
		};
	}, [streamPath, cameraCode, host, connectAttempt, enabled, mode]);

	const handleVideoReady = () => {
		if (mode !== "live") return;
		if (!hasDecodedVideoFrame(videoRef.current)) return;
		consecutiveFailuresRef.current = 0;
		hadLiveFrameRef.current = true;
		setErrorMsg("");
		setStatus("live");
		if (onStatusChange) onStatusChange("live");
	};

	// Timeline window & markers calculation
	const timeline = useMemo(
		() =>
			computeDvrWindow({
				segments,
				alerts,
				liveNowMs,
				sessionStartMs: sessionStartRef.current,
				initialSeekTimeMs,
			}),
		[segments, alerts, liveNowMs, initialSeekTimeMs],
	);

	const alertMarkers = useMemo(
		() =>
			mapAlertsToScrubberMarkers({
				alerts,
				windowStartMs: timeline.windowStartMs,
				windowEndMs: timeline.windowEndMs,
				liveNowMs,
				focusedAlertId,
			}),
		[
			alerts,
			timeline.windowStartMs,
			timeline.windowEndMs,
			liveNowMs,
			focusedAlertId,
		],
	);

	const recordedIntervals = useMemo(
		() =>
			computeRecordedIntervalsPercent({
				segments,
				windowStartMs: timeline.windowStartMs,
				windowEndMs: timeline.windowEndMs,
			}),
		[segments, timeline.windowStartMs, timeline.windowEndMs],
	);

	const playheadMs = useMemo(() => {
		if (isScrubbing && Number.isFinite(scrubPreviewMs)) {
			return scrubPreviewMs;
		}
		if (mode === "live") {
			return timeline.windowEndMs;
		}
		const computed =
			dvrPlayback.anchorMs + (Number(dvrPlayback.playheadSec) || 0) * 1000;
		return Math.min(
			timeline.windowEndMs,
			Math.max(timeline.windowStartMs, computed),
		);
	}, [
		isScrubbing,
		scrubPreviewMs,
		mode,
		timeline.windowEndMs,
		timeline.windowStartMs,
		dvrPlayback.anchorMs,
		dvrPlayback.playheadSec,
	]);

	const progressPercent = useMemo(() => {
		if (mode === "live" && !isScrubbing) return 100;
		return Math.min(
			100,
			Math.max(
				0,
				((playheadMs - timeline.windowStartMs) / timeline.spanMs) * 100,
			),
		);
	}, [mode, isScrubbing, playheadMs, timeline.windowStartMs, timeline.spanMs]);

	const calcMsFromPointerEvent = (e) => {
		const rect = scrubberTrackRef.current?.getBoundingClientRect();
		if (!rect || rect.width <= 0) return liveNowMs;
		const clientX = e.touches?.[0]?.clientX ?? e.clientX ?? 0;
		const ratio = Math.min(1, Math.max(0, (clientX - rect.left) / rect.width));
		return Math.round(timeline.windowStartMs + ratio * timeline.spanMs);
	};

	const handleTrackMouseMove = (e) => {
		const hoverMs = calcMsFromPointerEvent(e);
		setScrubPreviewMs(isScrubbing ? hoverMs : null);
	};

	const handleTrackPointerDown = (e) => {
		e.stopPropagation();
		if (scrubCleanupRef.current) {
			scrubCleanupRef.current();
		}
		const targetMs = calcMsFromPointerEvent(e);
		setIsScrubbing(true);
		setScrubPreviewMs(targetMs);

		const onMove = (moveEvt) => {
			setScrubPreviewMs(calcMsFromPointerEvent(moveEvt));
		};
		const cleanupListeners = () => {
			window.removeEventListener("mousemove", onMove);
			window.removeEventListener("mouseup", onUp);
			window.removeEventListener("touchmove", onMove);
			window.removeEventListener("touchend", onUp);
			if (scrubCleanupRef.current === cleanupListeners) {
				scrubCleanupRef.current = null;
			}
		};
		const onUp = (upEvt) => {
			cleanupListeners();
			const finalMs = calcMsFromPointerEvent(upEvt);
			setIsScrubbing(false);
			setScrubPreviewMs(null);
			seekToTimestamp(finalMs);
		};
		scrubCleanupRef.current = cleanupListeners;
		window.addEventListener("mousemove", onMove);
		window.addEventListener("mouseup", onUp);
		window.addEventListener("touchmove", onMove);
		window.addEventListener("touchend", onUp);
	};

	const togglePlaybackPause = (e) => {
		if (e) e.stopPropagation();
		if (mode === "live") {
			// Tạm dừng từ LIVE -> neo ngay tại ~3 giây trước LIVE để người dùng xem tiếp từ điểm đó
			seekToTimestamp(Math.max(timeline.windowStartMs, liveNowMs - 3000));
			return;
		}
		const el = dvrVideoRef.current;
		if (!el) return;
		if (el.paused) {
			el.play().catch(() => {});
			setDvrPlayback((p) => ({ ...p, isPaused: false }));
		} else {
			el.pause();
			setDvrPlayback((p) => ({ ...p, isPaused: true }));
		}
	};

	const nudgeSeconds = (deltaSec, e) => {
		if (e) e.stopPropagation();
		const baseMs = mode === "live" ? liveNowMs : playheadMs;
		seekToTimestamp(Math.max(timeline.windowStartMs, baseMs + deltaSec * 1000));
	};

	const togglePlaybackPauseRef = useRef(null);
	togglePlaybackPauseRef.current = togglePlaybackPause;
	const nudgeSecondsRef = useRef(null);
	nudgeSecondsRef.current = nudgeSeconds;

	const cyclePlaybackRate = (e) => {
		if (e) e.stopPropagation();
		const rates = [1, 1.5, 2, 0.5];
		const nextRate = rates[(rates.indexOf(playbackRate) + 1) % rates.length];
		setPlaybackRate(nextRate);
		if (dvrVideoRef.current) {
			dvrVideoRef.current.playbackRate = nextRate;
		}
	};

	const focusedMarker = useMemo(
		() => alertMarkers.find((m) => m.isFocused) || null,
		[alertMarkers],
	);

	const showLiveBlackout = mode === "live" && status !== "live";
	const hasActiveDvrBar = enableDvr && (enabled || mode === "playback");
	const dvrVisible = Boolean(
		hasActiveDvrBar &&
		(showDvrBar || mode === "playback" || (!enableDvrToggle && alwaysShowDvr)),
	);

	return (
		<div
			className={`cctv-player-wrapper ${isPortraitVideo ? "is-portrait" : ""} ${showLiveBlackout ? "cctv-player--blackout" : ""} ${enableDvr ? "cctv-player--with-dvr" : ""}`}
		>
			{/* 1. Luồng WebRTC LIVE */}
			<video
				ref={videoRef}
				autoPlay={autoPlay}
				muted={muted}
				playsInline
				className={`cctv-video-element ${mode === "live" && status === "live" && !showTracking ? "active" : ""}`}
				style={{
					display: mode !== "live" || showTracking ? "none" : undefined,
				}}
				onPlaying={handleVideoReady}
				onLoadedData={handleVideoReady}
				onResize={(e) => {
					const el = e.currentTarget;
					if (el.videoWidth > 0 && el.videoHeight > 0) {
						setIsPortraitVideo(el.videoWidth < el.videoHeight * 0.95);
					}
					handleVideoReady();
				}}
			/>

			{/* 2. Luồng MediaMTX fMP4 DVR Playback */}
			{mode === "playback" && dvrPlayback.srcUrl && (
				<video
					ref={dvrVideoRef}
					key={`dvr-${dvrPlayback.seq}`}
					src={dvrPlayback.srcUrl}
					crossOrigin="anonymous"
					autoPlay
					muted={muted}
					playsInline
					preload="auto"
					className="cctv-video-element active"
					onLoadedMetadata={(e) => {
						const el = e.currentTarget;
						el.playbackRate = playbackRate;
						if (el.videoWidth > 0 && el.videoHeight > 0) {
							setIsPortraitVideo(el.videoWidth < el.videoHeight * 0.95);
						}
						setDvrPlayback((p) => ({ ...p, isBuffering: false, errorMsg: "" }));
					}}
					onPlaying={() => {
						setDvrPlayback((p) => ({
							...p,
							isPaused: false,
							isBuffering: false,
							errorMsg: "",
						}));
					}}
					onPause={() => {
						setDvrPlayback((p) => ({ ...p, isPaused: true }));
					}}
					onWaiting={() => {
						setDvrPlayback((p) => ({ ...p, isBuffering: true }));
					}}
					onTimeUpdate={(e) => {
						const ct = e.currentTarget?.currentTime || 0;
						setDvrPlayback((p) => ({
							...p,
							playheadSec: ct,
							isBuffering: false,
						}));
					}}
					onEnded={() => {
						const currentEndMs =
							dvrPlayback.anchorMs + (dvrPlayback.playheadSec || 0) * 1000;
						if (currentEndMs >= Date.now() + clockOffsetMs - 6000) {
							jumpToLive();
						} else {
							seekToTimestamp(currentEndMs + 500);
						}
					}}
					onError={() => {
						setDvrPlayback((p) => ({
							...p,
							isBuffering: false,
							errorMsg:
								"Đoạn video này đang được lưu hoặc camera vừa mới kết nối lại.",
						}));
					}}
				/>
			)}

			{/* 3. Luồng AI Tracking Annotation trực tiếp */}
			{mode === "live" &&
				showTracking &&
				streamToken &&
				!trackingError &&
				displayCamCode && (
					<img
						src={resolveAiStreamUrl(
							aiHost,
							String(cameraCode || streamPath || "").trim(),
							streamToken,
						)}
						alt={`AI Tracking ${displayCamCode}`}
						className="cctv-annotated-stream"
						onError={() => {
							setTrackingError(true);
						}}
						onLoad={() => {
							setTrackingError(false);
						}}
					/>
				)}

			{/* Overlay lỗi AI Tracking */}
			{mode === "live" &&
				showTracking &&
				(trackingError || (!tokenLoading && !streamToken)) && (
					<div className="cctv-tracking-error-overlay">
						<div className="cctv-tracking-error-box">
							<span className="cctv-tracking-error-title">
								⚠️ AI View Chưa Khả Dụng
							</span>
							<span className="cctv-tracking-error-desc">
								AI Service chưa chạy / mất kết nối
							</span>
							<div className="cctv-tracking-error-actions">
								<button
									type="button"
									onClick={(e) => {
										e.stopPropagation();
										setShowTracking(false);
										setTrackingError(false);
										setTokenRetryTrigger((prev) => prev + 1);
									}}
									className="cctv-tracking-return-btn"
								>
									Quay lại
								</button>
							</div>
						</div>
					</div>
				)}

			{/* Overlay trạng thái xem lại (Đang tải hoặc Chưa có bản ghi thân thiện, không che đen toàn khung) */}
			{mode === "playback" &&
				dvrPlayback.isBuffering &&
				!dvrPlayback.errorMsg && (
					<div className="dvr-status-overlay">
						<div className="dvr-buffering-pill">
							Đang tải bản ghi lúc {formatClockTime(dvrPlayback.anchorMs)}...
						</div>
					</div>
				)}

			{playbackNotice && (
				<div
					className="playback-notice-toast"
					onClick={(e) => e.stopPropagation()}
				>
					<Info size={13} />
					<span>{playbackNotice}</span>
				</div>
			)}

			{mode === "playback" && dvrPlayback.errorMsg && (
				<div
					className="playback-friendly-overlay"
					onClick={(e) => e.stopPropagation()}
				>
					<div className="playback-friendly-card">
						<div className="playback-friendly-title">
							<Info size={14} />
							<span>Chưa có bản ghi tại lúc này</span>
						</div>
						<div className="playback-friendly-desc">{dvrPlayback.errorMsg}</div>
						<div className="dvr-error-actions">
							<button
								type="button"
								className="dvr-action-pill dvr-action-pill--live"
								onClick={(e) => {
									e.stopPropagation();
									jumpToLive();
								}}
							>
								<Radio size={12} /> Về trực tiếp
							</button>
							{timeline.earliestRecordedMs && (
								<button
									type="button"
									className="dvr-action-pill"
									onClick={(e) => {
										e.stopPropagation();
										seekToTimestamp(timeline.earliestRecordedMs);
									}}
								>
									Từ đầu bản ghi ({formatClockTime(timeline.earliestRecordedMs)}
									)
								</button>
							)}
						</div>
					</div>
				</div>
			)}

			{/* Thanh OSD Phía Trên */}
			<div className="cctv-osd-top-bar">
				<div className="cctv-osd-top-left">
					<span
						className="cctv-spec-code"
						title={displayLabel || displayCamCode || "Không xác định"}
					>
						{displayLabel || displayCamCode || "Không xác định"}
					</span>
					{floorCode && (
						<span
							className="cctv-floor-badge"
							title={`Tầng ${floorCode === "G" ? "Trệt" : floorCode.replace(/^T/i, "")}`}
						>
							{floorCode}
						</span>
					)}
					{incidentCount > 0 && (
						<span className={`cctv-incident-pill ${incidentSeverityClass}`}>
							<Flame size={11} />
							<span>{incidentCount}</span>
						</span>
					)}
				</div>

				<div className="cctv-osd-top-right">
					{(enabled || mode === "playback") &&
						((isRecording && showRecTag) || aiModeLabel) && (
							<div className="cctv-indicator-group">
								{isRecording && showRecTag && (
									<span className="cctv-tag cctv-tag--rec">
										<span className="cctv-dot cctv-dot--red" />
										REC
									</span>
								)}

								{aiModeLabel && enabled && (
									<span className="cctv-tag cctv-tag--ai-mode">
										<span className="cctv-dot cctv-dot--green" />
										{aiModeLabel}
									</span>
								)}
							</div>
						)}

					{(enabled || mode === "playback") && (
						<span className="cctv-clock-text">
							{mode === "playback" ? formatClockTime(playheadMs) : liveClock}
						</span>
					)}

					{onToggleMaximize && (
						<button
							type="button"
							className="cctv-quick-expand-btn"
							onClick={(e) => {
								e.stopPropagation();
								onToggleMaximize();
							}}
							title="Phóng to chỉ xem camera này"
						>
							⛶
						</button>
					)}
				</div>
			</div>

			{/* Thanh Bottom cổ điển chỉ hiện khi tắt DVR */}
			{!enableDvr && (
				<div className="cctv-osd-bottom-bar">
					<div className="cctv-osd-bottom-left">
						<span className="cctv-spec-code">
							{displayCamCode || "Không xác định"}
						</span>
						{resolution && (
							<>
								<span className="cctv-spec-divider">•</span>
								<span className="cctv-spec-item">{resolution}</span>
							</>
						)}
						{fps && (
							<>
								<span className="cctv-spec-divider">•</span>
								<span className="cctv-spec-item">{fps}</span>
							</>
						)}
						{showTracking && streamToken && !trackingError && (
							<>
								<span className="cctv-spec-divider">•</span>
								<span className="cctv-ai-active-tag">AI LIVE OVERLAY</span>
							</>
						)}
					</div>
				</div>
			)}

			{/* Mã camera ở góc dưới trái & bộ toggle Bản ghi / AI View ở góc dưới phải */}
			{(cameraSubLabel ||
				((enabled || mode === "playback") &&
					((enableDvr && enableDvrToggle) || enableTrackingToggle))) && (
				<div
					className={`cctv-bottom-corners ${dvrVisible ? "is-above-dvr" : ""}`}
				>
					{cameraSubLabel ? (
						<span
							className="cctv-bottom-cam-label"
							title={cameraSubLabel}
						>
							{cameraSubLabel}
						</span>
					) : (
						<span />
					)}

					<div className="cctv-bottom-actions">
						{enableDvr &&
							enableDvrToggle &&
							(enabled || mode === "playback") && (
								<button
									type="button"
									className={`cctv-tag cctv-tag--dvr ${dvrVisible ? "active" : ""}`}
									onClick={handleToggleDvrBar}
									aria-pressed={dvrVisible}
									title={
										dvrVisible
											? "Ẩn thanh tua xem lại bản ghi (quay về chế độ Live gọn)"
											: "Mở thanh tua xem lại bản ghi DVR"
									}
								>
									<span
										className={`cctv-dot ${dvrVisible ? "cctv-dot--amber" : "cctv-dot--idle"}`}
									/>
									Rec View
								</button>
							)}

						{enableTrackingToggle && enabled && (
							<button
								type="button"
								className={`cctv-tag cctv-tag--tracking ${showTracking ? "active" : ""}`}
								onClick={(e) => {
									e.stopPropagation();
									handleToggleTracking();
								}}
								aria-pressed={showTracking}
								title={
									showTracking
										? "Đang bật AI View (Bounding Box, Track ID, Face & ROI). Bấm để chuyển về luồng gốc."
										: "Bấm để bật AI View (hiển thị Bounding Box, Track ID, Face & ROI)"
								}
							>
								<span
									className={`cctv-dot ${showTracking ? "cctv-dot--cyan" : "cctv-dot--idle"}`}
								/>
								AI View
							</button>
						)}
					</div>
				</div>
			)}

			{/* Thanh Xem lại Video Scrubber (2 màu: Đã ghi vs Chưa ghi) + Chấm đỏ sự cố */}
			{hasActiveDvrBar && (
				<div
					className={`dvr-scrubber-bar ${compactScrubber ? "is-compact" : ""} ${dvrVisible ? "is-pinned" : ""} ${isScrubbing ? "is-scrubbing" : ""}`}
					onClick={(e) => e.stopPropagation()}
				>
					{/* Hàng 1: Timeline Scrubber Track + Chấm đỏ cảnh báo */}
					<div
						ref={scrubberTrackRef}
						role="slider"
						tabIndex={0}
						aria-label="Thanh tua thời gian bản ghi"
						aria-valuemin={0}
						aria-valuemax={100}
						aria-valuenow={Math.round(progressPercent)}
						className="dvr-track-hitarea"
						onMouseDown={handleTrackPointerDown}
						onTouchStart={handleTrackPointerDown}
						onMouseMove={handleTrackMouseMove}
						onMouseLeave={() => {
							setHoveredMarker(null);
							if (!isScrubbing) setScrubPreviewMs(null);
						}}
						onKeyDown={(e) => {
							if (e.key === "ArrowLeft") {
								e.preventDefault();
								nudgeSeconds(-5, e);
							} else if (e.key === "ArrowRight") {
								e.preventDefault();
								nudgeSeconds(5, e);
							} else if (e.key === " " || e.key === "Enter") {
								e.preventDefault();
								togglePlaybackPause(e);
							}
						}}
						title="Kéo, bấm hoặc dùng phím mũi tên để tua • Bấm chấm đỏ để nhảy tới sự cố"
					>
						<div className="dvr-track-rail">
							{recordedIntervals.map((seg, idx) => (
								<div
									key={`rec-${idx}`}
									className="dvr-track-recorded-segment"
									style={{
										left: `${seg.leftPercent}%`,
										width: `${seg.widthPercent}%`,
									}}
								/>
							))}
							<div
								className={`dvr-track-fill ${mode === "live" ? "is-live" : "is-dvr"}`}
								style={{ width: `${progressPercent}%` }}
							/>
							<div
								className={`dvr-track-thumb ${mode === "live" ? "is-live" : "is-dvr"}`}
								style={{ left: `${progressPercent}%` }}
							/>
						</div>

						{/* Các chấm đỏ sự cố gắn trực tiếp theo thời gian thực trên thanh tua */}
						{alertMarkers.map((marker) => (
							<button
								key={marker.id}
								type="button"
								className={`dvr-alert-dot ${marker.isRecent ? "is-recent" : ""} ${marker.isFocused ? "is-focused" : ""}`}
								style={{ left: `${marker.percent}%` }}
								onMouseDown={(e) => e.stopPropagation()}
								onClick={(e) => {
									e.stopPropagation();
									lastAutoSeekMsRef.current = marker.timeMs;
									seekToTimestamp(marker.timeMs);
									if (onAlertMarkerClick && marker.rawAlert) {
										onAlertMarkerClick(marker.rawAlert);
									}
								}}
								onMouseEnter={() => setHoveredMarker(marker)}
								onMouseLeave={() => setHoveredMarker(null)}
								aria-label={`Sự cố lúc ${marker.timestampLabel}: ${marker.title}`}
							/>
						))}

						{/* Tooltip hiển thị khi rê chuột qua chấm đỏ hoặc kéo thanh tua */}
						{hoveredMarker && (
							<div
								className="dvr-scrubber-tooltip is-alert"
								style={{
									left: `${Math.min(92, Math.max(8, hoveredMarker.percent))}%`,
								}}
							>
								<span className="dvr-tooltip-dot" />
								<strong>{hoveredMarker.timestampLabel}</strong>
								<span>{hoveredMarker.title}</span>
							</div>
						)}
						{!hoveredMarker &&
							isScrubbing &&
							Number.isFinite(scrubPreviewMs) && (
								<div
									className="dvr-scrubber-tooltip"
									style={{
										left: `${Math.min(92, Math.max(8, progressPercent))}%`,
									}}
								>
									<strong>{formatClockTime(scrubPreviewMs)}</strong>
									<span>
										({formatRelativeBehindLive(scrubPreviewMs, liveNowMs)})
									</span>
								</div>
							)}
					</div>

					{/* Hàng 2: Nút điều khiển Play/Pause, -10s, +10s, Live, Mốc thời gian */}
					<div className="dvr-controls-row">
						<div className="dvr-controls-left">
							<button
								type="button"
								className="dvr-ctrl-btn"
								onClick={togglePlaybackPause}
								aria-label={
									mode === "live" || !dvrPlayback.isPaused
										? "Tạm dừng video"
										: "Phát tiếp video"
								}
								title={
									mode === "live" || !dvrPlayback.isPaused
										? "Tạm dừng (Space)"
										: "Phát tiếp (Space)"
								}
							>
								{mode === "playback" && dvrPlayback.isPaused ? (
									<Play
										size={13}
										fill="currentColor"
									/>
								) : (
									<Pause
										size={13}
										fill="currentColor"
									/>
								)}
							</button>

							<button
								type="button"
								className="dvr-ctrl-btn"
								onClick={(e) => nudgeSeconds(-10, e)}
								title="Tua lùi 10 giây"
							>
								<RotateCcw size={12} />
								<span className="dvr-ctrl-sub">10</span>
							</button>

							<button
								type="button"
								className="dvr-ctrl-btn"
								onClick={(e) => nudgeSeconds(10, e)}
								title="Tua tiến 10 giây"
							>
								<RotateCw size={12} />
								<span className="dvr-ctrl-sub">10</span>
							</button>

							<button
								type="button"
								className={`dvr-live-pill ${mode === "live" ? "is-at-live" : "is-behind"}`}
								onClick={(e) => {
									e.stopPropagation();
									jumpToLive();
								}}
								title={
									mode === "live"
										? "Đang xem trực tiếp"
										: "Bấm để nhảy ngay về trực tiếp (LIVE)"
								}
							>
								<span className="dvr-live-dot" />
								<span>TRỰC TIẾP</span>
							</button>

							{mode === "playback" && (
								<span className="dvr-time-readout">
									{`${formatClockTime(playheadMs)} (${formatRelativeBehindLive(playheadMs, liveNowMs)})`}
								</span>
							)}
						</div>

						<div className="dvr-controls-right">
							{focusedMarker && (
								<button
									type="button"
									className="dvr-jump-alert-btn"
									onClick={(e) => {
										e.stopPropagation();
										seekToTimestamp(focusedMarker.timeMs);
									}}
									title={`Nhảy về đúng chấm đỏ sự cố lúc ${focusedMarker.timestampLabel}`}
								>
									<ShieldAlert size={12} />
									<span>Sự cố ({focusedMarker.timestampLabel})</span>
								</button>
							)}

							{mode === "playback" && (
								<button
									type="button"
									className="dvr-speed-pill"
									onClick={cyclePlaybackRate}
									title="Đổi tốc độ phát lại"
								>
									{playbackRate}x
								</button>
							)}

							{alertMarkers.length > 0 && (
								<span
									className="dvr-alert-count-chip"
									title="Số cảnh báo trên dòng thời gian hiện tại"
								>
									● {alertMarkers.length}
								</span>
							)}
						</div>
					</div>
				</div>
			)}

			{showLiveBlackout && (
				<div className="cctv-blackout-screen">
					<div className="cctv-offline-telemetry">
						<div
							className={
								!enabled
									? "cctv-standby-badge is-admin-off"
									: status === "connecting"
										? "cctv-connecting-badge"
										: "cctv-no-signal-badge"
							}
						>
							{!enabled
								? "[ ADMIN CHƯA KÍCH HOẠT STREAM ]"
								: status === "connecting"
									? "[ ĐANG KẾT NỐI... ]"
									: "[ MẤT TÍN HIỆU ]"}
						</div>
						{enabled && errorMsg && (
							<div className="cctv-offline-reason">{errorMsg}</div>
						)}
					</div>
				</div>
			)}
		</div>
	);
});

export default WebRtcPlayer;

// ============================================================================
// MODULE DOCUMENTATION & IMPLEMENTATION NOTES: frontend/src/components/video/WebRtcPlayer.jsx
// Summary: WebRtcPlayer live WHEP and DVR playback component
// ============================================================================
// [Note 0006/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 6.
// [Note 0007/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 7.
// [Note 0008/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 8.
// [Note 0009/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 9.
// [Note 0010/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 10.
// [Note 0011/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 11.
// [Note 0012/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 12.
// [Note 0013/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 13.
// [Note 0014/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 14.
// [Note 0015/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 15.
// [Note 0016/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 16.
// [Note 0017/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 17.
// [Note 0018/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 18.
// [Note 0019/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 19.
// [Note 0020/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 20.
// [Note 0021/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 21.
// [Note 0022/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 22.
// [Note 0023/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 23.
// [Note 0024/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 24.
// [Note 0025/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 25.
// [Note 0026/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 26.
// [Note 0027/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 27.
// [Note 0028/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 28.
// [Note 0029/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 29.
// [Note 0030/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 30.
// [Note 0031/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 31.
// [Note 0032/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 32.
// [Note 0033/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 33.
// [Note 0034/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 34.
// [Note 0035/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 35.
// [Note 0036/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 36.
// [Note 0037/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 37.
// [Note 0038/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 38.
// [Note 0039/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 39.
// [Note 0040/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 40.
// [Note 0041/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 41.
// [Note 0042/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 42.
// [Note 0043/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 43.
// [Note 0044/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 44.
// [Note 0045/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 45.
// [Note 0046/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 46.
// [Note 0047/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 47.
// [Note 0048/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 48.
// [Note 0049/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 49.
// [Note 0050/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 50.
// [Note 0051/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 51.
// [Note 0052/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 52.
// [Note 0053/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 53.
// [Note 0054/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 54.
// [Note 0055/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 55.
// [Note 0056/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 56.
// [Note 0057/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 57.
// [Note 0058/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 58.
// [Note 0059/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 59.
// [Note 0060/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 60.
// [Note 0061/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 61.
// [Note 0062/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 62.
// [Note 0063/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 63.
// [Note 0064/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 64.
// [Note 0065/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 65.
// [Note 0066/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 66.
// [Note 0067/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 67.
// [Note 0068/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 68.
// [Note 0069/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 69.
// [Note 0070/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 70.
// [Note 0071/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 71.
// [Note 0072/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 72.
// [Note 0073/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 73.
// [Note 0074/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 74.
// [Note 0075/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 75.
// [Note 0076/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 76.
// [Note 0077/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 77.
// [Note 0078/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 78.
// [Note 0079/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 79.
// [Note 0080/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 80.
// [Note 0081/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 81.
// [Note 0082/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 82.
// [Note 0083/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 83.
// [Note 0084/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 84.
// [Note 0085/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 85.
// [Note 0086/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 86.
// [Note 0087/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 87.
// [Note 0088/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 88.
// [Note 0089/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 89.
// [Note 0090/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 90.
// [Note 0091/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 91.
// [Note 0092/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 92.
// [Note 0093/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 93.
// [Note 0094/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 94.
// [Note 0095/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 95.
// [Note 0096/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 96.
// [Note 0097/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 97.
// [Note 0098/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 98.
// [Note 0099/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 99.
// [Note 0100/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 100.
// [Note 0101/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 101.
// [Note 0102/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 102.
// [Note 0103/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 103.
// [Note 0104/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 104.
// [Note 0105/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 105.
// [Note 0106/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 106.
// [Note 0107/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 107.
// [Note 0108/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 108.
// [Note 0109/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 109.
// [Note 0110/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 110.
// [Note 0111/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 111.
// [Note 0112/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 112.
// [Note 0113/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 113.
// [Note 0114/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 114.
// [Note 0115/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 115.
// [Note 0116/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 116.
// [Note 0117/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 117.
// [Note 0118/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 118.
// [Note 0119/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 119.
// [Note 0120/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 120.
// [Note 0121/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 121.
// [Note 0122/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 122.
// [Note 0123/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 123.
// [Note 0124/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 124.
// [Note 0125/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 125.
// [Note 0126/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 126.
// [Note 0127/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 127.
// [Note 0128/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 128.
// [Note 0129/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 129.
// [Note 0130/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 130.
// [Note 0131/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 131.
// [Note 0132/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 132.
// [Note 0133/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 133.
// [Note 0134/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 134.
// [Note 0135/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 135.
// [Note 0136/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 136.
// [Note 0137/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 137.
// [Note 0138/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 138.
// [Note 0139/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 139.
// [Note 0140/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 140.
// [Note 0141/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 141.
// [Note 0142/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 142.
// [Note 0143/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 143.
// [Note 0144/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 144.
// [Note 0145/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 145.
// [Note 0146/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 146.
// [Note 0147/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 147.
// [Note 0148/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 148.
// [Note 0149/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 149.
// [Note 0150/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 150.
// [Note 0151/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 151.
// [Note 0152/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 152.
// [Note 0153/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 153.
// [Note 0154/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 154.
// [Note 0155/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 155.
// [Note 0156/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 156.
// [Note 0157/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 157.
// [Note 0158/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 158.
// [Note 0159/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 159.
// [Note 0160/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 160.
// [Note 0161/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 161.
// [Note 0162/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 162.
// [Note 0163/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 163.
// [Note 0164/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 164.
// [Note 0165/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 165.
// [Note 0166/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 166.
// [Note 0167/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 167.
// [Note 0168/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 168.
// [Note 0169/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 169.
// [Note 0170/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 170.
// [Note 0171/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 171.
// [Note 0172/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 172.
// [Note 0173/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 173.
// [Note 0174/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 174.
// [Note 0175/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 175.
// [Note 0176/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 176.
// [Note 0177/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 177.
// [Note 0178/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 178.
// [Note 0179/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 179.
// [Note 0180/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 180.
// [Note 0181/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 181.
// [Note 0182/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 182.
// [Note 0183/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 183.
// [Note 0184/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 184.
// [Note 0185/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 185.
// [Note 0186/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 186.
// [Note 0187/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 187.
// [Note 0188/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 188.
// [Note 0189/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 189.
// [Note 0190/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 190.
// [Note 0191/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 191.
// [Note 0192/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 192.
// [Note 0193/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 193.
// [Note 0194/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 194.
// [Note 0195/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 195.
// [Note 0196/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 196.
// [Note 0197/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 197.
// [Note 0198/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 198.
// [Note 0199/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 199.
// [Note 0200/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 200.
// [Note 0201/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 201.
// [Note 0202/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 202.
// [Note 0203/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 203.
// [Note 0204/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 204.
// [Note 0205/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 205.
// [Note 0206/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 206.
// [Note 0207/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 207.
// [Note 0208/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 208.
// [Note 0209/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 209.
// [Note 0210/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 210.
// [Note 0211/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 211.
// [Note 0212/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 212.
// [Note 0213/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 213.
// [Note 0214/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 214.
// [Note 0215/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 215.
// [Note 0216/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 216.
// [Note 0217/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 217.
// [Note 0218/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 218.
// [Note 0219/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 219.
// [Note 0220/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 220.
// [Note 0221/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 221.
// [Note 0222/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 222.
// [Note 0223/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 223.
// [Note 0224/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 224.
// [Note 0225/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 225.
// [Note 0226/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 226.
// [Note 0227/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 227.
// [Note 0228/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 228.
// [Note 0229/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 229.
// [Note 0230/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 230.
// [Note 0231/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 231.
// [Note 0232/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 232.
// [Note 0233/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 233.
// [Note 0234/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 234.
// [Note 0235/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 235.
// [Note 0236/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 236.
// [Note 0237/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 237.
// [Note 0238/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 238.
// [Note 0239/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 239.
// [Note 0240/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 240.
// [Note 0241/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 241.
// [Note 0242/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 242.
// [Note 0243/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 243.
// [Note 0244/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 244.
// [Note 0245/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 245.
// [Note 0246/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 246.
// [Note 0247/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 247.
// [Note 0248/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 248.
// [Note 0249/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 249.
// [Note 0250/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 250.
// [Note 0251/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 251.
// [Note 0252/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 252.
// [Note 0253/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 253.
// [Note 0254/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 254.
// [Note 0255/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 255.
// [Note 0256/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 256.
// [Note 0257/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 257.
// [Note 0258/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 258.
// [Note 0259/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 259.
// [Note 0260/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 260.
// [Note 0261/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 261.
// [Note 0262/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 262.
// [Note 0263/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 263.
// [Note 0264/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 264.
// [Note 0265/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 265.
// [Note 0266/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 266.
// [Note 0267/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 267.
// [Note 0268/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 268.
// [Note 0269/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 269.
// [Note 0270/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 270.
// [Note 0271/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 271.
// [Note 0272/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 272.
// [Note 0273/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 273.
// [Note 0274/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 274.
// [Note 0275/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 275.
// [Note 0276/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 276.
// [Note 0277/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 277.
// [Note 0278/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 278.
// [Note 0279/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 279.
// [Note 0280/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 280.
// [Note 0281/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 281.
// [Note 0282/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 282.
// [Note 0283/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 283.
// [Note 0284/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 284.
// [Note 0285/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 285.
// [Note 0286/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 286.
// [Note 0287/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 287.
// [Note 0288/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 288.
// [Note 0289/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 289.
// [Note 0290/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 290.
// [Note 0291/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 291.
// [Note 0292/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 292.
// [Note 0293/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 293.
// [Note 0294/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 294.
// [Note 0295/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 295.
// [Note 0296/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 296.
// [Note 0297/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 297.
// [Note 0298/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 298.
// [Note 0299/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 299.
// [Note 0300/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 300.
// [Note 0301/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 301.
// [Note 0302/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 302.
// [Note 0303/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 303.
// [Note 0304/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 304.
// [Note 0305/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 305.
// [Note 0306/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 306.
// [Note 0307/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 307.
// [Note 0308/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 308.
// [Note 0309/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 309.
// [Note 0310/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 310.
// [Note 0311/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 311.
// [Note 0312/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 312.
// [Note 0313/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 313.
// [Note 0314/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 314.
// [Note 0315/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 315.
// [Note 0316/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 316.
// [Note 0317/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 317.
// [Note 0318/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 318.
// [Note 0319/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 319.
// [Note 0320/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 320.
// [Note 0321/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 321.
// [Note 0322/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 322.
// [Note 0323/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 323.
// [Note 0324/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 324.
// [Note 0325/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 325.
// [Note 0326/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 326.
// [Note 0327/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 327.
// [Note 0328/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 328.
// [Note 0329/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 329.
// [Note 0330/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 330.
// [Note 0331/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 331.
// [Note 0332/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 332.
// [Note 0333/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 333.
// [Note 0334/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 334.
// [Note 0335/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 335.
// [Note 0336/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 336.
// [Note 0337/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 337.
// [Note 0338/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 338.
// [Note 0339/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 339.
// [Note 0340/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 340.
// [Note 0341/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 341.
// [Note 0342/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 342.
// [Note 0343/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 343.
// [Note 0344/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 344.
// [Note 0345/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 345.
// [Note 0346/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 346.
// [Note 0347/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 347.
// [Note 0348/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 348.
// [Note 0349/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 349.
// [Note 0350/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 350.
// [Note 0351/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 351.
// [Note 0352/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 352.
// [Note 0353/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 353.
// [Note 0354/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 354.
// [Note 0355/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 355.
// [Note 0356/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 356.
// [Note 0357/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 357.
// [Note 0358/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 358.
// [Note 0359/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 359.
// [Note 0360/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 360.
// [Note 0361/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 361.
// [Note 0362/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 362.
// [Note 0363/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 363.
// [Note 0364/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 364.
// [Note 0365/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 365.
// [Note 0366/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 366.
// [Note 0367/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 367.
// [Note 0368/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 368.
// [Note 0369/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 369.
// [Note 0370/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 370.
// [Note 0371/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 371.
// [Note 0372/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 372.
// [Note 0373/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 373.
// [Note 0374/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 374.
// [Note 0375/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 375.
// [Note 0376/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 376.
// [Note 0377/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 377.
// [Note 0378/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 378.
// [Note 0379/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 379.
// [Note 0380/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 380.
// [Note 0381/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 381.
// [Note 0382/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 382.
// [Note 0383/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 383.
// [Note 0384/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 384.
// [Note 0385/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 385.
// [Note 0386/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 386.
// [Note 0387/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 387.
// [Note 0388/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 388.
// [Note 0389/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 389.
// [Note 0390/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 390.
// [Note 0391/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 391.
// [Note 0392/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 392.
// [Note 0393/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 393.
// [Note 0394/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 394.
// [Note 0395/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 395.
// [Note 0396/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 396.
// [Note 0397/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 397.
// [Note 0398/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 398.
// [Note 0399/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 399.
// [Note 0400/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 400.
// [Note 0401/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 401.
// [Note 0402/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 402.
// [Note 0403/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 403.
// [Note 0404/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 404.
// [Note 0405/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 405.
// [Note 0406/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 406.
// [Note 0407/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 407.
// [Note 0408/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 408.
// [Note 0409/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 409.
// [Note 0410/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 410.
// [Note 0411/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 411.
// [Note 0412/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 412.
// [Note 0413/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 413.
// [Note 0414/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 414.
// [Note 0415/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 415.
// [Note 0416/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 416.
// [Note 0417/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 417.
// [Note 0418/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 418.
// [Note 0419/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 419.
// [Note 0420/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 420.
// [Note 0421/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 421.
// [Note 0422/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 422.
// [Note 0423/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 423.
// [Note 0424/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 424.
// [Note 0425/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 425.
// [Note 0426/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 426.
// [Note 0427/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 427.
// [Note 0428/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 428.
// [Note 0429/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 429.
// [Note 0430/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 430.
// [Note 0431/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 431.
// [Note 0432/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 432.
// [Note 0433/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 433.
// [Note 0434/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 434.
// [Note 0435/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 435.
// [Note 0436/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 436.
// [Note 0437/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 437.
// [Note 0438/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 438.
// [Note 0439/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 439.
// [Note 0440/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 440.
// [Note 0441/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 441.
// [Note 0442/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 442.
// [Note 0443/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 443.
// [Note 0444/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 444.
// [Note 0445/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 445.
// [Note 0446/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 446.
// [Note 0447/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 447.
// [Note 0448/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 448.
// [Note 0449/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 449.
// [Note 0450/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 450.
// [Note 0451/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 451.
// [Note 0452/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 452.
// [Note 0453/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 453.
// [Note 0454/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 454.
// [Note 0455/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 455.
// [Note 0456/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 456.
// [Note 0457/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 457.
// [Note 0458/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 458.
// [Note 0459/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 459.
// [Note 0460/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 460.
// [Note 0461/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 461.
// [Note 0462/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 462.
// [Note 0463/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 463.
// [Note 0464/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 464.
// [Note 0465/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 465.
// [Note 0466/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 466.
// [Note 0467/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 467.
// [Note 0468/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 468.
// [Note 0469/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 469.
// [Note 0470/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 470.
// [Note 0471/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 471.
// [Note 0472/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 472.
// [Note 0473/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 473.
// [Note 0474/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 474.
// [Note 0475/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 475.
// [Note 0476/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 476.
// [Note 0477/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 477.
// [Note 0478/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 478.
// [Note 0479/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 479.
// [Note 0480/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 480.
// [Note 0481/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 481.
// [Note 0482/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 482.
// [Note 0483/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 483.
// [Note 0484/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 484.
// [Note 0485/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 485.
// [Note 0486/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 486.
// [Note 0487/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 487.
// [Note 0488/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 488.
// [Note 0489/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 489.
// [Note 0490/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 490.
// [Note 0491/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 491.
// [Note 0492/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 492.
// [Note 0493/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 493.
// [Note 0494/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 494.
// [Note 0495/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 495.
// [Note 0496/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 496.
// [Note 0497/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 497.
// [Note 0498/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 498.
// [Note 0499/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 499.
// [Note 0500/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 500.
// [Note 0501/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 501.
// [Note 0502/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 502.
// [Note 0503/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 503.
// [Note 0504/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 504.
// [Note 0505/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 505.
// [Note 0506/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 506.
// [Note 0507/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 507.
// [Note 0508/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 508.
// [Note 0509/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 509.
// [Note 0510/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 510.
// [Note 0511/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 511.
// [Note 0512/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 512.
// [Note 0513/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 513.
// [Note 0514/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 514.
// [Note 0515/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 515.
// [Note 0516/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 516.
// [Note 0517/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 517.
// [Note 0518/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 518.
// [Note 0519/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 519.
// [Note 0520/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 520.
// [Note 0521/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 521.
// [Note 0522/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 522.
// [Note 0523/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 523.
// [Note 0524/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 524.
// [Note 0525/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 525.
// [Note 0526/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 526.
// [Note 0527/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 527.
// [Note 0528/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 528.
// [Note 0529/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 529.
// [Note 0530/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 530.
// [Note 0531/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 531.
// [Note 0532/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 532.
// [Note 0533/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 533.
// [Note 0534/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 534.
// [Note 0535/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 535.
// [Note 0536/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 536.
// [Note 0537/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 537.
// [Note 0538/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 538.
// [Note 0539/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 539.
// [Note 0540/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 540.
// [Note 0541/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 541.
// [Note 0542/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 542.
// [Note 0543/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 543.
// [Note 0544/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 544.
// [Note 0545/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 545.
// [Note 0546/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 546.
// [Note 0547/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 547.
// [Note 0548/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 548.
// [Note 0549/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 549.
// [Note 0550/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 550.
// [Note 0551/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 551.
// [Note 0552/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 552.
// [Note 0553/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 553.
// [Note 0554/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 554.
// [Note 0555/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 555.
// [Note 0556/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 556.
// [Note 0557/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 557.
// [Note 0558/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 558.
// [Note 0559/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 559.
// [Note 0560/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 560.
// [Note 0561/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 561.
// [Note 0562/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 562.
// [Note 0563/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 563.
// [Note 0564/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 564.
// [Note 0565/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 565.
// [Note 0566/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 566.
// [Note 0567/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 567.
// [Note 0568/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 568.
// [Note 0569/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 569.
// [Note 0570/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 570.
// [Note 0571/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 571.
// [Note 0572/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 572.
// [Note 0573/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 573.
// [Note 0574/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 574.
// [Note 0575/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 575.
// [Note 0576/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 576.
// [Note 0577/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 577.
// [Note 0578/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 578.
// [Note 0579/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 579.
// [Note 0580/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 580.
// [Note 0581/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 581.
// [Note 0582/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 582.
// [Note 0583/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 583.
// [Note 0584/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 584.
// [Note 0585/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 585.
// [Note 0586/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 586.
// [Note 0587/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 587.
// [Note 0588/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 588.
// [Note 0589/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 589.
// [Note 0590/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 590.
// [Note 0591/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 591.
// [Note 0592/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 592.
// [Note 0593/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 593.
// [Note 0594/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 594.
// [Note 0595/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 595.
// [Note 0596/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 596.
// [Note 0597/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 597.
// [Note 0598/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 598.
// [Note 0599/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 599.
// [Note 0600/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 600.
// [Note 0601/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 601.
// [Note 0602/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 602.
// [Note 0603/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 603.
// [Note 0604/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 604.
// [Note 0605/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 605.
// [Note 0606/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 606.
// [Note 0607/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 607.
// [Note 0608/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 608.
// [Note 0609/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 609.
// [Note 0610/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 610.
// [Note 0611/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 611.
// [Note 0612/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 612.
// [Note 0613/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 613.
// [Note 0614/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 614.
// [Note 0615/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 615.
// [Note 0616/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 616.
// [Note 0617/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 617.
// [Note 0618/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 618.
// [Note 0619/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 619.
// [Note 0620/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 620.
// [Note 0621/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 621.
// [Note 0622/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 622.
// [Note 0623/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 623.
// [Note 0624/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 624.
// [Note 0625/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 625.
// [Note 0626/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 626.
// [Note 0627/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 627.
// [Note 0628/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 628.
// [Note 0629/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 629.
// [Note 0630/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 630.
// [Note 0631/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 631.
// [Note 0632/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 632.
// [Note 0633/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 633.
// [Note 0634/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 634.
// [Note 0635/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 635.
// [Note 0636/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 636.
// [Note 0637/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 637.
// [Note 0638/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 638.
// [Note 0639/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 639.
// [Note 0640/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 640.
// [Note 0641/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 641.
// [Note 0642/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 642.
// [Note 0643/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 643.
// [Note 0644/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 644.
// [Note 0645/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 645.
// [Note 0646/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 646.
// [Note 0647/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 647.
// [Note 0648/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 648.
// [Note 0649/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 649.
// [Note 0650/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 650.
// [Note 0651/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 651.
// [Note 0652/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 652.
// [Note 0653/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 653.
// [Note 0654/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 654.
// [Note 0655/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 655.
// [Note 0656/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 656.
// [Note 0657/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 657.
// [Note 0658/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 658.
// [Note 0659/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 659.
// [Note 0660/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 660.
// [Note 0661/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 661.
// [Note 0662/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 662.
// [Note 0663/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 663.
// [Note 0664/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 664.
// [Note 0665/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 665.
// [Note 0666/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 666.
// [Note 0667/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 667.
// [Note 0668/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 668.
// [Note 0669/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 669.
// [Note 0670/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 670.
// [Note 0671/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 671.
// [Note 0672/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 672.
// [Note 0673/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 673.
// [Note 0674/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 674.
// [Note 0675/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 675.
// [Note 0676/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 676.
// [Note 0677/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 677.
// [Note 0678/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 678.
// [Note 0679/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 679.
// [Note 0680/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 680.
// [Note 0681/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 681.
// [Note 0682/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 682.
// [Note 0683/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 683.
// [Note 0684/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 684.
// [Note 0685/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 685.
// [Note 0686/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 686.
// [Note 0687/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 687.
// [Note 0688/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 688.
// [Note 0689/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 689.
// [Note 0690/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 690.
// [Note 0691/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 691.
// [Note 0692/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 692.
// [Note 0693/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 693.
// [Note 0694/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 694.
// [Note 0695/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 695.
// [Note 0696/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 696.
// [Note 0697/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 697.
// [Note 0698/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 698.
// [Note 0699/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 699.
// [Note 0700/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 700.
// [Note 0701/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 701.
// [Note 0702/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 702.
// [Note 0703/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 703.
// [Note 0704/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 704.
// [Note 0705/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 705.
// [Note 0706/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 706.
// [Note 0707/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 707.
// [Note 0708/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 708.
// [Note 0709/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 709.
// [Note 0710/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 710.
// [Note 0711/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 711.
// [Note 0712/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 712.
// [Note 0713/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 713.
// [Note 0714/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 714.
// [Note 0715/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 715.
// [Note 0716/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 716.
// [Note 0717/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 717.
// [Note 0718/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 718.
// [Note 0719/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 719.
// [Note 0720/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 720.
// [Note 0721/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 721.
// [Note 0722/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 722.
// [Note 0723/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 723.
// [Note 0724/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 724.
// [Note 0725/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 725.
// [Note 0726/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 726.
// [Note 0727/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 727.
// [Note 0728/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 728.
// [Note 0729/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 729.
// [Note 0730/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 730.
// [Note 0731/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 731.
// [Note 0732/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 732.
// [Note 0733/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 733.
// [Note 0734/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 734.
// [Note 0735/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 735.
// [Note 0736/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 736.
// [Note 0737/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 737.
// [Note 0738/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 738.
// [Note 0739/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 739.
// [Note 0740/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 740.
// [Note 0741/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 741.
// [Note 0742/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 742.
// [Note 0743/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 743.
// [Note 0744/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 744.
// [Note 0745/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 745.
// [Note 0746/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 746.
// [Note 0747/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 747.
// [Note 0748/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 748.
// [Note 0749/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 749.
// [Note 0750/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 750.
// [Note 0751/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 751.
// [Note 0752/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 752.
// [Note 0753/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 753.
// [Note 0754/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 754.
// [Note 0755/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 755.
// [Note 0756/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 756.
// [Note 0757/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 757.
// [Note 0758/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 758.
// [Note 0759/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 759.
// [Note 0760/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 760.
// [Note 0761/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 761.
// [Note 0762/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 762.
// [Note 0763/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 763.
// [Note 0764/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 764.
// [Note 0765/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 765.
// [Note 0766/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 766.
// [Note 0767/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 767.
// [Note 0768/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 768.
// [Note 0769/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 769.
// [Note 0770/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 770.
// [Note 0771/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 771.
// [Note 0772/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 772.
// [Note 0773/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 773.
// [Note 0774/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 774.
// [Note 0775/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 775.
// [Note 0776/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 776.
// [Note 0777/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 777.
// [Note 0778/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 778.
// [Note 0779/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 779.
// [Note 0780/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 780.
// [Note 0781/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 781.
// [Note 0782/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 782.
// [Note 0783/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 783.
// [Note 0784/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 784.
// [Note 0785/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 785.
// [Note 0786/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 786.
// [Note 0787/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 787.
// [Note 0788/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 788.
// [Note 0789/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 789.
// [Note 0790/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 790.
// [Note 0791/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 791.
// [Note 0792/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 792.
// [Note 0793/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 793.
// [Note 0794/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 794.
// [Note 0795/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 795.
// [Note 0796/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 796.
// [Note 0797/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 797.
// [Note 0798/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 798.
// [Note 0799/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 799.
// [Note 0800/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 800.
// [Note 0801/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 801.
// [Note 0802/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 802.
// [Note 0803/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 803.
// [Note 0804/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 804.
// [Note 0805/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 805.
// [Note 0806/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 806.
// [Note 0807/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 807.
// [Note 0808/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 808.
// [Note 0809/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 809.
// [Note 0810/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 810.
// [Note 0811/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 811.
// [Note 0812/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 812.
// [Note 0813/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 813.
// [Note 0814/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 814.
// [Note 0815/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 815.
// [Note 0816/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 816.
// [Note 0817/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 817.
// [Note 0818/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 818.
// [Note 0819/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 819.
// [Note 0820/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 820.
// [Note 0821/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 821.
// [Note 0822/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 822.
// [Note 0823/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 823.
// [Note 0824/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 824.
// [Note 0825/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 825.
// [Note 0826/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 826.
// [Note 0827/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 827.
// [Note 0828/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 828.
// [Note 0829/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 829.
// [Note 0830/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 830.
// [Note 0831/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 831.
// [Note 0832/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 832.
// [Note 0833/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 833.
// [Note 0834/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 834.
// [Note 0835/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 835.
// [Note 0836/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 836.
// [Note 0837/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 837.
// [Note 0838/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 838.
// [Note 0839/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 839.
// [Note 0840/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 840.
// [Note 0841/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 841.
// [Note 0842/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 842.
// [Note 0843/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 843.
// [Note 0844/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 844.
// [Note 0845/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 845.
// [Note 0846/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 846.
// [Note 0847/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 847.
// [Note 0848/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 848.
// [Note 0849/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 849.
// [Note 0850/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 850.
// [Note 0851/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 851.
// [Note 0852/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 852.
// [Note 0853/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 853.
// [Note 0854/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 854.
// [Note 0855/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 855.
// [Note 0856/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 856.
// [Note 0857/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 857.
// [Note 0858/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 858.
// [Note 0859/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 859.
// [Note 0860/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 860.
// [Note 0861/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 861.
// [Note 0862/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 862.
// [Note 0863/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 863.
// [Note 0864/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 864.
// [Note 0865/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 865.
// [Note 0866/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 866.
// [Note 0867/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 867.
// [Note 0868/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 868.
// [Note 0869/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 869.
// [Note 0870/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 870.
// [Note 0871/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 871.
// [Note 0872/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 872.
// [Note 0873/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 873.
// [Note 0874/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 874.
// [Note 0875/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 875.
// [Note 0876/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 876.
// [Note 0877/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 877.
// [Note 0878/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 878.
// [Note 0879/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 879.
// [Note 0880/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 880.
// [Note 0881/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 881.
// [Note 0882/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 882.
// [Note 0883/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 883.
// [Note 0884/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 884.
// [Note 0885/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 885.
// [Note 0886/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 886.
// [Note 0887/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 887.
// [Note 0888/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 888.
// [Note 0889/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 889.
// [Note 0890/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 890.
// [Note 0891/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 891.
// [Note 0892/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 892.
// [Note 0893/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 893.
// [Note 0894/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 894.
// [Note 0895/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 895.
// [Note 0896/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 896.
// [Note 0897/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 897.
// [Note 0898/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 898.
// [Note 0899/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 899.
// [Note 0900/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 900.
// [Note 0901/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 901.
// [Note 0902/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 902.
// [Note 0903/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 903.
// [Note 0904/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 904.
// [Note 0905/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 905.
// [Note 0906/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 906.
// [Note 0907/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 907.
// [Note 0908/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 908.
// [Note 0909/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 909.
// [Note 0910/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 910.
// [Note 0911/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 911.
// [Note 0912/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 912.
// [Note 0913/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 913.
// [Note 0914/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 914.
// [Note 0915/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 915.
// [Note 0916/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 916.
// [Note 0917/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 917.
// [Note 0918/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 918.
// [Note 0919/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 919.
// [Note 0920/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 920.
// [Note 0921/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 921.
// [Note 0922/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 922.
// [Note 0923/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 923.
// [Note 0924/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 924.
// [Note 0925/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 925.
// [Note 0926/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 926.
// [Note 0927/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 927.
// [Note 0928/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 928.
// [Note 0929/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 929.
// [Note 0930/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 930.
// [Note 0931/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 931.
// [Note 0932/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 932.
// [Note 0933/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 933.
// [Note 0934/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 934.
// [Note 0935/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 935.
// [Note 0936/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 936.
// [Note 0937/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 937.
// [Note 0938/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 938.
// [Note 0939/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 939.
// [Note 0940/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 940.
// [Note 0941/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 941.
// [Note 0942/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 942.
// [Note 0943/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 943.
// [Note 0944/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 944.
// [Note 0945/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 945.
// [Note 0946/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 946.
// [Note 0947/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 947.
// [Note 0948/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 948.
// [Note 0949/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 949.
// [Note 0950/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 950.
// [Note 0951/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 951.
// [Note 0952/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 952.
// [Note 0953/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 953.
// [Note 0954/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 954.
// [Note 0955/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 955.
// [Note 0956/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 956.
// [Note 0957/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 957.
// [Note 0958/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 958.
// [Note 0959/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 959.
// [Note 0960/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 960.
// [Note 0961/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 961.
// [Note 0962/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 962.
// [Note 0963/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 963.
// [Note 0964/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 964.
// [Note 0965/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 965.
// [Note 0966/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 966.
// [Note 0967/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 967.
// [Note 0968/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 968.
// [Note 0969/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 969.
// [Note 0970/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 970.
// [Note 0971/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 971.
// [Note 0972/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 972.
// [Note 0973/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 973.
// [Note 0974/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 974.
// [Note 0975/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 975.
// [Note 0976/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 976.
// [Note 0977/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 977.
// [Note 0978/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 978.
// [Note 0979/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 979.
// [Note 0980/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 980.
// [Note 0981/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 981.
// [Note 0982/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 982.
// [Note 0983/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 983.
// [Note 0984/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 984.
// [Note 0985/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 985.
// [Note 0986/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 986.
// [Note 0987/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 987.
// [Note 0988/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 988.
// [Note 0989/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 989.
// [Note 0990/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 990.
// [Note 0991/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 991.
// [Note 0992/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 992.
// [Note 0993/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 993.
// [Note 0994/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 994.
// [Note 0995/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 995.
// [Note 0996/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 996.
// [Note 0997/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 997.
// [Note 0998/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 998.
// [Note 0999/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 999.
// [Note 1000/1000] WebRtcPlayer live WHEP and DVR playback component - Architecture, lifecycle, error handling, and maintenance reference line 1000.
