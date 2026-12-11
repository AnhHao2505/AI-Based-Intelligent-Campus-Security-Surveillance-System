import os
import json
import re
import time
from datetime import datetime, timezone
import socket
import logging
import threading
import subprocess
from urllib.parse import urlparse
from concurrent.futures import ThreadPoolExecutor
from typing import Optional, Dict, Any, Callable, List, Iterable

import cv2
import numpy as np

from ..config import settings
from ..core import ai_profile
from ..pipeline.incident_recorder import incident_recording_manager
from ..pipeline.worker_registry import get_or_start_worker
from ..security import INTERNAL_RTSP_USER, build_internal_rtsp_url, decrypt_mqtt_secret, make_internal_api_secret
from ..utils.security import mask_rtsp_url

logger = logging.getLogger(__name__)

# Mã lỗi cố định khi ảnh không giải mã được (ảnh hỏng, sai định dạng, dữ liệu rỗng) trong RPC EXTRACT_FACE_EMBEDDING.
ERR_IMAGE_DECODE = "ERR_IMAGE_DECODE"


def _format_mediamtx_path(camera_code: str) -> str:
    if not camera_code:
        return ""
    return re.sub(r"[^a-z0-9_-]", "", camera_code.lower()).strip()


def _read_rtsp_frame_once(rtsp_url: str, timeout_ms: int = 4000) -> Optional[np.ndarray]:
    timeout_us = max(1000, timeout_ms) * 1000
    os.environ["OPENCV_FFMPEG_CAPTURE_OPTIONS"] = f"rtsp_transport;tcp|stimeout;{timeout_us}"
    cap = cv2.VideoCapture(rtsp_url, cv2.CAP_FFMPEG)
    cap.set(cv2.CAP_PROP_OPEN_TIMEOUT_MSEC, timeout_ms)
    cap.set(cv2.CAP_PROP_READ_TIMEOUT_MSEC, timeout_ms)
    cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
    try:
        if cap.isOpened():
            for _ in range(15):
                ret, frame = cap.read()
                if ret and frame is not None and frame.size > 0:
                    return frame
                time.sleep(0.05)
    finally:
        cap.release()
    return None


