import React, { useState, useEffect, useMemo, useCallback } from "react";
import {
  Video,
  Search,
  Filter,
  Calendar,
  Clock,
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
} from "lucide-react";
import PageHeader from "../../components/ui/PageHeader";
import Button from "../../components/ui/Button";
import Pagination from "../../components/ui/Pagination";
import {
  RECORDING_TIME_RANGES,
  EVENT_TYPE_OPTIONS,
  fetchDiskRecordings,
  withRecordingStreamToken,
} from "../../services/recordingService";
import { useAuthorizedImage } from "../../hooks/useAuthorizedImage";
import { toast } from "sonner";
import "../../styles/RecordingPage.css";

const PAGE_SIZE = 12;

function formatLocalYyyyMmDd(date) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}
function RecordingThumbnail({ recording, isSecurity }) {
  const { url } = useAuthorizedImage(recording.thumbnailUrl);
  const [imgError, setImgError] = useState(false);

  if (url && !imgError) {
    return (
      <img
        src={url}
        alt={recording.filename || "Ảnh thu nhỏ video"}
        className="recording-card__thumb"
        onError={() => setImgError(true)}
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
          : "radial-gradient(circle at center, rgba(0,163,255,0.16) 0%, #090d16 100%)",
        color: isSecurity ? "#f87171" : "#38bdf8",
        gap: "6px",
        userSelect: "none",
      }}
    >
      {isSecurity ? <ShieldAlert size={30} /> : <Film size={30} />}
      <span style={{ fontSize: "11px", fontWeight: 700, letterSpacing: "0.06em", opacity: 0.85 }}>
        {recording.resolution ? `${recording.cameraId} • ${recording.resolution}` : recording.cameraId}
      </span>
    </div>
  );
}

function RecordingTableThumbnail({ recording, onClick }) {
  const { url } = useAuthorizedImage(recording.thumbnailUrl);
  const [imgError, setImgError] = useState(false);
  const isSecurity = recording.eventType === "SECURITY_EVENT";

  if (url && !imgError) {
    return (
      <div
        className="recording-table-thumb-wrap"
        onClick={onClick}
        style={{
          position: "relative",
          width: "64px",
          height: "38px",
          cursor: "pointer",
          overflow: "hidden",
          borderRadius: "3px",
        }}
      >
        <img
          src={url}
          alt={recording.filename}
          className="recording-table-thumb"
          style={{ width: "100%", height: "100%", objectFit: "cover" }}
          onError={() => setImgError(true)}
        />
      </div>
    );
  }

  return (
    <div
      className="recording-table-thumb"
      onClick={onClick}
      style={{
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        background: isSecurity ? "rgba(220,38,38,0.14)" : "rgba(0,163,255,0.14)",
        color: isSecurity ? "#f87171" : "#38bdf8",
        cursor: "pointer",
      }}
    >
      <Play size={16} fill="currentColor" />
    </div>
  );
}

