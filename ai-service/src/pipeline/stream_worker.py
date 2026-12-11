import os
import re
from ..utils.security import mask_rtsp_url
from ..utils.ffmpeg_options import get_ffmpeg_capture_options
os.environ["OPENCV_FFMPEG_CAPTURE_OPTIONS"] = get_ffmpeg_capture_options()
import cv2
import time
import logging
import threading
from typing import Optional, Dict, Any, List, Iterable

# Thời gian chờ tối đa mỗi thread khi stop(). Hết hạn mà thread còn kẹt trong code C thì KHÔNG release từ thread khác.
_THREAD_JOIN_TIMEOUT = 2.0
# Nhịp chờ khi đọc frame lỗi và độ trễ trước khi tạo lại VideoCapture (đều chờ được ngắt bằng stop_event).
_READ_FAIL_BACKOFF = 0.3
_RECONNECT_DELAY = 3.0


def select_stream_path(camera_code: str, available_paths: Optional[Iterable[str]] = None) -> str:
    """
    Chọn luồng MediaMTX tối ưu cho AI & Recording:
    - Định dạng chuẩn MediaMTX luôn là lowercase (ví dụ: cam-006 hoặc cam-006_main).
    - Nếu có luồng chính ({camera_code}_main) trong danh sách available_paths -> chọn {camera_code}_main.
    - Ngược lại -> chọn {camera_code}.
    """
    if not camera_code:
        return ""
    code = camera_code.strip()
    formatted = re.sub(r"[^a-z0-9_-]", "", code.lower()).strip()
    if not available_paths:
        return formatted

    paths_set = set(p.strip() for p in available_paths if p)
    main_variant = f"{formatted}_main"
    for p in paths_set:
        if p.lower() == main_variant:
            return p
    for p in paths_set:
        if p.lower() == formatted:
            return p
    return formatted

def resolve_camera_rtsp_url(
    camera_code: str,
    base_rtsp_gateway: Optional[str] = None,
    available_paths: Optional[Iterable[str]] = None
) -> str:
    """
    Tạo RTSP URL gateway cho camera, tự động ưu tiên {camera_code}_main nếu có trong MediaMTX
    và gắn thông tin xác thực nội bộ icss-internal để MediaMTX không trả về 401.
    """
    stream_name = select_stream_path(camera_code, available_paths)
    effective_base = base_rtsp_gateway or getattr(settings, "MEDIAMTX_RTSP_URL", "rtsp://localhost:8554")
    try:
        from ..security import build_internal_rtsp_url
        return build_internal_rtsp_url(effective_base, stream_name)
    except Exception:
        base = effective_base.rstrip("/")
        return f"{base}/{stream_name}"

from .video_pipeline import VideoPipeline
from .stream_recorder import StreamRecorder
from .incident_recorder import incident_recording_manager
from ..config import settings

logger = logging.getLogger(__name__)