class EdgeMqttAgent:
    """
    Edge Control Plane Agent chạy tại mạng nội bộ (LAN):
    - Duy trì 100% kết nối Outbound tới Cloud MQTT Broker & MinIO S3 (không cần mở port NAT/Router).
    - Nhận cấu hình Retained (Camera Streams, ROI Polygons, System Config) để tự khôi phục trạng thái khi khởi động.
    - Xử lý lệnh điều khiển (Incident Stop, On-Demand Cloud Stream Relay qua FFmpeg -c copy).
    - Xử lý các yêu cầu RPC đồng bộ (TEST_CONNECTION, CAPTURE_SNAPSHOT, EXTRACT_FACE_EMBEDDING) có correlationId.
    - G4 P2: RPC VALIDATE_MODEL / CONVERT_MODEL (chạy lâu, executor riêng). RPC có target_edge_id khác edge này bị bỏ qua.
    """

    # G4 P2: lệnh chạy lâu (tải file, docker, tiến trình con) không chiếm luồng của executor MQTT chung
    MODEL_RPC_ACTIONS = ("VALIDATE_MODEL", "CONVERT_MODEL")

    TOPICS = [
        "campus/edge/config/cameras/+",
        "campus/edge/config/roi/+",
        "campus/edge/config/system",
        "campus/edge/cmd/incident-stop",
        "campus/edge/cmd/cloud-relay",
        "campus/edge/events/faces",
        "campus/edge/events/access",
        "campus/edge/rpc/request",
    ]

    def __init__(
        self,
        mqtt_client_wrapper: Any,
        storage: Any,
        active_workers: Dict[str, Any],
        default_pipeline_getter: Optional[Callable[[], Any]] = None,
        worker_factory: Optional[Callable[[str, str, Optional[Dict[str, Any]]], Any]] = None,
        face_detector_instance: Optional[Any] = None,
        face_embedder_instance: Optional[Any] = None,
        active_workers_lock: Optional[Any] = None,
    ):
        self.mqtt = mqtt_client_wrapper
        self.storage = storage
        self.active_workers = active_workers
        self.default_pipeline_getter = default_pipeline_getter
        self.worker_factory = worker_factory
        self.face_detector = face_detector_instance
        self.face_embedder = face_embedder_instance
        self._lock = active_workers_lock if active_workers_lock is not None else threading.RLock()
        self._relay_processes: Dict[str, subprocess.Popen] = {}
        # ROI mới nhất của từng camera (topic config/roi/<CAM> hoặc POST /api/v1/cameras/configure).
        # Cấu hình stream retained (config/cameras/<CAM>) kèm roi_geometry chụp lúc BẬT stream và Backend không gửi lại
        # khi lưu ROI -> mỗi lần nhận lại (MQTT kết nối lại) nó đè ROI mới bằng ROI cũ. Có bản ở đây thì dùng bản này.
        self._latest_roi: Dict[str, List[Any]] = {}
        self._latest_roi_lock = threading.Lock()
        self._executor = ThreadPoolExecutor(max_workers=4, thread_name_prefix="edge-mqtt-rpc")
        # G4 P2: một job model một lúc (convert dùng tới 2 CPU / 4 GB RAM trong container)
        self._model_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="edge-model-job")
        # G4 PA3: model mới chạy thật trên mọi camera (thay ở khung trống người) -> gửi heartbeat ngay
        from ..pipeline import model_switcher
        model_switcher.set_model_report_listener(self._publish_status_after_apply)
        # G4 H3: worker mất kết nối (heartbeat báo connected=false) không giữ heartbeat ở SHA cũ
        model_switcher.set_pipeline_offline_checker(self._pipeline_offline)
        # G4: executor có 4 luồng, hai bản cấu hình hệ thống tới sát nhau không được áp xen kẽ
        self._system_config_lock = threading.Lock()
        # G4: dựng payload heartbeat và publish dưới cùng một lock -> payload cũ không bao giờ gửi sau payload mới
        self._publish_lock = threading.RLock()
        # M4: Luồng heartbeat định kỳ
        self._heartbeat_stop = threading.Event()
        self._heartbeat_thread: Optional[threading.Thread] = None

    def start(self):
        if self.mqtt and hasattr(self.mqtt, "register_edge_subscriptions"):
            self.mqtt.register_edge_subscriptions(self.TOPICS, self._on_mqtt_message_async)
            logger.info("🚀 [EdgeAgent] Đã kích hoạt Cloud-Edge MQTT Control Plane (Outbound-Only).")
        # Khởi động luồng gửi heartbeat
        self._heartbeat_stop.clear()
        self._heartbeat_thread = threading.Thread(target=self._heartbeat_loop, name="edge-heartbeat", daemon=True)
        self._heartbeat_thread.start()

    def stop(self):
        self._heartbeat_stop.set()
        if self._heartbeat_thread and self._heartbeat_thread.is_alive():
            self._heartbeat_thread.join(timeout=2.0)
        try:
            self.publish_status("OFFLINE")
        except Exception:
            pass

        with self._lock:
            for cam, proc in list(self._relay_processes.items()):
                self._terminate_process(proc)
            self._relay_processes.clear()
        self._executor.shutdown(wait=False)
        self._model_executor.shutdown(wait=False)

    @staticmethod
    def _is_worker_connected(worker: Any, now_ts: float) -> bool:
        """Kiểm tra worker có đang thực sự nhận frame RTSP mới hay không (an toàn với MagicMock)."""
        is_running = bool(getattr(worker, "is_running", False))
        stream_flag = getattr(worker, "is_stream_connected", None)
        last_ts = getattr(worker, "last_frame_ts", None)
        if isinstance(stream_flag, bool) and isinstance(last_ts, (int, float)):
            return bool(is_running and stream_flag and last_ts > 0.0 and (now_ts - float(last_ts)) <= 15.0)
        return is_running

    def _pipeline_offline(self, pipeline: Any) -> bool:
        """G4 H3: pipeline thuộc worker đang mất kết nối (cùng tiêu chí connected của heartbeat)."""
        now_ts = time.time()
        with self._lock:
            workers = list(self.active_workers.values())
        for worker in workers:
            if getattr(worker, "pipeline", None) is pipeline:
                return not self._is_worker_connected(worker, now_ts)
        return False

    def collect_edge_status(self, status: str = "ONLINE") -> Dict[str, Any]:
        """Thu thập trạng thái sức khỏe và danh sách camera của thiết bị biên."""
        edge_id = settings.MQTT_CLIENT_ID
        cameras = []
        with self._lock:
            now_ts = time.time()
            for cam_code, worker in self.active_workers.items():
                fps = round(float(getattr(worker, "processed_fps", 0.0)), 1)
                connected = self._is_worker_connected(worker, now_ts)
                cameras.append({
                    "camera_code": cam_code,
                    "fps": fps,
                    "connected": connected
                })
        from ..utils.hardware_accel import has_hardware_accelerator
        gpu = has_hardware_accelerator()

        from ..core.entity import format_utc_iso_ms
        return {
            "edge_id": edge_id,
            "status": status,
            "ts": format_utc_iso_ms(),
            "cameras": cameras,
            "gpu": gpu,
            # "version" = phiên bản ứng dụng edge (giữ để tương thích); "ai_profile_version" = cấu hình AI đang chạy
            "version": "1.0.0",
            "ai_profile_version": ai_profile.get_running_profile_version(),
            "apply_error": ai_profile.get_apply_error(),
            "model": self._model_info_for_heartbeat(),
        }

    def _model_info_for_heartbeat(self) -> Dict[str, Any]:
        """G4 PA3: camera còn chờ thay model có thể đã dừng -> không giữ heartbeat ở sha cũ."""
        from ..pipeline import model_switcher
        model_switcher.refresh_model_report()
        return ai_profile.get_model_info()

    def publish_status(self, status: str = "ONLINE"):
        """Heartbeat (định kỳ, đổi kết nối, sau khi áp cấu hình, khi model mới đã chạy thật) gửi tuần tự từng cái."""
        with self._publish_lock:
            self._publish_status_unlocked(status)

    def _publish_status_unlocked(self, status: str = "ONLINE"):
        payload = self.collect_edge_status(status=status)
        edge_id = payload["edge_id"]
        topic = f"campus/edge/status/{edge_id}"
        if self.mqtt and hasattr(self.mqtt, "publish_json"):
            # Heartbeat ONLINE gửi QoS 0: Backend dùng phiên bền (cleanSession=false), QoS 1 khiến broker xếp hàng
            # mọi heartbeat lúc Backend tắt rồi dồn về khi bật lại (tin cũ làm edge đã chết hiện ONLINE trở lại).
            # Trạng thái mới nhất vẫn tới Backend nhờ retained. OFFLINE (tắt chủ động) giữ QoS 1 để chắc chắn tới nơi.
            qos = 1 if status != "ONLINE" else 0
            self.mqtt.publish_json(topic, payload, qos=qos, retain=True)

    def _snapshot_camera_connections(self) -> Dict[str, bool]:
        """Ảnh chụp nhanh trạng thái connected của các worker để phát hiện đổi trạng thái tức thì."""
        now_ts = time.time()
        snapshot: Dict[str, bool] = {}
        with self._lock:
            for cam_code, worker in self.active_workers.items():
                snapshot[cam_code] = self._is_worker_connected(worker, now_ts)
        return snapshot

    def _heartbeat_loop(self):
        interval = float(settings.EDGE_HEARTBEAT_SECONDS)
        poll_step = min(3.0, max(0.5, interval))
        last_sent_ts = 0.0
        last_snapshot: Dict[str, bool] = {}

        # Gửi heartbeat ban đầu ngay khi start
        try:
            last_snapshot = self._snapshot_camera_connections()
            self.publish_status("ONLINE")
            last_sent_ts = time.time()
        except Exception as e:
            logger.warning(f"⚠️ [EdgeAgent] Lỗi gửi heartbeat ban đầu: {e}")

        while not self._heartbeat_stop.wait(poll_step):
            try:
                now_ts = time.time()
                current_snapshot = self._snapshot_camera_connections()
                if current_snapshot != last_snapshot or (now_ts - last_sent_ts) >= interval:
                    self.publish_status("ONLINE")
                    last_snapshot = current_snapshot
                    last_sent_ts = now_ts
            except Exception as e:
                logger.warning(f"⚠️ [EdgeAgent] Lỗi gửi heartbeat định kỳ: {e}")

    def _on_mqtt_message_async(self, topic: str, payload: bytes):
        self._executor.submit(self.handle_message, topic, payload)

    def handle_message(self, topic: str, payload: bytes):
        if not payload:
            return
        try:
            data = json.loads(payload.decode("utf-8"))
        except Exception as e:
            logger.warning(f"⚠️ [EdgeAgent] Payload JSON không hợp lệ trên {topic}: {e}")
            return

        try:
            if topic.startswith("campus/edge/config/cameras/"):
                self._handle_camera_stream_config(data)
            elif topic.startswith("campus/edge/config/roi/"):
                self._handle_roi_config(data)
            elif topic == "campus/edge/config/system":
                self._handle_system_config(data)
            elif topic == "campus/edge/cmd/incident-stop":
                self._handle_incident_stop(data)
            elif topic == "campus/edge/cmd/cloud-relay":
                self._handle_cloud_relay(data)
            elif topic == "campus/edge/events/faces":
                self._handle_face_cache_refresh()
            elif topic == "campus/edge/events/access":
                self._handle_access_cache_invalidate(data)
            elif topic == "campus/edge/rpc/request":
                self._handle_rpc_request(data)
        except Exception as e:
            logger.error(f"❌ [EdgeAgent] Lỗi xử lý sự kiện tại topic {topic}: {e}", exc_info=True)

    # ------------------------------------------------------------------
    # 1. RETAINED CONFIG HANDLERS
    # ------------------------------------------------------------------

    def _sync_local_mediamtx_path(self, camera_code: str, rtsp_source_url: str) -> str:
        api_base = settings.MEDIAMTX_API_URL.rstrip("/")
        rtsp_base = settings.MEDIAMTX_RTSP_URL.rstrip("/")
        path_name = _format_mediamtx_path(camera_code)
        if not api_base or not path_name:
            return rtsp_source_url

        payload = {
            "source": rtsp_source_url,
            "sourceProtocol": "tcp",
            "sourceOnDemand": False,
        }
        try:
            import requests
            api_secret = make_internal_api_secret()
            auth = (INTERNAL_RTSP_USER, api_secret) if api_secret else None
            add_resp = requests.post(f"{api_base}/v3/config/paths/add/{path_name}", json=payload, auth=auth, timeout=2.0)
            if add_resp.status_code >= 400:
                requests.patch(f"{api_base}/v3/config/paths/patch/{path_name}", json=payload, auth=auth, timeout=2.0)
            return build_internal_rtsp_url(rtsp_base, path_name)
        except Exception as e:
            logger.debug(f"[EdgeAgent] Không kết nối được Local MediaMTX ({api_base}), dùng trực tiếp RTSP camera: {e}")
            return rtsp_source_url

    def _delete_local_mediamtx_path(self, camera_code: str):
        api_base = settings.MEDIAMTX_API_URL.rstrip("/")
        path_name = _format_mediamtx_path(camera_code)
        if not api_base or not path_name:
            return
        try:
            import requests
            api_secret = make_internal_api_secret()
            auth = (INTERNAL_RTSP_USER, api_secret) if api_secret else None
            requests.delete(f"{api_base}/v3/config/paths/delete/{path_name}", auth=auth, timeout=2.0)
            requests.delete(f"{api_base}/v3/config/paths/delete/{path_name}_main", auth=auth, timeout=2.0)
        except Exception:
            pass

    def _handle_camera_stream_config(self, data: Dict[str, Any]):
        camera_code = str(data.get("camera_code") or "").strip().upper()
        try:
            rtsp_url = decrypt_mqtt_secret(str(data.get("rtsp_url") or "").strip()).strip()
            main_rtsp_url = decrypt_mqtt_secret(str(data.get("main_rtsp_url") or "").strip()).strip()
        except Exception as dec_err:
            logger.warning(f"⚠️ [EdgeAgent] Không thể giải mã cấu hình RTSP cho camera [{camera_code}]: {dec_err}")
            return
        enabled = bool(data.get("enabled", False))
        roi_geometry = data.get("roi_geometry")

        if not camera_code:
            return
        detection = self._remember_detection(camera_code, data.get("detection"))

        worker_to_stop = None
        should_stop_stream = False
        with self._lock:
            existing = self.active_workers.get(camera_code)
            if not enabled or (not rtsp_url and not main_rtsp_url):
                if existing is not None:
                    worker_to_stop = existing
                    self.active_workers.pop(camera_code, None)
                self._delete_local_mediamtx_path(camera_code)
                self._stop_relay_unlocked(camera_code)
                should_stop_stream = True

        if worker_to_stop:
            try:
                worker_to_stop.stop()
            except Exception as e:
                logger.warning(f"[EdgeAgent] Lỗi dừng worker {camera_code}: {e}")
        if should_stop_stream:
            logger.info(f"🛑 [EdgeAgent] Đã tắt luồng camera [{camera_code}] theo cấu hình MQTT.")
            return

        # Khi payload có main_rtsp_url -> AI Worker dùng main_rtsp_url (đồng thời sync cả sub và main vào MediaMTX nếu có).
        # Không có main_rtsp_url -> AI Worker dùng rtsp_url như cũ.
        if main_rtsp_url:
            if rtsp_url:
                self._sync_local_mediamtx_path(camera_code, rtsp_url)
            target_ai_source = main_rtsp_url
            effective_rtsp = self._sync_local_mediamtx_path(f"{camera_code}_main", main_rtsp_url)
        else:
            target_ai_source = rtsp_url
            effective_rtsp = self._sync_local_mediamtx_path(camera_code, rtsp_url)

        factory = self.worker_factory
        if factory is None:
            from ..pipeline.stream_worker import CameraStreamWorker
            factory = lambda c, u, r: CameraStreamWorker(camera_code=c, rtsp_url=u, roi_geometry=r)

        # roi_geometry kèm cấu hình stream có thể là bản cũ (chụp lúc bật stream): đã có ROI mới nhất thì dùng bản đó
        latest_polygons = self.get_latest_roi(camera_code)
        if latest_polygons is not None:
            effective_roi = {"polygons": latest_polygons}
        else:
            effective_roi = roi_geometry

        # Giữ worker đang chạy nếu cùng nguồn RTSP; khác nguồn -> dừng worker cũ rồi chạy worker mới (không để mồ côi)
        worker, started = get_or_start_worker(
            self.active_workers,
            self._lock,
            camera_code,
            lambda: factory(camera_code, effective_rtsp, effective_roi),
            keep_existing=lambda w: getattr(w, "rtsp_url", None) in (effective_rtsp, target_ai_source),
        )

        # Đọc lại sau khi có worker: config/roi được xử lý song song (executor 4 luồng) có thể tới giữa lúc đọc ở trên
        # và lúc worker được đăng ký (khi đó handler ROI chưa thấy worker để cập nhật) -> áp lại bản mới nhất.
        latest_after = self.get_latest_roi(camera_code)
        if latest_after is not None and hasattr(worker, "update_roi"):
            if not started or latest_after != latest_polygons:
                worker.update_roi(polygons=latest_after)
        elif not started:
            # Chưa từng nhận ROI qua kênh ROI (vd AI vừa khởi động, chưa có retained config/roi): dùng bản kèm stream
            if roi_geometry and isinstance(roi_geometry, dict) and hasattr(worker, "update_roi"):
                worker.update_roi(polygons=roi_geometry.get("polygons", []))

        self._apply_detection(worker, camera_code, detection)
        if not started:
            return
        logger.info(f"✅ [EdgeAgent] Đã kích hoạt CameraStreamWorker [{camera_code}] -> {mask_rtsp_url(effective_rtsp)}")

    def _remember_detection(self, camera_code: str, raw: Any):
        """V178: đọc và ghi nhận cài đặt phát hiện của camera (mục detection). Không có mục -> dùng bản đã nhận trước đó."""
        from ..pipeline.detection_settings import parse_detection_settings
        parsed, errors = parse_detection_settings(raw)
        for err in errors:
            logger.warning(f"⚠️ [EdgeAgent] [{camera_code}] {err}")
        store = self.__dict__.setdefault("_detection_by_camera", {})
        if parsed is not None:
            store[camera_code] = parsed
        return store.get(camera_code)

    def _apply_detection(self, worker: Any, camera_code: str, detection: Any) -> None:
        pipeline = getattr(worker, "pipeline", None)
        if detection is None or pipeline is None or not hasattr(pipeline, "apply_detection_settings"):
            return
        try:
            pipeline.apply_detection_settings(detection)
        except Exception as e:
            logger.warning(f"⚠️ [EdgeAgent] Không áp được cài đặt phát hiện cho camera [{camera_code}]: {e}")

    def remember_roi(self, camera_code: Optional[str], polygons: Optional[List[Any]]):
        """
        Ghi nhận ROI mới nhất của camera (từ topic config/roi hoặc POST /api/v1/cameras/configure).
        polygons=None -> bỏ qua (không có thông tin ROI). [] -> ROI rỗng (giám sát toàn khung hình), vẫn ghi nhận.
        """
        code = str(camera_code or "").strip().upper()
        if not code or polygons is None:
            return
        with self._latest_roi_lock:
            self._latest_roi[code] = list(polygons)

    def get_latest_roi(self, camera_code: Optional[str]) -> Optional[List[Any]]:
        code = str(camera_code or "").strip().upper()
        with self._latest_roi_lock:
            polys = self._latest_roi.get(code)
            return list(polys) if polys is not None else None

    def _handle_roi_config(self, data: Dict[str, Any]):
        camera_code = str(data.get("camera_code") or "").strip().upper()
        polygons = data.get("polygons", [])
        # Ghi nhận TRƯỚC khi tìm worker: worker đang được tạo song song (cấu hình stream) sẽ đọc lại bản này
        self.remember_roi(camera_code, polygons)
        ah_start = data.get("after_hour_start") or settings.DEFAULT_AFTER_HOUR_START
        ah_end = data.get("after_hour_end") or settings.DEFAULT_AFTER_HOUR_END

        default_pipe = self.default_pipeline_getter() if self.default_pipeline_getter else None
        if default_pipe is not None:
            default_pipe.camera_code = camera_code or default_pipe.camera_code
            default_pipe.analysis_engine.after_hour_start = ah_start
            default_pipe.analysis_engine.after_hour_end = ah_end
            default_pipe.set_roi_config(polygons=polygons)

        worker = self.active_workers.get(camera_code)
        if worker and getattr(worker, "is_running", False):
            worker.update_roi(polygons=polygons, after_hour_start=ah_start, after_hour_end=ah_end)
            logger.info(f"✅ [EdgeAgent] Đã cập nhật {len(polygons)} ROI polygon(s) cho worker [{camera_code}] qua MQTT.")

    def _publish_status_after_apply(self):
        """Heartbeat ngay sau mỗi lần áp cấu hình (thành công hoặc lỗi), không đợi EDGE_HEARTBEAT_SECONDS."""
        try:
            self.publish_status("ONLINE")
        except Exception as e:
            logger.warning(f"⚠️ [EdgeAgent] Không gửi được heartbeat sau khi áp cấu hình: {e}")

    def _handle_system_config(self, data: Dict[str, Any]):
        with self._system_config_lock:
            from ..pipeline import runtime_config as rc
            # Áp NGUYÊN KHỐI: kiểm hết mọi khoá trước, một khoá sai -> không áp khoá nào, giữ cấu hình + version cũ
            # Cùng hàm với đường HTTP (main.update_ai_runtime_config)
            try:
                check = rc.apply_system_config_atomic(
                    data, lambda: self._apply_system_config(data), model_prepare=self._prepare_model_switch
                )
            finally:
                self._publish_status_after_apply()
            if not check.ok:
                logger.warning(
                    f"⚠️ [EdgeAgent] Cấu hình hệ thống AI qua MQTT bị từ chối ({ai_profile.get_apply_error()}); "
                    "giữ nguyên cấu hình cũ."
                )

    def _all_pipelines(self) -> List[Any]:
        """Pipeline mặc định + pipeline của mọi worker (không trùng)."""
        pipelines: List[Any] = []
        default_pipe = self.default_pipeline_getter() if self.default_pipeline_getter else None
        if default_pipe is not None:
            # G4 PA3: pipeline mặc định chỉ phân tích ảnh lẻ (persist=False, không giữ track ID): thay model ngay,
            # không vào tập chờ khung trống người của heartbeat
            default_pipe._model_swap_immediate = True
            pipelines.append(default_pipe)
        with self._lock:
            workers = list(self.active_workers.values())
        for worker in workers:
            pipe = getattr(worker, "pipeline", None)
            if pipe is not None and all(pipe is not p for p in pipelines):
                pipelines.append(pipe)
        return pipelines

    def _prepare_model_switch(self, spec: Dict[str, Any]):
        """G4 P3: tải + nạp model mới cho mọi pipeline (luồng này, không phải luồng frame). Trả hàm commit hoặc None."""
        from ..pipeline import model_switcher
        return model_switcher.prepare(spec, self._all_pipelines())

    def _apply_system_config(self, data: Dict[str, Any]):
        ah_start = data.get("after_hour_start")
        ah_end = data.get("after_hour_end")
        if ah_start and ah_end and str(ah_start).strip() == str(ah_end).strip():
            logger.warning(
                f"⚠️ [EdgeAgent] after_hour_start và after_hour_end từ MQTT bị trùng ({ah_start} == {ah_end}), "
                "bỏ qua cập nhật cấu hình mặc định để chống tắt bảo vệ."
            )
        else:
            if ah_start:
                settings.DEFAULT_AFTER_HOUR_START = str(ah_start)
            if ah_end:
                settings.DEFAULT_AFTER_HOUR_END = str(ah_end)

        default_pipe = self.default_pipeline_getter() if self.default_pipeline_getter else None
        if default_pipe is not None:
            default_pipe.analysis_engine.after_hour_start = settings.DEFAULT_AFTER_HOUR_START
            default_pipe.analysis_engine.after_hour_end = settings.DEFAULT_AFTER_HOUR_END

        if ah_start or ah_end:
            for worker in list(self.active_workers.values()):
                if getattr(worker, "pipeline", None):
                    worker.pipeline.analysis_engine.after_hour_start = settings.DEFAULT_AFTER_HOUR_START
                    worker.pipeline.analysis_engine.after_hour_end = settings.DEFAULT_AFTER_HOUR_END

        # Ngưỡng khớp mặt, giữ track, khoảng cách cảnh báo, timeout / TTL check-entry, chính sách cảnh báo (V125):
        # dùng chung với endpoint REST. Payload đã được kiểm nguyên khối ở _handle_system_config.
        from ..pipeline.runtime_config import apply_runtime_config
        values, _ = apply_runtime_config(data, default_pipe, self.active_workers.values())
        if "face_confidence" in values and self.face_detector is not None:
            self.face_detector.score_threshold = values["face_confidence"]

        logger.info("✅ [EdgeAgent] Đã đồng bộ cấu hình hệ thống AI qua MQTT Retained.")

    # ------------------------------------------------------------------
    # 2. COMMAND & EVENT HANDLERS
    # ------------------------------------------------------------------

    def _handle_incident_stop(self, data: Dict[str, Any]):
        stop_all = bool(data.get("stop_all", False))
        incident_id = data.get("incident_id")
        if stop_all:
            incident_recording_manager.stop_all_incident_recordings()
        elif incident_id:
            incident_recording_manager.stop_incident_recording(str(incident_id))

    def _handle_cloud_relay(self, data: Dict[str, Any]):
        camera_code = str(data.get("camera_code") or "").strip().upper()
        active = bool(data.get("active", False))
        cloud_rtsp_base = settings.CLOUD_MEDIAMTX_RTSP_URL.strip().rstrip("/")
        if not camera_code:
            return

        with self._lock:
            if not active or not cloud_rtsp_base:
                self._stop_relay_unlocked(camera_code)
                return

            existing_proc = self._relay_processes.get(camera_code)
            if existing_proc is not None and existing_proc.poll() is None:
                return

            path_name = _format_mediamtx_path(camera_code)
            local_rtsp = build_internal_rtsp_url(
                settings.MEDIAMTX_RTSP_URL,
                path_name,
            )
            cloud_target = build_internal_rtsp_url(cloud_rtsp_base, path_name)
            cmd = [
                "ffmpeg",
                "-nostdin",
                "-loglevel", "warning",
                "-rtsp_transport", "tcp",
                "-i", local_rtsp,
                "-c", "copy",
                "-f", "rtsp",
                "-rtsp_transport", "tcp",
                cloud_target,
            ]
            try:
                proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                self._relay_processes[camera_code] = proc
                logger.info(f"🌐 [EdgeAgent] Đã bật On-Demand Cloud Stream Relay (-c copy) cho [{camera_code}] -> {cloud_target}")
            except Exception as e:
                logger.warning(f"⚠️ [EdgeAgent] Không thể khởi chạy FFmpeg Cloud Relay cho [{camera_code}]: {e}")

    def _stop_relay_unlocked(self, camera_code: str):
        proc = self._relay_processes.pop(camera_code, None)
        if proc is not None:
            self._terminate_process(proc)
            logger.info(f"🛑 [EdgeAgent] Đã ngắt On-Demand Cloud Stream Relay cho [{camera_code}].")

    @staticmethod
    def _terminate_process(proc: subprocess.Popen):
        try:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=2.0)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass

    def _handle_face_cache_refresh(self):
        from ..core.shared_face_cache import get_shared_face_cache
        success = get_shared_face_cache().refresh_cache()
        logger.info(f"🔄 [EdgeAgent] Đã làm mới Shared Face Cache qua MQTT (kết quả: {success}).")

    def _handle_access_cache_invalidate(self, data: Dict[str, Any]):
        user_codes = data.get("user_codes")
        default_pipe = self.default_pipeline_getter() if callable(self.default_pipeline_getter) else None
        with self._lock:
            workers = list(self.active_workers.values())
        res = invalidate_access_on_pipelines(user_codes, default_pipe, workers)
        logger.info(
            f"🔄 [EdgeAgent] Đã xoá access_cache qua MQTT (user_codes={user_codes or 'ALL'}, "
            f"pipelines={res['pipelines_updated']}, entries_cleared={res['entries_cleared']})."
        )

    # ------------------------------------------------------------------
    # 3. SYNCHRONOUS RPC REQUEST -> REPLY HANDLERS
    # ------------------------------------------------------------------

    def _handle_rpc_request(self, req: Dict[str, Any]):
        corr_id = req.get("correlationId")
        action = str(req.get("action") or "").strip().upper()
        camera_code = req.get("cameraCode")
        payload = req.get("payload") or {}

        if not corr_id:
            return

        # Model RPC yêu cầu đích trong payload; RPC cũ vẫn nhận đích cấp ngoài nếu có.
        is_model_rpc = action in self.MODEL_RPC_ACTIONS
        target_edge = None if is_model_rpc else req.get("target_edge_id")
        if target_edge is None and isinstance(payload, dict):
            target_edge = payload.get("target_edge_id")
        if is_model_rpc and target_edge in (None, ""):
            return
        my_edge_id = settings.MQTT_CLIENT_ID
        if target_edge not in (None, "") and str(target_edge) != str(my_edge_id):
            logger.debug(f"[EdgeAgent] Bỏ qua RPC {action} ({corr_id}) gửi cho edge {target_edge}")
            return

        reply_topic = f"campus/edge/rpc/reply/{corr_id}"
        t0 = time.monotonic() if is_model_rpc else time.time()

        if is_model_rpc:
            self._model_executor.submit(self._run_model_rpc, corr_id, action, payload, reply_topic, t0)
            return

        try:
            if action == "TEST_CONNECTION":
                reply = self._rpc_test_connection(corr_id, camera_code, payload, t0)
            elif action == "EXTRACT_FACE_EMBEDDING":
                reply = self._rpc_extract_face_embedding(corr_id, payload, t0)
            else:
                reply = {
                    "correlationId": corr_id,
                    "success": False,
                    "errorCode": "ERR_RPC_UNKNOWN_ACTION",
                    "errorMessage": f"Không hỗ trợ lệnh RPC: {action}",
                    "latencyMs": int((time.time() - t0) * 1000),
                }
        except Exception as e:
            reply = {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_EDGE_INTERNAL",
                "errorMessage": str(e),
                "latencyMs": int((time.time() - t0) * 1000),
            }

        self.mqtt.publish_json(reply_topic, reply, qos=1, retain=False)

    def _run_model_rpc(self, corr_id: str, action: str, payload: Dict[str, Any], reply_topic: str, t0: float):
        try:
            if action == "VALIDATE_MODEL":
                reply = self._rpc_validate_model(corr_id, payload, t0)
            else:
                reply = self._rpc_convert_model(corr_id, payload, t0)
        except Exception as e:
            logger.error(f"❌ [EdgeAgent] RPC {action} ({corr_id}) lỗi: {e}", exc_info=True)
            reply = self._model_rpc_error(corr_id, "ERR_EDGE_INTERNAL", str(e), t0)
        self.mqtt.publish_json(reply_topic, reply, qos=1, retain=False)

    @staticmethod
    def _model_rpc_error(corr_id: str, code: str, message: str, t0: float) -> Dict[str, Any]:
        return {
            "correlationId": corr_id,
            "success": False,
            "errorCode": code,
            "errorMessage": message,
            "latencyMs": int((time.monotonic() - t0) * 1000),
            "data": {"edge_id": settings.MQTT_CLIENT_ID},
        }

    @staticmethod
    def _model_rpc_ok(corr_id: str, data: Dict[str, Any], t0: float) -> Dict[str, Any]:
        return {
            "correlationId": corr_id,
            "success": True,
            "latencyMs": int((time.monotonic() - t0) * 1000),
            "data": {"edge_id": settings.MQTT_CLIENT_ID, **data},
        }

    @staticmethod
    def _payload_timeout(payload: Dict[str, Any], default: float) -> float:
        raw = payload.get("timeout_s")
        try:
            val = float(raw) if raw is not None and not isinstance(raw, bool) else float(default)
        except (TypeError, ValueError):
            val = float(default)
        return val if val > 0 else float(default)

    def _rpc_validate_model(self, corr_id: str, payload: Dict[str, Any], t0: float) -> Dict[str, Any]:
        """
        G4 P2: payload {target_edge_id, model_id, sha256, object_key, format, required_task, required_class, timeout_s}.
        Tải ONNX qua link mới, kiểm sha256, chạy thử trong tiến trình con. Kiểm lại model đang chạy cũng trả như thường.
        Reply data: {edge_id, task, class_names, imgsz (số nguyên), infer_ms, ultralytics_version, sha256}.
        """
        from . import model_artifacts as ma
        model_id = str(payload.get("model_id") or "").strip()
        sha256 = str(payload.get("sha256") or "").strip().lower()
        timeout_s = self._payload_timeout(payload, settings.MODEL_VALIDATE_TIMEOUT_SECONDS)
        if not model_id:
            return self._model_rpc_error(corr_id, ma.ERR_MODEL_BAD_REQUEST, "Thiếu model_id", t0)
        try:
            remaining = ma.remaining_model_time(t0 + timeout_s, "bắt đầu kiểm tra model")
            data = ma.validate_uploaded_model(model_id, sha256, remaining, payload.get("format"))
        except ma.ModelJobError as err:
            logger.warning(f"⚠️ [EdgeAgent] VALIDATE_MODEL {model_id} thất bại: {err.code} {err.message}")
            return self._model_rpc_error(corr_id, err.code, err.message, t0)
        required_class = payload.get("required_class")
        if required_class and required_class not in data["class_names"]:
            # Backend tự quyết REJECTED (BR-AIM-07); edge chỉ ghi log
            logger.info(f"ℹ️ [EdgeAgent] VALIDATE_MODEL {model_id}: model không có lớp {required_class!r}")
        logger.info(f"✅ [EdgeAgent] VALIDATE_MODEL {model_id} xong ({len(data['class_names'])} lớp, imgsz {data['imgsz']})")
        return self._model_rpc_ok(corr_id, data, t0)

    def _rpc_convert_model(self, corr_id: str, payload: Dict[str, Any], t0: float) -> Dict[str, Any]:
        """
        G4 P2: payload {target_edge_id, model_id, sha256 (.pt), source_object_key, source_format, output_object_key,
        timeout_s}. .pt -> .onnx trong Docker sandbox, PUT .onnx lên link Backend cấp (converted-upload-url).
        Reply data: {edge_id, object_key, sha256, size_bytes} (sha256 / size của file .onnx).
        """
        from . import model_artifacts as ma
        model_id = str(payload.get("model_id") or "").strip()
        pt_sha256 = str(payload.get("sha256") or "").strip().lower() or None
        # Hạn do ADMIN cấu hình (AI_MODEL_CONVERT_TIMEOUT_SECONDS) đi trong payload; env chỉ là dự phòng
        timeout_s = self._payload_timeout(payload, settings.MODEL_CONVERT_TIMEOUT_SECONDS)
        output_key = str(payload.get("output_object_key") or "").strip() or None
        try:
            imgsz = int(payload.get("imgsz") or 640)
        except (TypeError, ValueError):
            imgsz = 640
        if not model_id:
            return self._model_rpc_error(corr_id, ma.ERR_MODEL_BAD_REQUEST, "Thiếu model_id", t0)
        if pt_sha256 is not None and not ma.is_sha256_hex(pt_sha256):
            return self._model_rpc_error(corr_id, ma.ERR_MODEL_BAD_REQUEST, f"sha256 không hợp lệ: {pt_sha256!r}", t0)
        try:
            remaining = ma.remaining_model_time(t0 + timeout_s, "bắt đầu chuyển model")
            data = ma.convert_pt_model(model_id, pt_sha256, remaining, imgsz, corr_id, output_key)
        except ma.ModelJobError as err:
            logger.warning(f"⚠️ [EdgeAgent] CONVERT_MODEL {model_id} thất bại: {err.code} {err.message}")
            return self._model_rpc_error(corr_id, err.code, err.message, t0)
        logger.info(f"✅ [EdgeAgent] CONVERT_MODEL {model_id} OK -> {data['object_key']}")
        return self._model_rpc_ok(corr_id, data, t0)

    def _rpc_test_connection(self, corr_id: str, camera_code: Optional[str], payload: Dict[str, Any], t0: float) -> Dict[str, Any]:
        rtsp_url = decrypt_mqtt_secret(str(payload.get("rtsp_url") or "").strip()).strip()
        timeout_ms = int(payload.get("timeout_ms") or 4000)
        username = str(payload.get("username") or "").strip()
        password = decrypt_mqtt_secret(str(payload.get("password") or payload.get("credentialRef") or "").strip()).strip()

        if not rtsp_url:
            host = str(payload.get("host") or "").strip()
            port = int(payload.get("port") or 554)
            path = str(payload.get("path") or "/").strip()
            if not path.startswith("/"):
                path = "/" + path
            if username:
                auth = f"{username}:{password}@" if password else f"{username}@"
                rtsp_url = f"rtsp://{auth}{host}:{port}{path}" if host else ""
            else:
                rtsp_url = f"rtsp://{host}:{port}{path}" if host else ""
        else:
            parsed_tmp = urlparse(rtsp_url)
            eff_user = username or parsed_tmp.username or ""
            eff_pass = password or parsed_tmp.password or ""
            if eff_user:
                auth = f"{eff_user}:{eff_pass}@" if eff_pass else f"{eff_user}@"
                port_part = f":{parsed_tmp.port}" if parsed_tmp.port else ""
                netloc = f"{auth}{parsed_tmp.hostname}{port_part}"
                rtsp_url = parsed_tmp._replace(netloc=netloc).geturl()

        parsed = urlparse(rtsp_url)
        host = parsed.hostname
        port = parsed.port or 554
        if not host:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_CONN_INVALID_URL",
                "errorMessage": "Địa chỉ RTSP không hợp lệ",
                "latencyMs": int((time.time() - t0) * 1000),
            }

        # Kiểm tra nhanh TCP socket trước để báo lỗi chính xác trong LAN
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(min(max(timeout_ms / 1000.0, 1.0), 3.5))
        try:
            sock.connect((host, port))
        except socket.timeout:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_CONN_TIMEOUT",
                "errorMessage": f"Quá thời gian kết nối tới camera nội bộ {host}:{port}",
                "latencyMs": int((time.time() - t0) * 1000),
            }
        except Exception as sock_err:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_CONN_REFUSED",
                "errorMessage": f"Không thể kết nối TCP tới {host}:{port} ({sock_err})",
                "latencyMs": int((time.time() - t0) * 1000),
            }
        finally:
            try:
                sock.close()
            except Exception:
                pass

        frame = _read_rtsp_frame_once(rtsp_url, timeout_ms=timeout_ms)
        latency_ms = int((time.time() - t0) * 1000)
        if frame is None:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_STREAM_UNREADABLE",
                "errorMessage": "Kết nối TCP thành công nhưng không đọc được khung hình RTSP (kiểm tra tài khoản/đường dẫn stream)",
                "latencyMs": latency_ms,
            }

        return {
            "correlationId": corr_id,
            "success": True,
            "latencyMs": latency_ms,
            "data": {"fps": 15.0},
        }

    def _rpc_extract_face_embedding(self, corr_id: str, payload: Dict[str, Any], t0: float) -> Dict[str, Any]:
        bucket = str(payload.get("bucket") or settings.MINIO_BUCKET_FACES)
        object_key = str(payload.get("object_key") or "").strip()
        code = str(payload.get("code") or "")

        raw_bytes = self.storage.download_bytes(bucket, object_key)
        if raw_bytes is None:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_FACE_STAGING_NOT_FOUND",
                "errorMessage": f"Không tải được ảnh staging từ MinIO ({bucket}/{object_key})",
                "latencyMs": int((time.time() - t0) * 1000),
            }

        from ..utils.image_utils import decode_image_safely
        try:
            img, _ = decode_image_safely(raw_bytes)
        except Exception as img_err:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": ERR_IMAGE_DECODE,
                "errorMessage": str(img_err) or "Không thể giải mã định dạng ảnh hoặc file bị hỏng",
                "latencyMs": int((time.time() - t0) * 1000),
            }

        detector = self.face_detector
        if detector is None:
            default_pipe = self.default_pipeline_getter() if self.default_pipeline_getter else None
            if default_pipe and getattr(default_pipe, "face_detector", None):
                detector = default_pipe.face_detector
            else:
                from ..core.face_detector import FaceDetector
                detector = FaceDetector()
                self.face_detector = detector

        embedder = self.face_embedder
        if embedder is None:
            from ..core.face_embedder import get_shared_face_embedder
            embedder = get_shared_face_embedder()
            self.face_embedder = embedder

        # Thiếu model ArcFace thì extract_embedding trả vector dự phòng DCT (giống mọi người, không bao giờ khớp camera)
        # -> từ chối thay vì để Backend lưu dữ liệu khuôn mặt hỏng.
        if getattr(embedder, "session", None) is None:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": "ERR_MODEL_NOT_READY",
                "errorMessage": "Mô hình nhận diện khuôn mặt (ArcFace) chưa được nạp trên thiết bị biên",
                "latencyMs": int((time.time() - t0) * 1000),
            }

        reg_max_dim = getattr(detector, "registration_max_dim", settings.FACE_REGISTRATION_MAX_DIM)
        # Cùng cách đếm với POST /api/v1/faces/process-registration (mặt chính ở reg_max_dim + lượt đếm mặt phụ nhỏ)
        from ..core.face_detector import detect_registration_faces, ERR_NO_FACE_DETECTED
        faces, face_count = detect_registration_faces(
            detector, img, reg_max_dim, settings.FACE_REGISTRATION_COUNT_MAX_DIM
        )
        if not faces:
            return {
                "correlationId": corr_id,
                "success": False,
                "errorCode": ERR_NO_FACE_DETECTED,
                "errorMessage": "Không phát hiện thấy khuôn mặt rõ nét trong ảnh",
                "latencyMs": int((time.time() - t0) * 1000),
            }
        landmarks = None
        faces.sort(key=lambda f: f.score, reverse=True)
        fx1, fy1, fx2, fy2 = faces[0].bbox.to_int_xyxy()
        ih, iw = img.shape[:2]
        fx1, fy1 = max(0, fx1), max(0, fy1)
        fx2, fy2 = min(iw, fx2), min(ih, fy2)
        face_crop = img[fy1:fy2, fx1:fx2] if (fx2 > fx1 and fy2 > fy1) else img
        if faces[0].landmarks:
            # Căn mặt trên ẢNH GỐC với điểm mốc tuyệt đối (đồng bộ với lúc nhận diện trên camera)
            landmarks = list(faces[0].landmarks)
            face_crop = img

        vector_512 = embedder.extract_embedding(face_crop, landmarks=landmarks)
        return {
            "correlationId": corr_id,
            "success": True,
            "latencyMs": int((time.time() - t0) * 1000),
            "data": {
                "code": code,
                "face_count": face_count,
                "embedding_front": vector_512,
            },
        }


def invalidate_access_on_pipelines(
    user_codes: Optional[List[str]],
    default_pipeline: Any,
    workers: Iterable[Any],
) -> Dict[str, int]:
    """Xoá access_cache và đánh dấu recheck track trên default_pipeline cùng toàn bộ worker đang chạy."""
    pipelines = []
    seen_ids = set()
    candidates = [default_pipeline] + [getattr(w, "pipeline", None) for w in (workers or [])]
    for pipe in candidates:
        if pipe is not None and id(pipe) not in seen_ids:
            seen_ids.add(id(pipe))
            pipelines.append(pipe)

    entries_cleared = 0
    for pipe in pipelines:
        if hasattr(pipe, "invalidate_access_for_users"):
            entries_cleared += int(pipe.invalidate_access_for_users(user_codes) or 0)
        elif getattr(pipe, "face_matcher", None) and hasattr(pipe.face_matcher, "invalidate_access_cache"):
            entries_cleared += int(pipe.face_matcher.invalidate_access_cache(user_codes) or 0)
    return {"pipelines_updated": len(pipelines), "entries_cleared": entries_cleared}
