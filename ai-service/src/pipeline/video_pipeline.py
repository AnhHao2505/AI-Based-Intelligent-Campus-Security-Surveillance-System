import copy
import threading
import time
import logging
from concurrent.futures import TimeoutError as FutureTimeoutError
import cv2
import numpy as np
from typing import Dict, List, Optional, Tuple, Any

from ..config import settings
from ..core.entity import Point, TrackedPerson, SecurityAlertEvent, RoiPolygonConfig, BoundingBox, MotionResult, format_utc_iso_ms
from ..core.motion_detector import MotionDetector
from ..core.zone_state_machine import ZoneStateMachine, ZoneState
from ..core.human_detector import ANIMAL_CLASS_NAMES, HumanDetector
from ..core.pose_orientation import PoseOrientationChecker
from ..core.face_detector import FaceDetector
from ..core.face_matcher import FaceMatcher
from ..core.face_liveness import (
    LIVENESS_MODE_ENFORCE,
    LIVENESS_MODE_OFF,
    REASON_FACE_TOO_SMALL,
    create_face_liveness_checker,
    normalize_liveness_mode,
)
from ..core.access_reasons import is_identity_gone_reason
from .detection_settings import DetectionSettings
from .track_context import FaceScanJob, TrackContext, new_identify_stats
from ..core.frame_analysis_engine import FrameAnalysisEngine
from ..core.alert_gate import AlertGate
from ..core.tailgating_detector import (
    REASON_AUTHORIZED_LATE,
    REASON_SUPERSEDED_BY_INCIDENT,
    TRIGGER_PEEL_OFF,
    TRIGGER_SWALLOWED,
    TRIGGER_TRAILING,
    TailgatingDetector,
    TailgatingResolution,
    TailgatingSuspicion,
)

_TAILGATING_TRIGGER_REASONS = {
    TRIGGER_TRAILING: "Người đi bám sát sau người có quyền",
    TRIGGER_SWALLOWED: "Người nấp kín sau lưng người có quyền",
    TRIGGER_PEEL_OFF: "Người tách ra từ sau người có quyền",
}
_SUPERSEDING_INCIDENT_TYPES = frozenset({
    "UNAUTHORIZED_PERSON",
    "PERSON_INTRUSION",
    "FACE_SPOOF",
    "DISGUISED_PERSON",
})
from ..integration.mqtt_client import get_security_mqtt_client
from ..integration.storage_service import StorageService
from ..utils.visualizer import FrameVisualizer
from ..utils.geometry import is_point_in_polygon, scale_polygon_to_frame, normalize_polygon_to_unit
from ..utils.hardware_accel import allocate_worker_device
from .incident_recorder import incident_recording_manager

logger = logging.getLogger(__name__)

# Hẹn hỏi lại backend sau bấy nhiêu giây khi mốc starts_at/expires_at đã qua theo đồng hồ AI (lệch giờ giữa hai máy).
# Tham số kỹ thuật chống lặp gọi backend, không phải tham số nghiệp vụ.
WINDOW_RECHECK_RETRY_SECONDS = 1.0