export default function RecordingPage() {
  const [recordings, setRecordings] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);

  // Filters state
  const [timeRange, setTimeRange] = useState("all");
  const [customFromDate, setCustomFromDate] = useState("");
  const [customToDate, setCustomToDate] = useState("");
  const [customFromTime, setCustomFromTime] = useState("00:00");
  const [customToTime, setCustomToTime] = useState("23:59");

  const [selectedCameraId, setSelectedCameraId] = useState("");
  const [selectedEventType, setSelectedEventType] = useState("");
  const [searchKeyword, setSearchKeyword] = useState("");

  // View mode: grid or table
  const [viewMode, setViewMode] = useState("grid");
  const [currentPage, setCurrentPage] = useState(0);

  // Selected video for modal player
  const [activeVideo, setActiveVideo] = useState(null);
  const [videoError, setVideoError] = useState(false);
  const [measuredDurationText, setMeasuredDurationText] = useState(null);

  // BE-03: URL video cần token ngắn hạn (thẻ <video> không gửi header Authorization) -> xin token rồi mới phát
  const handleOpenVideo = async (recording) => {
    setVideoError(false);
    setMeasuredDurationText(null);
    try {
      const signedVideoUrl = await withRecordingStreamToken(recording.videoUrl);
      setActiveVideo({ ...recording, videoUrl: signedVideoUrl });
    } catch (err) {
      toast.error(err.message || "Không lấy được liên kết xem video");
    }
  };

  // Mở tab trước (giữ thao tác người dùng để trình duyệt không chặn popup), có token rồi mới chuyển tab sang link tải
  const handleDownload = async (recording) => {
    const popup = window.open("", "_blank");
    try {
      const signedUrl = await withRecordingStreamToken(recording.downloadUrl || recording.videoUrl);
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

  const backendDateRange = useMemo(() => {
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
  }, [timeRange, customFromDate, customToDate]);

  // Tải danh sách video từ kho lưu trữ của hệ thống
  const loadRecordings = useCallback(async () => {
    try {
      setLoading(true);
      setError(null);
      const data = await fetchDiskRecordings({
        cameraId: selectedCameraId,
        search: searchKeyword,
        fromDate: backendDateRange.fromDate,
        toDate: backendDateRange.toDate,
      });
      setRecordings(data);
    } catch (err) {
      console.error("Lỗi khi tải danh sách video ghi hình:", err);
      setError(err.message || "Không thể kết nối đến máy chủ lưu trữ video.");
    } finally {
      setLoading(false);
    }
  }, [selectedCameraId, searchKeyword, backendDateRange.fromDate, backendDateRange.toDate]);

  useEffect(() => {
    loadRecordings();
  }, [loadRecordings]);

  // Tự động trích xuất danh sách Camera từ các file ghi nhận được
  const cameraOptions = useMemo(() => {
    const map = new Map();
    recordings.forEach((rec) => {
      if (rec.cameraId && !map.has(rec.cameraId)) {
        map.set(
          rec.cameraId,
          rec.areaName ? `${rec.cameraId} - ${rec.areaName}` : rec.cameraId,
        );
      }
    });
    return Array.from(map.entries()).map(([value, label]) => ({
      value,
      label,
    }));
  }, [recordings]);

  // Bộ lọc thời gian và loại sự kiện
  const filteredRecordings = useMemo(() => {
    return recordings.filter((item) => {
      // Filter by Camera
      if (selectedCameraId && item.cameraId !== selectedCameraId) {
        return false;
      }

      // Filter by Event Type
      if (selectedEventType && item.eventType !== selectedEventType) {
        return false;
      }

      // Filter by Keyword
      if (searchKeyword.trim()) {
        const kw = searchKeyword.toLowerCase();
        const matches =
          item.cameraId?.toLowerCase().includes(kw) ||
          item.cameraName?.toLowerCase().includes(kw) ||
          item.areaName?.toLowerCase().includes(kw) ||
          item.building?.toLowerCase().includes(kw) ||
          item.filename?.toLowerCase().includes(kw) ||
          (item.notes && item.notes.toLowerCase().includes(kw));
        if (!matches) return false;
      }

      // Filter by Time Range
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
      } else if (timeRange === "custom") {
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
    searchKeyword,
    timeRange,
    customFromDate,
    customToDate,
    customFromTime,
    customToTime,
  ]);

  const totalPages = Math.max(1, Math.ceil(filteredRecordings.length / PAGE_SIZE));

  const paginatedRecordings = useMemo(() => {
    const start = currentPage * PAGE_SIZE;
    return filteredRecordings.slice(start, start + PAGE_SIZE);
  }, [filteredRecordings, currentPage]);

  useEffect(() => {
    setCurrentPage(0);
  }, [
    selectedCameraId,
    selectedEventType,
    searchKeyword,
    timeRange,
    customFromDate,
    customToDate,
    customFromTime,
    customToTime,
  ]);

  // Quick stats
  const totalVideos = filteredRecordings.length;
  const securityEventsCount = filteredRecordings.filter(
    (r) => r.eventType === "SECURITY_EVENT"
  ).length;
  const normalRecordingsCount = filteredRecordings.filter(
    (r) => r.eventType === "NORMAL_RECORDING"
  ).length;

  const totalSizeBytes = useMemo(() => {
    return filteredRecordings.reduce((acc, curr) => acc + (curr.fileSizeBytes || 0), 0);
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
    setSearchKeyword("");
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
      <div style={{ display: "flex", justifyContent: "space-between", alignItems: "flex-start" }}>
        <PageHeader
          title="Kho lưu trữ video ghi hình"
        />
        <div style={{ marginTop: "4px" }}>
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
        </div>
      </div>

      {/* Overview Stat Badges */}
      <div className="recording-stats-grid">
        <div className="recording-stat-card">
          <div className="recording-stat-card__icon recording-stat-card__icon--blue">
            <Film size={22} />
          </div>
          <div className="recording-stat-card__content">
            <span className="recording-stat-card__value">{totalVideos}</span>
            <span className="recording-stat-card__label">Tổng video tìm thấy</span>
          </div>
        </div>

        <div className="recording-stat-card">
          <div className="recording-stat-card__icon recording-stat-card__icon--green">
            <CheckCircle2 size={22} />
          </div>
          <div className="recording-stat-card__content">
            <span className="recording-stat-card__value">{normalRecordingsCount}</span>
            <span className="recording-stat-card__label">Video định kỳ</span>
          </div>
        </div>

        <div className="recording-stat-card">
          <div className="recording-stat-card__icon recording-stat-card__icon--red" style={{ background: "rgba(239, 68, 68, 0.15)", color: "#ef4444" }}>
            <ShieldAlert size={22} />
          </div>
          <div className="recording-stat-card__content">
            <span className="recording-stat-card__value" style={{ color: "#ef4444" }}>{securityEventsCount}</span>
            <span className="recording-stat-card__label">Bằng chứng sự cố</span>
          </div>
        </div>

        <div className="recording-stat-card">
          <div className="recording-stat-card__icon recording-stat-card__icon--purple">
            <Camera size={22} />
          </div>
          <div className="recording-stat-card__content">
            <span className="recording-stat-card__value">{cameraOptions.length}</span>
            <span className="recording-stat-card__label">Camera có video lưu</span>
          </div>
        </div>

        <div className="recording-stat-card">
          <div className="recording-stat-card__icon recording-stat-card__icon--blue">
            <HardDrive size={22} />
          </div>
          <div className="recording-stat-card__content">
            <span className="recording-stat-card__value">{formattedTotalStorage}</span>
            <span className="recording-stat-card__label">Tổng dung lượng lưu trữ</span>
          </div>
        </div>
      </div>

      {/* Multi-Parameter Filter Card */}
      <div className="recording-filter-card">
        <div className="recording-filter-bar">
          {/* Time Range Dropdown */}
          <div className="recording-filter-group">
            <label>
              <Calendar size={14} /> Khoảng thời gian
            </label>
            <select
              value={timeRange}
              onChange={(e) => setTimeRange(e.target.value)}
              aria-label="Lọc theo khoảng thời gian"
            >
              {RECORDING_TIME_RANGES.map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </select>
          </div>

          {/* Camera ID Dropdown */}
          <div className="recording-filter-group">
            <label>
              <Camera size={14} /> Camera
            </label>
            <select
              value={selectedCameraId}
              onChange={(e) => setSelectedCameraId(e.target.value)}
              aria-label="Lọc theo Camera ID"
            >
              <option value="">Tất cả camera</option>
              {cameraOptions.map((cam) => (
                <option key={cam.value} value={cam.value}>
                  {cam.label}
                </option>
              ))}
            </select>
          </div>

          {/* Event Type Dropdown */}
          <div className="recording-filter-group">
            <label>
              <Filter size={14} /> Phân loại
            </label>
            <select
              value={selectedEventType}
              onChange={(e) => setSelectedEventType(e.target.value)}
              aria-label="Lọc theo loại sự kiện"
            >
              {EVENT_TYPE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>

          {/* Search Box */}
          <div className="recording-filter-group" style={{ flex: 1.2 }}>
            <label>
              <Search size={14} /> Tìm kiếm
            </label>
            <input
              type="text"
              placeholder="Nhập tên camera, mã file, khu vực..."
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
            />
          </div>

          {/* Reset button */}
          <div style={{ marginTop: "20px" }}>
            <Button
              variant="outline"
              size="md"
              onClick={handleResetFilters}
              title="Đặt lại bộ lọc"
            >
              <RotateCcw size={15} style={{ marginRight: "6px" }} /> Đặt lại
            </Button>
          </div>
        </div>

        {/* Custom Hour to Hour, Date to Date inputs if custom is chosen */}
        {timeRange === "custom" && (
          <div className="recording-custom-time-row">
            <div className="recording-custom-time-group">
              <label>Từ ngày:</label>
              <input
                type="date"
                value={customFromDate}
                onChange={(e) => setCustomFromDate(e.target.value)}
              />
              <label>Giờ:</label>
              <input
                type="time"
                value={customFromTime}
                onChange={(e) => setCustomFromTime(e.target.value)}
              />
            </div>

            <div className="recording-custom-time-group">
              <label>Đến ngày:</label>
              <input
                type="date"
                value={customToDate}
                onChange={(e) => setCustomToDate(e.target.value)}
              />
              <label>Giờ:</label>
              <input
                type="time"
                value={customToTime}
                onChange={(e) => setCustomToTime(e.target.value)}
              />
            </div>
          </div>
        )}
      </div>

      {/* Results Header with View Mode Switch */}
      <div className="recording-results-header">
        <div className="recording-results-count">
          Tìm thấy <strong>{filteredRecordings.length}</strong> video ghi hình
        </div>

        <div className="recording-view-mode-toggle">
          <button
            type="button"
            className={`recording-view-btn ${viewMode === "grid" ? "recording-view-btn--active" : ""}`}
            onClick={() => setViewMode("grid")}
            title="Dạng lưới"
          >
            <LayoutGrid size={16} />
          </button>
          <button
            type="button"
            className={`recording-view-btn ${viewMode === "table" ? "recording-view-btn--active" : ""}`}
            onClick={() => setViewMode("table")}
            title="Dạng bảng"
          >
            <List size={16} />
          </button>
        </div>
      </div>

      {/* Main Content Area */}
      {loading ? (
        <div
          style={{
            background: "var(--theme-bg-surface)",
            border: "1px dashed var(--theme-border)",
            borderRadius: "6px",
            padding: "60px 24px",
            textAlign: "center",
          }}
        >
          <RefreshCw
            size={40}
            style={{
              color: "#00a3ff",
              marginBottom: "16px",
              animation: "spin 1s linear infinite",
            }}
          />
          <h3 style={{ margin: "0 0 8px 0", color: "var(--theme-text-primary)" }}>
            Đang tải danh sách video ghi hình...
          </h3>
          <p style={{ margin: 0, fontSize: "14px", color: "var(--theme-text-secondary)" }}>
            Đang truy xuất dữ liệu từ kho lưu trữ video...
          </p>
        </div>
      ) : error ? (
        <div
          style={{
            background: "rgba(239, 68, 68, 0.08)",
            border: "1px solid rgba(239, 68, 68, 0.3)",
            borderRadius: "6px",
            padding: "40px 24px",
            textAlign: "center",
          }}
        >
          <AlertTriangle size={40} style={{ color: "#ef4444", marginBottom: "12px" }} />
          <h3 style={{ margin: "0 0 8px 0", color: "#ef4444" }}>Lỗi truy xuất kho video</h3>
          <p style={{ margin: "0 0 16px 0", color: "var(--theme-text-secondary)" }}>{error}</p>
          <Button variant="primary" size="md" onClick={loadRecordings}>
            <RefreshCw size={14} style={{ marginRight: "6px" }} /> Thử lại
          </Button>
        </div>
      ) : filteredRecordings.length === 0 ? (
        <div
          style={{
            background: "var(--theme-bg-surface)",
            border: "1px dashed var(--theme-border)",
            borderRadius: "6px",
            padding: "60px 24px",
            textAlign: "center",
          }}
        >
          <FolderOpen size={48} style={{ color: "var(--theme-text-muted)", marginBottom: "16px" }} />
          <h3 style={{ margin: "0 0 8px 0", color: "var(--theme-text-primary)" }}>
            Chưa có video ghi hình nào phù hợp
          </h3>
          <Button variant="outline" size="md" onClick={loadRecordings}>
            <RefreshCw size={14} style={{ marginRight: "6px" }} /> Tải lại danh sách
          </Button>
        </div>
      ) : viewMode === "grid" ? (
        <>
          <div className="recording-grid">
            {paginatedRecordings.map((recording) => {
            const isSecurity = recording.eventType === "SECURITY_EVENT";

            return (
              <div key={recording.id} className="recording-card">
                {/* Thumbnail / Media Container */}
                <div
                  className="recording-card__media"
                  onClick={() => handleOpenVideo(recording)}
                >
                  <RecordingThumbnail recording={recording} isSecurity={isSecurity} />
                  <div className="recording-card__play-overlay">
                    <div className="recording-play-icon-circle">
                      <Play size={22} fill="currentColor" style={{ marginLeft: "3px" }} />
                    </div>
                  </div>

                  {/* Event Type Badge */}
                  <span
                    className={`recording-card__event-badge ${
                      isSecurity ? "recording-badge--security" : "recording-badge--normal"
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

                  {/* Live Recording Badge */}
                  {recording.status === "RECORDING" && (
                    <span className="recording-card__live-badge">
                      <span className="recording-live-pulse-dot" /> Đang ghi hình
                    </span>
                  )}

                  {/* Duration Badge */}
                  <span className="recording-card__duration-badge">
                    <Clock size={11} /> {recording.duration}
                  </span>
                </div>

                {/* Card Body */}
                <div className="recording-card__body">
                  <div className="recording-card__cam-info">
                    <div>
                      <span className="recording-card__cam-code">
                        {recording.cameraId}
                      </span>
                      <h4 className="recording-card__cam-name">
                        {recording.areaName || recording.building || recording.cameraId}
                      </h4>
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
                        {recording.building} ({recording.floor}) — {recording.fileSize}
                      </span>
                    </div>
                  </div>

                  <div className="recording-card__actions">
                    <Button
                      variant="primary"
                      size="sm"
                      onClick={() => handleOpenVideo(recording)}
                    >
                      <Play size={13} style={{ marginRight: "4px" }} /> Phát video
                    </Button>

                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => handleDownload(recording)}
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
                  <th>Camera ID / Tên</th>
                  <th>Tên tệp video</th>
                  <th>Thời gian bắt đầu</th>
                  <th>Thời lượng</th>
                  <th>Dung lượng</th>
                  <th>Vị trí</th>
                  <th style={{ textAlign: "right" }}>Thao tác</th>
                </tr>
              </thead>
              <tbody>
                {paginatedRecordings.map((recording) => {
                return (
                  <tr key={recording.id}>
                    <td>
                      <RecordingTableThumbnail recording={recording} onClick={() => handleOpenVideo(recording)} />
                    </td>
                    <td>
                      <span
                        style={{
                          fontSize: "11px",
                          fontWeight: 700,
                          color: "#00a3ff",
                          marginRight: "6px",
                        }}
                      >
                        {recording.cameraId}
                      </span>
                      <div style={{ fontWeight: 600 }}>
                        {recording.areaName || recording.building || recording.cameraId}
                      </div>
                    </td>
                    <td>
                      <span style={{ fontSize: "12px", fontFamily: "monospace", color: "var(--theme-text-muted)" }}>
                        {recording.filename}
                      </span>
                    </td>
                    <td>{formatDisplayTime(recording.startTime)}</td>
                    <td>
                      <span
                        style={{
                          fontWeight: 600,
                          color: recording.status === "RECORDING" ? "#ef4444" : "#10b981",
                          display: "inline-flex",
                          alignItems: "center",
                          gap: "6px",
                        }}
                      >
                        {recording.status === "RECORDING" && (
                          <span className="recording-live-pulse-dot recording-live-pulse-dot--danger" />
                        )}
                        {recording.duration}
                      </span>
                    </td>
                    <td>{recording.fileSize}</td>
                    <td>
                      {recording.building} ({recording.floor})
                    </td>
                    <td style={{ textAlign: "right" }}>
                      <div style={{ display: "inline-flex", gap: "6px" }}>
                        <Button
                          variant="primary"
                          size="sm"
                          onClick={() => handleOpenVideo(recording)}
                        >
                          <Play size={12} />
                        </Button>
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() => handleDownload(recording)}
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
            onClick={(e) => e.stopPropagation()}
          >
            <div className="recording-player-modal__header">
              <div className="recording-player-modal__title-group">
                <Video size={18} style={{ color: "#00a3ff" }} />
                <div>
                  <div className="recording-player-modal__title" style={{ display: "flex", alignItems: "center", gap: "8px" }}>
                    <span>
                      [{activeVideo.cameraId}]{" "}
                      {activeVideo.areaName || activeVideo.building || ""}
                    </span>
                    {activeVideo.status === "RECORDING" && (
                      <span className="recording-card__live-badge" style={{ position: "static", padding: "2px 6px", fontSize: "10px" }}>
                        <span className="recording-live-pulse-dot" /> Đang ghi hình
                      </span>
                    )}
                  </div>
                  <div style={{ fontSize: "12px", color: "#9ca3af" }}>
                    {formatDisplayTime(activeVideo.startTime)} — Thời lượng: {measuredDurationText || activeVideo.duration} ({activeVideo.fileSize})
                  </div>
                </div>
              </div>

              <button
                type="button"
                className="recording-player-modal__close"
                onClick={() => setActiveVideo(null)}
              >
                <X size={20} />
              </button>
            </div>

            <div className="recording-player-modal__video-wrapper">
              {videoError ? (
                <div style={{
                  display: "flex",
                  flexDirection: "column",
                  alignItems: "center",
                  justifyContent: "center",
                  height: "100%",
                  padding: "24px",
                  textAlign: "center",
                  color: "#f87171",
                  background: "radial-gradient(circle, rgba(239,68,68,0.15) 0%, rgba(0,0,0,0.95) 100%)",
                }}>
                  <AlertTriangle size={42} style={{ marginBottom: "12px", color: "#ef4444" }} />
                  <div style={{ fontSize: "16px", fontWeight: 600, color: "#fff", marginBottom: "6px" }}>
                    Không thể phát trực tiếp video trên trình duyệt
                  </div>
                  <div style={{ fontSize: "13px", color: "#9ca3af", maxWidth: "480px", marginBottom: "16px", lineHeight: 1.5 }}>
                    Tệp video có thể vừa được tạo, đang ghi hình chưa kết thúc hoặc codec của tệp cũ không hỗ trợ HTML5. Bạn có thể bấm nút bên dưới để tải trực tiếp file về máy mở bằng VLC hoặc Windows Media Player.
                  </div>
                  <Button
                    variant="primary"
                    size="md"
                    onClick={() => handleDownload(activeVideo)}
                  >
                    <Download size={15} style={{ marginRight: "6px" }} /> Tải tệp MP4 về máy ({activeVideo.fileSize})
                  </Button>
                </div>
              ) : (
                <video
                  key={activeVideo.id || activeVideo.videoUrl}
                  src={activeVideo.videoUrl}
                  controls
                  autoPlay
                  preload="auto"
                  type="video/mp4"
                  className="recording-player-modal__video"
                  onLoadedMetadata={(e) => {
                    const sec = e.currentTarget?.duration;
                    if (Number.isFinite(sec) && sec > 0) {
                      const totalSec = Math.max(1, Math.round(sec));
                      const m = String(Math.floor(totalSec / 60)).padStart(2, "0");
                      const s = String(totalSec % 60).padStart(2, "0");
                      setMeasuredDurationText(
                        activeVideo.status === "RECORDING"
                          ? `${m}:${s} (đang ghi)`
                          : `${m}:${s} (${totalSec}s)`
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
                  <strong>Phân loại:</strong> {activeVideo.eventType === "SECURITY_EVENT" ? "Bằng chứng sự cố an ninh" : "Video ghi hình định kỳ"}
                </div>
                <div>
                  <strong>Độ phân giải & Định dạng:</strong> {activeVideo.resolution || "—"} — {activeVideo.format || "MP4"}
                </div>
                <div>
                  <strong>Vị trí:</strong> {activeVideo.building} - {activeVideo.areaName}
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
                <Download size={14} style={{ marginRight: "6px" }} /> Tải xuống file MP4
              </Button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