class CameraStreamWorker:
    @staticmethod
    def _fetch_roi_geometry(camera_code: str) -> Optional[Dict[str, Any]]:
        import psycopg2
        import json
        from ..config import settings
        conn = None
        try:
            conn = psycopg2.connect(
                host=settings.DB_HOST,
                port=settings.DB_PORT,
                user=settings.POSTGRES_USER,
                password=settings.POSTGRES_PASSWORD,
                dbname=settings.POSTGRES_DB,
                connect_timeout=3
            )
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT roi_geometry FROM cameras WHERE camera_code = %s AND deleted_at IS NULL",
                    (camera_code,)
                )
                row = cur.fetchone()
                if row and row[0]:
                    geom = row[0]
                    if isinstance(geom, str):
                        geom = json.loads(geom)
                    return geom
        except Exception as e:
            logger.warning(f"Không thể tải roi_geometry từ DB cho camera [{camera_code}]: {e}")
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
        return None

    """
    Worker xử lý ngầm luồng video RTSP từ MediaMTX:
    - Kéo frame liên tục từ RTSP stream theo từng camera
    - Ghi hình liên tục vào ổ đĩa, cắt chuẩn xác 1 phút/session
    - Phân tích qua VideoPipeline (YOLO26 + SCRFD + ArcFace)
    - Gửi Incident Event sang MQTT Broker khi phát hiện vi phạm
    """
    def __init__(
        self,
        camera_code: str,
        rtsp_url: str,
        roi_geometry: Optional[Dict[str, Any]] = None,
        analysis_max_fps: Optional[float] = None
    ):
        if not camera_code or not camera_code.strip():
            raise ValueError("camera_code is required and cannot be empty")
        if not rtsp_url or not rtsp_url.strip():
            raise ValueError("rtsp_url is required and cannot be empty")

        self.camera_code = camera_code.strip()
        self.rtsp_url = rtsp_url.strip()
        if "8554" in self.rtsp_url and "@" not in self.rtsp_url:
            try:
                from ..security import build_internal_rtsp_url
                path_part = self.rtsp_url.split("/")[-1]
                clean_path = re.sub(r"[^a-z0-9_-]", "", path_part.lower()).strip()
                base_part = self.rtsp_url.rsplit("/", 1)[0]
                self.rtsp_url = build_internal_rtsp_url(base_part, clean_path)
            except Exception as e:
                logger.warning(f"Không thể gắn internal RTSP secret cho [{self.camera_code}]: {e}")
        self.analysis_max_fps = analysis_max_fps if analysis_max_fps is not None else getattr(settings, "ANALYSIS_MAX_FPS", 10.0)
        self.pipeline = VideoPipeline(camera_code=self.camera_code, analysis_max_fps=self.analysis_max_fps)
        if not roi_geometry:
            roi_geometry = self._fetch_roi_geometry(self.camera_code)

        if roi_geometry:
            polys = roi_geometry.get("polygons", [])
            self.pipeline.set_roi_config(polygons=polys)
            logger.info(f"Stream Worker camera [{self.camera_code}] đã tải {len(polys)} ROI polygons từ DB.")
        
        # Recorder tự động ghi hình toàn bộ luồng camera theo từng phân đoạn tại C:\DATN\...\recording
        self.recorder = StreamRecorder(
            camera_code=self.camera_code,
            base_dir=settings.RECORDING_BASE_DIR,
            segment_seconds=int(getattr(settings, "RECORDING_SEGMENT_SECONDS", 60))
        )

        self.is_running = False
        self.is_stream_connected = False
        self.last_frame_ts: float = 0.0
        self.capture_thread: Optional[threading.Thread] = None
        self.analysis_thread: Optional[threading.Thread] = None
        self.raw_frame = None
        self.raw_frame_captured_ts: Optional[float] = None
        self.frame_id: int = 0
        self.raw_frame_lock = threading.Lock()
        self.latest_frame = None
        self.processed_fps = 0.0
        self.lock = threading.Lock()
        self._active_clients_count: int = 0
        self._clients_lock = threading.Lock()
        self.new_frame_event = threading.Event()
        # Dừng an toàn: mỗi lần start() có một stop_event riêng để thread cũ (đang kẹt trong cap.read())
        # không bị "sống lại" khi worker được start lại. Chỉ capture thread được phép release VideoCapture.
        self._stop_event = threading.Event()
        self._stop_lock = threading.Lock()
        self._stopped = False
        # pipeline.stop() chỉ gọi 1 lần mỗi lần chạy, và không bao giờ gọi khi analysis thread còn trong process_frame:
        # nếu thread còn sống sau timeout join thì stop() chỉ đặt cờ _pipeline_stop_requested, analysis thread tự gọi khi thoát.
        self._pipeline_lock = threading.Lock()
        self._pipeline_stop_requested = False
        self._pipeline_stopped = False
        self._analysis_done = threading.Event()
        self._analysis_done.set()  # chưa có analysis thread nào chạy
        self.cap = None
        from ..utils.system_threads import enable_high_precision_timer
        enable_high_precision_timer()

    def set_recording_segment_seconds(self, seconds: int):
        if self.recorder is not None:
            self.recorder.set_segment_seconds(seconds)

    def add_client(self):
        """Đăng ký client đang xem live-annotated stream (P1-05 Lazy Overlay)"""
        with self._clients_lock:
            self._active_clients_count += 1

    def remove_client(self):
        """Hủy đăng ký client xem live-annotated stream (P1-05 Lazy Overlay)"""
        with self._clients_lock:
            self._active_clients_count = max(0, self._active_clients_count - 1)

    @property
    def has_active_client(self) -> bool:
        """Có ít nhất 1 client đang xem stream qua web/client (P1-05 Lazy Overlay)"""
        with self._clients_lock:
            return self._active_clients_count > 0

    def update_roi(self, polygons: Optional[List[Any]] = None,
                   after_hour_start: Optional[str] = None, after_hour_end: Optional[str] = None):
        """
        Cập nhật cấu hình ROI / giờ ban đêm cho worker đang chạy.
        polygons=None  -> GIỮ NGUYÊN ROI hiện tại (chỉ đổi giờ ban đêm). Trước đây None xoá ROI, khiến đồng bộ
                          giờ ban đêm biến cả khung hình thành vùng giám sát.
        polygons=[]    -> xoá ROI chủ động -> giám sát toàn khung hình (tính năng "camera không vẽ ROI").
        """
        if self.pipeline:
            if polygons is not None:
                self.pipeline.set_roi_config(polygons=polygons)
            if after_hour_start:
                self.pipeline.analysis_engine.after_hour_start = after_hour_start
            if after_hour_end:
                self.pipeline.analysis_engine.after_hour_end = after_hour_end
            if polygons is not None:
                logger.info(f"Đã cập nhật ROI ({len(polygons)} polygons) cho Stream Worker [{self.camera_code}].")
            else:
                logger.info(f"Đã cập nhật giờ ban đêm cho Stream Worker [{self.camera_code}] (giữ nguyên ROI).")

    def update_runtime_config(
        self,
        max_inactive_seconds: Optional[float] = None,
        unknown_alert_cooldown: Optional[float] = None,
        analysis_max_fps: Optional[float] = None
    ):
        """Cập nhật cấu hình runtime tracking, cooldown và analysis FPS cho worker đang chạy (P0-03)"""
        if self.pipeline and self.pipeline.analysis_engine:
            if max_inactive_seconds is not None:
                self.pipeline.analysis_engine.max_inactive_seconds = max_inactive_seconds
            if unknown_alert_cooldown is not None:
                self.pipeline.analysis_engine.unknown_alert_cooldown = unknown_alert_cooldown
        if analysis_max_fps is not None and analysis_max_fps > 0:
            self.analysis_max_fps = analysis_max_fps
            if self.pipeline and hasattr(self.pipeline, "set_analysis_max_fps"):
                self.pipeline.set_analysis_max_fps(analysis_max_fps)
        logger.info(f"Đã cập nhật runtime config cho Stream Worker [{self.camera_code}]: analysis_fps={self.analysis_max_fps}")

    def start(self):
        """Bắt đầu worker đọc luồng, ghi hình và phân tích AI trên các luồng độc lập"""
        with self._stop_lock:
            self._start_locked()

    def _start_locked(self):
        if self.is_running:
            logger.info(f"Worker camera [{self.camera_code}] đang chạy rồi.")
            return

        old = self.capture_thread
        if old is not None and old.is_alive():
            logger.warning(
                f"Capture thread cũ của camera [{self.camera_code}] chưa thoát (kẹt trong cap.read()); "
                f"thread cũ sẽ tự release và thoát, thread mới dùng VideoCapture riêng."
            )
        # Event mới cho lần chạy mới: thread cũ giữ event đã set nên vẫn thoát đúng.
        self._stop_event = threading.Event()
        self._stopped = False
        with self._pipeline_lock:
            self._pipeline_stop_requested = False
            self._pipeline_stopped = False
        analysis_done = threading.Event()
        self._analysis_done = analysis_done
        stop_event = self._stop_event
        self.is_running = True
        if self.recorder:
            self.recorder.start()
        self.capture_thread = threading.Thread(target=self._capture_loop, args=(stop_event,), daemon=True)
        self.capture_thread.start()
        self.analysis_thread = threading.Thread(target=self._analysis_loop, args=(stop_event, analysis_done), daemon=True)
        self.analysis_thread.start()
        logger.info(f"Đã khởi động Stream Worker (Threaded Grabber & Continuous Recorder) cho Camera [{self.camera_code}] từ: {mask_rtsp_url(self.rtsp_url)}")

    def stop(self):
        """
        Dừng worker và hoàn tất ghi file video.

        An toàn khi gọi nhiều lần / đồng thời (idempotent, có lock). KHÔNG release VideoCapture ở đây:
        cap.release() từ thread khác trong lúc capture thread đang ở giữa cap.read() (code C của OpenCV/FFmpeg)
        gây segfault. Capture thread tự release khi thoát vòng lặp; nếu nó còn kẹt trong read() sau khi hết
        timeout join thì chỉ log cảnh báo và để nó tự release khi read() trả về.
        """
        with self._stop_lock:
            self._stop_locked()

    def _stop_locked(self):
        if self._stopped:
            return
        self._stopped = True
        self.is_running = False
        self._stop_event.set()
        self.new_frame_event.set()

        capture_thread = self.capture_thread
        if capture_thread and capture_thread.is_alive() and capture_thread is not threading.current_thread():
            capture_thread.join(timeout=_THREAD_JOIN_TIMEOUT)
            if capture_thread.is_alive():
                logger.warning(
                    f"Capture thread camera [{self.camera_code}] chưa thoát sau {_THREAD_JOIN_TIMEOUT}s "
                    f"(đang kẹt trong cap.read()/open). Không release VideoCapture từ thread khác; "
                    f"thread sẽ tự release khi read() trả về."
                )
            else:
                self.capture_thread = None
        else:
            self.capture_thread = None

        analysis_thread = self.analysis_thread
        if analysis_thread and analysis_thread.is_alive() and analysis_thread is not threading.current_thread():
            analysis_thread.join(timeout=_THREAD_JOIN_TIMEOUT)
            if analysis_thread.is_alive():
                logger.warning(f"Analysis thread camera [{self.camera_code}] chưa thoát sau {_THREAD_JOIN_TIMEOUT}s.")
            else:
                self.analysis_thread = None
        else:
            self.analysis_thread = None

        if self.recorder:
            self.recorder.stop()
        # Chốt phiên ghi hình sự cố nếu đang ghi dở khi camera dừng
        try:
            incident_recording_manager.stop_camera_recordings(self.camera_code)
        except Exception as ex:
            logger.warning(f"Lỗi khi dừng incident_recording_manager trong StreamWorker.stop: {ex}")
        # Analysis thread còn sống (kẹt trong process_frame) -> KHÔNG dừng pipeline từ đây: pipeline.stop() huỷ
        # executor mà process_frame đang dùng. Để analysis thread tự dừng pipeline khi thoát vòng lặp.
        with self._pipeline_lock:
            defer = not self._analysis_done.is_set()
            if defer:
                self._pipeline_stop_requested = True
        if defer:
            logger.warning(
                f"Hoãn pipeline.stop() camera [{self.camera_code}]: analysis thread còn trong process_frame, "
                f"sẽ tự dừng pipeline khi thoát."
            )
        else:
            self._stop_pipeline_once()
        logger.info(f"Đã dừng Stream Worker cho Camera [{self.camera_code}].")

    def _stop_pipeline_once(self):
        """Gọi pipeline.stop() đúng 1 lần mỗi lần chạy (từ stop() hoặc từ analysis thread khi thoát)."""
        with self._pipeline_lock:
            if self._pipeline_stopped:
                return
            self._pipeline_stopped = True
        if getattr(self, "pipeline", None) is not None:
            try:
                self.pipeline.stop()
            except Exception as ex:
                logger.warning(f"Lỗi khi dừng pipeline trong CameraStreamWorker: {ex}")

    def _open_capture(self):
        cap = cv2.VideoCapture(self.rtsp_url, cv2.CAP_FFMPEG)
        cap.set(cv2.CAP_PROP_OPEN_TIMEOUT_MSEC, 5000)
        cap.set(cv2.CAP_PROP_READ_TIMEOUT_MSEC, 5000)
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        return cap

    def _capture_loop(self, stop_event: Optional[threading.Event] = None):
        """
        Luồng chuyên biệt kéo frame RTSP liên tục và ghi hình vào đĩa (zero lag).
        Thread này là chủ sở hữu duy nhất của VideoCapture: chỉ nó được tạo và release cap.
        """
        if stop_event is None:
            stop_event = self._stop_event

        def keep_running() -> bool:
            return self.is_running and not stop_event.is_set()

        logger.info(f"Khởi động Capture Thread cho camera [{self.camera_code}]: {mask_rtsp_url(self.rtsp_url)}")
        os.environ["OPENCV_FFMPEG_CAPTURE_OPTIONS"] = get_ffmpeg_capture_options(timeout_us=5000000)
        cap = None
        fail_count = 0

        try:
            if keep_running():
                cap = self._open_capture()
                self.cap = cap

            while cap is not None and keep_running():
                try:
                    ret, frame = cap.read()
                except Exception as ex_read:
                    logger.warning(f"Lỗi đọc frame camera [{self.camera_code}]: {ex_read}")
                    ret, frame = False, None

                if not keep_running():
                    break

                if not ret or frame is None:
                    fail_count += 1
                    if fail_count >= 3:
                        self.is_stream_connected = False
                    if stop_event.wait(_READ_FAIL_BACKOFF):
                        break
                    if fail_count >= 10:
                        self.is_stream_connected = False
                        self.processed_fps = 0.0
                        logger.warning(
                            f"⚠️ [StreamWorker] Camera [{self.camera_code}] chưa có luồng từ MediaMTX ({mask_rtsp_url(self.rtsp_url)}). "
                            f"Kiểm tra xem camera/điện thoại phát RTSP đã bật và đúng địa chỉ IP chưa. Đang thử kết nối lại sau 3s..."
                        )
                        # Reconnect: chính thread này release cap cũ (không còn ai đang read) rồi tạo cap mới.
                        try:
                            cap.release()
                        except Exception:
                            pass
                        cap = None
                        if self.cap is not None:
                            self.cap = None
                        if stop_event.wait(_RECONNECT_DELAY) or not keep_running():
                            break
                        cap = self._open_capture()
                        self.cap = cap
                        fail_count = 0
                    continue
                fail_count = 0
                capture_ts = time.time()
                self.is_stream_connected = True
                self.last_frame_ts = capture_ts

                # Ghi hình liên tục vào đĩa (Non-blocking qua hàng đợi)
                if self.recorder:
                    self.recorder.write_frame(frame)

                with self.raw_frame_lock:
                    self.raw_frame = frame
                    self.raw_frame_captured_ts = capture_ts
                    self.frame_id += 1
                self.new_frame_event.set()
        except Exception as e:
            logger.error(f"Lỗi ngoại lệ trong capture thread camera [{self.camera_code}]: {e}")
        finally:
            if cap is not None:
                try:
                    cap.release()
                except Exception:
                    pass
            if self.cap is cap:
                self.cap = None
            # Thread cũ (đã bị thay bằng lần start() mới) không được đụng vào recorder của lần chạy mới.
            if self.recorder and stop_event is self._stop_event:
                self.recorder.stop()
            logger.info(f"Đã đóng Capture Thread cho camera [{self.camera_code}].")

    def _analysis_loop(self, stop_event: Optional[threading.Event] = None, analysis_done: Optional[threading.Event] = None):
        """Luồng phân tích AI: Luôn lấy frame mới nhất (Fresh Frame) để xử lý theo chu kỳ ANALYSIS_MAX_FPS (P0-03)"""
        if stop_event is None:
            stop_event = self._stop_event
        if analysis_done is None:
            analysis_done = threading.Event()
        logger.info(f"Khởi động Analysis Thread cho camera [{self.camera_code}] (target FPS: {self.analysis_max_fps})")
        fps_timer = time.time()
        frame_counter = 0

        last_processed_frame_id = -1
        last_analysis_time = 0.0

        try:
            while self.is_running and not stop_event.is_set():
                min_analysis_interval = (1.0 / self.analysis_max_fps) if (self.analysis_max_fps and self.analysis_max_fps > 0) else 0.0
                if min_analysis_interval > 0:
                    now = time.time()
                    elapsed = now - last_analysis_time
                    if elapsed < min_analysis_interval:
                        sleep_dur = min(0.05, max(0.001, min_analysis_interval - elapsed))
                        time.sleep(sleep_dur)
                        continue

                frame_captured_ts = None
                with self.raw_frame_lock:
                    if self.raw_frame is not None and self.frame_id != last_processed_frame_id:
                        # Zero-copy handoff: cap.read() cấp phát mảng mới mỗi frame và VideoPipeline/Recorder
                        # không bao giờ ghi đè in-place lên frame gốc -> lấy trực tiếp tham chiếu, không tốn ~6MB memcpy trong lock.
                        frame = self.raw_frame
                        frame_captured_ts = self.raw_frame_captured_ts
                        last_processed_frame_id = self.frame_id
                    else:
                        frame = None

                if frame is None:
                    self.new_frame_event.wait(timeout=0.005)
                    self.new_frame_event.clear()
                    continue

                last_analysis_time = time.time()
                try:
                    need_annotated = (
                        self.has_active_client
                        or incident_recording_manager.is_recording(self.camera_code)
                        or getattr(self.pipeline, "is_incident_active_or_pending", False)
                    )
                    annotated_frame, tracked_persons, alerts = self.pipeline.process_frame(
                        frame,
                        need_annotated=need_annotated,
                        frame_captured_at=frame_captured_ts,
                    )
                    with self.lock:
                        self.latest_frame = annotated_frame
                    if need_annotated or alerts:
                        incident_recording_manager.write_frame_for_camera(self.camera_code, annotated_frame)

                    frame_counter += 1
                    if time.time() - fps_timer >= 2.0:
                        self.processed_fps = round(frame_counter / (time.time() - fps_timer), 1)
                        fps_timer = time.time()
                        frame_counter = 0
                        active_cnt = len(self.pipeline.analysis_engine.active_tracks) if self.pipeline else 0
                        state_val = self.pipeline.state_machine.state.value if (self.pipeline and hasattr(self.pipeline, "state_machine")) else "N/A"
                        logger.debug(
                            f"📊 [StreamWorker:{self.camera_code}] Trạng thái: {self.processed_fps} FPS | Vùng: {state_val} | Người đang theo dõi: {active_cnt}"
                        )

                except Exception as e:
                    logger.error(f"Lỗi phân tích frame camera [{self.camera_code}]: {e}")
                    time.sleep(0.05)
        finally:
            try:
                incident_recording_manager.stop_camera_recordings(self.camera_code)
            except Exception:
                pass
            # Báo "đã thoát process_frame" và nhận lại việc dừng pipeline nếu stop() đã hoãn (cùng lock -> không lọt khe).
            # Thread cũ của lần chạy trước (đã bị start() thay) không được dừng pipeline của lần chạy mới.
            with self._pipeline_lock:
                analysis_done.set()
                owns_pipeline_stop = self._pipeline_stop_requested and stop_event is self._stop_event
            if owns_pipeline_stop:
                self._stop_pipeline_once()
            logger.info(f"Đã đóng Analysis Thread cho camera [{self.camera_code}].")

    def get_current_raw_frame(self) -> Optional[Any]:
        with self.raw_frame_lock:
            return self.raw_frame.copy() if self.raw_frame is not None else None

    def get_status(self) -> Dict[str, Any]:
        return {
            "camera_code": self.camera_code,
            "rtsp_url": self.rtsp_url,
            "is_running": self.is_running,
            "processed_fps": self.processed_fps,
            "active_tracks_count": len(self.pipeline.analysis_engine.active_tracks) if self.pipeline else 0
        }