class VideoPipeline:
    """
    Pipeline tích hợp toàn diện quy trình phân tích luồng Video:
    1. Tiền xử lý chuyển động & Chống phá hoại (OpenCV MOG2 MotionDetector)
    2. Cổng lọc tải & Máy trạng thái chốt giữ (ZoneStateMachine Latch)
    3. Human Detection & Tracking (YOLO26 + ByteTrack)
    4. Đối soát ngụy trang / Xâm nhập bất thường (SUSPICIOUS_MOVING_OBJECT)
    5. Crop vùng người & Face Detection (SCRFD)
    6. Face Recognition Matching (pgvector Cosine Search)
    7. Violation Analysis (ROI Polygon Check)
    8. Cảnh báo tự động (MTQQ Event + MinIO Snapshot Upload)
    9. Visualization & Overlay Rendering
    """
    def __init__(
        self,
        camera_code: str,
        roi_polygon: Optional[List[Point]] = None,
        conf_threshold: Optional[float] = None,
        model_yolo_path: Optional[str] = None,
        model_face_detector_path: Optional[str] = None,
        model_scrfd_path: Optional[str] = None,
        roi_polygons: Optional[List[Any]] = None,
        after_hour_start: Optional[str] = None,
        after_hour_end: Optional[str] = None,
        enable_motion_gating: bool = True,
        max_motion_track_hold_seconds: Optional[float] = None,
        analysis_max_fps: Optional[float] = None,
        device: Optional[Any] = None
    ):
        self.analysis_max_fps = analysis_max_fps if analysis_max_fps is not None else settings.ANALYSIS_MAX_FPS
        self.camera_code = camera_code
        self.roi_polygon = roi_polygon or []
        self.roi_polygons: List[RoiPolygonConfig] = []

        if roi_polygons:
            self.set_roi_config(roi_polygons)
        elif self.roi_polygon:
            self.set_roi_polygon(self.roi_polygon)

        # Khởi tạo các module core
        yolo_path = model_yolo_path or settings.MODEL_YOLO_PATH
        face_path = model_face_detector_path or model_scrfd_path or settings.MODEL_FACE_DETECTOR_PATH
        detector_conf = conf_threshold if conf_threshold is not None else settings.DEFAULT_DETECTION_CONFIDENCE
        ah_start = after_hour_start or settings.DEFAULT_AFTER_HOUR_START
        ah_end = after_hour_end or settings.DEFAULT_AFTER_HOUR_END

        yolo_device, onnx_device_id = allocate_worker_device(device)
        self.assigned_device = yolo_device
        self.assigned_device_id = onnx_device_id

        req_dev_str = str(device if device is not None else settings.AI_DEVICE).strip().lower()
        hd_device = yolo_device if (yolo_device != "cpu" or req_dev_str == "cpu") else "auto"

        logger.info(
            f"Khởi tạo VideoPipeline cho Camera [{camera_code}] (device={yolo_device}, onnx_device_id={onnx_device_id})..."
        )
        # G4 P3: detector mới (đổi model) chờ thay ở đầu frame kế tiếp, dưới lock. Tạo TRƯỚC khi đăng ký với
        # model_switcher: commit đổi model chạy xen giữa có thể giao detector mới ngay.
        self._detector_swap_lock = threading.Lock()
        self._pending_detector: Optional[Any] = None
        # G4 PA3: lúc nhận yêu cầu thay (đồng hồ monotonic), hàm báo đã thay, số phát hiện khác IGNORE ở khung YOLO gần nhất
        self._pending_requested_at: Optional[float] = None
        self._pending_on_swapped: Optional[Any] = None
        self._last_yolo_track_count: Optional[int] = None
        # G4 PA3: ByteTrack của model mới cấp lại ID từ 1 (BYTETracker.__init__ gọi reset_id). ID của detector mới được
        # cộng offset = ID lớn nhất đã cấp + 1, để người mới không đọc nhầm bản ghi cũ (_tracks, active_tracks, tailgating)
        self._track_id_offset: int = 0
        self._max_track_id_seen: int = -1
        # G4 P3: pipeline tạo sau khi đã đổi model dùng model đang có hiệu lực (ONNX tải lên) + chính sách lớp
        from .model_switcher import active_detector_kwargs
        active_kwargs = active_detector_kwargs(self)
        if model_yolo_path is None and active_kwargs.get("model_path"):
            yolo_path = active_kwargs["model_path"]
        detector_kwargs = {"class_policies": active_kwargs["class_policies"]} if active_kwargs.get("class_policies") else {}
        if active_kwargs.get("imgsz"):
            detector_kwargs["imgsz"] = active_kwargs["imgsz"]   # G4 E1: model tải lên
        from .model_switcher import owns_model_report
        if owns_model_report():
            detector_kwargs["register_info"] = False   # G4 PA3: chỉ switcher báo SHA cho heartbeat
        detector_kwargs["model_generation"] = getattr(self, "_model_generation", 0)   # G4 H2: SHA ghi kèm thế hệ
        self.human_detector = HumanDetector(
            model_path=yolo_path,
            conf_threshold=detector_conf,
            device=hd_device,
            analysis_fps=self.analysis_max_fps,
            **detector_kwargs,
        )
        # Vật thể LOG_ONLY đã ghi log (theo lớp + track_id), giới hạn kích thước
        self._logged_object_keys: set = set()
        # Lớp ALERT: đợt đang theo dõi / chờ xác nhận theo tên lớp, và lần phát cuối (cooldown) theo tên lớp
        self._object_alert_episodes: Dict[str, Dict[str, Any]] = {}
        self._object_alert_last_time: Dict[str, float] = {}
        self.face_detector = FaceDetector(
            model_path=face_path,
            score_threshold=settings.DEFAULT_FACE_CONFIDENCE,
            device_id=onnx_device_id,
        )
        self.face_matcher = (
            FaceMatcher()
            if not onnx_device_id
            else FaceMatcher(device_id=onnx_device_id)
        )
        # Chống giả mạo bằng ảnh in (chỉ chạy sau khi ArcFace khớp); mode off -> None
        self.face_liveness_mode = normalize_liveness_mode(settings.FACE_LIVENESS_MODE)
        self.face_liveness = create_face_liveness_checker(device_id=onnx_device_id)
        self._onnx_device_id = onnx_device_id
        # V178: cài đặt phát hiện của camera do Backend gửi (EdgeMqttAgent -> apply_detection_settings).
        # Chưa nhận: mặc định chạy cả ngày lẫn đêm, bật mọi loại cảnh báo trừ tailgating (V186, không còn luật theo loại camera).
        self.detection_settings = DetectionSettings()
        self.analysis_engine = FrameAnalysisEngine(after_hour_start=ah_start, after_hour_end=ah_end)
        self.analysis_engine.alert_gate = self.detection_settings.alert_gate()
        self.pose_checker = PoseOrientationChecker(
            model_path=getattr(settings, "MODEL_POSE_PATH", "yolo11n-pose.pt"),
            device=yolo_device,
            mask_world_model_path=getattr(settings, "MODEL_MASK_WORLD_PATH", None),
        )
        self._track_pose_scan_times: dict = {}

        # Khởi tạo module Motion Detector & State Machine
        self.enable_motion_gating = enable_motion_gating
        self.max_motion_track_hold_seconds = max_motion_track_hold_seconds if max_motion_track_hold_seconds is not None else settings.MAX_MOTION_TRACK_HOLD_SECONDS
        self.motion_detector = MotionDetector(
            history=500,
            var_threshold=25.0,
            min_motion_area=settings.MIN_MOTION_AREA,
            lighting_spike_ratio=0.70
        )
        self.state_machine = ZoneStateMachine(
            cooldown_seconds=5.0,
            motion_to_occupied_seconds=1.0
        )

        # Cấu hình tối ưu nhận diện khuôn mặt cho track chưa định danh (P0-02)
        self.face_scan_throttling_enabled = settings.FACE_SCAN_THROTTLING_ENABLED
        self.face_scan_initial_interval = settings.FACE_SCAN_INITIAL_INTERVAL
        self.face_scan_initial_window = settings.FACE_SCAN_INITIAL_WINDOW_SECONDS
        self.face_scan_backoff_interval = settings.FACE_SCAN_BACKOFF_INTERVAL
        self.face_min_crop_size = settings.FACE_MIN_CROP_SIZE
        self.face_min_laplacian_variance = settings.FACE_MIN_LAPLACIAN_VARIANCE
        # Trạng thái theo track (throttle quét mặt / ArcFace, chống giả mạo, bộ đếm độ trễ): track_id -> TrackContext
        self._tracks: Dict[int, TrackContext] = {}
        self._identify_stats_lock = threading.Lock()
        self._last_occupied_motion_time: float = 0.0
        self._cached_motion_res = None
        self._suspicious_motion_start_time: Optional[float] = None
        self._last_suspicious_candidate_time: Optional[float] = None
        self._last_suspicious_motion_time: float = 0.0
        self._suspicious_motion_cooldown: float = float(settings.SUSPICIOUS_MOTION_COOLDOWN_SECONDS)
        self.suspicious_motion_min_duration: float = float(settings.SUSPICIOUS_MOTION_MIN_DURATION)
        self.suspicious_motion_gap_tolerance: float = float(settings.SUSPICIOUS_MOTION_GAP_TOLERANCE)
        # G1 (TH4): chuyển động đủ min_duration -> PENDING, chờ thêm suspicious_motion_confirm_seconds; YOLO thấy người
        # trùng vùng chuyển động trong lúc chờ -> huỷ. Hết giờ chờ -> phát với detected_at = lúc bắt đầu chuyển động,
        # ảnh = frame có tổng diện tích chuyển động trong ROI lớn nhất từ lúc bắt đầu tới lúc phát.
        self.suspicious_motion_confirm_seconds: float = float(settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS)
        self._suspicious_pending_since: Optional[float] = None
        self._suspicious_region_boxes: List[BoundingBox] = []
        self._suspicious_best_area: float = 0.0
        self._suspicious_best_frame: Optional[np.ndarray] = None
        self._suspicious_best_boxes: List[BoundingBox] = []
        # event_id -> ảnh bằng chứng riêng của cảnh báo (thay cho frame lúc phát)
        self._alert_snapshot_overrides: Dict[str, np.ndarray] = {}
        self.tailgating_detector = TailgatingDetector()
        self._pending_access_checks = set()
        self._pending_checks_lock = threading.Lock()
        self._invalidated_users_lock = threading.Lock()
        self._invalidated_user_codes = set()
        self._invalidate_all_users = False
        self.heartbeat_interval_seconds: float = float(settings.MOTION_GATING_HEARTBEAT_SECONDS)

        # Khởi tạo các module tích hợp
        from concurrent.futures import ThreadPoolExecutor
        self.access_executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix=f"access-{camera_code}")
        # Ghi log VÀO/RA ROI (skip_cache, không ảnh hưởng hiển thị) chạy executor riêng để không chặn hàng đợi
        # kiểm tra quyền -> người vừa nhận diện xong không phải chờ các request ghi log phía trước.
        self.access_log_executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix=f"access-log-{camera_code}")
        self.upload_executor = ThreadPoolExecutor(max_workers=4, thread_name_prefix=f"upload-{camera_code}")
        self.io_executor = ThreadPoolExecutor(max_workers=4, thread_name_prefix=f"io-{camera_code}")
        self.executor = self.io_executor  # Backward compatibility
        self.mqtt_client = get_security_mqtt_client()
        self.kafka_producer = self.mqtt_client  # Backward compatibility
        self.storage_service = StorageService()
        self.visualizer = FrameVisualizer()
        self._last_heartbeat_time: Optional[float] = None

        # Vòng đời ghi hình sự cố (Incident Recording Lifecycle):
        # 1. Bắt đầu ghi hình sau 2 giây kể từ phát hiện đầu tiên (2s start delay)
        # 2. Kết thúc ghi hình khi không còn phát hiện sự cố (end when no detection anymore)
        # 3. Bảo vệ click "Đã xem" không ngắt video
        self.incident_start_delay_seconds: float = float(settings.INCIDENT_RECORDING_START_DELAY_SECONDS)
        self.incident_no_detection_timeout_seconds: float = float(settings.INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS)
        self._incident_first_detected_at: Optional[float] = None
        self._incident_last_detected_at: Optional[float] = None
        self._pending_incident_params: Optional[Dict[str, Any]] = None
        self._incident_recording_active: bool = False
        self._is_daytime_sleeping: bool = False

    @property
    def is_incident_active_or_pending(self) -> bool:
        """Kiểm tra có đang ghi hình sự cố hoặc đang trong đếm ngược 2s hay không"""
        return bool(
            self._incident_first_detected_at is not None
            or self._incident_recording_active
        )

    def reset_incident_state(self):
        """Khôi phục trạng thái bộ đếm ghi hình sự cố"""
        self._incident_first_detected_at = None
        self._incident_last_detected_at = None
        self._pending_incident_params = None
        self._incident_recording_active = False

    def _track_ctx(self, track_id: int, current_time: float) -> TrackContext:
        """TrackContext của track (tạo mới với bộ đếm độ trễ bắt đầu từ current_time nếu chưa có)."""
        ctx = self._tracks.get(track_id)
        if ctx is None:
            ctx = TrackContext(stats=new_identify_stats(current_time))
            self._tracks[track_id] = ctx
        return ctx

    def _record_access_checked(self, track_id: int, user_code: Optional[str], current_time: Optional[float] = None):
        """Ghi nhận mốc thời gian có kết quả thẩm định quyền và kích hoạt log hiệu năng (IdentifyLatency)"""
        ctx = self._tracks.get(track_id)
        stats = ctx.stats if ctx is not None else None
        if not stats:
            return
        # Được gọi từ cả luồng phân tích lẫn access_executor -> khoá để không in log 2 lần
        with self._identify_stats_lock:
            now = current_time or time.time()
            if stats.get("access_checked_time") is None:
                stats["access_checked_time"] = now
            if user_code and not stats.get("matched_code"):
                stats["matched_code"] = user_code
            if stats.get("first_matched_time") is not None and not stats.get("latency_logged", False):
                self._log_identify_latency(track_id, stats, now)

    def _log_identify_latency(self, track_id: int, stats: dict, current_time: float):
        """In MỘT dòng log INFO tóm tắt hiệu năng nhận diện khi track được định danh hoặc bị xóa"""
        if stats.get("latency_logged", False):
            return
        stats["latency_logged"] = True

        first_seen = stats.get("first_seen_time", current_time)
        first_matched = stats.get("first_matched_time")
        access_checked = stats.get("access_checked_time")
        target = stats.get("matched_code")

        drop_nf = stats.get("drop_no_face", 0)
        drop_ts = stats.get("drop_too_small", 0)
        drop_bl = stats.get("drop_blurry", 0)
        drop_ls = stats.get("drop_low_score", 0)
        best_sc = stats.get("best_unmatched_score", 0.0)

        if first_matched is not None and target:
            see_to_match = max(0.0, first_matched - first_seen)
            if access_checked is not None:
                match_to_access = max(0.0, access_checked - first_matched)
                access_str = f"khớp→có quyền {match_to_access:.2f}s"
            else:
                access_str = "khớp→có quyền N/A"
            logger.info(
                f"⏱️ [IdentifyLatency:{self.camera_code}] Track #{track_id} -> {target}: "
                f"thấy→khớp {see_to_match:.2f}s, {access_str}, "
                f"bỏ: không mặt={drop_nf}, nhỏ={drop_ts}, mờ={drop_bl}, dưới ngưỡng={drop_ls} (best {best_sc:.2f})"
            )
        else:
            duration = max(0.0, current_time - first_seen)
            logger.info(
                f"⏱️ [IdentifyLatency:{self.camera_code}] Track #{track_id} -> CHƯA ĐỊNH DANH (tồn tại {duration:.2f}s), "
                f"bỏ: không mặt={drop_nf}, nhỏ={drop_ts}, mờ={drop_bl}, dưới ngưỡng={drop_ls} (best {best_sc:.2f})"
            )

    def _apply_access_decision(self, face_info, is_allowed: bool, access_reason: str, area_name: Optional[str],
                               access_source: Optional[str] = None, access_deny_reason: Optional[str] = None,
                               track_id: Optional[int] = None, expires_at: Optional[float] = None,
                               starts_at: Optional[float] = None, verification_status: Optional[str] = None):
        # starts_at chỉ có nghĩa khi bị từ chối, expires_at chỉ khi được phép. Backend chỉ trả mốc nằm sau thời điểm
        # nó xét; nếu mốc đã qua theo đồng hồ AI thì hai máy lệch giờ -> hẹn hỏi lại sau WINDOW_RECHECK_RETRY_SECONDS
        # thay vì bỏ mốc (bỏ mốc sẽ làm người kẹt màu cũ tới lượt quét lại kế tiếp).
        now_ts = time.time()
        effective_starts_at = None
        if starts_at is not None and not is_allowed:
            effective_starts_at = starts_at if starts_at > now_ts else now_ts + WINDOW_RECHECK_RETRY_SECONDS
        effective_expires_at = None
        if expires_at is not None and is_allowed:
            effective_expires_at = expires_at if expires_at > now_ts else now_ts + WINDOW_RECHECK_RETRY_SECONDS

        # Chỉ gỡ danh tính khi Backend báo NGƯỜI không còn (không gỡ khi "Camera/Khu vực không tồn tại")
        if is_identity_gone_reason(access_reason, access_deny_reason):
            face_info.matched_code = None
            face_info.matched_name = None
            face_info.is_authorized = False
            face_info.access_reason = "Đối tượng không xác định"
            face_info.access_source = None
            face_info.access_deny_reason = None
            face_info.expires_at = None
            face_info.starts_at = None
            face_info.access_verification_status = None
        else:
            face_info.is_authorized = is_allowed
            face_info.access_reason = access_reason
            face_info.area_name = area_name
            face_info.access_source = access_source
            face_info.access_deny_reason = access_deny_reason
            face_info.expires_at = effective_expires_at
            face_info.starts_at = effective_starts_at
            face_info.access_verification_status = verification_status
        face_info.access_checked = True
        target_name = face_info.matched_name or face_info.matched_code or "Đối tượng"
        logger.info(
            f"🚪 [VideoPipeline:{self.camera_code}] [AccessDecision] Thẩm quyền của [{target_name}] tại [{area_name or self.camera_code}]: "
            f"{'✅ HỢP LỆ' if face_info.is_authorized else '⛔ TỪ CHỐI'} (Lý do: {face_info.access_reason}, Nguồn: {face_info.access_source or 'N/A'}, Bắt đầu: {face_info.starts_at}, Hết hạn: {face_info.expires_at})"
        )
        # Không dò track_id bằng cách duyệt active_tracks: hàm này chạy cả trên luồng access_executor / API,
        # duyệt dict trong lúc luồng phân tích sửa sẽ gây "dictionary changed size during iteration".
        if track_id is not None:
            self._record_access_checked(track_id, face_info.matched_code)
            existing = self.analysis_engine.active_tracks.get(track_id)
            if existing is not None:
                existing.expires_at = effective_expires_at
                existing.starts_at = effective_starts_at

    def _handle_identity_switch(
        self,
        track_id: int,
        old_code: str,
        new_code: str,
        roi_label: str,
        need_entry: bool = True
    ):
        """
        Xử lý đổi danh tính từ old_code sang new_code (POINT-08):
        Ghi ENTRY(new_code) nếu need_entry=True.
        (Lưu ý: Không gửi EXIT vì Backend đã bỏ chức năng ghi nhận EXIT).
        """
        if need_entry and self.face_matcher and new_code:
            try:
                logger.info(f"🔄 [Identity Switch] Ghi nhận ENTRY cho mã mới: {new_code} (thay thế {old_code})")
                res = self.face_matcher.check_camera_access(
                    self.camera_code,
                    new_code,
                    roi_label=roi_label,
                    event_direction="ENTRY",
                    skip_cache=True,
                )
                is_allowed = res[0]
                access_reason = res[1]
                area_name = res[2]
                access_source = res[3] if len(res) >= 4 else None
                deny_reason = res[4] if len(res) >= 5 else None
                expires_at = getattr(res, "expires_at", None) if hasattr(res, "expires_at") else (res[5] if len(res) >= 6 else None)
                starts_at = getattr(res, "starts_at", None) if hasattr(res, "starts_at") else (res[6] if len(res) >= 7 else None)
                ver_status = getattr(res, "verification_status", None) if hasattr(res, "verification_status") else None
                existing = self.analysis_engine.active_tracks.get(track_id)
                if existing and existing.face_info and existing.face_info.matched_code == new_code:
                    self._apply_access_decision(existing.face_info, is_allowed, access_reason, area_name, access_source, deny_reason, track_id=track_id, expires_at=expires_at, starts_at=starts_at, verification_status=ver_status)
                    existing.roi_entry_logged = True
            except Exception as e:
                logger.warning(f"[VideoPipeline] Lỗi khi ghi ENTRY cho mã mới {new_code}: {e}")

    def _async_resolve_camera_access(self, track_id: int, user_code: str, roi_label: str):
        try:
            res = self.face_matcher.check_camera_access(
                self.camera_code,
                user_code,
                roi_label=roi_label,
                event_direction=None
            )
            is_allowed = res[0]
            access_reason = res[1]
            area_name = res[2]
            access_source = res[3] if len(res) >= 4 else None
            deny_reason = res[4] if len(res) >= 5 else None
            expires_at = getattr(res, "expires_at", None) if hasattr(res, "expires_at") else (res[5] if len(res) >= 6 else None)
            starts_at = getattr(res, "starts_at", None) if hasattr(res, "starts_at") else (res[6] if len(res) >= 7 else None)
            ver_status = getattr(res, "verification_status", None) if hasattr(res, "verification_status") else None
            existing = self.analysis_engine.active_tracks.get(track_id)
            if existing and existing.face_info and existing.face_info.matched_code == user_code:
                self._apply_access_decision(existing.face_info, is_allowed, access_reason, area_name, access_source, deny_reason, track_id=track_id, expires_at=expires_at, starts_at=starts_at, verification_status=ver_status)
        except Exception as e:
            logger.warning(f"[VideoPipeline] Lỗi kiểm tra quyền bất đồng bộ cho user {user_code}: {e}")
        finally:
            with self._pending_checks_lock:
                self._pending_access_checks.discard(f"{self.camera_code}:{user_code}")

    def invalidate_access_for_users(self, user_codes: Optional[List[str]] = None) -> int:
        """Xoá cache quyền và đánh dấu track đang hoạt động cần hỏi lại Backend ngay ở frame kế tiếp."""
        cleared = 0
        if self.face_matcher and hasattr(self.face_matcher, "invalidate_access_cache"):
            cleared = self.face_matcher.invalidate_access_cache(user_codes)
        with self._invalidated_users_lock:
            if not user_codes:
                self._invalidate_all_users = True
                self._invalidated_user_codes.clear()
            else:
                for code in user_codes:
                    c = str(code or "").strip()
                    if c:
                        self._invalidated_user_codes.add(c)
        return cleared

    def _async_record_roi_access(
        self,
        user_code: str,
        roi_label: str,
        direction: str,
        duration: Optional[float] = None,
        track_id: Optional[int] = None,
        force_recheck: bool = False
    ):
        """
        Ghi nhận sự kiện ROI về backend (backend ghi nhật ký ra vào). Với lượt hỏi lại do chạm mốc starts_at /
        expires_at (force_recheck, có track_id): áp kết quả vào đúng track đó và đặt cờ window_recheck_result_ready
        để engine xét lại màu / cảnh báo. Không dò track theo mã người bằng cách duyệt active_tracks (luồng này chạy
        song song với luồng phân tích).
        """
        try:
            res = self.face_matcher.check_camera_access(
                self.camera_code,
                user_code,
                roi_label=roi_label,
                event_direction=direction,
                duration_seconds=duration,
                skip_cache=True
            )
            is_allowed = res[0]
            access_reason = res[1]
            area_name = res[2]
            access_source = res[3] if len(res) >= 4 else None
            deny_reason = res[4] if len(res) >= 5 else None
            expires_at = getattr(res, "expires_at", None) if hasattr(res, "expires_at") else (res[5] if len(res) >= 6 else None)
            starts_at = getattr(res, "starts_at", None) if hasattr(res, "starts_at") else (res[6] if len(res) >= 7 else None)
            ver_status = getattr(res, "verification_status", None) if hasattr(res, "verification_status") else None

            if not force_recheck or track_id is None:
                return
            target_track = self.analysis_engine.active_tracks.get(track_id)
            if target_track and target_track.face_info and target_track.face_info.matched_code == user_code:
                self._apply_access_decision(
                    target_track.face_info,
                    is_allowed,
                    access_reason,
                    area_name,
                    access_source,
                    deny_reason,
                    track_id=target_track.track_id,
                    expires_at=expires_at,
                    starts_at=starts_at,
                    verification_status=ver_status,
                )
                target_track.window_recheck_result_ready = True
        except Exception as e:
            logger.warning(f"[VideoPipeline] Lỗi khi ghi nhận ROI access cho {user_code}: {e}")

    def _apply_roi_access_result(self, face, result):
        self._apply_access_decision(
            face, result[0], result[1], result[2],
            result[3] if len(result) >= 4 else None,
            result[4] if len(result) >= 5 else None,
            expires_at=getattr(result, "expires_at", None),
            starts_at=getattr(result, "starts_at", None),
            verification_status=getattr(result, "verification_status", None),
        )
        return face

    def _roi_access_fallback(self, camera_code, face, now):
        result = self.face_matcher.access_unavailable(camera_code, face.matched_code, now, "Quá thời gian chờ")
        return self._apply_roi_access_result(face, result)

    def _check_roi_pass_access(self, pass_id, face, roi_label):
        try:
            result = self.face_matcher.check_camera_access(
                self.camera_code, face.matched_code, roi_label=roi_label,
                event_direction="ENTRY", duration_seconds=0.0, skip_cache=True,
            )
            self.analysis_engine.queue_roi_access_result(pass_id, self._apply_roi_access_result(face, result))
        except Exception:
            logger.exception("Không nhận được kết quả check-entry cho lượt ROI %s", pass_id)

    def set_roi_polygon(self, polygon: List[Point]):
        """Cập nhật tọa độ vùng cấm ROI (đơn lẻ, tương thích ngược)"""
        self.roi_polygon = polygon
        self.roi_polygons = [
            RoiPolygonConfig(
                label="Vùng ROI",
                vertices=polygon
            )
        ]

    def set_analysis_max_fps(self, fps: float):
        """Cập nhật giới hạn FPS phân tích cho VideoPipeline (P0-03)"""
        self.analysis_max_fps = fps
        if hasattr(self, "human_detector") and self.human_detector:
            self.human_detector.set_analysis_fps(fps)

    def set_roi_config(self, polygons: Optional[List[Any]] = None):
        """Cập nhật danh sách đa polygon ROI đầy đủ thuộc tính chuẩn hóa"""
        configs: List[RoiPolygonConfig] = []
        if polygons:
            for p in polygons:
                if isinstance(p, RoiPolygonConfig):
                    configs.append(p)
                elif isinstance(p, dict):
                    raw_vertices = p.get("vertices", [])
                    ref_w = p.get("reference_width", 1920)
                    ref_h = p.get("reference_height", 1080)
                    pts = normalize_polygon_to_unit(raw_vertices, ref_w, ref_h)
                    configs.append(
                        RoiPolygonConfig(
                            label=p.get("label", ""),
                            target_area_id=p.get("target_area_id"),
                            vertices=pts
                        )
                    )
        self.roi_polygons = configs
        if configs:
            self.roi_polygon = configs[0].vertices
        else:
            self.roi_polygon = []

    @staticmethod
    def _is_box_overlapping_any(
        box: BoundingBox,
        targets: List[BoundingBox],
        overlap_threshold: float = 0.08,
        margin: float = 35.0
    ) -> bool:
        """
        Kiểm tra xem 1 box (ví dụ motion box) có nằm trong, trùng lặp hoặc sát cơ thể (margin) với bất kỳ target box (human box) nào không.
        Mở rộng margin 35-50px để bao quát bàn chân đang bước, cánh tay vung và bóng đổ của người.
        """
        if not targets:
            return False

        box_area = max(1.0, (box.x2 - box.x1) * (box.y2 - box.y1))
        cx = (box.x1 + box.x2) / 2.0
        cy = (box.y1 + box.y2) / 2.0

        for tgt in targets:
            exp_x1 = tgt.x1 - margin
            exp_y1 = tgt.y1 - margin
            exp_x2 = tgt.x2 + margin
            exp_y2 = tgt.y2 + margin + 15.0  # Thêm margin hướng xuống cho bước chân & bóng đổ sàn

            # 1. Nếu tâm của motion box nằm trong expanded human box
            if (exp_x1 <= cx <= exp_x2) and (exp_y1 <= cy <= exp_y2):
                return True

            # 2. Hoặc diện tích phần giao cắt chiếm >= overlap_threshold diện tích của motion box
            ix1 = max(box.x1, exp_x1)
            iy1 = max(box.y1, exp_y1)
            ix2 = min(box.x2, exp_x2)
            iy2 = min(box.y2, exp_y2)
            inter_w = max(0.0, ix2 - ix1)
            inter_h = max(0.0, iy2 - iy1)
            inter_area = inter_w * inter_h

            if (inter_area / box_area) >= overlap_threshold:
                return True

        return False

    def process_single_frame(
        self,
        frame: np.ndarray,
        current_time: Optional[float] = None
    ) -> Tuple[np.ndarray, List[TrackedPerson], List[SecurityAlertEvent]]:
        """
        Phân tích 1 ảnh tĩnh đơn lẻ (dùng cho API analyze-frame / snapshot) mà KHÔNG làm bẩn
        tracker state (ByteTrack) hay active_tracks của pipeline luồng video dùng chung.
        """
        if frame is None or frame.size == 0:
            return frame, [], []
        # G4 P3: đổi model (nếu có) trước khi dùng detector
        self._apply_pending_detector_swap()

        if current_time is None:
            current_time = time.time()

        h, w = frame.shape[:2]
        if hasattr(self.human_detector, "detect"):
            detected_tracks = self.human_detector.detect(frame)
        else:
            detected_tracks = self.human_detector.detect_and_track(frame, persist=False)

        temp_engine = FrameAnalysisEngine(
            after_hour_start=self.analysis_engine.after_hour_start,
            after_hour_end=self.analysis_engine.after_hour_end,
            max_inactive_seconds=self.analysis_engine.max_inactive_seconds,
            unknown_alert_cooldown=self.analysis_engine.unknown_alert_cooldown
        )

        for track_id, bbox in detected_tracks:
            if getattr(bbox, "object_type", "person") == "animal":
                continue
            x1, y1, x2, y2 = bbox.to_int_xyxy()
            x1, y1 = max(0, x1), max(0, y1)
            x2, y2 = min(w, x2), min(h, y2)
            if (x2 - x1) > 20 and (y2 - y1) > 20:
                box_w, box_h = (x2 - x1), (y2 - y1)
                crop_ratio = 1.0 if (box_h / max(1, box_w)) < 1.35 else settings.UPPER_BODY_CROP_RATIO
                crop_h = int(box_h * crop_ratio)
                upper_crop = frame[y1:y1 + crop_h, x1:x2]
                if upper_crop.size > 0:
                    face_res = self.face_detector.detect_best_face_in_crop(upper_crop, offset_xy=(x1, y1))
                    if face_res:
                        fx1, fy1, fx2, fy2 = face_res.bbox.to_int_xyxy()
                        fx1, fy1 = max(0, fx1), max(0, fy1)
                        fx2, fy2 = min(w, fx2), min(h, fy2)
                        f_crop = frame[fy1:fy2, fx1:fx2]
                        if f_crop.size > 0:
                            lm = face_res.landmarks if getattr(face_res, "landmarks", None) else None
                            # Điểm mốc là toạ độ tuyệt đối trên frame -> căn mặt trên frame gốc (trước đây truyền f_crop
                            # kèm toạ độ tuyệt đối nên phép căn lệch hẳn)
                            m = self.face_matcher.match_face(frame if lm else f_crop, landmarks=lm)
                            if m and self._single_frame_is_spoof(frame, face_res, m[0]):
                                m = None
                            if m:
                                code, name, score, is_active, role = m
                                face_res.matched_code = code
                                face_res.matched_name = name
                                face_res.is_active = is_active
                                face_res.role = role
                                face_res.score = score
                                # check_camera_access trả 5 phần tử (allowed, reason, area, source, deny_reason)
                                res = self.face_matcher.check_camera_access(self.camera_code, code)
                                expires_at = getattr(res, "expires_at", None) if hasattr(res, "expires_at") else (res[5] if len(res) >= 6 else None)
                                starts_at = getattr(res, "starts_at", None) if hasattr(res, "starts_at") else (res[6] if len(res) >= 7 else None)
                                ver_status = getattr(res, "verification_status", None) if hasattr(res, "verification_status") else None
                                self._apply_access_decision(
                                    face_res, res[0], res[1], res[2],
                                    res[3] if len(res) >= 4 else None,
                                    res[4] if len(res) >= 5 else None,
                                    expires_at=expires_at,
                                    starts_at=starts_at,
                                    verification_status=ver_status,
                                )
                            else:
                                face_res.is_authorized = False
                                face_res.access_reason = "Người lạ chưa xác thực"
                                face_res.area_name = self.face_matcher.get_camera_area_name(self.camera_code) if self.face_matcher else None
                                face_res.access_checked = True
                        temp_engine.associate_face(track_id, face_res)

        active_persons, alerts, _ = temp_engine.process_frame(
            detected_tracks=detected_tracks,
            roi_polygons=self.roi_polygons if self.roi_polygons else None,
            frame_size=(w, h),
            camera_code=self.camera_code,
            current_time=current_time,
            track_roi_passes=False,
        )

        has_roi = bool(self.roi_polygons or self.roi_polygon)
        annotated_frame = FrameVisualizer.draw_all_rois(
            frame.copy(),
            polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None)
        )
        annotated_frame = self.visualizer.draw_tracked_persons(
            annotated_frame,
            active_persons,
            only_in_roi=has_roi
        )
        return annotated_frame, active_persons, alerts

    @staticmethod
    def _head_fit_cost(face_bbox, person_bbox, require_inside: bool) -> Optional[float]:
        """
        Độ lệch giữa tâm mặt và vị trí đầu kỳ vọng của một người (giữa-trên khung người), chuẩn hoá theo kích thước khung.
        Càng nhỏ càng có khả năng mặt thuộc người này. require_inside=True: mặt phải nằm trong vùng quét mặt
        (UPPER_BODY_CROP_RATIO phía trên khung) của người đó, ngược lại trả None (không phải ứng viên).
        """
        pw, ph = person_bbox.width, person_bbox.height
        if pw <= 0 or ph <= 0:
            return None
        fcx = (face_bbox.x1 + face_bbox.x2) / 2.0
        fcy = (face_bbox.y1 + face_bbox.y2) / 2.0
        if require_inside:
            upper_y2 = person_bbox.y1 + ph * settings.UPPER_BODY_CROP_RATIO
            if not (person_bbox.x1 <= fcx <= person_bbox.x2 and person_bbox.y1 <= fcy <= upper_y2):
                return None
        pcx = (person_bbox.x1 + person_bbox.x2) / 2.0
        return abs(fcx - pcx) / pw + abs(fcy - person_bbox.y1) / ph

    def _is_face_owned_by(self, face_bbox, person_bbox, other_bboxes) -> bool:
        """
        Mặt tìm thấy trong vùng quét của người này có thật sự là của người này không.
        Khi hai người đứng chồng lên nhau, vùng quét của người đứng trước thường chứa mặt người đứng sau (mặt đó lại
        rõ hơn nếu người trước đang cúi / quay đi) -> gán nhầm danh tính. Mặt thuộc về người có đầu kỳ vọng gần nhất;
        hoà điểm coi như không xác định được chủ -> không dùng để định danh.
        """
        own = self._head_fit_cost(face_bbox, person_bbox, require_inside=False)
        if own is None:
            return False
        for ob in other_bboxes:
            other = self._head_fit_cost(face_bbox, ob, require_inside=True)
            if other is not None and other <= own:
                return False
        return True

    def _is_reverify_due(self, existing, current_time: float) -> bool:
        """
        Track đã có danh tính: có quét lại mặt ở frame này không (Điểm 8).
        - Danh tính kế thừa (chưa xác thực trên chính track này): quét mọi frame tới khi xác thực hoặc gỡ.
        - Còn lại: chỉ khi điểm cao nhất từng đạt < FACE_REVERIFY_SCORE_THRESHOLD và đã qua
          FACE_REVERIFY_MIN_INTERVAL_SECONDS kể từ lần KHỚP gần nhất lẫn lần THỬ quét lại gần nhất.
          Trước đây chỉ tính từ lần khớp, nên lần thử không khớp (mặt nghiêng, quay đi) khiến người đó bị quét
          ở MỌI frame cho tới khi khớp lại.
        """
        face_info = existing.face_info
        if getattr(existing, "is_inherited_identity", False) or (face_info and getattr(face_info, "is_inherited", False)):
            return True
        prev_score = getattr(face_info, "score", 0.0) or 0.0
        if prev_score >= settings.FACE_REVERIFY_SCORE_THRESHOLD:
            return False
        last_match_t = getattr(existing, "last_face_match_time", 0.0) or existing.first_seen_time
        last_attempt_t = getattr(existing, "last_reverify_attempt_time", 0.0) or 0.0
        interval = settings.FACE_REVERIFY_MIN_INTERVAL_SECONDS
        if (current_time - max(last_match_t, last_attempt_t)) < interval:
            return False
        existing.last_reverify_attempt_time = current_time
        return True

    def _maybe_revoke_inherited_identity(self, existing, is_reverifying: bool, face_result, best_score: float) -> bool:
        """
        Track nhận danh tính KẾ THỪA (từ track vừa mất dấu gần đó) mà 2 lần quét lại ra điểm RÕ LÀ NGƯỜI KHÁC
        (điểm cao nhất < FACE_REVOKE_MAX_SCORE) -> gỡ danh tính, xử lý như người lạ.
        Điểm từ FACE_REVOKE_MAX_SCORE tới dưới ngưỡng khớp là vùng mơ hồ (người thật nghiêng mặt, mờ): không tính,
        không reset bộ đếm. Điểm <= 0 (không tính được vector) cũng không tính.
        Danh tính tự nhận diện trên chính track này (không kế thừa) không bao giờ bị gỡ ở đây.
        """
        if not (is_reverifying and existing is not None and existing.face_info is not None
                and existing.face_info.matched_code):
            return False
        inherited = getattr(existing, "is_inherited_identity", False) or getattr(existing.face_info, "is_inherited", False)
        if not inherited:
            return False
        revoke_max = float(settings.FACE_REVOKE_MAX_SCORE)
        if best_score <= 0.0 or best_score >= revoke_max:
            return False
        existing.inherited_mismatch_count = getattr(existing, "inherited_mismatch_count", 0) + 1
        if existing.inherited_mismatch_count < 2:
            return False

        old_code = existing.face_info.matched_code
        logger.warning(
            f"🕵️ [VideoPipeline:{self.camera_code}] Track #{existing.track_id}: danh tính kế thừa [{old_code}] "
            f"2 lần ra điểm rõ là người khác (< {revoke_max:.2f}) -> gỡ danh tính, xử lý như người lạ"
        )
        self._clear_track_identity(existing, face_result, f"Danh tính kế thừa {old_code} không khớp khuôn mặt")
        return True

    def _clear_track_identity(self, existing, face_result, display_reason: str) -> None:
        """Gỡ danh tính của track (face_result không mang mã người) -> engine xử lý như người lạ từ frame sau."""
        existing.face_info = face_result
        existing.face_detected = True
        existing.is_inherited_identity = False
        existing.inherited_mismatch_count = 0
        existing.identity_verified_at = None
        existing.alert_unknown_sent = False
        existing.alert_unauthorized_sent = False
        existing.unknown_verdict_time = None
        existing.unknown_verdict_session_id = None
        existing.identity_update_sent = False
        existing.entry_logged_as_unknown = False
        existing.roi_entry_logged = False
        self.analysis_engine._set_security_display_state(existing, "UNKNOWN", self.camera_code, display_reason)

    def _single_frame_is_spoof(self, frame: np.ndarray, face_res, matched_code: str) -> bool:
        """Ảnh tĩnh đơn lẻ (analyze-frame): enforce -> bỏ kết quả khớp nếu ảnh bị kết luận là ảnh in."""
        checker = getattr(self, "face_liveness", None)
        mode = getattr(self, "face_liveness_mode", LIVENESS_MODE_OFF)
        if checker is None or mode != LIVENESS_MODE_ENFORCE:
            return False
        try:
            res = checker.check(frame, face_res.bbox.to_xyxy(), face_res.landmarks)
        except Exception as e:
            logger.debug(f"[VideoPipeline:{self.camera_code}] [Liveness] Lỗi kiểm tra ảnh tĩnh: {e}")
            return False
        if res.is_spoof:
            logger.warning(
                f"🖨️ [VideoPipeline:{self.camera_code}] [Liveness:{mode}] Ảnh tĩnh khớp {matched_code} nhưng nghi ẢNH IN ({res.short()})"
            )
        return res.is_spoof

    def _liveness_spoof_blocks_match(self, track_id: int, frame: np.ndarray, face_result, matched_code: str,
                                     existing, current_time: float, perf: Optional[dict] = None,
                                     precomputed=None) -> bool:
        """
        Chống giả mạo bằng ảnh in cho khuôn mặt VỪA KHỚP danh tính (src/core/face_liveness.py).
        - off: tắt, trả False.
        - enforce: trả True (bỏ kết quả khớp của frame này) khi frame bị kết luận ảnh in, hoặc track đã bị khoá vì
          có >= FACE_LIVENESS_SPOOF_FRAMES frame ảnh in. Lúc bị khoá, danh tính đang có của chính track này bị gỡ.
        - enforce + mặt quá nhỏ (FACE_TOO_SMALL) khi track chưa có danh tính và chưa từng qua LIVE: trả True và đánh
          dấu CHỜ XÁC MINH (state["pending_*"]); engine giữ ĐANG KIỂM TRA tối đa FACE_LIVENESS_PENDING_MAX_SECONDS.
        Các kết luận UNKNOWN khác (thiếu model...) không chặn. state["last_block"] = "SPOOF" / "PENDING" / None.
        """
        checker = getattr(self, "face_liveness", None)
        mode = getattr(self, "face_liveness_mode", LIVENESS_MODE_OFF)
        if checker is None or mode != LIVENESS_MODE_ENFORCE:
            return False
        ctx = self._track_ctx(track_id, current_time)
        if ctx.liveness is None:
            ctx.liveness = {"spoof": 0, "live": 0, "flagged": False, "last_log": 0.0}
        state = ctx.liveness
        state["last_block"] = None
        if state["flagged"]:
            state["last_block"] = "SPOOF"
            return True

        try:
            res = precomputed if precomputed is not None else checker.check(
                frame, face_result.bbox.to_xyxy(), face_result.landmarks
            )
        except Exception as e:
            logger.debug(f"[VideoPipeline:{self.camera_code}] [Liveness] Lỗi kiểm tra track #{track_id}: {e}")
            return False
        if perf is not None:
            perf["lv"] = res
        # Đếm frame ảnh in LIÊN TIẾP (frame LIVE reset): điểm của mặt thật dao động theo góc mặt / ánh sáng,
        # cộng dồn thì người thật đứng lâu sẽ dần bị khoá. Frame UNKNOWN (mặt nhỏ, thiếu dữ kiện) không đổi bộ đếm.
        if res.is_spoof:
            state["spoof"] += 1
        elif res.verdict == "LIVE":
            state["live"] += 1
            state["spoof"] = 0
            state.pop("pending_since", None)
            state.pop("pending_code", None)

        newly_flagged = False
        spoof_frames = max(1, int(settings.FACE_LIVENESS_SPOOF_FRAMES))
        if res.is_spoof and not state["flagged"] and state["spoof"] >= spoof_frames:
            state["flagged"] = True
            newly_flagged = True
        if res.verdict in ("LIVE", "SPOOF"):
            state["verdict"] = res.verdict
            state["live_score"] = res.model_live_score
        if res.is_spoof and matched_code:
            state["spoof_code"] = matched_code

        who_str = matched_code or "UNMATCHED"
        if res.is_spoof and (newly_flagged or (current_time - state["last_log"]) >= 2.0):
            state["last_log"] = current_time
            action = "khoá danh tính" if state["flagged"] else "bỏ kết quả khớp frame này"
            logger.warning(
                f"🖨️ [VideoPipeline:{self.camera_code}] [Liveness:{mode}] Track #{track_id} khớp {who_str} nhưng nghi "
                f"ẢNH IN ({res.short()}, frame ảnh in liên tiếp={state['spoof']}, frame thật={state['live']}) -> {action}"
            )
        else:
            logger.debug(
                f"[VideoPipeline:{self.camera_code}] [Liveness:{mode}] Track #{track_id} ({who_str}): {res.short()}"
            )

        if newly_flagged and existing is not None and getattr(existing, "track_id", None) == track_id \
                and existing.face_info is not None and existing.face_info.matched_code:
            old_code = existing.face_info.matched_code
            self._clear_track_identity(existing, face_result, f"Nghi giả mạo khuôn mặt {old_code} bằng ảnh in")
        if res.is_spoof or state["flagged"]:
            state["last_block"] = "SPOOF"
            return True

        # Chờ xác minh: mặt quá nhỏ để biết là người thật hay ảnh in. Track đã qua LIVE, hoặc đang giữ danh tính
        # (quét lại định kỳ / kế thừa) thì không chặn: mặt nhỏ ở lần quét lại không làm mất danh tính.
        has_identity = bool(
            existing is not None and getattr(existing, "face_info", None) is not None
            and getattr(existing.face_info, "matched_code", None)
        )
        pending_max = float(settings.FACE_LIVENESS_PENDING_MAX_SECONDS or 0.0)
        if (matched_code and pending_max > 0 and res.reason == REASON_FACE_TOO_SMALL and state["live"] == 0 and not has_identity):
            if state.get("pending_since") is None:
                state["pending_since"] = current_time
                logger.info(
                    f"⏳ [VideoPipeline:{self.camera_code}] [Liveness:{mode}] Track #{track_id} khớp {matched_code} nhưng mặt "
                    f"quá nhỏ để kiểm tra người thật -> CHỜ XÁC MINH (tối đa {pending_max:.0f}s sau thời gian đệm)"
                )
            state["pending_code"] = matched_code
            state["last_block"] = "PENDING"
            return True
        return False

    def _sync_liveness_to_tracks(self) -> None:
        """
        Chép kết luận liveness của từng track lên TrackedPerson để FrameVisualizer vẽ nhãn (luồng live-annotated,
        ảnh/video sự cố). Gọi sau engine.process_frame: ở frame đầu, track chưa có trong engine lúc liveness chạy.
        """
        engine = getattr(self, "analysis_engine", None)
        if engine is None:
            return
        for tid, ctx in self._tracks.items():
            state = ctx.liveness
            if not state:
                continue
            person = engine.active_tracks.get(tid)
            if person is None:
                continue
            if state.get("verdict"):
                person.liveness_verdict = state["verdict"]
                person.liveness_live_score = state.get("live_score")
            if state.get("spoof_code"):
                person.liveness_spoof_code = state["spoof_code"]
            person.liveness_flagged = bool(state.get("flagged"))
            person.liveness_pending_since = state.get("pending_since")
            person.liveness_pending_code = state.get("pending_code")

    def _check_unmatched_liveness_spoof(
        self,
        track_id: int,
        frame: np.ndarray,
        face_result,
        existing,
        in_roi: bool,
        current_time: float,
        precomputed=None,
    ) -> None:
        """Chạy MiniFASNet ở enforce mode cho mặt đủ lớn trong ROI dù ArcFace chưa khớp (ảnh giả người lạ / chói)."""
        checker = getattr(self, "face_liveness", None)
        mode = getattr(self, "face_liveness_mode", LIVENESS_MODE_OFF)
        if not in_roi or checker is None or mode != LIVENESS_MODE_ENFORCE:
            return
        fx1, fy1, fx2, fy2 = face_result.bbox.to_int_xyxy()
        min_px = int(getattr(settings, "FACE_LIVENESS_MODEL_MIN_FACE_PX", 64) or 64)
        if min(max(0, fx2 - fx1), max(0, fy2 - fy1)) < min_px:
            return
        self._liveness_spoof_blocks_match(
            track_id, frame, face_result, None, existing, current_time, precomputed=precomputed
        )

    def _sync_tailgating_to_tracks(self, current_time: Optional[float] = None) -> None:
        """Đồng bộ phiên TAILGATING chưa đóng & nhãn OSD lên TrackedPerson để Engine / Visualizer dùng."""
        detector = getattr(self, "tailgating_detector", None)
        engine = getattr(self, "analysis_engine", None)
        if detector is None or engine is None:
            return
        sessions = detector.active_alert_sessions() if callable(getattr(detector, "active_alert_sessions", None)) else {}
        now = time.time() if current_time is None else current_time
        osd = detector.active_osd_states(now) if callable(getattr(detector, "active_osd_states", None)) else {}
        for tid, person in engine.active_tracks.items():
            if tid in sessions:
                person.tailgating_alert_sent = True
                person.tailgating_session_id = sessions[tid]
            else:
                person.tailgating_alert_sent = False
                person.tailgating_session_id = None
                person.tailgating_superseded_sent = False
            if tid in osd:
                trig, front_tid = osd[tid]
                person.tailgating_active = True
                person.tailgating_trigger = trig
                person.tailgating_front_track_id = front_tid
            else:
                person.tailgating_active = False
                person.tailgating_trigger = None
                person.tailgating_front_track_id = None

    def apply_detection_settings(self, detection: DetectionSettings) -> None:
        """V178: áp cài đặt phát hiện theo camera (lịch ban ngày/ban đêm, loại cảnh báo, chuyển động lạ, chống giả mạo)."""
        if detection is None:
            return
        old = self.detection_settings
        self.detection_settings = detection
        self.analysis_engine.alert_gate = detection.alert_gate()
        if self.face_matcher is not None and hasattr(self.face_matcher, "set_camera_public"):
            self.face_matcher.set_camera_public(self.camera_code, detection.area_public)
        if detection.liveness_mode is not None:
            self._set_liveness_mode(detection.liveness_mode)
        if not detection.suspicious_motion_enabled:
            self._reset_suspicious_episode()
        if not detection.tailgating_alert_enabled:
            self.tailgating_detector.reset()
        if detection != old:
            logger.info(f"🎛️ [VideoPipeline:{self.camera_code}] Áp cài đặt phát hiện: {detection}")

    def _set_liveness_mode(self, mode: str) -> None:
        mode = normalize_liveness_mode(mode)
        if mode == self.face_liveness_mode and (mode == LIVENESS_MODE_OFF or self.face_liveness is not None):
            return
        self.face_liveness_mode = mode
        if mode == LIVENESS_MODE_OFF:
            return
        if self.face_liveness is None:
            try:
                from ..core.face_liveness import FaceLivenessChecker
                self.face_liveness = FaceLivenessChecker(device_id=getattr(self, "_onnx_device_id", None))
            except Exception as e:
                logger.error(f"❌ [VideoPipeline:{self.camera_code}] Không bật được chống giả mạo ({mode}): {e}")
                self.face_liveness_mode = LIVENESS_MODE_OFF

    @property
    def alert_gate(self) -> AlertGate:
        """Cổng cảnh báo của camera (core/alert_gate.py): nơi duy nhất quyết định loại cảnh báo được phát."""
        return self.analysis_engine.alert_gate

    def _suspicious_motion_enabled(self) -> bool:
        """SUSPICIOUS_MOVING_OBJECT (chuyển động lạ và lớp vật thể ALERT) có được phát không."""
        return self.alert_gate.suspicious_motion

    def _gate_alerts(self, alerts: List[SecurityAlertEvent], current_time: float) -> List[SecurityAlertEvent]:
        """
        Lưới cuối trước khi ghi hình / gửi Backend: bỏ mọi cảnh báo cổng không cho phát. Engine đã hỏi cổng từ sớm (để
        không vẽ đỏ / mở phiên cho cảnh báo bị tắt); lưới này bảo đảm không loại cảnh báo nào lọt qua công tắc.
        """
        if not alerts:
            return alerts
        gate = self.alert_gate
        after_hours = bool(self.analysis_engine.is_after_hours(current_time)) if hasattr(
            self.analysis_engine, "is_after_hours") else False
        kept = []
        for alert in alerts:
            if gate.allows(alert.event_type, after_hours):
                kept.append(alert)
            else:
                logger.debug(f"🔕 [VideoPipeline:{self.camera_code}] Cổng cảnh báo bỏ {alert.event_type} "
                             f"(track #{alert.track_id}) theo cài đặt phát hiện của camera")
        return kept

    def _is_area_public(self) -> bool:
        """Khu công cộng (chỉ cho phân quyền): ưu tiên cờ Backend gửi kèm cài đặt phát hiện, không có thì danh sách DB."""
        area_public = self.detection_settings.area_public
        if area_public is not None:
            return area_public
        return bool(self.face_matcher and self.face_matcher.is_camera_public(self.camera_code) is True)

    def _is_face_blurry(self, face_crop: np.ndarray) -> bool:
        """
        Kiểm tra ảnh mặt có bị mờ (motion blur / defocus) qua phương sai Laplacian (P0-02).
        Trả về True nếu ảnh mờ và cần bỏ qua ArcFace.
        Bỏ qua kiểm tra nếu min_variance <= 0 hoặc nếu là ảnh synthetic mock (pixels đồng nhất).
        """
        if self.face_min_laplacian_variance <= 0.0 or face_crop is None or face_crop.size == 0:
            return False
        if np.max(face_crop) == np.min(face_crop):
            return False
        if len(face_crop.shape) == 3:
            if face_crop.shape[2] == 3:
                gray = cv2.cvtColor(face_crop, cv2.COLOR_BGR2GRAY)
            elif face_crop.shape[2] == 4:
                gray = cv2.cvtColor(face_crop, cv2.COLOR_BGRA2GRAY)
            else:
                gray = face_crop[:, :, 0]
        else:
            gray = face_crop
        var = float(cv2.Laplacian(gray, cv2.CV_64F).var())
        min_var = self.face_min_laplacian_variance
        # Đối với khuôn mặt ở xa ngoài hành lang (< 35px), phương sai tự nhiên thấp hơn
        if min(face_crop.shape[0], face_crop.shape[1]) < 35:
            min_var = max(6.0, min_var * 0.5)
        return var < min_var

    def is_bbox_in_roi(self, bbox: BoundingBox, frame_w: int, frame_h: int) -> Tuple[bool, str]:
        """
        Kiểm tra xem vị trí chân người (bottom_center) có nằm trong bất kỳ polygon ROI nào không.
        Trả về: (in_roi: bool, matched_label: str)
        """
        if not self.roi_polygons and not self.roi_polygon:
            return True, "Toàn khung hình"

        bc = bbox.bottom_center
        if self.roi_polygons:
            for poly in self.roi_polygons:
                pts = poly.to_pixel_points(frame_w, frame_h) if (frame_w > 0 and frame_h > 0) else poly.vertices
                if len(pts) >= 3 and is_point_in_polygon(bc, pts):
                    return True, poly.label or "Vùng ROI"
        elif self.roi_polygon and len(self.roi_polygon) >= 3:
            pts = scale_polygon_to_frame(self.roi_polygon, frame_w, frame_h) if (frame_w > 0 and frame_h > 0) else self.roi_polygon
            if is_point_in_polygon(bc, pts):
                return True, "Vùng ROI" 

        return False, ""

    def is_bbox_near_or_in_roi(
        self,
        bbox: BoundingBox,
        frame_w: int,
        frame_h: int,
        margin: float = 40.0
    ) -> bool:
        """
        Kiểm tra xem bounding box của người có chạm, giao cắt hoặc nằm sát biên ROI không
        (dùng để nhận biết người đang bước vào mép ROI, triệt tiêu cảnh báo ngụy trang giả).
        """
        if not self.roi_polygons and not self.roi_polygon:
            return True

        cx = (bbox.x1 + bbox.x2) / 2.0
        cy = (bbox.y1 + bbox.y2) / 2.0
        test_points = [
            bbox.bottom_center,
            Point(bbox.x1, bbox.y2),
            Point(bbox.x2, bbox.y2),
            Point(cx, cy),
            Point(bbox.x1, (bbox.y1 + bbox.y2) / 2.0),
            Point(bbox.x2, (bbox.y1 + bbox.y2) / 2.0),
        ]

        polygon_list = []
        if self.roi_polygons:
            for poly in self.roi_polygons:
                pts = poly.to_pixel_points(frame_w, frame_h) if (frame_w > 0 and frame_h > 0) else poly.vertices
                if len(pts) >= 3:
                    polygon_list.append(pts)
        elif self.roi_polygon and len(self.roi_polygon) >= 3:
            pts = scale_polygon_to_frame(self.roi_polygon, frame_w, frame_h) if (frame_w > 0 and frame_h > 0) else self.roi_polygon
            polygon_list.append(pts)

        for pts in polygon_list:
            for pt in test_points:
                if is_point_in_polygon(pt, pts):
                    return True

            cv_pts = np.array([[int(round(p.x)), int(round(p.y))] for p in pts], dtype=np.int32)
            for pt in (bbox.bottom_center, Point(bbox.x1, bbox.y2), Point(bbox.x2, bbox.y2)):
                dist = cv2.pointPolygonTest(cv_pts, (float(pt.x), float(pt.y)), measureDist=True)
                if dist >= -margin:
                    return True

        return False

    # ------------------------------------------------------------------
    # G1 (TH4): chờ xác nhận cảnh báo chuyển động lạ
    # ------------------------------------------------------------------
    _SUSPICIOUS_REGION_MAX_BOXES = 64

    _LOGGED_OBJECT_KEYS_MAX = 512

    # ------------------------------------------------------------------
    # G4 P3: đổi model giữa 2 frame + chính sách lớp khác person
    # ------------------------------------------------------------------
    def request_detector_swap(self, detector: Any, on_swapped: Optional[Any] = None) -> None:
        """
        Giao detector mới (đã nạp + chạy thử ở luồng nền). Thay thật ở đầu một frame khi _swap_ready (G4 PA3).
        on_swapped: gọi sau khi thay thật (model_switcher ghi model vào heartbeat khi mọi pipeline đã thay).
        """
        with self._detector_swap_lock:
            if self._pending_detector is None or getattr(self, "_pending_requested_at", None) is None:
                self._pending_requested_at = self._swap_now()   # yêu cầu chồng yêu cầu: giữ mốc chờ đầu tiên
            self._pending_detector = detector
            self._pending_on_swapped = on_swapped

    def _swap_now(self) -> float:
        return time.monotonic()

    def _swap_ready(self) -> bool:
        """
        G4 PA3: chỉ thay model khi (a) camera đang ngủ theo lịch (khung không chạy YOLO), hoặc (b) khung YOLO gần nhất
        không còn phát hiện nào thuộc lớp khác IGNORE (person, LOG_ONLY, ALERT), hoặc (c) đã chờ đủ
        AI_MODEL_SWAP_MAX_WAIT_SECONDS từ lúc nhận yêu cầu (ép thay, WARNING). Giá trị 0 = thay ngay.
        """
        max_wait = float(settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS)
        if max_wait <= 0:
            return True
        # Pipeline ảnh lẻ (default_pipeline, persist=False): không giữ track ID nào, thay ngay
        if getattr(self, "_model_swap_immediate", False):
            return True
        # G4 H3: worker mất kết nối lúc đang chờ (model_switcher đánh dấu): thay ở frame đầu tiên khi có frame lại
        if getattr(self, "_model_swap_on_next_frame", False):
            return True
        # (a) camera đang ngủ: _apply_schedule đã đặt cờ ở frame trước, frame này cũng không chạy YOLO
        if getattr(self, "_is_daytime_sleeping", False):
            return True
        # (b) không còn track nào cần giữ ID (chưa chạy YOLO lần nào = không có track)
        remaining = getattr(self, "_last_yolo_track_count", None) or 0
        if remaining == 0:
            return True
        # (c) quá thời gian chờ: ép thay
        requested_at = getattr(self, "_pending_requested_at", None)
        if requested_at is not None and (self._swap_now() - requested_at) >= max_wait:
            logger.warning(
                f"⚠️ [VideoPipeline:{self.camera_code}] Ép thay model YOLO sau {max_wait:g}s chờ khung trống người: "
                f"còn {remaining} track (person / LOG_ONLY / ALERT) sẽ mất ID"
            )
            return True
        return False

    def _apply_pending_detector_swap(self) -> None:
        # Một số pipeline tối giản không dùng model switcher.
        lock = getattr(self, "_detector_swap_lock", None)
        if lock is None:
            return
        with lock:
            new_detector = self._pending_detector
            if new_detector is None or not self._swap_ready():
                return
            self._pending_detector = None
            on_swapped, self._pending_on_swapped = getattr(self, "_pending_on_swapped", None), None
            self._pending_requested_at = None
            self._last_yolo_track_count = None
            self._model_swap_on_next_frame = False
            old_detector = self.human_detector
            # Ngưỡng có thể đã đổi qua cấu hình runtime trong lúc nạp model mới
            old_conf = getattr(old_detector, "conf_threshold", None)
            if isinstance(old_conf, (int, float)):
                new_detector.conf_threshold = old_conf
            if hasattr(new_detector, "set_analysis_fps"):
                new_detector.set_analysis_fps(self.analysis_max_fps)
            self.human_detector = new_detector
            if hasattr(new_detector, "reset_tracker"):
                new_detector.reset_tracker()
            self._reset_suspicious_episode()
            self._logged_object_keys.clear()
            self._object_alert_episodes.clear()
            # ID mới bắt đầu trên mọi ID đã cấp; bản ghi của track cũ tự hết hạn như người rời khung hình
            self._track_id_offset = getattr(self, "_max_track_id_seen", -1) + 1
        logger.info(
            f"🔁 [VideoPipeline:{self.camera_code}] Đã thay model YOLO ({getattr(new_detector, 'model_path', '?')}); "
            "ByteTrack tracker reset, track ID mới bắt đầu từ frame này"
        )
        if on_swapped is not None:
            try:
                on_swapped()
            except Exception as err:
                logger.warning(f"⚠️ [VideoPipeline:{self.camera_code}] Lỗi báo đã thay model: {err}")

    def _remap_track_ids(self, tracks: List[Tuple[int, BoundingBox]]) -> List[Tuple[int, BoundingBox]]:
        """G4 PA3: cộng offset cho track ID (>= 0) của detector hiện tại; nhớ ID lớn nhất đã cấp."""
        offset = getattr(self, "_track_id_offset", 0)
        if offset:
            tracks = [(tid + offset if tid >= 0 else tid, bbox) for tid, bbox in tracks]
        ids = [tid for tid, _ in tracks if tid >= 0]
        if ids:
            self._max_track_id_seen = max(getattr(self, "_max_track_id_seen", -1), max(ids))
        return tracks

    def _handle_detected_objects(self, w: int, h: int) -> List[Tuple[str, BoundingBox]]:
        """
        Vật thể không phải người ở frame vừa phát hiện: LOG_ONLY -> ghi log (một lần cho mỗi track),
        ALERT trong ROI -> trả về để đi vào cơ chế chờ xác nhận / cooldown của SUSPICIOUS_MOVING_OBJECT.
        """
        objects = getattr(self.human_detector, "last_objects", None)
        if not isinstance(objects, list) or not objects:
            return []
        alert_objects: List[Tuple[str, BoundingBox]] = []
        for obj in objects:
            policy = getattr(obj, "policy", None)
            bbox = getattr(obj, "bbox", None)
            name = str(getattr(obj, "class_name", "") or "")
            if bbox is None:
                continue
            if policy == "LOG_ONLY":
                key = (name, int(getattr(obj, "track_id", -1)))
                if key[1] < 0 or key not in self._logged_object_keys:
                    if key[1] >= 0:
                        if len(self._logged_object_keys) >= self._LOGGED_OBJECT_KEYS_MAX:
                            self._logged_object_keys.clear()
                        self._logged_object_keys.add(key)
                    logger.info(
                        f"📝 [VideoPipeline:{self.camera_code}] [ClassPolicy] LOG_ONLY: thấy '{name}' "
                        f"(track {key[1]}, conf {getattr(bbox, 'confidence', 0.0):.2f})"
                    )
            elif policy == "ALERT" and name.lower() not in ANIMAL_CLASS_NAMES and self.is_bbox_in_roi(bbox, w, h)[0]:
                alert_objects.append((name, bbox))
        return alert_objects

    def _update_object_alerts(
        self,
        alert_objects: List[Tuple[str, BoundingBox]],
        current_time: float,
        frame: np.ndarray,
        alerts_out: List[SecurityAlertEvent],
    ) -> None:
        """
        G4 P3: lớp có chính sách ALERT trong ROI -> SUSPICIOUS_MOVING_OBJECT "Phát hiện <tên lớp>".
        Cùng các bước của cảnh báo chuyển động lạ nhưng theo từng lớp: thấy liên tục >= suspicious_motion_min_duration
        (khoảng hở <= suspicious_motion_gap_tolerance) -> chờ xác nhận suspicious_motion_confirm_seconds (vật thể vẫn còn
        thấy) -> phát; sau đó cooldown _suspicious_motion_cooldown cho lớp đó. KHÔNG huỷ khi có người ở gần. Có phát hay
        không do cổng cảnh báo quyết định (cùng công tắc chuyển động lạ của camera, nơi gọi đã lọc).
        """
        episodes = getattr(self, "_object_alert_episodes", None)
        if episodes is None:
            return
        gap = float(getattr(self, "suspicious_motion_gap_tolerance", 0.5))
        min_duration = float(getattr(self, "suspicious_motion_min_duration", 0.5))
        confirm = float(getattr(self, "suspicious_motion_confirm_seconds", 1.0))
        cooldown = float(getattr(self, "_suspicious_motion_cooldown", 30.0))

        seen: Dict[str, List[BoundingBox]] = {}
        for name, bbox in alert_objects:
            seen.setdefault(name, []).append(bbox)
        for name, boxes in seen.items():
            ep = episodes.get(name)
            if ep is None or (current_time - ep["last_seen"]) > gap:
                ep = {"start": current_time, "last_seen": current_time, "pending_since": None,
                      "best_conf": 0.0, "best_frame": None, "best_boxes": []}
                episodes[name] = ep
            ep["last_seen"] = current_time
            conf = max(float(getattr(b, "confidence", 0.0) or 0.0) for b in boxes)
            if ep["best_frame"] is None or conf > ep["best_conf"]:
                ep["best_conf"] = conf
                ep["best_frame"] = frame.copy() if frame is not None else None
                ep["best_boxes"] = [copy.copy(b) for b in boxes]
            if (
                ep["pending_since"] is None
                and (current_time - ep["start"]) >= min_duration
                and (current_time - self._object_alert_last_time.get(name, float("-inf"))) >= cooldown
            ):
                ep["pending_since"] = current_time
                logger.info(
                    f"⏳ [VideoPipeline:{self.camera_code}] [ClassPolicy] ALERT '{name}' đủ {min_duration}s "
                    f"-> chờ xác nhận {confirm}s"
                )

        for name in list(episodes):
            ep = episodes[name]
            if (current_time - ep["last_seen"]) > gap:
                if ep["pending_since"] is not None:
                    logger.info(f"🙈 [VideoPipeline:{self.camera_code}] [ClassPolicy] Huỷ cảnh báo '{name}': mất dấu vật thể")
                del episodes[name]
                continue
            if ep["pending_since"] is None or (current_time - ep["pending_since"]) < confirm:
                continue
            alerts_out.append(self._emit_object_alert(name, ep))
            self._object_alert_last_time[name] = current_time
            del episodes[name]

    def _emit_object_alert(self, name: str, ep: Dict[str, Any]) -> SecurityAlertEvent:
        from ..utils.clock_sync import to_synced_epoch
        cam_area_name = self.face_matcher.get_camera_area_name(self.camera_code) if self.face_matcher else None
        loc_name = cam_area_name or "Khu vực giám sát"
        logger.warning(f"🚨 [VideoPipeline:{self.camera_code}] [ClassPolicy] CẢNH BÁO: phát hiện '{name}' (Vị trí: {loc_name})")
        alert = SecurityAlertEvent(
            camera_code=self.camera_code,
            event_type="SUSPICIOUS_MOVING_OBJECT",
            details=f"[SUSPICIOUS_MOVING_OBJECT] Phát hiện {name}. Vị trí: {loc_name}",
            confidence=round(float(ep["best_conf"]), 3) if ep["best_conf"] else 0.9,
            track_id=-1,
            detected_at=format_utc_iso_ms(to_synced_epoch(ep["start"])),
        )
        if ep["best_frame"] is not None:
            evidence = FrameVisualizer.draw_all_rois(
                ep["best_frame"],
                polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None)
            )
            evidence = FrameVisualizer.draw_motion_boxes(evidence, ep["best_boxes"])
            self._alert_snapshot_overrides[alert.event_id] = evidence
        return alert

    def _clear_suspicious_evidence(self) -> None:
        self._suspicious_pending_since = None
        self._suspicious_region_boxes = []
        self._suspicious_best_area = 0.0
        self._suspicious_best_frame = None
        self._suspicious_best_boxes = []

    def _reset_suspicious_episode(self) -> None:
        """Bỏ cả đợt chuyển động: lần sau phải đủ lại SUSPICIOUS_MOTION_MIN_DURATION."""
        self._suspicious_motion_start_time = None
        self._last_suspicious_candidate_time = None
        self._clear_suspicious_evidence()

    def _track_suspicious_evidence(self, frame: np.ndarray, motion_boxes: List[BoundingBox]) -> None:
        """Ghi vùng chuyển động (để huỷ khi YOLO thấy người trùng vùng) và giữ frame có tổng diện tích chuyển động lớn nhất."""
        if not motion_boxes:
            return
        self._suspicious_region_boxes.extend(copy.copy(b) for b in motion_boxes)
        if len(self._suspicious_region_boxes) > self._SUSPICIOUS_REGION_MAX_BOXES:
            self._suspicious_region_boxes = self._suspicious_region_boxes[-self._SUSPICIOUS_REGION_MAX_BOXES:]
        area = float(sum(max(0.0, b.width) * max(0.0, b.height) for b in motion_boxes))
        if self._suspicious_best_frame is None or area > self._suspicious_best_area:
            self._suspicious_best_area = area
            self._suspicious_best_frame = frame.copy()
            self._suspicious_best_boxes = [copy.copy(b) for b in motion_boxes]

    def _person_overlaps_suspicious_region(self, detected_tracks: List[Tuple[int, BoundingBox]]) -> bool:
        """
        Tiêu chí như khi lọc chuyển động của người: trong / gần 80px quanh người, hoặc IoU / intersection_ratio.
        Chỉ track người hợp lệ (track_id >= 0) mới huỷ; phát hiện chưa có track_id là bằng chứng chuyển động.
        """
        person_boxes = [b for tid, b in detected_tracks if tid >= 0]
        if not person_boxes:
            return False
        for mb in self._suspicious_region_boxes:
            if self._is_box_overlapping_any(mb, person_boxes, overlap_threshold=0.08, margin=80.0):
                return True
            if any(mb.iou(pb) > 0.25 or mb.intersection_ratio(pb) > 0.45 for pb in person_boxes):
                return True
        return False

    def _flush_suspicious_pending(
        self,
        current_time: float,
        detected_tracks: List[Tuple[int, BoundingBox]],
        alerts_out: List[SecurityAlertEvent],
    ) -> None:
        """PENDING: người trùng vùng chuyển động -> huỷ; hết suspicious_motion_confirm_seconds -> phát SUSPICIOUS_MOVING_OBJECT."""
        if self._suspicious_pending_since is None:
            return
        if not self._suspicious_motion_enabled():
            self._reset_suspicious_episode()
            return
        if self._person_overlaps_suspicious_region(detected_tracks):
            logger.info(
                f"🙋 [VideoPipeline:{self.camera_code}] [SuspiciousMotion] Huỷ cảnh báo chờ xác nhận: "
                f"phát hiện người trùng vùng chuyển động"
            )
            self._reset_suspicious_episode()
            return
        if (current_time - self._suspicious_pending_since) < float(self.suspicious_motion_confirm_seconds):
            return

        from ..utils.clock_sync import to_synced_epoch
        start_t = self._suspicious_motion_start_time if self._suspicious_motion_start_time is not None else self._suspicious_pending_since
        cam_area_name = self.face_matcher.get_camera_area_name(self.camera_code) if self.face_matcher else None
        loc_name = cam_area_name or "Khu vực giám sát"
        logger.warning(
            f"🕵️ [VideoPipeline:{self.camera_code}] [SuspiciousMotion] CẢNH BÁO: Chuyển động nghi vấn ngụy trang trong ROI (Vị trí: {loc_name})"
        )
        anomaly_alert = SecurityAlertEvent(
            camera_code=self.camera_code,
            event_type="SUSPICIOUS_MOVING_OBJECT",
            details=f"[SUSPICIOUS_MOVING_OBJECT] Vị trí: {loc_name}",
            confidence=0.9,
            track_id=-1,
            detected_at=format_utc_iso_ms(to_synced_epoch(start_t)),
        )
        if self._suspicious_best_frame is not None:
            evidence = FrameVisualizer.draw_all_rois(
                self._suspicious_best_frame,
                polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None)
            )
            evidence = FrameVisualizer.draw_motion_boxes(evidence, self._suspicious_best_boxes)
            self._alert_snapshot_overrides[anomaly_alert.event_id] = evidence
        self._last_suspicious_motion_time = current_time
        alerts_out.append(anomaly_alert)
        self._clear_suspicious_evidence()

    def _draw_fast_pass_markers(self, vis_frame: np.ndarray, current_time: Optional[float]) -> np.ndarray:
        """Vẽ dấu mất dấu còn hiệu lực, trừ các dấu đang chồng người."""
        markers_fn = getattr(self.analysis_engine, "active_fast_pass_markers", None)
        if not callable(markers_fn):
            return vis_frame
        return FrameVisualizer.draw_fast_pass_markers(vis_frame, markers_fn(current_time))

    # ------------------------------------------------------------------
    # V180: nghi ngờ người nấp sau người có quyền
    # ------------------------------------------------------------------
    def _roi_pixel_polygons(self, frame_w: int, frame_h: int) -> List[List[Point]]:
        """Polygon ROI theo pixel; rỗng = cả khung hình là vùng giám sát."""
        if self.roi_polygons:
            polygons = [poly.to_pixel_points(frame_w, frame_h) for poly in self.roi_polygons]
        elif self.roi_polygon:
            polygons = [scale_polygon_to_frame(self.roi_polygon, frame_w, frame_h)]
        else:
            polygons = []
        return [pts for pts in polygons if len(pts) >= 3]

    def _detect_tailgating(self, frame, detected_tracks, w: int, h: int, current_time: float) -> List[SecurityAlertEvent]:
        """Chỉ chạy khi camera bật; ngoài khung giờ được bật thì process_frame đã dừng từ _apply_schedule."""
        if not self.alert_gate.tailgating:
            return []
        suspicions = self.tailgating_detector.update(
            frame,
            detected_tracks,
            self.analysis_engine.active_tracks,
            in_roi=lambda bbox: self.is_bbox_in_roi(bbox, w, h)[0],
            roi_polygons=self._roi_pixel_polygons(w, h),
            current_time=current_time,
        )
        return [self._build_tailgating_alert(s) for s in suspicions]

    def _build_tailgating_alert(self, suspicion: TailgatingSuspicion) -> SecurityAlertEvent:
        from ..utils.clock_sync import to_synced_epoch
        reason = _TAILGATING_TRIGGER_REASONS.get(suspicion.trigger, "Phát hiện người trà trộn sau người có quyền")
        ratio = suspicion.occlusion_ratio
        person = self.analysis_engine.active_tracks.get(suspicion.suspect_track_id)
        prior_unknown = None
        if (
            person is not None
            and getattr(person, "alert_unknown_sent", False)
            and getattr(person, "unknown_verdict_session_id", None)
        ):
            prior_unknown = person.unknown_verdict_session_id
        alert = SecurityAlertEvent(
            event_id=suspicion.event_id,
            camera_code=self.camera_code,
            event_type="TAILGATING",
            track_id=suspicion.suspect_track_id,
            duration_seconds=suspicion.duration_seconds,
            confidence=float(suspicion.suspect_bbox.confidence),
            detected_at=format_utc_iso_ms(to_synced_epoch(suspicion.started_at)),
            details=f"[TAILGATING] {reason}",
            roi_session_id=suspicion.event_id,
            supersedes_session_id=prior_unknown,
            trigger=suspicion.trigger,
            track_ids=list(suspicion.track_ids),
            front_identity_code=suspicion.front_identity_code,
            occlusion_ratio=round(ratio, 3) if ratio is not None else None,
            appear_point=suspicion.appear_point,
            after_hours=self.analysis_engine.last_after_hours,
            crop_frame=suspicion.crop,
        )
        snapshot = FrameVisualizer.draw_all_rois(
            suspicion.snapshot.copy(),
            polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None),
        )
        front_tid = suspicion.track_ids[0] if len(suspicion.track_ids) >= 2 else None
        suspect_person = TrackedPerson(
            track_id=int(suspicion.suspect_track_id),
            bbox=suspicion.suspect_bbox,
            is_in_roi=True,
            security_display_state="TAILGATING",
            tailgating_active=True,
            tailgating_trigger=suspicion.trigger,
            tailgating_front_track_id=front_tid,
        )
        snapshot = FrameVisualizer.draw_tracked_persons(snapshot, [suspect_person], only_in_roi=False)
        self._alert_snapshot_overrides[alert.event_id] = snapshot
        return alert

    def _reconcile_tailgating_resolutions(
        self,
        gated_alerts: List[SecurityAlertEvent],
        current_time: float,
        captured_at: Optional[str] = None,
    ) -> None:
        from ..utils.clock_sync import to_synced_epoch
        superseded_tids = {
            a.track_id
            for a in gated_alerts
            if a.track_id >= 0 and a.event_type in _SUPERSEDING_INCIDENT_TYPES
        }
        resolutions = self.tailgating_detector.reconcile_resolutions(
            self.analysis_engine.active_tracks, superseded_tids, current_time
        )
        if not resolutions:
            return
        by_id = {a.event_id: a for a in gated_alerts}
        for res in resolutions:
            if res.reason == REASON_AUTHORIZED_LATE:
                person = self.analysis_engine.active_tracks.get(res.track_id)
                user_code = res.user_code or (person.face_info.matched_code if (person and person.face_info) else None)
                user_name = (
                    (person.face_info.matched_name if (person and person.face_info and person.face_info.matched_name) else None)
                    or user_code
                )
                if not user_code:
                    continue
                gated_alerts.append(SecurityAlertEvent(
                    camera_code=self.camera_code,
                    event_type="IDENTITY_UPDATE",
                    track_id=res.track_id,
                    detected_at=format_utc_iso_ms(to_synced_epoch(res.resolved_at)),
                    details=f"[IDENTITY_UPDATE] Tên: {user_name} ({user_code})\nKết quả: Có quyền ra vào",
                    roi_session_id=res.target_event_id,
                    identity_outcome="AUTHORIZED",
                    user_code=user_code,
                    user_name=user_name,
                    frame_captured_at=captured_at,
                ))
            elif res.reason == REASON_SUPERSEDED_BY_INCIDENT:
                if res.target_event_id in by_id:
                    # Cùng một frame: huỷ tin TAILGATING chưa gửi, chỉ phát sự cố nghiêm trọng hơn
                    gated_alerts[:] = [a for a in gated_alerts if a.event_id != res.target_event_id]
                    self._alert_snapshot_overrides.pop(res.target_event_id, None)
                    by_id.pop(res.target_event_id, None)
                else:
                    # Thẻ TAILGATING đã gửi ở frame trước -> gắn supersedes_session_id vào cảnh báo mới để nâng cấp tại chỗ
                    for a in gated_alerts:
                        if a.track_id == res.track_id and a.event_type in _SUPERSEDING_INCIDENT_TYPES and not a.supersedes_session_id:
                            a.supersedes_session_id = res.target_event_id
                            break

    def _upload_alert_crop(self, alert: SecurityAlertEvent) -> None:
        """Upload ảnh cắt người bị nghi ngờ, cùng bucket và quy tắc với ảnh bằng chứng: chỉ gửi key khi đã lên MinIO."""
        crop = alert.crop_frame
        alert.crop_frame = None
        if not self.storage_service or crop.size == 0:
            return
        try:
            object_name, object_key, file_name, date_str = self.storage_service.precompute_evidence_key(
                self.camera_code, alert.track_id, event_type=f"{alert.event_type}_CROP"
            )
            result = self.storage_service.upload_frame_evidence_with_key(
                crop, self.camera_code, object_name, object_key, file_name, date_str
            )
            if result == object_key:
                alert.crop_image_url = object_key
        except Exception as e:
            logger.error(f"🚨 [VideoPipeline:{self.camera_code}] Upload ảnh cắt của nghi ngờ thất bại: {e}")

    def _snapshot_for_alert(
        self,
        alert: SecurityAlertEvent,
        default_frame: np.ndarray,
        raw_frame: Optional[np.ndarray] = None,
        annotated_frame: Optional[np.ndarray] = None,
    ) -> np.ndarray:
        override = self._alert_snapshot_overrides.pop(alert.event_id, None)
        if override is not None:
            return override
        evidence = getattr(alert, "evidence_frame", None)
        if evidence is not None:
            if raw_frame is not None and evidence is raw_frame and annotated_frame is not None:
                return annotated_frame
            evidence_bbox = getattr(alert, "evidence_bbox", None)
            if evidence_bbox is not None:
                annotated = FrameVisualizer.draw_all_rois(
                    evidence.copy(),
                    polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None),
                )
                state_map = {
                    "FACE_SPOOF": "SPOOF",
                    "DISGUISED_PERSON": "DISGUISED",
                    "PERSON_INTRUSION": "INTRUSION",
                    "UNAUTHORIZED_PERSON": "UNAUTHORIZED",
                    "ANIMAL_INTRUSION": "ANIMAL",
                }
                evidence_person = TrackedPerson(
                    track_id=int(getattr(alert, "track_id", -1)),
                    bbox=evidence_bbox,
                    is_in_roi=True,
                    security_display_state=state_map.get(alert.event_type, "UNKNOWN"),
                )
                return FrameVisualizer.draw_tracked_persons(annotated, [evidence_person], only_in_roi=False)
            return evidence
        return default_frame

    def _render_overlay(
        self,
        base_frame: np.ndarray,
        active_persons: List[TrackedPerson],
        alerts: List[SecurityAlertEvent],
        motion_boxes: Optional[List[BoundingBox]] = None,
        only_in_roi: Optional[bool] = None,
        current_time: Optional[float] = None
    ) -> np.ndarray:
        """Render các lớp đồ họa lên khung hình (P1-05 Lazy Overlay)."""
        vis_frame = base_frame.copy()
        vis_frame = FrameVisualizer.draw_all_rois(
            vis_frame,
            polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None)
        )
        vis_frame = self._draw_fast_pass_markers(vis_frame, current_time)
        has_suspicious_motion_alert = any(a.event_type in ("SUSPICIOUS_MOVING_OBJECT", "SUSPICIOUS_MOTION") for a in alerts)
        if has_suspicious_motion_alert and motion_boxes:
            vis_frame = FrameVisualizer.draw_motion_boxes(vis_frame, motion_boxes)

        if active_persons:
            has_roi = bool(self.roi_polygons or self.roi_polygon)
            roi_filter = only_in_roi if only_in_roi is not None else (settings.DRAW_ONLY_IN_ROI and has_roi)
            vis_frame = self.visualizer.draw_tracked_persons(
                vis_frame,
                active_persons,
                only_in_roi=roi_filter
            )
        return vis_frame

    def _reset_state_on_daytime_sleep(self) -> None:
        """
        Phase 3: Khi camera Công cộng (PUBLIC_AREA) hoặc Hành lang (CORRIDOR) bước vào giờ hoạt động ban ngày,
        đưa pipeline về trạng thái ngủ hoàn toàn (tắt MOG2, YOLO26, SCRFD, ArcFace, SUSPICIOUS_MOVING_OBJECT,
        check-entry, CameraAccessLog) và giải phóng track/recording tồn đọng từ ca đêm.
        """
        self._is_daytime_sleeping = True
        self.analysis_engine.active_tracks.clear()
        self.analysis_engine.pending_faces.clear()
        reset_passes = getattr(self.analysis_engine, "reset_roi_passes", None)
        if callable(reset_passes):
            reset_passes()
        self._tracks.clear()
        self._reset_suspicious_episode()
        self.tailgating_detector.reset()
        if hasattr(self.analysis_engine, "fast_pass_markers"):
            self.analysis_engine.fast_pass_markers.clear()
        self._cached_motion_res = None
        if hasattr(self, "state_machine") and self.state_machine is not None:
            self.state_machine.reset()

        if self._incident_recording_active or incident_recording_manager.is_recording(self.camera_code):
            try:
                incident_recording_manager.stop_camera_recordings(self.camera_code)
            except Exception as e:
                logger.warning(f"⚠️ [VideoPipeline:{self.camera_code}] Lỗi dừng ghi hình khi chuyển sang ngủ ban ngày: {e}")
        self._incident_recording_active = False
        self._incident_first_detected_at = None
        self._incident_last_detected_at = None
        self._pending_incident_params = None

        logger.info(
            f"🌙➡️☀️ [VideoPipeline:{self.camera_code}] Camera Công cộng / Hành lang đang trong giờ hoạt động -> "
            f"Ngủ AI 100% (tắt MOG2, YOLO26, SCRFD, ArcFace & không ghi Access Log)"
        )

    def process_frame(
        self,
        frame: np.ndarray,
        current_time: Optional[float] = None,
        need_annotated: Optional[bool] = None,
        frame_captured_at: Optional[float] = None,
    ) -> Tuple[np.ndarray, List[TrackedPerson], List[SecurityAlertEvent]]:
        """
        Xử lý 1 khung hình qua toàn bộ pipeline.
        Trả về: (annotated_frame, danh sách người đang được track, danh sách cảnh báo phát sinh)
        """
        if frame is None or frame.size == 0:
            return frame, [], []
        # G4 P3: đổi model (nếu có) ở ranh giới giữa 2 frame, trước lịch ngủ: camera đang ngủ cũng nhận model mới
        self._apply_pending_detector_swap()

        if current_time is None:
            current_time = time.time()

        resting = self._apply_schedule(frame, current_time, need_annotated)
        if resting is not None:
            return resting

        early_alerts: List[SecurityAlertEvent] = []
        h, w = frame.shape[:2]

        # 1. Chuyển động (MOG2) + cổng motion-gating
        motion_res, has_any_motion, is_safe_authorized_state = self._run_motion_detection(frame, current_time)
        captured_at = None
        if frame_captured_at is not None:
            from ..utils.clock_sync import to_synced_epoch
            captured_at = format_utc_iso_ms(to_synced_epoch(frame_captured_at))
        gated = self._motion_gate(frame, current_time, need_annotated, motion_res, has_any_motion, early_alerts)
        if gated is not None:
            advance = getattr(self.analysis_engine, "advance_roi_access", None)
            if not callable(advance) or not self.analysis_engine.roi_passes:
                return gated
            area_name = self.face_matcher.get_camera_area_name(self.camera_code) if self.face_matcher else None
            alerts = advance(self.camera_code, area_name, current_time,
                             self._roi_access_fallback if self.face_matcher else None)
            alerts = self._gate_alerts(alerts, current_time)
            reconcile = getattr(self, "_reconcile_tailgating_resolutions", None)
            if callable(reconcile):
                reconcile(alerts, current_time, captured_at=captured_at)
            if not alerts:
                return gated
            annotated_frame, people, earlier = gated
            self._update_incident_recording(alerts, False, current_time)
            self._dispatch_alerts(alerts, annotated_frame, frame)
            return annotated_frame, people, earlier + alerts

        # 2. Người (YOLO + ByteTrack), vùng ROI, chuyển động lạ
        detected_tracks, human_ms, perf_by_tid = self._detect_people(frame, current_time)
        tracked_detections, untracked_in_roi, current_frame_tids = self._mask_human_motion(
            detected_tracks, motion_res, w, h, current_time
        )
        tracked_person_in_roi = self._update_zone_state(tracked_detections, untracked_in_roi, motion_res, w, h, current_time)
        is_suspicious_candidate = self._update_suspicious_motion(
            frame, motion_res, tracked_detections, untracked_in_roi, tracked_person_in_roi,
            is_safe_authorized_state, w, h, current_time
        )
        # G1 (TH4): xét huỷ / phát cảnh báo đang chờ xác nhận (người biến mất khỏi khung không làm huỷ)
        self._flush_suspicious_pending(current_time, detected_tracks, early_alerts)
        # G4 PA3: số phát hiện khác IGNORE ở khung YOLO vừa chạy (điều kiện (b) để thay model ở khung trống người)
        _objs = getattr(self.human_detector, "last_objects", None)
        self._last_yolo_track_count = len(detected_tracks)
        if isinstance(_objs, list):
            # Track động vật ALERT đã nằm trong detected_tracks để engine xử lý ROI.
            self._last_yolo_track_count += sum(
                obj.policy != "ALERT" or obj.class_name.lower() not in ANIMAL_CLASS_NAMES for obj in _objs
            )
        # G4 P3: lớp khác person ở khung YOLO vừa chạy: LOG_ONLY -> log; ALERT trong ROI -> cảnh báo riêng từng lớp
        # (không bị nén khi có người ở gần). Cùng loại SUSPICIOUS_MOVING_OBJECT nên theo cùng công tắc của cổng cảnh báo.
        object_alerts = self._handle_detected_objects(w, h)
        if not self._suspicious_motion_enabled():
            object_alerts = []
        self._update_object_alerts(object_alerts, current_time, frame, early_alerts)

        # 3. Khuôn mặt (SCRFD + ArcFace + chống giả mạo)
        submitted_access_checks_this_frame = self._scan_faces(
            frame, detected_tracks, current_frame_tids, perf_by_tid, w, h, current_time
        )

        # 4. Phân tích xâm nhập (FrameAnalysisEngine)
        self._apply_pending_invalidations(current_time)
        cam_area_name = self.face_matcher.get_camera_area_name(self.camera_code) if self.face_matcher else None
        self._sync_liveness_to_tracks()
        self._sync_tailgating_to_tracks(current_time)
        active_persons, alerts, roi_events = self.analysis_engine.process_frame(
            detected_tracks=detected_tracks,
            roi_polygon=self.roi_polygon,
            camera_code=self.camera_code,
            current_time=current_time,
            roi_polygons=self.roi_polygons,
            frame_size=(w, h),
            is_public_area=self._is_area_public(),
            area_name=cam_area_name,
            evidence_frame=frame,
            captured_at=captured_at,
            access_fallback=self._roi_access_fallback if self.face_matcher else None,
        )
        self._sync_liveness_to_tracks()
        if hasattr(self, "tailgating_detector") and self.tailgating_detector is not None:
            for old_tid, new_tid in getattr(self.analysis_engine, "last_merged_tracks", ()):
                self.tailgating_detector.remap_track_id(old_tid, new_tid)
        for person in active_persons:
            face = person.face_info
            if face and face.matched_code and face.access_checked and not person.is_inherited_identity:
                self._record_access_checked(person.track_id, face.matched_code, current_time)
        # 4c. Sự cố bám đuôi / trà trộn (TAILGATING): đi chung luồng sự cố an ninh thực thụ
        tailgating_alerts = self._detect_tailgating(frame, detected_tracks, w, h, current_time)
        self._sync_tailgating_to_tracks(current_time)

        if perf_by_tid:
            self._log_perf_summary(perf_by_tid, active_persons, human_ms, current_time)
        self._cleanup_track_state(current_time)

        if early_alerts:
            alerts = early_alerts + alerts
        if tailgating_alerts:
            alerts = alerts + tailgating_alerts
        alerts = self._gate_alerts(alerts, current_time)
        reconcile = getattr(self, "_reconcile_tailgating_resolutions", None)
        if callable(reconcile):
            reconcile(alerts, current_time, captured_at=captured_at)

        if captured_at is not None:
            for alert in alerts:
                if getattr(alert, "frame_captured_at", None) is None:
                    alert.frame_captured_at = captured_at

        if roi_events and self.face_matcher:
            self._dispatch_roi_events(roi_events, submitted_access_checks_this_frame)

        # 5. Vẽ khung (chỉ khi cần), ghi hình sự cố, gửi cảnh báo
        is_incident_busy = (
            self._incident_first_detected_at is not None
            or self._incident_recording_active
            or incident_recording_manager.is_recording(self.camera_code)
        )
        render_required = (
            (need_annotated is True) or bool(alerts) or getattr(self, "has_active_client", False) or is_incident_busy
        )
        annotated_frame = None
        if render_required:
            annotated_frame = self._render_overlay(
                frame,
                active_persons,
                alerts,
                motion_boxes=motion_res.motion_boxes if motion_res else [],
                current_time=current_time
            )

        self._update_incident_recording(alerts, is_suspicious_candidate, current_time)
        if alerts:
            self._dispatch_alerts(alerts, annotated_frame, frame)

        result_frame = annotated_frame if annotated_frame is not None else frame
        return result_frame, active_persons, alerts

    def _apply_schedule(self, frame: np.ndarray, current_time: float, need_annotated: Optional[bool]):
        """Lịch hoạt động: ngoài khung giờ được bật -> AI nghỉ, trả kết quả rỗng; trong khung -> None (chạy tiếp)."""
        # Lịch hoạt động: AI chỉ chạy khi camera bật "Chạy AI" (V186) và đang ở khung ban ngày / ban đêm được bật.
        # Chỉ cài đặt phát hiện của camera quyết định; loại camera / khu công cộng không còn tác dụng.
        detection = self.detection_settings
        can_sleep = not detection.always_on
        if can_sleep and hasattr(self.analysis_engine, "is_after_hours"):
            after_hours = self.analysis_engine.is_after_hours(current_time)
            period_on = detection.period_enabled(after_hours)
            if not period_on:
                if not getattr(self, "_is_daytime_sleeping", False):
                    self._reset_state_on_daytime_sleep()
                if need_annotated is True and (self.roi_polygons or self.roi_polygon):
                    annotated_frame = FrameVisualizer.draw_all_rois(
                        frame.copy(),
                        polygons=self.roi_polygons if self.roi_polygons else self.roi_polygon
                    )
                    return annotated_frame, [], []
                return frame, [], []
            elif getattr(self, "_is_daytime_sleeping", False):
                self._is_daytime_sleeping = False
                self._last_heartbeat_time = current_time
                logger.info(
                    f"⏰ [VideoPipeline:{self.camera_code}] Vào khung giờ được bật "
                    f"({'ban đêm' if after_hours else 'ban ngày'}) -> Đánh thức toàn bộ pipeline AI"
                )
        elif not can_sleep and getattr(self, "_is_daytime_sleeping", False):
            self._is_daytime_sleeping = False
            self._last_heartbeat_time = current_time
            logger.info(
                f"🔄 [VideoPipeline:{self.camera_code}] Camera chạy cả ban ngày lẫn ban đêm -> "
                f"Đánh thức toàn bộ pipeline AI"
            )
        return None

    def _run_motion_detection(self, frame: np.ndarray, current_time: float):
        """Bước 1: MOG2 (giãn tần suất khi trong phòng chỉ có người hợp lệ). Trả (motion_res, có chuyển động, phòng an toàn)."""
        # Dynamic MOG2: Khi có người HỢP LỆ (AUTHORIZED) trong phòng, giảm tần suất xuống 3 lần/s
        active_persons_list = list(self.analysis_engine.active_tracks.values())
        has_authorized_person = any(
            getattr(p, "security_display_state", "") == "AUTHORIZED" or 
            (p.face_detected and p.face_info and p.face_info.matched_code and getattr(p.face_info, "is_authorized", False))
            for p in active_persons_list
        )
        has_unverified_or_threat = any(
            getattr(p, "security_display_state", "NEUTRAL") in ("UNKNOWN", "UNAUTHORIZED", "INTRUSION", "SPOOF", "VERIFYING")
            for p in active_persons_list
        )
        is_safe_authorized_state = has_authorized_person and not has_unverified_or_threat

        can_run_motion = True
        if is_safe_authorized_state:
            if (current_time - self._last_occupied_motion_time) < 0.33:
                can_run_motion = False

        if can_run_motion:
            self._last_occupied_motion_time = current_time
            motion_res = self.motion_detector.detect(
                frame,
                self.roi_polygons if self.roi_polygons else None
            )
            self._cached_motion_res = motion_res
        else:
            motion_res = self._cached_motion_res if self._cached_motion_res is not None else MotionResult()
        has_full_attr = getattr(motion_res, "has_motion_full", None)
        has_any_motion = has_full_attr if isinstance(has_full_attr, bool) else bool(getattr(motion_res, "has_motion", False))
        if has_any_motion:
            logger.debug(
                f"⚡ [VideoPipeline:{self.camera_code}] [MotionDetector] Phát hiện chuyển động (Full-Frame={has_any_motion}, ROI={getattr(motion_res, 'has_motion_roi', motion_res.has_motion)}): "
                f"diện tích={motion_res.motion_area}px, số box ROI={len(motion_res.motion_boxes)}"
            )
        return motion_res, has_any_motion, is_safe_authorized_state

    def _motion_gate(self, frame: np.ndarray, current_time: float, need_annotated: Optional[bool], motion_res, has_any_motion: bool, early_alerts: List[SecurityAlertEvent]):
        """Bước 1b: phòng trống, không chuyển động -> bỏ qua suy luận nặng (trả kết quả), trừ nhịp heartbeat. None = chạy tiếp."""
        # 1b. Cổng Motion-Gating: Nếu ở IDLE và hoàn toàn không có chuyển động trên TOÀN BỘ KHUNG HÌNH
        #     Bỏ qua 100% suy luận Deep Learning nặng (YOLO26, SCRFD, ArcFace) để giải phóng CPU/GPU.
        #     Tuy nhiên, cứ mỗi heartbeat_interval_seconds (mặc định 4s), chạy 1 frame YOLO thăm dò
        #     để phát hiện đối tượng ngồi yên trong ROI (tránh lọt lưới do MOG2 hấp thụ vào background).
        needs_observation = getattr(self.analysis_engine, "requires_roi_observation", None)
        if (
            self.enable_motion_gating
            and not (callable(needs_observation) and needs_observation(current_time) is True)
            and self.state_machine.state == ZoneState.IDLE
            and not has_any_motion
            and not motion_res.is_lighting_spike
        ):
            if self._last_heartbeat_time is None:
                self._last_heartbeat_time = current_time
            is_heartbeat = (current_time - self._last_heartbeat_time) >= self.heartbeat_interval_seconds
            if not is_heartbeat:
                if not hasattr(self, "_last_idle_log_time"):
                    self._last_idle_log_time = 0.0
                if (current_time - self._last_idle_log_time) >= 5.0:
                    self._last_idle_log_time = current_time
                    logger.debug(
                        f"💤 [VideoPipeline:{self.camera_code}] [Motion-Gating] Trạng thái IDLE (phòng trống) -> Bỏ qua Deep Learning để tiết kiệm CPU/GPU"
                    )
                # G1 (TH4): phòng đã yên (không chạy YOLO) mà cảnh báo chuyển động đang chờ xác nhận hết giờ -> phát
                self._flush_suspicious_pending(current_time, [], early_alerts)
                early_alerts[:] = self._gate_alerts(early_alerts, current_time)
                if early_alerts:
                    annotated_frame = self._render_overlay(frame, [], early_alerts, motion_boxes=[], current_time=current_time)
                    for alert in early_alerts:
                        snapshot = self._snapshot_for_alert(alert, annotated_frame)
                        if self.io_executor and not getattr(self.io_executor, "_shutdown", False):
                            self.io_executor.submit(self._dispatch_alert_async, alert, snapshot)
                    return annotated_frame, [], early_alerts
                elif need_annotated is True:
                    annotated_frame = FrameVisualizer.draw_all_rois(
                        frame.copy(),
                        polygons=self.roi_polygons if self.roi_polygons else (self.roi_polygon if self.roi_polygon else None)
                    )
                    annotated_frame = self._draw_fast_pass_markers(annotated_frame, current_time)
                    return annotated_frame, [], []
                else:
                    return frame, [], []
            else:
                self._last_heartbeat_time = current_time
                logger.debug(
                    f"💓 [VideoPipeline:{self.camera_code}] [Heartbeat] Chạy thăm dò YOLO26 định kỳ ({self.heartbeat_interval_seconds}s) để rà soát người ngồi yên trong ROI"
                )
        return None

    def _detect_people(self, frame: np.ndarray, current_time: float):
        """Bước 2: YOLO + ByteTrack. Trả (detected_tracks, human_ms, perf_by_tid)."""
        self._last_heartbeat_time = current_time
        t_human_start = time.perf_counter()
        detected_tracks = self.human_detector.detect_and_track(frame, persist=True)
        detected_tracks = self._remap_track_ids(detected_tracks)   # G4 PA3: không dùng lại ID của model trước
        human_ms = (time.perf_counter() - t_human_start) * 1000.0
        perf_by_tid: Dict[int, Dict[str, Any]] = {}
        for tid, tb in detected_tracks:
            if tid >= 0:
                perf_by_tid[tid] = {
                    "tid": tid,
                    "h_score": float(getattr(tb, "confidence", 0.0) or 0.0),
                    "f_ran": False,
                    "f_score": 0.0,
                    "f_ms": 0.0,
                    "m_ran": False,
                    "m_score": 0.0,
                    "m_ms": 0.0,
                    "m_res": "NO_MATCH",
                }
        return detected_tracks, human_ms, perf_by_tid

    def _mask_human_motion(self, detected_tracks, motion_res, w: int, h: int, current_time: float):
        """Bước 2a: bỏ box chuyển động nằm trên người (vừa thấy hoặc đang track). Trả (tracked_detections, untracked_in_roi, current_frame_tids)."""
        # 2a. TRIỆT TIÊU MOTION DETECTION TRONG BOUNDING BOX NGƯỜI (HUMAN MASKING)
        # Loại bỏ 100% các bounding box vàng của motion detection nằm bên trong hoặc trùng lên người.
        # Bao gồm cả người vừa phát hiện trong frame và người đang được duy trì track (active tracks).
        # Khi người cúi xuống / ngồi xuống khiến YOLO tạm thời trượt detection, chuyển động của họ
        # vẫn được nhận diện là của người đó -> duy trì track ID và KHÔNG cảnh báo ngụy trang giả!
        current_frame_tids = {tid for tid, _ in detected_tracks if tid >= 0}
        detected_boxes = [bbox for _, bbox in detected_tracks]
        active_tracked_boxes: List[BoundingBox] = []
        # G1: người YOLO thấy nhưng ByteTrack CHƯA cấp track_id (track_id < 0, thường là 1-2 frame đầu của người chạy
        # nhanh): engine bỏ qua, nên không dùng để che chuyển động; nằm trong ROI thì là bằng chứng chuyển động cho
        # SUSPICIOUS_MOVING_OBJECT (vẫn qua bước chờ xác nhận).
        tracked_detections = [(tid, b) for tid, b in detected_tracks if tid >= 0]
        untracked_in_roi = [b for tid, b in detected_tracks if tid < 0 and self.is_bbox_in_roi(b, w, h)[0]]
        if settings.AI_TRACK_DEBUG_LOG:
            untracked_count = sum(1 for tid, _ in detected_tracks if tid < 0)
            if untracked_count:
                logging.getLogger("ai_service.track_debug").debug(
                    f"[TrackDebug:{self.camera_code}] t={current_time:.3f} YOLO thấy {untracked_count} người chưa có "
                    f"track_id ({len(untracked_in_roi)} trong ROI)"
                )

        for tid, p in list(self.analysis_engine.active_tracks.items()):
            inactive_dur = current_time - p.last_seen_time
            if inactive_dur <= self.analysis_engine.max_inactive_seconds:
                # Kiểm tra xem vị trí của track cũ có đang trùng lấn với detection mới nào từ YOLO không
                has_active_yolo_det = any(
                    p.bbox.iou(d_box) > 0.25 or p.bbox.intersection_ratio(d_box) > 0.45
                    for d_box in detected_boxes
                )
                if has_active_yolo_det and tid not in current_frame_tids:
                    # Đã có detection mới của YOLO tại vị trí này -> Track cũ không còn visible, nhường quyền cho track mới
                    p.is_currently_visible = False
                elif tid not in current_frame_tids and motion_res.motion_boxes:
                    # Người thật sự cúi người/ngồi khuất và YOLO trượt detection:
                    # Giới hạn thời gian tối đa motion box được phép gia hạn track (tránh track ma do chuyển động nền)
                    yolo_last = getattr(p, "yolo_last_seen_time", p.first_seen_time) or p.first_seen_time
                    if (current_time - yolo_last) <= self.max_motion_track_hold_seconds:
                        overlapping_mb = [
                            mb for mb in motion_res.motion_boxes
                            if self._is_box_overlapping_any(mb, [p.bbox], overlap_threshold=0.08)
                        ]
                        if overlapping_mb:
                            # Duy trì sự tồn tại của track nhưng KHÔNG phình to box vô tận
                            p.last_seen_time = current_time
                            p.is_currently_visible = True
                    else:
                        p.is_currently_visible = False
                active_tracked_boxes.append(p.bbox)

        all_human_boxes = [bbox for _, bbox in tracked_detections] + active_tracked_boxes
        if all_human_boxes and motion_res.motion_boxes:
            non_human_motion_boxes = [
                mb for mb in motion_res.motion_boxes
                if not self._is_box_overlapping_any(mb, all_human_boxes, overlap_threshold=0.08)
            ]
            motion_res.motion_boxes = non_human_motion_boxes
            if not motion_res.motion_boxes:
                motion_res.motion_area = 0
        return tracked_detections, untracked_in_roi, current_frame_tids

    def _update_zone_state(self, tracked_detections, untracked_in_roi, motion_res, w: int, h: int, current_time: float) -> bool:
        """Bước 2b: có người trong ROI không; cập nhật máy trạng thái vùng. Trả tracked_person_in_roi."""
        # 2b. Kiểm tra người trong ROI và cập nhật Máy trạng thái chốt giữ
        person_in_roi = False
        for track_id, bbox in tracked_detections:
            in_roi, _ = self.is_bbox_in_roi(bbox, w, h)
            if in_roi:
                person_in_roi = True
                break

        # Nếu frame hiện tại YOLO trượt phát hiện nhưng người đang được track đang ở trong ROI
        if not person_in_roi:
            for p in self.analysis_engine.active_tracks.values():
                if (current_time - p.last_seen_time) <= self.analysis_engine.max_inactive_seconds:
                    in_roi, _ = self.is_bbox_in_roi(p.bbox, w, h)
                    if in_roi:
                        person_in_roi = True
                        break

        tracked_person_in_roi = person_in_roi
        self.state_machine.update(
            has_motion=motion_res.has_motion,
            person_in_roi=person_in_roi or bool(untracked_in_roi),
            current_time=current_time
        )
        return tracked_person_in_roi

    def _update_suspicious_motion(self, frame: np.ndarray, motion_res, tracked_detections, untracked_in_roi, tracked_person_in_roi: bool, is_safe_authorized_state: bool, w: int, h: int, current_time: float) -> bool:
        """Bước 2c: chuyển động lạ trong ROI mà không có người (SUSPICIOUS_MOVING_OBJECT). Trả is_suspicious_candidate."""
        # 2c. Phát hiện Đột nhập Ngụy trang (SUSPICIOUS_MOVING_OBJECT):
        # Có chuyển động đáng kể trong ROI nhưng YOLO không nhận diện được dáng người (và không phải do người tạo ra).
        # Tăng margin ức chế lên 80px để bao trọn bóng đổ, tà áo và vật dụng của người đi lại.
        # Yêu cầu chuyển động phải duy trì liên tục >= 0.5 giây (15 frames ở 30 FPS) mới kích hoạt cảnh báo!
        has_roi_attr = getattr(motion_res, "has_motion_roi", None)
        has_roi_motion = has_roi_attr if isinstance(has_roi_attr, bool) else bool(getattr(motion_res, "has_motion", False))
        has_roi_motion = has_roi_motion or bool(untracked_in_roi)
        # Không ghi vào motion_res (có thể là kết quả cache dùng lại ở frame sau)
        suspicious_motion_boxes = list(motion_res.motion_boxes) + untracked_in_roi
        has_nearby_human = any(
            self.is_bbox_near_or_in_roi(bbox, w, h, margin=80.0)
            for _, bbox in tracked_detections
        ) or any(
            self.is_bbox_near_or_in_roi(p.bbox, w, h, margin=80.0)
            for p in self.analysis_engine.active_tracks.values()
            if (current_time - p.last_seen_time) <= self.analysis_engine.max_inactive_seconds
        )
        has_recent_roi_human = any(
            getattr(p, "has_entered_roi", False) and (current_time - p.last_seen_time) <= 3.0
            for p in self.analysis_engine.active_tracks.values()
        )

        is_suspicious_candidate = (
            self._suspicious_motion_enabled()  # V178: công tắc theo camera
            and has_roi_motion
            and not tracked_person_in_roi
            and not has_nearby_human
            and not has_recent_roi_human
            and not is_safe_authorized_state
            and len(suspicious_motion_boxes) > 0
        )

        if is_suspicious_candidate:
            if self._suspicious_motion_start_time is None:
                self._suspicious_motion_start_time = current_time
            elif self._last_suspicious_candidate_time is not None:
                if (current_time - self._last_suspicious_candidate_time) > self.suspicious_motion_gap_tolerance:
                    self._suspicious_motion_start_time = current_time

            self._last_suspicious_candidate_time = current_time
            self._track_suspicious_evidence(frame, suspicious_motion_boxes)

            if (current_time - self._suspicious_motion_start_time) >= self.suspicious_motion_min_duration:
                if (
                    self._suspicious_pending_since is None
                    and (current_time - self._last_suspicious_motion_time) >= self._suspicious_motion_cooldown
                ):
                    # G1 (TH4): chưa phát ngay, chờ xác nhận (YOLO có thể nhận ra người trong giây tiếp theo)
                    self._suspicious_pending_since = current_time
                    logger.info(
                        f"⏳ [VideoPipeline:{self.camera_code}] [SuspiciousMotion] Chuyển động lạ đủ "
                        f"{self.suspicious_motion_min_duration}s -> chờ xác nhận {self.suspicious_motion_confirm_seconds}s"
                    )
        else:
            if self._last_suspicious_candidate_time is not None:
                if (current_time - self._last_suspicious_candidate_time) > self.suspicious_motion_gap_tolerance:
                    self._suspicious_motion_start_time = None
                    self._last_suspicious_candidate_time = None
                    if self._suspicious_pending_since is None:
                        self._clear_suspicious_evidence()
        return is_suspicious_candidate

    def _scan_faces(self, frame: np.ndarray, detected_tracks, current_frame_tids, perf_by_tid, w: int, h: int, current_time: float) -> set:
        """
        Bước 3: quét mặt (SCRFD + ArcFace + chống giả mạo), chạy theo pha cho cả khung hình:
        chuẩn bị từng track -> phát hiện mặt (gộp người đứng gần nhau, việc #1) -> lọc chất lượng -> khớp theo lô
        (việc #2) -> áp kết quả từng track. Trả mã người đã gửi check-entry ở frame này.
        """
        submitted_access_checks_this_frame: set = set()
        jobs: List[FaceScanJob] = []
        for track_id, bbox in detected_tracks:
            if track_id < 0:
                continue
            if getattr(bbox, "object_type", "person") == "animal":
                continue
            job = self._prepare_face_job(frame, track_id, bbox, detected_tracks, current_frame_tids,
                                         submitted_access_checks_this_frame, w, h, current_time)
            if job is not None:
                jobs.append(job)
        if not jobs:
            return submitted_access_checks_this_frame

        self._detect_faces_for_jobs(frame, jobs, perf_by_tid)
        ready: List[FaceScanJob] = []
        for job in jobs:
            if job.skip:
                continue
            if not job.face_result:
                job.ctx.stats["drop_no_face"] += 1
                if (
                    job.in_roi
                    and job.existing is not None
                    and self.pose_checker.model is not None
                    and job.bbox.height >= float(getattr(settings, "DISGUISED_PERSON_MIN_BOX_HEIGHT", 120))
                    and (current_time - self._track_pose_scan_times.get(job.track_id, 0.0)) >= 1.0
                ):
                    self._track_pose_scan_times[job.track_id] = current_time
                    x1, y1, x2, y2 = job.bbox.to_int_xyxy()
                    is_edge_clipped = x1 <= 4 or x2 >= (w - 4) or y1 <= 4
                    person_full_crop = frame[max(0, y1):min(h, y2), max(0, x1):min(w, x2)]
                    facing = self.pose_checker.check_crop(person_full_crop)
                    if facing is False:
                        job.existing.is_facing_camera = False
                    elif facing is True:
                        job.existing.is_facing_camera = False if is_edge_clipped else True
                continue
            if self._qualify_face_job(frame, job, w, h, current_time):
                ready.append(job)

        self._match_face_jobs(ready)
        self._precompute_liveness(frame, ready)
        for job in ready:
            self._apply_face_job(frame, job, perf_by_tid, submitted_access_checks_this_frame, current_time)
        return submitted_access_checks_this_frame

    def _prepare_face_job(self, frame: np.ndarray, track_id: int, bbox: BoundingBox, detected_tracks, current_frame_tids,
                          submitted_access_checks_this_frame: set, w: int, h: int, current_time: float) -> Optional[FaceScanJob]:
        """Track có cần quét mặt ở frame này không (đã định danh / quét lại / throttle theo ROI). None = không quét."""
        ctx = self._track_ctx(track_id, current_time)
        track_stats = ctx.stats

        in_roi, roi_label = self.is_bbox_in_roi(bbox, w, h)

        # Tối ưu hiệu năng: Nếu Track ID này đã nhận diện được danh tính trong active_tracks,
        # ByteTrack tiếp tục bám theo mượt mà mà không cần chạy lại SCRFD + ArcFace + pgvector mỗi frame!
        existing = self.analysis_engine.active_tracks.get(track_id)
        is_parent_inherited = False
        if not existing and hasattr(self.analysis_engine, "find_matching_parent_track"):
            parent_res = self.analysis_engine.find_matching_parent_track(
                bbox=bbox,
                current_time=current_time,
                exclude_tids=current_frame_tids,
                frame_size=(w, h)
            )
            if parent_res:
                existing = parent_res[1]
                # Track cha chỉ khớp theo khoảng cách khi có người khác trong frame: không mượn danh tính của họ
                safe_check = getattr(self.analysis_engine, "parent_identity_is_safe", None)
                if callable(safe_check) and not safe_check(bbox, existing, visible_count=len(current_frame_tids)):
                    existing = None
                else:
                    is_parent_inherited = True

        is_reverifying = False
        if existing and existing.face_detected and existing.face_info and existing.face_info.matched_code:
            if is_parent_inherited:
                # G3.5: Track mới mượn danh tính từ cha parent_res phải dùng bản sao riêng, không ghi đè
                # cờ kế thừa lên track cha đang nằm trong active_tracks (tránh làm track cha xác thực liên tục).
                existing = copy.copy(existing)
                existing.face_info = copy.copy(existing.face_info)
                existing.is_inherited_identity = True
                if existing.face_info:
                    existing.face_info.is_inherited = True

            if track_stats.get("first_matched_time") is None:
                # Danh tính có sẵn (kế thừa từ track cha / bộ đếm tạo lại sau khi track bị xoá rồi xuất hiện lại):
                # độ trễ đã được đo và in ở lần nhận diện gốc. Không đo lại ở đây, vì first_seen_time của người
                # có thể từ hàng chục giây trước -> ra số vô nghĩa ("khớp→có quyền 55s") và in trùng dòng log.
                track_stats["first_matched_time"] = current_time
                track_stats["matched_code"] = existing.face_info.matched_code
                track_stats["latency_logged"] = True

            # Điểm 8: Kiểm tra điều kiện Re-verification / Face Quality Upgrade
            if is_parent_inherited or self._is_reverify_due(existing, current_time):
                is_reverifying = True
            else:
                return
        if not is_reverifying:
            # Track CHƯA định danh: Throttling theo vị trí ROI (Cascade Quality Gate)
            if in_roi and existing and not getattr(existing, "was_in_roi", False):
                # Vừa bước chân chạm vào ROI -> Reset ngay timer để quét tức thì ở frame này
                ctx.face_scan_time = None
                ctx.arcface_time = None

            if not in_roi:
                # NGOÀI ROI: Áp dụng throttling 1.0s/lần (Cách B - Thăm dò từ xa)
                if self.face_scan_throttling_enabled and ctx.face_scan_time is not None:
                    last_scan_t = ctx.face_scan_time
                    if (current_time - last_scan_t) < (self.face_scan_backoff_interval - 1e-4):
                        return
        x1, y1, x2, y2 = bbox.to_int_xyxy()
        x1, y1 = max(0, x1), max(0, y1)
        x2, y2 = min(w, x2), min(h, y2)
        if not ((x2 - x1) > 20 and (y2 - y1) > 20):
            track_stats["drop_too_small"] += 1
            return None
        box_w, box_h = (x2 - x1), (y2 - y1)
        crop_ratio = 1.0 if (box_h / max(1, box_w)) < 1.35 else settings.UPPER_BODY_CROP_RATIO
        crop_h = int(box_h * crop_ratio)
        if frame[y1:y1 + crop_h, x1:x2].size == 0:
            track_stats["drop_no_face"] += 1
            return None
        if not is_reverifying:
            ctx.face_scan_time = current_time
        crop_box = BoundingBox(x1=x1, y1=y1, x2=x2, y2=y1 + crop_h)
        other_bboxes = [
            ob for otid, ob in detected_tracks
            if otid >= 0 and otid != track_id and crop_box.iou(ob) > 0.0
        ]
        return FaceScanJob(
            track_id=track_id, bbox=bbox, ctx=ctx, in_roi=in_roi, roi_label=roi_label, existing=existing,
            is_parent_inherited=is_parent_inherited, is_reverifying=is_reverifying,
            crop_box=(x1, y1, x2, y1 + crop_h), other_bboxes=other_bboxes,
        )

    def _detect_faces_for_jobs(self, frame: np.ndarray, jobs: List[FaceScanJob], perf_by_tid) -> None:
        """Phát hiện mặt cho các job: người đứng gần nhau dùng chung một lần SCRFD (việc #1), còn lại từng người."""
        groups = self._group_face_jobs(jobs) if settings.FACE_DETECT_MERGE_NEARBY_CROPS else [[j] for j in jobs]
        for group in groups:
            if len(group) == 1:
                self._detect_face_single(frame, group[0], perf_by_tid)
            else:
                self._detect_faces_merged(frame, group, perf_by_tid)

    def _group_face_jobs(self, jobs: List[FaceScanJob]) -> List[List[FaceScanJob]]:
        """
        Gộp các vùng quét mặt khi vùng bao của cả nhóm, đổi cỡ theo hệ số của crop cần PHÓNG TO NHẤT trong nhóm, vẫn
        vừa khung SCRFD cố định (FACE_DETECT_FIXED_INPUT). Mỗi người vì thế được quét ở độ phân giải >= khi quét riêng,
        còn chi phí chỉ còn MỘT lần chạy thay vì N lần (mỗi crop nhỏ vốn đã được đệm thành khung cố định).
        """
        det = self.face_detector
        fixed = int(getattr(det, "fixed_input_size", 0) or 0)
        if fixed <= 0 or not hasattr(det, "crop_scale") or not hasattr(det, "detect_faces_in_region") or len(jobs) < 2:
            return [[j] for j in jobs]
        groups: List[Dict[str, Any]] = []
        for job in sorted(jobs, key=lambda j: (j.crop_box[0], j.crop_box[1])):
            x1, y1, x2, y2 = job.crop_box
            s_job = float(det.crop_scale(x2 - x1, y2 - y1))
            for g in groups:
                gx1, gy1, gx2, gy2 = g["box"]
                ux1, uy1, ux2, uy2 = min(gx1, x1), min(gy1, y1), max(gx2, x2), max(gy2, y2)
                s = max(g["scale"], s_job)
                if (ux2 - ux1) * s <= fixed and (uy2 - uy1) * s <= fixed:
                    g["jobs"].append(job)
                    g["box"], g["scale"] = (ux1, uy1, ux2, uy2), s
                    break
            else:
                groups.append({"jobs": [job], "box": job.crop_box, "scale": s_job})
        return [g["jobs"] for g in groups]

    def _detect_faces_merged(self, frame: np.ndarray, group: List[FaceScanJob], perf_by_tid) -> None:
        """Một lần SCRFD cho cả nhóm; mỗi người nhận mặt (tâm nằm trong vùng quét của mình) thuộc về chính mình."""
        det = self.face_detector
        ux1 = min(j.crop_box[0] for j in group)
        uy1 = min(j.crop_box[1] for j in group)
        ux2 = max(j.crop_box[2] for j in group)
        uy2 = max(j.crop_box[3] for j in group)
        scale = max(float(det.crop_scale(j.crop_box[2] - j.crop_box[0], j.crop_box[3] - j.crop_box[1])) for j in group)
        t0 = time.perf_counter()
        faces = det.detect_faces_in_region(frame, (ux1, uy1, ux2, uy2), scale)
        per_job_ms = (time.perf_counter() - t0) * 1000.0 / len(group)
        for job in group:
            x1, y1, x2, y2 = job.crop_box
            in_crop = [
                f for f in faces
                if x1 <= (f.bbox.x1 + f.bbox.x2) / 2.0 <= x2 and y1 <= (f.bbox.y1 + f.bbox.y2) / 2.0 <= y2
            ]
            owned = (
                [f for f in in_crop if self._is_face_owned_by(f.bbox, job.bbox, job.other_bboxes)]
                if job.other_bboxes else in_crop
            )
            best = max(owned, key=lambda f: f.score) if owned else None
            if job.track_id in perf_by_tid:
                ps = perf_by_tid[job.track_id]
                ps["f_ran"] = True
                ps["f_ms"] = per_job_ms
                ps["f_score"] = float(max((f.score for f in in_crop), default=0.0) or 0.0)
            if in_crop and best is None:
                job.ctx.stats["drop_foreign_face"] = job.ctx.stats.get("drop_foreign_face", 0) + 1
                logger.debug(
                    f"👥 [VideoPipeline:{self.camera_code}] [FaceOwner] Track #{job.track_id}: mặt trong vùng quét "
                    f"thuộc người đứng chồng lên -> không dùng để định danh track này"
                )
                job.skip = True
            job.face_result = best

    def _detect_face_single(self, frame: np.ndarray, job: FaceScanJob, perf_by_tid) -> None:
        """Phát hiện mặt trong vùng quét của MỘT người (người khác chồng lên thì chỉ nhận mặt thuộc về người này)."""
        track_id, bbox = job.track_id, job.bbox
        x1, y1, x2, crop_y2 = job.crop_box
        person_upper_crop = frame[y1:crop_y2, x1:x2]
        track_stats = job.ctx.stats
        other_bboxes = job.other_bboxes
        t_face_start = time.perf_counter()
        face_result = self.face_detector.detect_best_face_in_crop(
            person_upper_crop,
            offset_xy=(x1, y1)
        )
        face_ms = (time.perf_counter() - t_face_start) * 1000.0
        if track_id in perf_by_tid:
            ps = perf_by_tid[track_id]
            ps["f_ran"] = True
            ps["f_ms"] = face_ms
            ps["f_score"] = float(getattr(face_result, "score", 0.0) or 0.0) if face_result else 0.0
        # Người khác đứng chồng lên vùng quét mặt của người này: mặt điểm cao nhất có thể là của họ
        # -> chỉ nhận mặt thuộc về chính người này (quét lại có lọc), không thấy thì bỏ qua frame này.
        if face_result and other_bboxes and not self._is_face_owned_by(face_result.bbox, bbox, other_bboxes):
            face_result = self.face_detector.detect_best_face_in_crop(
                person_upper_crop,
                offset_xy=(x1, y1),
                face_filter=lambda f, _b=bbox, _o=other_bboxes: self._is_face_owned_by(f.bbox, _b, _o)
            )
            if face_result and not self._is_face_owned_by(face_result.bbox, bbox, other_bboxes):
                face_result = None
            if not face_result:
                track_stats["drop_foreign_face"] = track_stats.get("drop_foreign_face", 0) + 1
                logger.debug(
                    f"👥 [VideoPipeline:{self.camera_code}] [FaceOwner] Track #{track_id}: mặt trong vùng quét "
                    f"thuộc người đứng chồng lên -> không dùng để định danh track này"
                )
                job.skip = True
                return
        job.face_result = face_result

    def _is_animal_face_disguise(self, frame: np.ndarray, job: FaceScanJob, face_result: Any, current_time: float) -> bool:
        """
        Khi SCRFD bắt nhầm mặt nạ thú tả thực (mắt/mũi/miệng giống thật nhưng điểm thấp < 0.70),
        kiểm tra xem YOLO có nhận diện lớp động vật (conf >= 0.45) phủ lên cùng người hoặc vùng mặt đó không.
        """
        if not job.in_roi or float(getattr(face_result, "score", 1.0) or 0.0) >= 0.70:
            return False
        ctx = job.ctx
        if ctx.animal_face_check_time is not None and (current_time - ctx.animal_face_check_time) < 1.0:
            return ctx.animal_face_masked
        ctx.animal_face_check_time = current_time
        ctx.animal_face_masked = False

        hd = getattr(self, "human_detector", None)
        model = getattr(hd, "model", None)
        class_names = getattr(hd, "class_names", None)
        if not callable(model) or not isinstance(class_names, dict):
            return False
        animal_ids = [i for i, name in class_names.items() if name in ANIMAL_CLASS_NAMES]
        if not animal_ids:
            return False
        try:
            res = model(
                frame,
                classes=animal_ids,
                conf=0.45,
                device=getattr(hd, "device", None),
                **getattr(hd, "_precision_kwargs", {}),
                **getattr(hd, "_imgsz_kwargs", {}),
                verbose=False,
            )
            boxes = res[0].boxes if res and len(res) > 0 else None
            if boxes is None or len(boxes) == 0:
                return False
            fb = face_result.bbox
            face_area = max(1.0, (fb.x2 - fb.x1) * (fb.y2 - fb.y1))
            for b in boxes:
                xyxy = b.xyxy[0].cpu().numpy()
                ax1, ay1, ax2, ay2 = float(xyxy[0]), float(xyxy[1]), float(xyxy[2]), float(xyxy[3])
                ab = BoundingBox(x1=ax1, y1=ay1, x2=ax2, y2=ay2)
                ix1, iy1 = max(ax1, fb.x1), max(ay1, fb.y1)
                ix2, iy2 = min(ax2, fb.x2), min(ay2, fb.y2)
                face_cov = max(0.0, ix2 - ix1) * max(0.0, iy2 - iy1) / face_area
                if ab.iou(job.bbox) >= 0.50 or face_cov >= 0.50:
                    ctx.animal_face_masked = True
                    return True
        except Exception as e:
            logger.debug(f"[VideoPipeline:{self.camera_code}] Lỗi kiểm tra mặt nạ động vật trên SCRFD crop: {e}")
        return False

    def _qualify_face_job(self, frame: np.ndarray, job: FaceScanJob, w: int, h: int, current_time: float) -> bool:
        """Lọc chất lượng mặt (kích thước, độ mờ), chuẩn bị ảnh căn mặt và throttle ArcFace. False = bỏ mặt này."""
        track_id, face_result, ctx = job.track_id, job.face_result, job.ctx
        track_stats = ctx.stats
        in_roi, is_reverifying = job.in_roi, job.is_reverifying
        fx1, fy1, fx2, fy2 = face_result.bbox.to_int_xyxy()
        fx1, fy1 = max(0, fx1), max(0, fy1)
        fx2, fy2 = min(w, fx2), min(h, fy2)
        face_w = fx2 - fx1
        face_h = fy2 - fy1

        # Lọc chất lượng mặt (P0-02):
        # 1. Kích thước tối thiểu
        if face_w < self.face_min_crop_size or face_h < self.face_min_crop_size:
            # Mặt quá nhỏ, chất lượng kém -> Bỏ qua, không xóa danh tính cũ và không phá vỡ grace period
            track_stats["drop_too_small"] += 1
            return False
        face_crop = frame[fy1:fy2, fx1:fx2]
        if face_crop.size == 0:
            track_stats["drop_too_small"] += 1
            return False
        raw_masked = PoseOrientationChecker.is_face_masked(face_crop)
        if not raw_masked and self._is_animal_face_disguise(frame, job, face_result, current_time):
            raw_masked = True
        if (
            not raw_masked
            and in_roi
            and self.pose_checker.mask_model is not None
            and (job.existing is None or getattr(job.existing, "is_facing_camera", None) is not False)
            and job.bbox.height >= float(getattr(settings, "DISGUISED_PERSON_MIN_BOX_HEIGHT", 120))
            and (current_time - self._track_pose_scan_times.get(track_id, 0.0)) >= 1.0
        ):
            self._track_pose_scan_times[track_id] = current_time
            ux1, uy1, ux2, uy2 = job.crop_box
            if self.pose_checker.check_mask_in_upper_crop(frame[uy1:uy2, ux1:ux2]):
                raw_masked = True
        ctx.mask_streak = (ctx.mask_streak + 1) if raw_masked else 0
        face_result.is_masked = ctx.mask_streak >= 2
        if job.existing is not None:
            job.existing.is_face_masked = face_result.is_masked
            job.existing.is_facing_camera = None
        # 2. Lọc độ mờ (Laplacian variance)
        if self._is_face_blurry(face_crop):
            track_stats["drop_blurry"] += 1
            logger.debug(
                f"⚠️ [VideoPipeline:{self.camera_code}] [FaceFilter] Track #{track_id}: Mặt bị mờ do chuyển động -> Bỏ qua ArcFace"
            )
            # Mặt bị mờ do chuyển động -> Bỏ qua, không xóa danh tính cũ và không phá vỡ grace period
            return False
        # Căn mặt trên FRAME GỐC với điểm mốc tuyệt đối (giống InsightFace norm_crop): cắt sát khung mặt
        # trước rồi mới căn sẽ để lại viền đen trong ảnh 112x112 đưa vào ArcFace.
        align_src = frame if face_result.landmarks else face_crop
        align_landmarks = face_result.landmarks if face_result.landmarks else None

        # Tầng 2: ArcFace Throttling (0.2s/lần trong ROI để chống bão CPU)
        can_run_arcface = True
        if in_roi and not is_reverifying:
            if ctx.arcface_time is not None:
                last_arcface_t = ctx.arcface_time
                if (current_time - last_arcface_t) < (self.face_scan_initial_interval - 1e-4):
                    can_run_arcface = False

        if can_run_arcface:
            ctx.arcface_time = current_time
        job.align_src, job.align_landmarks, job.can_run_arcface = align_src, align_landmarks, can_run_arcface
        return True

    def _match_face_jobs(self, jobs: List[FaceScanJob]) -> None:
        """Khớp ArcFace cho các job được phép chạy (việc #2: một lần chạy cho cả lô khi FACE_MATCH_BATCH)."""
        run = [j for j in jobs if j.can_run_arcface]
        if not run:
            return
        if settings.FACE_MATCH_BATCH and len(run) > 1 and callable(getattr(type(self.face_matcher), "match_faces_batch", None)):
            results = self.face_matcher.match_faces_batch(
                [(j.align_src, j.align_landmarks) for j in run], threshold=settings.FACE_MATCH_THRESHOLD
            )
            for job, (match, best_score, ms) in zip(run, results):
                job.match, job.best_score_raw, job.match_ms_raw = match, best_score, ms
            return
        for job in run:
            job.match = self.face_matcher.match_face(
                job.align_src,
                threshold=settings.FACE_MATCH_THRESHOLD,
                landmarks=job.align_landmarks
            )
            job.best_score_raw = getattr(self.face_matcher, "last_best_score", 0.0)
            job.match_ms_raw = getattr(self.face_matcher, "last_match_ms", 0.0)

    def _precompute_liveness(self, frame: np.ndarray, jobs: List[FaceScanJob]) -> None:
        """Chấm chống giả mạo theo lô cho các mặt vừa khớp danh tính (track đã bị khoá ở chế độ enforce thì không chấm)."""
        checker = getattr(self, "face_liveness", None)
        mode = getattr(self, "face_liveness_mode", LIVENESS_MODE_OFF)
        if not settings.FACE_MATCH_BATCH or checker is None or mode != LIVENESS_MODE_ENFORCE:
            return
        if not callable(getattr(type(checker), "check_many", None)):
            return
        cands = [
            j for j in jobs
            if (j.match or (
                j.in_roi
                and min(
                    max(0, j.face_result.bbox.to_int_xyxy()[2] - j.face_result.bbox.to_int_xyxy()[0]),
                    max(0, j.face_result.bbox.to_int_xyxy()[3] - j.face_result.bbox.to_int_xyxy()[1]),
                ) >= int(getattr(settings, "FACE_LIVENESS_MODEL_MIN_FACE_PX", 64) or 64)
            )) and not (j.ctx.liveness or {}).get("flagged")
        ]
        if len(cands) < 2:
            return
        try:
            results = checker.check_many(frame, [(j.face_result.bbox.to_xyxy(), j.face_result.landmarks) for j in cands])
        except Exception as e:
            logger.debug(f"[VideoPipeline:{self.camera_code}] [Liveness] Chấm theo lô lỗi, chấm từng mặt: {e}")
            return
        for job, res in zip(cands, results):
            job.lv_result = res

    def _apply_face_job(self, frame: np.ndarray, job: FaceScanJob, perf_by_tid, submitted_access_checks_this_frame: set,
                        current_time: float) -> None:
        """Áp kết quả khớp của MỘT track: chống giả mạo, quét lại / đổi danh tính, xét quyền, gắn mặt cho engine."""
        track_id, ctx = job.track_id, job.ctx
        track_stats = ctx.stats
        in_roi, roi_label, existing = job.in_roi, job.roi_label, job.existing
        is_reverifying, is_parent_inherited = job.is_reverifying, job.is_parent_inherited
        face_result, match, can_run_arcface = job.face_result, job.match, job.can_run_arcface
        spoof_blocked = False
        if can_run_arcface:
            if match and self._liveness_spoof_blocks_match(
                track_id, frame, face_result, match[0], existing, current_time,
                perf=perf_by_tid.get(track_id), precomputed=job.lv_result,
            ):
                spoof_blocked = True
                lv_state = ctx.liveness or {}
                block_kind = lv_state.get("last_block") or "SPOOF"
                stat_key = "drop_liveness_pending" if block_kind == "PENDING" else "drop_spoof"
                track_stats[stat_key] = track_stats.get(stat_key, 0) + 1
                if track_id in perf_by_tid:
                    perf_by_tid[track_id]["m_res"] = f"{block_kind} ({match[0]})"
                match = None
            elif match is None:
                self._check_unmatched_liveness_spoof(
                    track_id, frame, face_result, existing, in_roi, current_time, precomputed=job.lv_result
                )
            if track_id in perf_by_tid:
                ps = perf_by_tid[track_id]
                ps["m_ran"] = True
                ps["m_ms"] = float(job.match_ms_raw or 0.0)
                ps["m_score"] = float(job.best_score_raw or 0.0)
                if not spoof_blocked:
                    ps["m_res"] = f"{match[0]} ({match[1]})" if match else "NO_MATCH"
        if match:
            if len(match) >= 5:
                code, name, score, is_active, role = match
            else:
                code, name, score, is_active = match[:4]
                role = "NORMAL_USER"

            if track_stats.get("first_matched_time") is None:
                track_stats["first_matched_time"] = current_time
                track_stats["matched_code"] = code

            logger.debug(
                f"✅ [VideoPipeline:{self.camera_code}] [FaceMatcher] Track #{track_id} -> Nhận diện: {code} ({name}) "
                f"[Khớp: {score:.1%}, Vai trò: {role}, Hoạt động: {is_active}]"
            )
            # Điểm 8: Nếu đang re-verify cho 1 track đã có danh tính:
            if is_reverifying and existing and existing.face_info and existing.face_info.matched_code:
                prev_code = existing.face_info.matched_code
                prev_score = getattr(existing.face_info, "score", 0.0) or 0.0
                existing.last_face_match_time = current_time

                if code == prev_code:
                    # Cùng mã: xóa candidate pending
                    existing.pending_reverify_code = None
                    existing.pending_reverify_count = 0
                    # Đã xác thực khuôn mặt độc lập trên track này -> Xóa cờ kế thừa!
                    existing.is_inherited_identity = False
                    existing.inherited_mismatch_count = 0
                    if existing.face_info:
                        existing.face_info.is_inherited = False
                    # Chỉ cập nhật điểm nếu điểm mới cao hơn điểm cũ
                    if score > prev_score:
                        existing.face_info.score = score
                        face_result.score = score
                    if not is_parent_inherited:
                        existing.identity_verified_at = current_time
                        return
                else:
                    # Mã mới KHÁC danh tính hiện tại:
                    # Điểm mới phải >= prev_score + 0.05. Riêng danh tính KẾ THỪA: prev_score là điểm mặt của
                    # track cha (có thể là người khác đứng gần), không phải mặt quét được trên track này
                    # -> không bắt vượt điểm đó, chỉ cần 2 lần khớp liên tiếp cùng mã mới.
                    inherited_identity = (
                        getattr(existing, "is_inherited_identity", False)
                        or getattr(existing.face_info, "is_inherited", False)
                    )
                    if not inherited_identity and score < (prev_score + 0.05):
                        return
                    # Yêu cầu 2 lần match liên tiếp cùng mã mới trước khi đổi (POINT-08a)
                    if getattr(existing, "pending_reverify_code", None) == code:
                        existing.pending_reverify_count = getattr(existing, "pending_reverify_count", 0) + 1
                    else:
                        existing.pending_reverify_code = code
                        existing.pending_reverify_count = 1

                    if existing.pending_reverify_count < 2:
                        # Lần 1: chưa đủ 2 lần liên tiếp -> BỎ QUA, không đổi
                        return
                    # Lần 2 liên tiếp cùng mã mới -> Thực hiện đổi danh tính:
                    logger.info(
                        f"🔄 [Face Re-verify] Track #{track_id} đổi danh tính từ {prev_code} "
                        f"sang {code} (score mới: {score:.3f}, score cũ: {prev_score:.3f})"
                    )
                    existing.pending_reverify_code = None
                    existing.pending_reverify_count = 0
                    existing.is_inherited_identity = False
                    if existing.face_info:
                        existing.face_info.is_inherited = False

                    # POINT-08b: Reset cảnh báo vi phạm
                    existing.alert_unauthorized_sent = False
                    existing.alert_unknown_sent = False
                    existing.unknown_verdict_time = None
                    existing.unknown_verdict_session_id = None
                    existing.identity_update_sent = False
                    # Cooldown cảnh báo vi phạm theo track nằm ở engine (track_last_unauthorized_alert_time),
                    # không phải thuộc tính trên person: xoá đúng chỗ engine đọc để B không bị chặn bởi
                    # cooldown 30s còn lại của A.
                    self.analysis_engine.track_last_unauthorized_alert_time.pop(track_id, None)

            face_result.matched_code = code
            face_result.matched_name = name
            face_result.is_active = is_active
            face_result.role = role
            face_result.score = score
            face_result.matched_at = current_time

            if existing:
                existing.last_face_match_time = current_time

            if in_roi:
                # A fresh cached decision can render immediately. The engine queues the ENTRY with its pass id.
                cached = self.face_matcher.get_cached_access(self.camera_code, code) if self.face_matcher else None
                if cached is not None:
                    self._apply_roi_access_result(face_result, cached)
            else:
                # Người dùng đang ở ngoài vùng ROI:
                cached_decision = self.face_matcher.get_cached_access(self.camera_code, code) if self.face_matcher else None
                if existing and getattr(existing, "has_entered_roi", False) and existing.face_info and getattr(existing.face_info, "access_checked", False):
                    # Giữ nguyên thẩm quyền đã được thẩm định khi vào ROI (Sticky State)
                    face_result.is_authorized = existing.face_info.is_authorized
                    face_result.access_reason = existing.face_info.access_reason
                    face_result.access_source = existing.face_info.access_source
                    face_result.access_deny_reason = existing.face_info.access_deny_reason
                    face_result.access_verification_status = existing.face_info.access_verification_status
                    face_result.access_checked = True
                elif cached_decision is not None:
                    self._apply_roi_access_result(face_result, cached_decision)
                    self._record_access_checked(track_id, code, current_time=current_time)
                else:
                    face_result.is_authorized = False
                    face_result.access_reason = "Đang ở ngoài vùng ROI"
                    face_result.access_checked = False
                    # Pre-warm: Tải trước quyền truy cập từ Backend ngay khi nhận diện ngoài hành lang
                    if self.face_matcher and not (
                        existing and existing.has_entered_roi
                        or self.analysis_engine.crosses_roi_between_detections(
                            track_id, job.bbox, self._roi_pixel_polygons(frame.shape[1], frame.shape[0])
                        )
                    ):
                        cache_key = f"{self.camera_code}:{code}"
                        should_submit = False
                        with self._pending_checks_lock:
                            if cache_key not in self._pending_access_checks:
                                self._pending_access_checks.add(cache_key)
                                should_submit = True
                        if should_submit and self.access_executor and not getattr(self.access_executor, "_shutdown", False):
                            self.access_executor.submit(self._async_resolve_camera_access, track_id, code, roi_label or "Vùng giám sát")
        elif can_run_arcface and not spoof_blocked:
            # Chỉ đếm khi ArcFace thực sự chạy (frame bị throttle không phải "dưới ngưỡng")
            track_stats["drop_low_score"] += 1
            raw_sc = job.best_score_raw
            try:
                last_sc = float(raw_sc)
            except (TypeError, ValueError):
                last_sc = 0.0
            if last_sc > track_stats["best_unmatched_score"]:
                track_stats["best_unmatched_score"] = last_sc
            logger.debug(
                f"❓ [VideoPipeline:{self.camera_code}] [FaceMatcher] Track #{track_id} -> Không khớp khuôn mặt trong CSDL (UNKNOWN)"
            )
            self._maybe_revoke_inherited_identity(existing, is_reverifying, face_result, last_sc)

        # Mặt đã qua lọc kích thước và độ mờ: engine dùng mốc này để quyết định có giữ thêm (hold) trước khi chốt UNKNOWN
        face_result.seen_at = current_time
        if not (is_parent_inherited and not getattr(face_result, "matched_code", None) and getattr(existing, "face_info", None) and getattr(existing.face_info, "matched_code", None)):
            self.analysis_engine.associate_face(track_id, face_result)

    def _apply_pending_invalidations(self, current_time: float) -> None:
        """Quyền của người dùng vừa đổi (Backend báo): hết hạn quyền đang giữ để xét lại."""
        invalidate_all = False
        invalidated_codes = set()
        with self._invalidated_users_lock:
            if self._invalidate_all_users or self._invalidated_user_codes:
                invalidate_all = self._invalidate_all_users
                invalidated_codes = set(self._invalidated_user_codes)
                self._invalidate_all_users = False
                self._invalidated_user_codes.clear()
        if invalidate_all or invalidated_codes:
            for track in self.analysis_engine.active_tracks.values():
                f_info = getattr(track, "face_info", None)
                matched = getattr(f_info, "matched_code", None) if f_info else None
                if track.face_detected and matched and (invalidate_all or matched in invalidated_codes):
                    if getattr(track, "has_entered_roi", False):
                        track.expires_at = current_time
                        f_info.expires_at = current_time
                    elif getattr(f_info, "access_checked", False):
                        f_info.access_checked = False
                        f_info.expires_at = None
                        f_info.starts_at = None


    def _log_perf_summary(self, perf_by_tid, active_persons, human_ms: float, current_time: float) -> None:
        """Một dòng log hiệu năng (ưu tiên track có sự kiện mới), tối đa mỗi AI_PERF_LOG_INTERVAL_SECONDS."""
        if not hasattr(self, "_perf_logged_face_tids"):
            self._perf_logged_face_tids = set()
            self._perf_logged_match_tids = {}
            self._perf_last_states = {}

        person_state_by_tid = {
            p.track_id: getattr(p, "security_display_state", "NEUTRAL") or "NEUTRAL"
            for p in active_persons
        }

        # Ưu tiên track có sự kiện mới (lần đầu thấy mặt / lần đầu khớp hoặc đổi danh tính / đổi trạng thái)
        transition_ps = None
        for tid, ps in perf_by_tid.items():
            st = person_state_by_tid.get(tid, "NEUTRAL")
            first_face = ps["f_score"] > 0.0 and tid not in self._perf_logged_face_tids
            match_changed = ps["m_ran"] and ps["m_res"] != "NO_MATCH" and self._perf_logged_match_tids.get(tid) != ps["m_res"]
            state_changed = tid in self._perf_last_states and self._perf_last_states[tid] != st
            if first_face or match_changed or state_changed:
                transition_ps = ps
                break

        last_perf_log = getattr(self, "_last_perf_summary_log_time", 0.0)
        perf_interval = float(settings.AI_PERF_LOG_INTERVAL_SECONDS or 1.0)
        if transition_ps is not None or (current_time - last_perf_log) >= perf_interval:
            chosen_ps = transition_ps
            if chosen_ps is None:
                # Chọn track có chạy Matcher > chạy FaceDetector > track đầu tiên
                chosen_ps = max(
                    perf_by_tid.values(),
                    key=lambda ps: (2 if ps["m_ran"] else (1 if ps["f_ran"] else 0), -ps["tid"]),
                )
            self._last_perf_summary_log_time = current_time
            tid = chosen_ps["tid"]
            st = person_state_by_tid.get(tid, "NEUTRAL")
            if chosen_ps["f_score"] > 0.0:
                self._perf_logged_face_tids.add(tid)
            if chosen_ps["m_ran"] and chosen_ps["m_res"] != "NO_MATCH":
                self._perf_logged_match_tids[tid] = chosen_ps["m_res"]
            self._perf_last_states[tid] = st

            raw_h_conf = getattr(self.human_detector, "conf_threshold", settings.DEFAULT_DETECTION_CONFIDENCE)
            human_conf = float(raw_h_conf) if isinstance(raw_h_conf, (int, float)) else float(settings.DEFAULT_DETECTION_CONFIDENCE)
            raw_f_conf = getattr(self.face_detector, "score_threshold", settings.DEFAULT_FACE_CONFIDENCE)
            face_conf = float(raw_f_conf) if isinstance(raw_f_conf, (int, float)) else float(settings.DEFAULT_FACE_CONFIDENCE)
            match_th = float(settings.FACE_MATCH_THRESHOLD)
            lv = chosen_ps.get("lv")
            total_ms = human_ms + chosen_ps["f_ms"] + chosen_ps["m_ms"] + (lv.elapsed_ms if lv is not None else 0.0)
            budget_flag = " ⚠️" if total_ms > 50.0 else ""
            face_part = (
                f"Mặt: {chosen_ps['f_score']:.2f}/{face_conf:.2f} ({chosen_ps['f_ms']:4.1f}ms)"
                if chosen_ps["f_ran"]
                else "Mặt: -                 "
            )
            match_part = (
                f"Khớp: {chosen_ps['m_score']:.3f}/{match_th:.2f} ({chosen_ps['m_ms']:4.1f}ms) -> {chosen_ps['m_res']}"
                if chosen_ps["m_ran"]
                else "Khớp: -"
            )
            lv_part = f" | Sống: {lv.short()} ({lv.elapsed_ms:3.1f}ms)" if lv is not None else ""
            logger.info(
                f"[{self.camera_code}] #{tid:<3} | "
                f"Người: {chosen_ps['h_score']:.2f}/{human_conf:.2f} ({human_ms:4.1f}ms) | "
                f"{face_part} | {match_part:<34}{lv_part} | {st:<12} | Tổng: {total_ms:5.1f}ms{budget_flag}"
            )


    def _cleanup_track_state(self, current_time: float) -> None:
        """Dọn trạng thái theo track của track đã biến mất (TrackContext, log hiệu năng) và in tóm tắt độ trễ nhận diện."""
        active_tids = set(self.analysis_engine.active_tracks.keys())
        for tid in list(self._tracks.keys()):
            if tid not in active_tids:
                ctx = self._tracks.pop(tid)
                with self._identify_stats_lock:
                    if not ctx.stats.get("latency_logged", False):
                        self._log_identify_latency(tid, ctx.stats, current_time)
        if hasattr(self, "_perf_logged_face_tids"):
            self._perf_logged_face_tids.intersection_update(active_tids)
            for tid in list(self._perf_logged_match_tids.keys()):
                if tid not in active_tids:
                    del self._perf_logged_match_tids[tid]
            for tid in list(self._perf_last_states.keys()):
                if tid not in active_tids:
                    del self._perf_last_states[tid]

    def _dispatch_roi_events(self, roi_events, submitted_access_checks_this_frame: set) -> None:
        """Bước 4b: ghi nhật ký VÀO vùng ROI (bất đồng bộ). Sự kiện RA không ghi."""
        # 4b. Xử lý ghi log sự kiện RA / VÀO vùng ROI ngầm (Async qua ThreadPoolExecutor)
        # Lưu ý: Chức năng ghi log khi out ROI đã bị xoá, bỏ qua toàn bộ sự kiện EXIT
        if roi_events and self.face_matcher:
            log_executor = getattr(self, "access_log_executor", None) or self.access_executor
            access_executor = self.access_executor or log_executor
            for ev in roi_events:
                if ev.get("pass_id"):
                    if access_executor and not getattr(access_executor, "_shutdown", False):
                        access_executor.submit(self._check_roi_pass_access, ev["pass_id"], ev["access_face"], ev["roi_label"])
                    continue
                if ev.get("direction") == "EXIT":
                    continue
                if (
                    ev.get("direction") == "ENTRY"
                    and not ev.get("force_recheck", False)
                    and ev.get("user_code") in submitted_access_checks_this_frame
                ):
                    continue
                if log_executor and not getattr(log_executor, "_shutdown", False):
                    log_executor.submit(
                        self._async_record_roi_access,
                        ev["user_code"],
                        ev["roi_label"],
                        ev["direction"],
                        ev.get("duration"),
                        ev.get("track_id"),
                        bool(ev.get("force_recheck", False))
                    )


    def _update_incident_recording(self, alerts: List[SecurityAlertEvent], is_suspicious_candidate: bool, current_time: float) -> None:
        """Bước 5a: vòng đời ghi hình sự cố (bắt đầu sau INCIDENT_RECORDING_START_DELAY_SECONDS, dừng khi hết phát hiện)."""
        # ------------------------------------------------------------------
        # 5a. QUẢN LÝ VÒNG ĐỜI GHI HÌNH SỰ CỐ (INCIDENT RECORDING):
        # - Bắt đầu ghi hình sau 2 giây kể từ phát hiện đầu tiên (2s start delay)
        # - Kết thúc ghi hình khi không còn phát hiện sự cố (end when no detection anymore)
        # - Bảo vệ click "Đã xem" không ngắt video
        # ------------------------------------------------------------------
        active_incident_alert = None
        if alerts:
            for alert in alerts:
                ev_type = str(alert.event_type or "").upper()
                if any(k in ev_type for k in ["UNAUTHORIZED", "INTRUSION", "AFTER_HOUR", "OUT_OF_TIME", "UNKNOWN", "DISGUISED", "ANIMAL", "SUSPICIOUS_MOTION", "SUSPICIOUS_MOVING_OBJECT"]):
                    active_incident_alert = alert
                    break

        has_violating_person = False
        for p in self.analysis_engine.active_tracks.values():
            if getattr(p, "is_currently_visible", True) and (current_time - p.last_seen_time <= 2.0):
                p_state = str(getattr(p, "security_display_state", "NEUTRAL")).upper()
                if p_state in ("UNAUTHORIZED", "INTRUSION", "UNKNOWN", "DISGUISED", "ANIMAL"):
                    if self.roi_polygons or self.roi_polygon:
                        if getattr(p, "is_in_roi", False) or getattr(p, "has_entered_roi", False):
                            has_violating_person = True
                            break
                    else:
                        has_violating_person = True
                        break

        is_rec_running = incident_recording_manager.is_recording(self.camera_code)
        # Chuyển động nghi vấn:
        # - Nếu đang ghi hình sự cố: tiếp tục duy trì ghi hình khi vẫn còn chuyển động nghi vấn (is_suspicious_candidate)
        # - Nếu chưa ghi hình: chỉ kích hoạt khi chuyển động đã duy trì đủ thời gian để sinh cảnh báo SUSPICIOUS_MOVING_OBJECT
        has_suspicious_motion = (
            (is_rec_running or self._incident_recording_active) and bool(is_suspicious_candidate)
        ) or (
            self._suspicious_motion_start_time is not None
            and (current_time - self._suspicious_motion_start_time >= self.suspicious_motion_min_duration)
            and (current_time - self._last_suspicious_motion_time <= 2.0)
        )

        has_incident_detection = (active_incident_alert is not None) or has_violating_person or has_suspicious_motion
        has_active_or_armed_incident = (
            self._incident_first_detected_at is not None
            or self._incident_recording_active
            or is_rec_running
        )

        # Chỉ khởi tạo phiên ghi hình bằng chứng MỚI khi có cảnh báo sự cố thực sự được phát đi
        # (không kích hoạt video mới cho các frame bị suppress bởi cooldown).
        if active_incident_alert is not None and self._incident_first_detected_at is None and not is_rec_running:
            self._incident_first_detected_at = current_time
            self._incident_last_detected_at = current_time
            self._pending_incident_params = {
                "incident_id": active_incident_alert.event_id or f"EVT-{int(current_time * 1000)}",
                "event_type": active_incident_alert.event_type,
                "details": active_incident_alert.details or "Phát hiện sự cố an ninh",
            }
            has_active_or_armed_incident = True

        if has_incident_detection and has_active_or_armed_incident:
            self._incident_last_detected_at = current_time
            if active_incident_alert and not self._pending_incident_params:
                self._pending_incident_params = {
                    "incident_id": active_incident_alert.event_id or f"EVT-{int(current_time * 1000)}",
                    "event_type": active_incident_alert.event_type,
                    "details": active_incident_alert.details or "Phát hiện sự cố an ninh",
                }

            # Quy tắc 1: Bắt đầu ghi hình sau 2 giây kể từ phát hiện đầu tiên
            elapsed_from_first = current_time - (self._incident_first_detected_at or current_time)
            if not is_rec_running and not self._incident_recording_active:
                if elapsed_from_first >= self.incident_start_delay_seconds:
                    params = self._pending_incident_params or {
                        "incident_id": f"EVT-{int(current_time * 1000)}",
                        "event_type": "SECURITY_INCIDENT",
                        "details": "Phát hiện sự cố an ninh",
                    }
                    try:
                        logger.info(
                            f"🚨 [VideoPipeline:{self.camera_code}] Đã đủ {self.incident_start_delay_seconds}s từ phát hiện đầu tiên "
                            f"({elapsed_from_first:.2f}s). Bắt đầu phiên ghi hình sự cố!"
                        )
                        incident_recording_manager.start_incident_recording(
                            incident_id=params["incident_id"],
                            camera_code=self.camera_code,
                            event_type=params["event_type"],
                            details=params["details"],
                        )
                        self._incident_recording_active = True
                    except Exception as e:
                        logger.error(f"Lỗi kích hoạt ghi hình sự cố cho camera [{self.camera_code}]: {e}")
            else:
                self._incident_recording_active = True

        elif has_active_or_armed_incident:
            # Không còn phát hiện sự cố trong frame này
            if not is_rec_running and not self._incident_recording_active:
                if self._incident_first_detected_at is not None:
                    # Sự cố tự biến mất trước ngưỡng 2s -> Huỷ đếm ngược (tránh file video rác)
                    self._incident_first_detected_at = None
                    self._incident_last_detected_at = None
                    self._pending_incident_params = None
            else:
                # Quy tắc 2: Đang ghi hình sự cố -> Dừng khi không còn phát hiện nữa
                silent_elapsed = current_time - (self._incident_last_detected_at or current_time)
                if silent_elapsed >= self.incident_no_detection_timeout_seconds:
                    logger.info(
                        f"⏹️ [VideoPipeline:{self.camera_code}] Không còn phát hiện sự cố ({silent_elapsed:.2f}s không có detection). "
                        f"Kết thúc phiên ghi hình sự cố!"
                    )
                    try:
                        incident_recording_manager.stop_camera_recordings(self.camera_code)
                    except Exception as e:
                        logger.error(f"Lỗi dừng ghi hình sự cố cho camera [{self.camera_code}]: {e}")
                    finally:
                        self._incident_recording_active = False
                        self._incident_first_detected_at = None
                        self._incident_last_detected_at = None
                        self._pending_incident_params = None


    def _dispatch_alerts(self, alerts: List[SecurityAlertEvent], annotated_frame: Optional[np.ndarray], frame: np.ndarray) -> None:
        """Gửi cảnh báo kèm ảnh bằng chứng (dùng lại khung đã vẽ nếu có)."""
        if alerts:
            # Tái sử dụng kết quả vẽ giữa snapshot và annotated (P1-05)
            snapshot_frame = annotated_frame if annotated_frame is not None else frame
            for alert in alerts:
                logger.warning(
                    f"🚨 [VideoPipeline:{self.camera_code}] [SecurityAlert] PHÁT HIỆN SỰ CỐ AN NINH: "
                    f"Loại=[{alert.event_type}], Track=#{alert.track_id}, Vị trí=[{alert.camera_code}], Chi tiết: {alert.details}"
                )
                alert_snapshot = self._snapshot_for_alert(
                    alert, snapshot_frame, raw_frame=frame, annotated_frame=annotated_frame
                )
                if self.io_executor and not getattr(self.io_executor, "_shutdown", False):
                    self.io_executor.submit(self._dispatch_alert_async, alert, alert_snapshot)


    def _dispatch_alert_async(self, alert: SecurityAlertEvent, snapshot_frame: np.ndarray):
        # 1. Tính trước object key của ảnh bằng chứng và gán alert.image_url ngay lập tức (POINT-13)
        object_name, object_key, file_name, date_str = (None, None, None, None)
        if self.storage_service and hasattr(self.storage_service, "precompute_evidence_key"):
            try:
                res_key = self.storage_service.precompute_evidence_key(
                    self.camera_code,
                    alert.track_id,
                    event_type=alert.event_type
                )
                if isinstance(res_key, (tuple, list)) and len(res_key) >= 4:
                    object_name, object_key, file_name, date_str = res_key[:4]
                    alert.image_url = object_key
            except Exception as e:
                logger.warning(f"⚠️ [VideoPipeline] Không thể tính trước object key cho ảnh bằng chứng: {e}")
        elif not alert.image_url:
            date_str = time.strftime("%Y-%m-%d")
            time_str = time.strftime("%H%M%S")
            file_name = f"{alert.event_type}_Track{alert.track_id}_{time_str}.jpg"
            object_name = f"{date_str}/{self.camera_code}/{file_name}"
            object_key = f"security-evidence/{object_name}"
            alert.image_url = object_key

        # 2. Upload chạy nền qua io_executor (không tạo threading.Thread mới, không vượt giới hạn pool)
        # uploaded: True = ảnh đã lên MinIO; False = upload lỗi (kể cả MinIO từ chối SSE, NFR-05);
        #           None = chưa biết (còn chạy nền / không có ảnh / nhánh không có key tính trước).
        upload_future = None
        uploaded = None
        if self.storage_service and snapshot_frame is not None and snapshot_frame.size > 0:
            frame_copy = snapshot_frame.copy()

            def _upload_task() -> Optional[bool]:
                try:
                    if hasattr(self.storage_service, "upload_frame_evidence_with_key") and object_name:
                        result = self.storage_service.upload_frame_evidence_with_key(
                            frame_copy,
                            self.camera_code,
                            object_name,
                            object_key,
                            file_name,
                            date_str
                        )
                        # upload_frame_evidence_with_key trả object_key khi lên MinIO; đường dẫn local / None khi lỗi
                        if result != object_key:
                            logger.error(
                                f"🚨 [VideoPipeline:{self.camera_code}] Ảnh bằng chứng KHÔNG lên được MinIO: {object_key}"
                            )
                            return False
                        logger.debug(
                            f"☁️ [VideoPipeline:{self.camera_code}] [MinIO] Đã upload ảnh bằng chứng vi phạm: {object_key}"
                        )
                        return True
                    else:
                        self.storage_service.upload_frame_evidence(
                            frame_copy,
                            self.camera_code,
                            alert.track_id,
                            event_type=alert.event_type
                        )
                        return None
                except Exception as e:
                    logger.error(f"🚨 [VideoPipeline] Background upload ảnh bằng chứng thất bại cho {object_key}: {e}")
                    try:
                        if hasattr(self.storage_service, "save_local_snapshot") and file_name and date_str:
                            self.storage_service.save_local_snapshot(frame_copy, self.camera_code, file_name, date_str)
                    except Exception as err:
                        logger.error(f"🚨 [VideoPipeline] Lưu local fallback cũng thất bại: {err}")
                    return False

            exec_to_use = self.upload_executor if (hasattr(self, "upload_executor") and self.upload_executor and not getattr(self.upload_executor, "_shutdown", False)) else self.io_executor
            if exec_to_use and not getattr(exec_to_use, "_shutdown", False):
                try:
                    upload_future = exec_to_use.submit(_upload_task)
                except Exception as e:
                    logger.error(f"🚨 [VideoPipeline] Không thể submit task upload: {e}")
                    uploaded = False
            else:
                uploaded = _upload_task()

        # 3. Chờ kết quả upload tối đa ALERT_IMAGE_WAIT_SECONDS (mặc định 0.8s) trước khi gửi alert (POINT-13)
        wait_seconds = float(settings.ALERT_IMAGE_WAIT_SECONDS)
        if upload_future is not None:
            try:
                uploaded = upload_future.result(timeout=wait_seconds)
            except (TimeoutError, FutureTimeoutError):
                logger.warning(
                    f"⚠️ [VideoPipeline] Upload ảnh bằng chứng vượt quá {wait_seconds}s! "
                    f"Gửi cảnh báo ngay KHÔNG kèm ảnh; upload tiếp tục chạy nền."
                )
            except Exception as e:
                logger.warning(f"⚠️ [VideoPipeline] Upload ảnh bằng chứng gặp lỗi trong thời gian chờ: {e}")
                uploaded = False

        # 3b. NFR-05 / NFR-06 / DEF-18: outbox (alert_outbox.py) chỉ lưu tin MQTT, không thử lại upload ảnh. Chỉ kèm ảnh
        #     khi upload ĐÃ xác nhận lên MinIO (uploaded is True). Lỗi (vd. MinIO từ chối SSE), quá thời gian chờ (upload
        #     có thể lỗi sau đó) hoặc không rõ kết quả -> vẫn gửi cảnh báo nhưng KHÔNG kèm ảnh, để không trỏ tới object
        #     không tồn tại.
        if uploaded is False:
            logger.error(
                f"🚨 [VideoPipeline:{self.camera_code}] Ảnh bằng chứng không lên được MinIO ({object_key}); "
                f"gửi cảnh báo KHÔNG kèm ảnh"
            )
        if uploaded is not True:
            alert.image_url = None
        if alert.crop_frame is not None:
            self._upload_alert_crop(alert)

        # 4. Gửi cảnh báo qua MQTT / Durable Outbox (image_url = key đã upload xong, hoặc None)
        try:
            self.mqtt_client.send_alert(alert)
            logger.info(
                f"📡 [VideoPipeline:{self.camera_code}] [MQTT] Đã gửi cảnh báo [{alert.event_type}] "
                f"(Track #{alert.track_id}) lên broker MQTT thành công"
            )
        except Exception as e:
            logger.error(f"🚨 [VideoPipeline] Lỗi gửi cảnh báo an ninh sang MQTT/Outbox: {e}")



    def stop(self):
        """Dừng an toàn cả ba executor và chốt phiên ghi hình sự cố nếu đang ghi dở (cancel_futures=True)"""
        try:
            incident_recording_manager.stop_camera_recordings(self.camera_code)
        except Exception as ex:
            logger.warning(f"Lỗi khi dừng incident_recording_manager trong VideoPipeline.stop: {ex}")
        self._incident_recording_active = False
        self._incident_first_detected_at = None
        self._incident_last_detected_at = None
        self._pending_incident_params = None

        if hasattr(self, "access_executor") and self.access_executor:
            try:
                self.access_executor.shutdown(wait=False, cancel_futures=True)
            except TypeError:
                self.access_executor.shutdown(wait=False)
            self.access_executor = None
        if getattr(self, "access_log_executor", None):
            try:
                self.access_log_executor.shutdown(wait=False, cancel_futures=True)
            except TypeError:
                self.access_log_executor.shutdown(wait=False)
            self.access_log_executor = None
        if hasattr(self, "upload_executor") and self.upload_executor:
            try:
                self.upload_executor.shutdown(wait=False, cancel_futures=True)
            except TypeError:
                self.upload_executor.shutdown(wait=False)
            self.upload_executor = None
        if hasattr(self, "io_executor") and self.io_executor:
            try:
                self.io_executor.shutdown(wait=False, cancel_futures=True)
            except TypeError:
                self.io_executor.shutdown(wait=False)
            self.io_executor = None
        self.executor = None
