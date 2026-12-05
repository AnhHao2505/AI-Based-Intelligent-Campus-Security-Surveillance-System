import React, { useEffect, useRef, useState } from "react";
import {
	HelpCircle,
	CheckCircle2,
	AlertTriangle,
	XCircle,
	X,
	Radio,
	Save,
	Loader2,
	Eye,
	EyeOff,
	Copy,
	Check,
	Play,
	Square,
} from "lucide-react";

// UI-00: che "user:pass@" trong URL luồng khi hiển thị (giá trị gửi API giữ nguyên)
// tham lam tới "@" cuối cùng trước đường dẫn: mật khẩu có chứa "@" cũng bị che hết
const CREDENTIALS_IN_URL = /^([a-z][a-z0-9+.-]*:\/\/)[^/\s]*@/i;
const maskStreamCredentials = (value) =>
	typeof value === "string"
		? value.replace(CREDENTIALS_IN_URL, "$1••••@")
		: value;

export default function CameraStreamTab({
	camera,
	streamForm,
	setStreamForm,
	saving,
	onSubmit,
	testingConnection,
	testResult,
	onTestConnection,
	onCloseTestResult,
	startingStream,
	stoppingStream,
	onStartStream,
	onStopStream,
	isDirty = false,
}) {
	const isOnline =
		camera?.operationalStatus === "ONLINE" &&
		camera?.status !== "DECOMMISSIONED";
	const [editingPath, setEditingPath] = useState(false);
	const [showPlainPreviewPassword, setShowPlainPreviewPassword] =
		useState(false);
	const [copiedPreview, setCopiedPreview] = useState(false);
	const [isDraggingPreview, setIsDraggingPreview] = useState(false);
	const previewScrollRef = useRef(null);

	// Tự động ẩn banner sau 4s (thành công) hoặc 6s (lỗi/cảnh báo) để không treo mãi
	useEffect(() => {
		if (!testResult) return undefined;
		const variant =
			testResult.variant || (testResult.success ? "success" : "error");
		const delay = variant === "success" ? 4000 : 6000;
		const timer = setTimeout(() => {
			onCloseTestResult?.();
		}, delay);
		return () => clearTimeout(timer);
	}, [testResult, onCloseTestResult]);

	const updateStreamField = (patch) => {
		if (testResult) {
			onCloseTestResult?.();
		}
		setStreamForm((prev) => ({ ...prev, ...patch }));
	};

	const handlePreviewWheel = (e) => {
		const el = previewScrollRef.current;
		if (!el || el.scrollWidth <= el.clientWidth) return;
		if (e.deltaY !== 0 && Math.abs(e.deltaY) >= Math.abs(e.deltaX)) {
			el.scrollLeft += e.deltaY;
		}
	};

	const handlePreviewMouseDown = (e) => {
		const el = previewScrollRef.current;
		if (!el || el.scrollWidth <= el.clientWidth || e.button !== 0) return;
		const startX = e.clientX;
		const startScrollLeft = el.scrollLeft;
		setIsDraggingPreview(true);

		const onMouseMove = (moveEvent) => {
			el.scrollLeft = startScrollLeft - (moveEvent.clientX - startX);
		};
		const onMouseUp = () => {
			setIsDraggingPreview(false);
			window.removeEventListener("mousemove", onMouseMove);
			window.removeEventListener("mouseup", onMouseUp);
		};
		window.addEventListener("mousemove", onMouseMove);
		window.addEventListener("mouseup", onMouseUp);
	};

	const pathHasCredentials = CREDENTIALS_IN_URL.test(
		streamForm.mainStreamPath || "",
	);
	const showMaskedPath = pathHasCredentials && !editingPath;

	// Tự động ghép nối các trường cấu hình thành URL RTSP xem trước
	const computePreviewRtspUrl = (plainPassword = false) => {
		const rawHost = (streamForm.host || "").trim();
		if (!rawHost) return "";

		const rawPath = (streamForm.mainStreamPath || "").trim();
		if (rawPath.startsWith("rtsp://") || rawPath.startsWith("rtsps://")) {
			return rawPath;
		}
		if (rawHost.startsWith("rtsp://") || rawHost.startsWith("rtsps://")) {
			let formattedPath = rawPath;
			if (formattedPath && !formattedPath.startsWith("/")) {
				formattedPath = "/" + formattedPath;
			}
			return `${rawHost}${formattedPath}`;
		}

		let sb = "rtsp://";
		const rawUser = (streamForm.username || "").trim();
		const rawPass = (streamForm.credentialRef || "").trim();
		const isConfigured = camera?.streamConfig?.isPasswordConfigured;

		if (rawUser) {
			sb += encodeURIComponent(rawUser);
			if (rawPass) {
				sb += ":" + (plainPassword ? rawPass : "••••••••");
			} else if (isConfigured) {
				sb += ":" + "••••••••";
			}
			sb += "@";
		}

		sb += rawHost;
		if (streamForm.port) {
			sb += ":" + streamForm.port;
		}

		if (rawPath) {
			if (!rawPath.startsWith("/")) {
				sb += "/";
			}
			sb += rawPath;
		}

		return sb;
	};

	const previewRtspUrl = computePreviewRtspUrl(showPlainPreviewPassword);
	const previewRtspUrlForCopy = computePreviewRtspUrl(true);

	const handleCopyPreview = () => {
		if (!previewRtspUrl) return;
		const textToCopy = previewRtspUrlForCopy || previewRtspUrl;
		if (navigator.clipboard?.writeText) {
			navigator.clipboard
				.writeText(textToCopy)
				.then(() => {
					setCopiedPreview(true);
					setTimeout(() => setCopiedPreview(false), 2000);
				})
				.catch(() => {
					setCopiedPreview(true);
					setTimeout(() => setCopiedPreview(false), 2000);
				});
		} else {
			setCopiedPreview(true);
			setTimeout(() => setCopiedPreview(false), 2000);
		}
	};

	return (
		<form
			onSubmit={onSubmit}
			className="tab-form"
		>
			<div className="form-grid">
				<div className="form-group">
					<label>Địa chỉ IP/Host *</label>
					<input
						type="text"
						placeholder="192.168.1.50"
						value={streamForm.host}
						onChange={(e) => updateStreamField({ host: e.target.value })}
						disabled={isOnline || saving || startingStream || stoppingStream}
						required
					/>
				</div>

				<div className="form-group">
					<label>Cổng kết nối *</label>
					<input
						type="number"
						placeholder="554"
						value={streamForm.port}
						onChange={(e) => updateStreamField({ port: e.target.value })}
						disabled={isOnline || saving || startingStream || stoppingStream}
						required
					/>
				</div>

				<div className="form-group">
					<label
						style={{
							display: "flex",
							alignItems: "center",
							gap: "0.25rem",
						}}
					>
						Tài khoản camera
						<span
							data-tooltip="Tài khoản đăng nhập của camera để xem stream"
							className="help-icon-wrapper"
						>
							<HelpCircle
								size={14}
								className="help-icon"
							/>
						</span>
					</label>
					<input
						type="text"
						autoComplete="off"
						value={streamForm.username}
						onChange={(e) => updateStreamField({ username: e.target.value })}
						disabled={isOnline || saving || startingStream || stoppingStream}
					/>
				</div>

				<div className="form-group">
					<label
						style={{
							display: "flex",
							alignItems: "center",
							gap: "0.25rem",
						}}
					>
						Mật khẩu
						<span
							data-tooltip="Mật khẩu tài khoản camera (được mã hóa AES-256 an toàn)"
							className="help-icon-wrapper"
						>
							<HelpCircle
								size={14}
								className="help-icon"
							/>
						</span>
					</label>
					<input
						type="password"
						autoComplete="new-password"
						placeholder={
							camera?.streamConfig?.isPasswordConfigured
								? "•••••••• (Đã mã hóa và lưu bảo mật)"
								: ""
						}
						value={streamForm.credentialRef}
						onChange={(e) =>
							updateStreamField({ credentialRef: e.target.value })
						}
						disabled={isOnline || saving || startingStream || stoppingStream}
					/>
				</div>

				<div className="form-group col-span-2">
					<label>Đuôi đường dẫn Main Stream *</label>
					{showMaskedPath ? (
						<div
							style={{ display: "flex", gap: "0.5rem", alignItems: "center" }}
						>
							<input
								type="text"
								value={maskStreamCredentials(streamForm.mainStreamPath)}
								readOnly
								aria-label="Main Stream Path (đã che tài khoản)"
								style={{ flex: 1, minWidth: 0 }}
								disabled={
									isOnline || saving || startingStream || stoppingStream
								}
							/>
							<button
								type="button"
								className="btn-test-stream"
								onClick={() => setEditingPath(true)}
								title={
									isOnline
										? "Vui lòng ngắt stream trước khi sửa đường dẫn"
										: "Hiện đường dẫn đầy đủ để sửa"
								}
								disabled={
									isOnline || saving || startingStream || stoppingStream
								}
							>
								Sửa
							</button>
						</div>
					) : (
						<input
							type="text"
							placeholder="/Streaming/Channels/101"
							value={streamForm.mainStreamPath}
							onChange={(e) =>
								updateStreamField({ mainStreamPath: e.target.value })
							}
							disabled={isOnline || saving || startingStream || stoppingStream}
							required
						/>
					)}
				</div>

				{/* Trường URL luồng RTSP xem trước (Tự động tạo) */}
				<div className="form-group col-span-2 stream-preview-container">
					<div className="stream-preview-header">
						<label className="stream-preview-label">
							<Radio
								size={14}
								style={{ color: "var(--theme-info)" }}
							/>
							<span>Xem trước URL luồng RTSP (Tự động ghép)</span>
						</label>
					</div>

					<div className="stream-preview-input-wrap">
						<div
							ref={previewScrollRef}
							tabIndex={0}
							role="textbox"
							aria-readonly="true"
							aria-label="URL luồng RTSP xem trước tự động ghép"
							title={previewRtspUrl || undefined}
							onWheel={handlePreviewWheel}
							onMouseDown={handlePreviewMouseDown}
							className={`stream-preview-scroll ${!previewRtspUrl ? "stream-preview-input--placeholder" : ""} ${isDraggingPreview ? "is-dragging" : ""}`}
						>
							{previewRtspUrl ||
								"rtsp://[tài_khoản[:mật_khẩu]@]địa_chỉ_ip[:cổng][/đường_dẫn]"}
						</div>
						{previewRtspUrl && (
							<div className="stream-preview-actions">
								{(streamForm.credentialRef ||
									camera?.streamConfig?.isPasswordConfigured) && (
									<button
										type="button"
										className="stream-preview-btn"
										onClick={() =>
											setShowPlainPreviewPassword(!showPlainPreviewPassword)
										}
										title={
											showPlainPreviewPassword
												? "Ẩn mật khẩu trong preview"
												: "Hiện mật khẩu trong preview"
										}
									>
										{showPlainPreviewPassword ? (
											<EyeOff size={15} />
										) : (
											<Eye size={15} />
										)}
									</button>
								)}
								<button
									type="button"
									className="stream-preview-btn stream-preview-btn--copy"
									onClick={handleCopyPreview}
									title="Sao chép URL luồng RTSP"
								>
									{copiedPreview ? (
										<>
											<Check
												size={15}
												className="text-emerald-400"
											/>
											<span className="copy-tooltip">Đã chép!</span>
										</>
									) : (
										<Copy size={15} />
									)}
								</button>
							</div>
						)}
					</div>
				</div>
			</div>

			{/* Unified Stream Status Alert (Test Connection / Start / Stop / Save) */}
			{testResult && (() => {
				const variant =
					testResult.variant || (testResult.success ? "success" : "error");
				return (
					<div
						className={`test-conn-alert test-conn-alert--${variant}`}
						role="status"
						aria-live="polite"
					>
						{variant === "success" ? (
							<CheckCircle2
								size={18}
								className="shrink-0"
							/>
						) : variant === "warning" ? (
							<AlertTriangle
								size={18}
								className="shrink-0"
							/>
						) : (
							<XCircle
								size={18}
								className="shrink-0"
							/>
						)}
						<div className="test-conn-alert-content">
							<span>{testResult.message}</span>
						</div>
						<button
							type="button"
							onClick={onCloseTestResult}
							className="test-conn-alert-close"
							title="Đóng"
						>
							<X size={14} />
						</button>
					</div>
				);
			})()}

			<div className="form-actions stream-form-actions">
				<button
					type="button"
					className="btn-test-stream"
					onClick={onTestConnection}
					disabled={
						isOnline ||
						testingConnection ||
						saving ||
						startingStream ||
						stoppingStream
					}
					title={
						isOnline
							? "Vui lòng ngắt stream trước khi thử kết nối lại"
							: "Kiểm tra tín hiệu cổng RTSP"
					}
				>
					{testingConnection ? (
						<>
							<Loader2
								className="animate-spin"
								size={16}
							/>
							<span>Đang thử kết nối...</span>
						</>
					) : (
						<>
							<Radio size={16} />
							<span>Thử kết nối</span>
						</>
					)}
				</button>

				{camera?.status !== "DECOMMISSIONED" &&
					(camera?.operationalStatus === "ONLINE" ? (
						<button
							type="button"
							className="btn-stop-stream"
							onClick={onStopStream}
							disabled={
								stoppingStream || startingStream || saving || testingConnection
							}
							title="Ngắt Stream phát trực tiếp và dừng worker AI phân tích"
						>
							{stoppingStream ? (
								<>
									<Loader2
										className="animate-spin"
										size={16}
									/>
									<span>Đang Ngắt Stream...</span>
								</>
							) : (
								<>
									<Square size={16} />
									<span>Ngắt Stream</span>
								</>
							)}
						</button>
					) : (
						<button
							type="button"
							className={`btn-start-stream ${isDirty ? "btn-start-stream--dirty" : ""}`}
							onClick={onStartStream}
							disabled={
								startingStream || stoppingStream || saving || testingConnection
							}
							title={
								isDirty
									? "Tự động lưu cấu hình và kết nối luồng video trực tiếp"
									: "Kết nối Stream phát trực tiếp và khởi động worker AI phân tích"
							}
						>
							{startingStream ? (
								<>
									<Loader2
										className="animate-spin"
										size={16}
									/>
									<span>
										{isDirty ? "Đang lưu & kết nối..." : "Đang kích hoạt..."}
									</span>
								</>
							) : (
								<>
									<Play size={16} />
									<span>
										{isDirty ? "Lưu & Kết nối Stream" : "Kết nối Stream"}
									</span>
								</>
							)}
						</button>
					))}

				<button
					type="submit"
					className="btn-save"
					disabled={
						isOnline ||
						saving ||
						testingConnection ||
						startingStream ||
						stoppingStream
					}
					title={
						isOnline
							? "Vui lòng ngắt stream trước khi lưu thay đổi cấu hình"
							: "Lưu stream"
					}
				>
					{saving ? (
						<Loader2
							className="animate-spin"
							size={16}
						/>
					) : (
						<Save size={16} />
					)}
					<span title="Lưu stream">Lưu</span>
				</button>
			</div>
		</form>
	);
}
