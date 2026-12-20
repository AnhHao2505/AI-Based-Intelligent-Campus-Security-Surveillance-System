from .utils.geometry import normalize_polygon_to_unit
from .utils.security import mask_rtsp_url, setup_uvicorn_access_log_filter
import os
import sys

# Đảm bảo Windows tìm được thư viện OpenH264 để mã hóa chuẩn AVC1/H.264
_current_dir = os.path.dirname(os.path.abspath(__file__))
_ai_service_dir = os.path.dirname(_current_dir)
_repo_dir = os.path.dirname(_ai_service_dir)

for p_dir in [_ai_service_dir, _current_dir, _repo_dir, os.getcwd()]:
    if os.path.exists(p_dir):
        if hasattr(os, "add_dll_directory"):
            try:
                os.add_dll_directory(p_dir)
            except Exception:
                pass
        if p_dir not in os.environ.get("PATH", ""):
            os.environ["PATH"] = p_dir + os.pathsep + os.environ.get("PATH", "")

import cv2
import time
import base64
import asyncio
import numpy as np
from fastapi import FastAPI, File, UploadFile, HTTPException, Query, Depends
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, model_validator
from typing import List, Optional, Dict, Any

import logging
from .config import settings, INTERNAL_SERVICE_KEY_HEADER
from .security import require_service_key, verify_stream_token
from .pipeline.video_pipeline import VideoPipeline
from .pipeline.stream_worker import CameraStreamWorker
from .pipeline.worker_registry import find_worker_key, get_or_start_worker
from .pipeline.incident_recorder import incident_recording_manager
from .integration.storage_service import StorageService

from .utils.logger import setup_ai_logging, log_ai_step
from .utils.system_threads import configure_system_threads
from .pipeline.model_warmup import warmup_pipeline_models

setup_ai_logging(
    level=settings.AI_LOG_LEVEL,
    use_colors=settings.AI_LOG_TERMINAL_COLORS
)
configure_system_threads()
models_warmed_up: bool = False
logger = logging.getLogger("ai_service")
logging.getLogger("urllib3.connectionpool").setLevel(logging.ERROR)
setup_uvicorn_access_log_filter()
storage_service = StorageService()
import threading

active_workers: Dict[str, CameraStreamWorker] = {}
active_workers_lock = threading.RLock()

app = FastAPI(
    title=settings.APP_NAME,
    version="1.0.0",
    description="Microservice xử lý AI: Human Detection, Tracking (ByteTrack), Face Detection & Violation Analysis"
)

# Cho phép CORS cho frontend và các service khác
app.add_middleware(
    CORSMiddleware,
    allow_origins=[o.strip() for o in settings.AI_CORS_ALLOWED_ORIGINS.split(",") if o.strip()],
    allow_credentials=False,
    allow_methods=["GET", "POST"],
    allow_headers=["Content-Type", "X-Service-Key"],
)

# Pipeline mặc định (resolve từ cấu hình / DB camera thực tế thay vì hardcode CAM-001)
default_pipeline: Optional[VideoPipeline] = None
edge_agent = None


def _query_first_camera_code_from_db() -> Optional[str]:
    """Lấy camera_code đầu tiên còn hoạt động từ bảng cameras (nếu AI service kết nối được DB)."""
    try:
        import psycopg2
        conn = psycopg2.connect(
            host=settings.DB_HOST,
            port=settings.DB_PORT,
            user=settings.POSTGRES_USER,
            password=settings.POSTGRES_PASSWORD,
            dbname=settings.POSTGRES_DB,
            connect_timeout=2,
        )
        try:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT UPPER(camera_code) FROM cameras WHERE deleted_at IS NULL "
                    "ORDER BY created_at ASC, camera_code ASC LIMIT 1"
                )
                row = cur.fetchone()
                if row and row[0]:
                    return str(row[0]).strip().upper()
        finally:
            conn.close()
    except Exception as e:
        logger.debug(f"Không thể truy vấn camera mặc định từ DB: {e}")
    return None


def resolve_default_camera_code() -> str:
    """
    Xác định camera_code cho default_pipeline lúc khởi động:
    1. Biến môi trường DEFAULT_CAMERA_CODE (nếu cấu hình).
    2. Danh sách camera trong SharedFaceCache (đồng bộ từ Backend /api/internal/ai/sync-data).
    3. Truy vấn trực tiếp bảng cameras trong PostgreSQL (nếu khả dụng).
    4. Fallback trung tính 'CAM-DEFAULT' (không hardcode 'CAM-001').
    """
    configured = (settings.DEFAULT_CAMERA_CODE or "").strip().upper()
    if configured:
        return configured

    try:
        from .core.shared_face_cache import get_shared_face_cache
        cache = get_shared_face_cache()
        area_map = getattr(cache, "camera_area_map", None) or {}
        if not area_map and hasattr(cache, "refresh_cache"):
            cache.refresh_cache()
            area_map = getattr(cache, "camera_area_map", None) or {}
        if area_map:
            return sorted(str(code).strip().upper() for code in area_map.keys() if code)[0]
    except Exception as e:
        logger.debug(f"Không thể lấy camera mặc định từ SharedFaceCache: {e}")

    db_cam = _query_first_camera_code_from_db()
    if db_cam:
        return db_cam

    return "CAM-DEFAULT"

async def sync_ai_config_from_backend(max_retries: int = 10, retry_delay: float = 3.0):
    """
    Tự động kéo cấu hình an ninh và runtime mới nhất từ Backend CSDL khi khởi động.
    Tránh lệch ngưỡng giữa AI service và Database khi restart hoặc demo sau khi bật máy.
    """
    backend_url = settings.BACKEND_API_URL.rstrip("/")
    endpoint = f"{backend_url}/api/internal/ai/runtime-config"
    for attempt in range(1, max_retries + 1):
        try:
            import requests
            from .utils.clock_sync import update_clock_offset_from_http_response
            t0 = time.time()
            resp = await asyncio.to_thread(
                requests.get,
                endpoint,
                headers={INTERNAL_SERVICE_KEY_HEADER: settings.INTERNAL_SERVICE_KEY},
                timeout=3.0
            )
            t1 = time.time()
            update_clock_offset_from_http_response(resp, t0, t1)
            if resp.status_code == 401:
                logger.warning("⚠️ Backend từ chối X-Service-Key khi kéo cấu hình AI: kiểm tra INTERNAL_SERVICE_KEY hai bên có trùng nhau")
            if resp.status_code == 200:
                body = resp.json()
                data = body.get("data", {})
                if data:
                    threshold = data.get("face_match_threshold")
                    ah_start = data.get("after_hour_start")
                    ah_end = data.get("after_hour_end")
                    max_inactive = data.get("max_inactive_seconds")
                    cooldown = data.get("unknown_alert_cooldown")
                    rec_seg = data.get("recording_segment_seconds")

                    if threshold is not None:
                        settings.FACE_MATCH_THRESHOLD = float(threshold)
                    if ah_start and ah_end:
                        if str(ah_start).strip() == str(ah_end).strip():
                            logger.warning(
                                f"⚠️ Giờ ngoài giờ nhận được từ Backend bị trùng nhau ({ah_start} == {ah_end}), "
                                "bỏ qua không cập nhật để tránh vô hiệu hoá bảo vệ."
                            )
                        else:
                            settings.DEFAULT_AFTER_HOUR_START = str(ah_start)
                            settings.DEFAULT_AFTER_HOUR_END = str(ah_end)
                    elif ah_start:
                        settings.DEFAULT_AFTER_HOUR_START = str(ah_start)
                    elif ah_end:
                        settings.DEFAULT_AFTER_HOUR_END = str(ah_end)
                    if max_inactive is not None:
                        settings.DEFAULT_TRACK_MAX_INACTIVE_SECONDS = float(max_inactive)
                    if cooldown is not None:
                        settings.DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS = float(cooldown)
                    if rec_seg is not None:
                        settings.RECORDING_SEGMENT_SECONDS = int(rec_seg)

                    if default_pipeline:
                        if ah_start:
                            default_pipeline.analysis_engine.after_hour_start = settings.DEFAULT_AFTER_HOUR_START
                        if ah_end:
                            default_pipeline.analysis_engine.after_hour_end = settings.DEFAULT_AFTER_HOUR_END
                        if max_inactive is not None:
                            default_pipeline.analysis_engine.max_inactive_seconds = settings.DEFAULT_TRACK_MAX_INACTIVE_SECONDS
                        if cooldown is not None:
                            default_pipeline.analysis_engine.unknown_alert_cooldown = settings.DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS

                    with active_workers_lock:
                        workers = list(active_workers.values())
                    from .pipeline.runtime_config import apply_runtime_config
                    apply_runtime_config(data, default_pipeline, workers)
                    for worker in workers:
                        worker.update_runtime_config(
                            max_inactive_seconds=settings.DEFAULT_TRACK_MAX_INACTIVE_SECONDS,
                            unknown_alert_cooldown=settings.DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS
                        )
                        if ah_start or ah_end:
                            worker.update_roi(
                                after_hour_start=settings.DEFAULT_AFTER_HOUR_START,
                                after_hour_end=settings.DEFAULT_AFTER_HOUR_END
                            )

                    logger.info(
                        f"✅ Đồng bộ cấu hình AI thành công từ Backend: threshold={settings.FACE_MATCH_THRESHOLD}, "
                        f"after_hours={settings.DEFAULT_AFTER_HOUR_START}-{settings.DEFAULT_AFTER_HOUR_END}, "
                        f"night_allowed_sources={settings.NIGHT_ALLOWED_ACCESS_SOURCES}, "
                        f"max_inactive={settings.DEFAULT_TRACK_MAX_INACTIVE_SECONDS}s, cooldown={settings.DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS}s"
                    )
                    return True
        except Exception as e:
            logger.debug(f"Thử kéo cấu hình từ Backend (lần {attempt}/{max_retries}) chưa thành công: {e}")
        await asyncio.sleep(retry_delay)
    logger.warning("⚠️ Không thể kết nối Backend để lấy cấu hình runtime, sử dụng cấu hình mặc định cục bộ.")
    return False


async def sync_clock_with_backend_loop(interval_seconds: float = 60.0):
    """Định kỳ đồng bộ clock offset với Backend để tránh trôi giờ giữa AI và hệ thống deploy."""
    from .utils.clock_sync import sync_clock_with_backend
    while True:
        try:
            await asyncio.to_thread(sync_clock_with_backend)
        except Exception as e:
            logger.debug(f"Lỗi khi đồng bộ giờ định kỳ với Backend: {e}")
        await asyncio.sleep(interval_seconds)


_retry_upload_thread: Optional[threading.Thread] = None
_retry_upload_stop_event = threading.Event()

def _retry_upload_worker():
    interval = settings.RETRY_UPLOAD_INTERVAL_SECONDS
    max_batch = settings.RETRY_UPLOAD_MAX_BATCH_FILES
    logger.info(f"🔄 [Retry Uploader] Background worker started (interval={interval}s, batch={max_batch})")
    while not _retry_upload_stop_event.is_set():
        try:
            from .pipeline.stream_recorder import retry_pending_uploads
            from .integration.storage_service import storage_service
            from .integration.mqtt_client import get_security_mqtt_client
            uploaded = retry_pending_uploads(
                storage_service=storage_service,
                mqtt_client=get_security_mqtt_client(),
                max_batch=max_batch,
            )
            if uploaded > 0:
                logger.info(f"🔄 [Retry Uploader] Đã retry upload thành công {uploaded} video còn tồn lên MinIO.")
        except Exception as e:
            logger.warning(f"⚠️ [Retry Uploader] Lỗi trong chu kỳ retry upload: {e}")
        _retry_upload_stop_event.wait(timeout=interval)
    logger.info("🛑 [Retry Uploader] Background worker stopped cleanly.")

async def sync_online_cameras_worker():
    """
    Tự động quét MediaMTX để kích hoạt Stream Worker & Ghi hình định kỳ liên tục
    cho mọi camera đang ONLINE mà chưa có worker chạy (kể cả khi restart service).
    """
    await asyncio.sleep(2.0)
    api_base = settings.MEDIAMTX_API_URL.rstrip("/")
    while True:
        try:
            import requests
            resp = await asyncio.to_thread(requests.get, f"{api_base}/v3/paths/list", timeout=2.5)
            if resp.status_code == 200:
                data = resp.json()
                items = data.get("items", [])
                for item in items:
                    name = item.get("name", "")
                    ready = bool(item.get("ready", False))
                    if not name or not ready:
                        continue
                    cam_code = name.upper()
                    if cam_code.endswith("_MAIN"):
                        cam_code = cam_code[:-5]

                    with active_workers_lock:
                        existing = active_workers.get(find_worker_key(active_workers, cam_code) or cam_code)
                        is_running = bool(existing and getattr(existing, "is_running", False))

                    if not is_running:
                        try:
                            from .pipeline.stream_worker import resolve_camera_rtsp_url
                            _, started = await asyncio.to_thread(
                                get_or_start_worker,
                                active_workers,
                                active_workers_lock,
                                cam_code,
                                lambda code=cam_code: CameraStreamWorker(
                                    camera_code=code,
                                    rtsp_url=resolve_camera_rtsp_url(code)
                                ),
                            )
                            if started:
                                logger.info(f"📹 [Auto-Record] Đã tự động kích hoạt Stream Worker & Ghi hình định kỳ cho camera [{cam_code}] từ MediaMTX ({name})")
                        except Exception as w_err:
                            logger.warning(f"⚠️ [Auto-Record] Không thể khởi động worker cho camera [{cam_code}]: {w_err}")
        except Exception:
            pass
        await asyncio.sleep(8.0)

# /health không cần xác thực nên không được mở kết nối DB theo từng lần gọi: trạng thái DB do tác vụ nền cập nhật.
DB_HEALTH_CHECK_INTERVAL_SECONDS = 30.0
db_health_state: Dict[str, Any] = {"connected": False, "checked_at": None}
_db_health_task: Optional[asyncio.Task] = None


def probe_db_health() -> None:
    """Mở thử một kết nối DB và ghi kết quả cùng thời điểm kiểm tra vào db_health_state."""
    if not (default_pipeline and default_pipeline.face_matcher):
        return
    try:
        conn = default_pipeline.face_matcher._get_connection()
        conn.close()
        connected = True
    except Exception:
        connected = False
    db_health_state.update(connected=connected, checked_at=time.time())


async def monitor_db_health():
    while True:
        await asyncio.to_thread(probe_db_health)
        await asyncio.sleep(DB_HEALTH_CHECK_INTERVAL_SECONDS)


@app.on_event("shutdown")
async def shutdown_event():
    global default_pipeline, edge_agent
    global _retry_upload_thread, _retry_upload_stop_event
    if _retry_upload_thread and _retry_upload_thread.is_alive():
        _retry_upload_stop_event.set()
        _retry_upload_thread.join(timeout=3.0)
        _retry_upload_thread = None
        logger.info("🛑 [FastAPI Shutdown] Đã dừng thread retry upload.")
    logger.info("🛑 [FastAPI Shutdown] Đang dọn dẹp tài nguyên và luồng nền...")
    if default_pipeline is not None:
        try:
            default_pipeline.stop()
            logger.info("🛑 [FastAPI Shutdown] Đã giải phóng default_pipeline.")
        except Exception as e:
            logger.warning(f"Lỗi khi giải phóng default_pipeline: {e}")
        default_pipeline = None

    if edge_agent is not None:
        try:
            edge_agent.stop()
        except Exception as e:
            logger.warning(f"Lỗi khi dừng edge_agent: {e}")
        edge_agent = None

    with active_workers_lock:
        workers = list(active_workers.values())
        active_workers.clear()
    for worker in workers:
        try:
            worker.stop()
        except Exception as e:
            logger.warning(f"Lỗi khi dừng worker: {e}")
    try:
        from .core.shared_face_cache import get_shared_face_cache
        get_shared_face_cache().stop_background_refresh()
    except Exception as e_cache_stop:
        logger.warning(f"Lỗi khi dừng background face cache: {e_cache_stop}")
    try:
        from .utils.http_client import close_http_session
        close_http_session()
    except Exception as e_session_close:
        logger.warning(f"Lỗi khi đóng shared HTTP session: {e_session_close}")


@app.on_event("startup")
async def startup_event():
    logger.info("🚀 [FastAPI] Khởi động AI Microservice (Campus Security Surveillance System)...")
    logger.info(
        f"⚙️ [FastAPI] Cấu hình AI: Thiết bị={settings.AI_DEVICE}, FaceThreshold={settings.FACE_MATCH_THRESHOLD}, "
        f"AfterHours={settings.DEFAULT_AFTER_HOUR_START}-{settings.DEFAULT_AFTER_HOUR_END}, FPS_Max={settings.ANALYSIS_MAX_FPS}"
    )
    try:
        from .core.shared_face_cache import get_shared_face_cache
        get_shared_face_cache().start_background_refresh()
    except Exception as e_cache:
        logger.warning(f"⚠️ Không thể khởi động background face cache: {e_cache}")
    global default_pipeline
    try:
        default_cam_code = await asyncio.to_thread(resolve_default_camera_code)
        default_pipeline = VideoPipeline(
            camera_code=default_cam_code,
            conf_threshold=settings.DEFAULT_DETECTION_CONFIDENCE
        )
        default_pipeline._model_swap_immediate = True   # G4 PA3: chỉ phân tích ảnh lẻ (persist=False), thay model ngay
    except Exception as e:
        print(f"[!] Cảnh báo khi khởi tạo pipeline: {e}")

    global models_warmed_up
    try:
        if default_pipeline:
            warmup_pipeline_models(default_pipeline)
            models_warmed_up = True
    except Exception as e_warm:
        logger.warning(f"⚠️ Lỗi khi warm-up models: {e_warm}")

    global edge_agent
    try:
        from .integration.mqtt_client import get_security_mqtt_client
        from .integration.edge_agent import EdgeMqttAgent
        edge_agent = EdgeMqttAgent(
            mqtt_client_wrapper=get_security_mqtt_client(),
            storage=storage_service,
            active_workers=active_workers,
            default_pipeline_getter=lambda: default_pipeline,
            face_detector_instance=face_detector,
            face_embedder_instance=face_embedder,
            active_workers_lock=active_workers_lock,
        )
        edge_agent.start()
    except Exception as e:
        logger.warning(f"⚠️ Không thể khởi tạo EdgeMqttAgent: {e}")
    asyncio.create_task(sync_ai_config_from_backend())
    asyncio.create_task(sync_clock_with_backend_loop())
    asyncio.create_task(sync_online_cameras_worker())
    global _db_health_task
    _db_health_task = asyncio.create_task(monitor_db_health())
        # Khởi động background thread retry upload bù video tồn khi MinIO online (BUG-04a)
    global _retry_upload_thread, _retry_upload_stop_event
    _retry_upload_stop_event.clear()
    _retry_upload_thread = threading.Thread(
        target=_retry_upload_worker,
        daemon=True,
        name="pending-upload-retrier"
    )
    _retry_upload_thread.start()

@app.get("/")
async def root():
    return {
        "service": settings.APP_NAME,
        "status": "ONLINE",
        "timestamp": time.time(),
        "version": "1.0.0"
    }

@app.get("/health")
async def health_check():
    pipeline_ready = default_pipeline is not None
    yolo_loaded = (
        pipeline_ready
        and getattr(default_pipeline, "human_detector", None) is not None
        and getattr(default_pipeline.human_detector, "model", None) is not None
    ) or os.path.exists(settings.MODEL_YOLO_PATH)
    scrfd_loaded = (
        pipeline_ready
        and getattr(default_pipeline, "face_detector", None) is not None
        and getattr(default_pipeline.face_detector, "session", None) is not None
    ) or os.path.exists(settings.MODEL_FACE_DETECTOR_PATH)
    arcface_loaded = os.path.exists(settings.MODEL_ARCFACE_PATH)

    mqtt_connected = bool(default_pipeline.mqtt_client.is_connected) if (default_pipeline and default_pipeline.mqtt_client) else False
    minio_connected = bool(default_pipeline.storage_service.is_connected) if (default_pipeline and default_pipeline.storage_service) else False

    is_healthy = pipeline_ready and yolo_loaded and scrfd_loaded and arcface_loaded and models_warmed_up
    return {
        "status": "UP" if is_healthy else "DOWN",
        "pipeline_ready": pipeline_ready,
        "models_warmed_up": models_warmed_up,
        "models": {
            "yolo_model": yolo_loaded,
            "scrfd_model": scrfd_loaded,
            "arcface_model": arcface_loaded
        },
        "db_connected": db_health_state["connected"],
        "db_checked_at": db_health_state["checked_at"],
        "mqtt_connected": mqtt_connected,
        "minio_connected": minio_connected
    }

class ROIConfigRequest(BaseModel):
    camera_code: str
    roi_polygon: Optional[List[Dict[str, float]]] = None
    polygons: Optional[List[Dict[str, Any]]] = None
    reference_width: Optional[int] = 1920
    reference_height: Optional[int] = 1080
    after_hour_start: Optional[str] = None
    after_hour_end: Optional[str] = None

    @model_validator(mode="after")
    def validate_after_hours_differ(self):
        if self.after_hour_start and self.after_hour_end:
            if self.after_hour_start.strip() == self.after_hour_end.strip():
                raise ValueError("Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau")
        return self

class AfterHourConfigRequest(BaseModel):
    start: str
    end: str

    @model_validator(mode="after")
    def validate_after_hours_differ(self):
        if self.start.strip() == self.end.strip():
            raise ValueError("Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau")
        return self

@app.post("/api/v1/system-config/after-hour", dependencies=[Depends(require_service_key)])
async def update_after_hour_config(req: AfterHourConfigRequest):
    import datetime
    try:
        datetime.time.fromisoformat(req.start)
        datetime.time.fromisoformat(req.end)
    except ValueError:
        raise HTTPException(status_code=400, detail="after-hour times must use HH:mm")
    if req.start.strip() == req.end.strip():
        raise HTTPException(status_code=400, detail="Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau")
    if default_pipeline:
        default_pipeline.analysis_engine.after_hour_start = req.start
        default_pipeline.analysis_engine.after_hour_end = req.end
    with active_workers_lock:
        workers = list(active_workers.values())
    for worker in workers:
        worker.pipeline.analysis_engine.after_hour_start = req.start
        worker.pipeline.analysis_engine.after_hour_end = req.end
    return {"success": True, "start": req.start, "end": req.end}

class AIRuntimeConfigRequest(BaseModel):
    max_inactive_seconds: Optional[float] = None
    unknown_alert_cooldown: Optional[float] = None
    face_match_threshold: Optional[float] = None
    detection_confidence: Optional[float] = None
    animal_detection_confidence: Optional[float] = None
    face_confidence: Optional[float] = None
    access_check_timeout_seconds: Optional[float] = None
    access_decision_cache_ttl: Optional[float] = None
    access_deny_cache_ttl: Optional[float] = None
    # V125: chính sách cảnh báo
    identity_grace_seconds: Optional[float] = None
    unauthorized_alert_cooldown: Optional[float] = None
    suspicious_motion_cooldown: Optional[float] = None
    suspicious_motion_min_duration: Optional[float] = None
    # V126: thời hạn lưu trữ video ghi hình (giờ)
    recording_retention_hours: Optional[float] = None
    # V127 (origin/main): thời gian giữ thêm trước khi chốt cảnh báo người lạ (giây)
    identity_hold_seconds: Optional[float] = None
    # V128 (origin/main): khoảng cách tối thiểu giữa 2 cảnh báo người lạ trên cùng một camera (giây)
    camera_unknown_min_interval: Optional[float] = None
    # V130: độ trễ bắt đầu và kết thúc ghi hình sự cố an ninh
    incident_start_delay_seconds: Optional[float] = None
    incident_no_detection_timeout_seconds: Optional[float] = None
    # V131: thời lượng mỗi phân đoạn video ghi hình camera định kỳ (giây)
    recording_segment_seconds: Optional[int] = None
    # V150: danh sách nguồn quyền được miễn giờ giới nghiêm
    night_allowed_access_sources: Optional[List[str]] = None
    # G1 (V175): thời gian xác nhận cảnh báo chuyển động lạ; G4: thời gian giữ dấu / nhãn người lạ
    suspicious_motion_confirm_seconds: Optional[float] = None
    unknown_marker_seconds: Optional[float] = None
    # G4: phiên bản AI Profile; Any để kiểu sai (chuỗi, bool) đi tới validate_system_config và thành apply_error như MQTT
    ai_profile_version: Optional[Any] = None
    # G4 P2+P3: khối model (Backend gửi trong mọi lần cấu hình); Any để khối sai đi tới validate_system_config như MQTT
    model: Optional[Any] = None
    # G4 PA3: chờ khung trống người trước khi thay model (AI_MODEL_SWAP_MAX_WAIT_SECONDS)
    model_swap_max_wait_seconds: Optional[float] = None
    # V195/V196: độ nhạy liveness; V201: thời gian tối đa CHỜ XÁC MINH khi mặt quá nhỏ để kiểm tra người thật
    liveness_model_threshold: Optional[float] = None
    liveness_pending_max_seconds: Optional[float] = None

@app.post("/api/v1/system-config/ai-runtime", dependencies=[Depends(require_service_key)])
async def update_ai_runtime_config(req: AIRuntimeConfigRequest):
    # Áp giống hệt đường MQTT (EdgeMqttAgent._handle_system_config): cùng apply_system_config_atomic -> kiểm nguyên khối,
    # sai một khoá thì không áp khoá nào, cập nhật running_profile_version / apply_error. Khoảng min/max do Backend kiểm
    # khi admin lưu; ở đây chỉ chặn giá trị vô nghĩa.
    from .pipeline.runtime_config import apply_runtime_config, apply_system_config_atomic, current_runtime_config
    from .pipeline import model_switcher
    payload = req.model_dump(exclude_none=True)

    def _apply() -> None:
        with active_workers_lock:
            workers = list(active_workers.values())
        values, _ = apply_runtime_config(payload, default_pipeline, workers)
        if "face_confidence" in values and face_detector is not None:
            face_detector.score_threshold = values["face_confidence"]

    def _prepare_model(spec):
        # G4 P3: như MQTT (EdgeMqttAgent._prepare_model_switch): nạp model mới cho mọi pipeline trước khi áp khoá nào
        with active_workers_lock:
            workers = list(active_workers.values())
        pipelines = [default_pipeline] + [getattr(w, "pipeline", None) for w in workers]
        return model_switcher.prepare(spec, [p for p in pipelines if p is not None])

    try:
        # Nạp model có thể mất vài giây: chạy ngoài event loop
        check = await asyncio.to_thread(apply_system_config_atomic, payload, _apply, _prepare_model)
    finally:
        # Như MQTT: báo ngay version / apply_error trong heartbeat nếu đang chạy chế độ edge
        if edge_agent is not None and hasattr(edge_agent, "_publish_status_after_apply"):
            edge_agent._publish_status_after_apply()
    if not check.ok:
        raise HTTPException(status_code=400, detail="; ".join(msg for _, msg in check.errors))
    return {"success": True, **current_runtime_config(), "ai_profile_version": check.version}

@app.post("/api/v1/cameras/configure", dependencies=[Depends(require_service_key)])
async def configure_camera(req: ROIConfigRequest):
    global default_pipeline
    if not default_pipeline:
        raise HTTPException(status_code=500, detail="Pipeline chưa sẵn sàng.")

    ref_w = req.reference_width or 1920
    ref_h = req.reference_height or 1080

    polygons_to_set = []
    if req.polygons:
        for p in req.polygons:
            raw_v = p.get("vertices", [])
            p_ref_w = p.get("reference_width", ref_w)
            p_ref_h = p.get("reference_height", ref_h)
            norm_v = [
                {"x": pt.x, "y": pt.y}
                for pt in normalize_polygon_to_unit(raw_v, p_ref_w, p_ref_h)
            ]
            p_copy = dict(p)
            p_copy["vertices"] = norm_v
            polygons_to_set.append(p_copy)
    elif req.roi_polygon:
        norm_v = [
            {"x": pt.x, "y": pt.y}
            for pt in normalize_polygon_to_unit(req.roi_polygon, ref_w, ref_h)
        ]
        polygons_to_set = [{
            "label": "Vùng ROI",
            "alert_rules": ["ENTRY_EXIT_TRACKING"],
            "vertices": norm_v
        }]

    ah_start = req.after_hour_start or settings.DEFAULT_AFTER_HOUR_START
    ah_end = req.after_hour_end or settings.DEFAULT_AFTER_HOUR_END

    # Báo edge agent ROI mới nhất: cấu hình stream retained (MQTT) nhận lại sau này không được đè ROI này bằng bản cũ
    if edge_agent is not None and hasattr(edge_agent, "remember_roi"):
        edge_agent.remember_roi(req.camera_code, polygons_to_set)

    worker_updated = False
    with active_workers_lock:
        target_worker = active_workers.get(req.camera_code)
    if target_worker and target_worker.is_running:
        target_worker.update_roi(
            polygons=polygons_to_set,
            after_hour_start=ah_start,
            after_hour_end=ah_end
        )
        worker_updated = True
    elif default_pipeline and req.camera_code and req.camera_code == getattr(default_pipeline, "camera_code", ""):
        default_pipeline.analysis_engine.after_hour_start = ah_start
        default_pipeline.analysis_engine.after_hour_end = ah_end
        default_pipeline.set_roi_config(polygons=polygons_to_set)
    else:
        logger.info(f"ℹ️ Camera [{req.camera_code}] chưa có Stream Worker đang chạy. Giữ nguyên cấu hình pipeline dùng chung.")

    return {
        "success": True,
        "camera_code": req.camera_code,
        "polygons_count": len(polygons_to_set),
        "worker_updated": worker_updated
    }

@app.post("/api/v1/analyze-frame", dependencies=[Depends(require_service_key)])
async def analyze_frame(file: UploadFile = File(...)):
    global default_pipeline
    if not default_pipeline:
        raise HTTPException(status_code=500, detail="Pipeline chưa sẵn sàng.")

    contents = await file.read()
    nparr = np.frombuffer(contents, np.uint8)
    frame = await asyncio.to_thread(cv2.imdecode, nparr, cv2.IMREAD_COLOR)

    if frame is None:
        raise HTTPException(status_code=400, detail="Ảnh không hợp lệ hoặc bị hỏng.")

    annotated_frame, active_persons, alerts = await asyncio.to_thread(default_pipeline.process_single_frame, frame)

    return {
        "total_persons": len(active_persons),
        "persons": [
            {
                "track_id": p.track_id,
                "bbox": p.bbox.to_int_xyxy(),
                "is_in_roi": p.is_in_roi,
                "face_detected": p.face_detected,
                "face_score": p.face_info.score if p.face_info else None,
                "alert_unauthorized_sent": p.alert_unauthorized_sent
            }
            for p in active_persons
        ],
        "alerts_generated": [a.to_dict() for a in alerts]
    }

from fastapi import Form
from fastapi.responses import JSONResponse
from .core.face_detector import FaceDetector, detect_registration_faces, ERR_NO_FACE_DETECTED
from .core.face_embedder import get_shared_face_embedder

face_detector = FaceDetector()
face_embedder = get_shared_face_embedder()

@app.post("/api/v1/faces/process-registration", dependencies=[Depends(require_service_key)])
async def process_face_registration(
    code: str = Form(...),
    full_name: Optional[str] = Form(None),
    front_image: UploadFile = File(...)
):
    raw_bytes = await front_image.read()
    if not raw_bytes:
        raise HTTPException(status_code=400, detail="Ảnh chính diện bị rỗng.")

    from .utils.image_utils import decode_image_safely

    try:
        img, jpeg_bytes = decode_image_safely(raw_bytes)
    except Exception as e:
        raise HTTPException(status_code=400, detail=f"Không thể đọc file ảnh chính diện: {str(e)}")

    # Thiếu model ArcFace thì extract_embedding âm thầm trả vector dự phòng DCT: vector đó "giống" mọi người
    # (cos ~0.8) và không bao giờ khớp mặt thật trên camera -> phải từ chối đăng ký thay vì lưu dữ liệu hỏng.
    if getattr(face_embedder, "session", None) is None:
        raise HTTPException(
            status_code=503,
            detail="Mô hình nhận diện khuôn mặt (ArcFace) chưa được nạp trên AI service, không thể tạo dữ liệu khuôn mặt. Vui lòng thử lại sau."
        )

    try:
        detector = default_pipeline.face_detector if default_pipeline else face_detector
        reg_max_dim = getattr(detector, "registration_max_dim", settings.FACE_REGISTRATION_MAX_DIM)
        # Mặt chính ở reg_max_dim như trước; thêm lượt đếm mặt phụ nhỏ ở FACE_REGISTRATION_COUNT_MAX_DIM (chỉ luồng này)
        faces, face_count = detect_registration_faces(
            detector, img, reg_max_dim, settings.FACE_REGISTRATION_COUNT_MAX_DIM
        )

        if not faces:
            # Mã cố định errorCode (cùng mã với RPC EXTRACT_FACE_EMBEDDING ở edge_agent.py) để Backend không phải so câu chữ;
            # giữ nguyên detail để Backend bản cũ (so khớp tiền tố câu) vẫn nhận ra "0 khuôn mặt".
            return JSONResponse(
                status_code=400,
                content={
                    "detail": "Không phát hiện thấy khuôn mặt rõ nét trong ảnh chính diện. Vui lòng chụp lại ảnh chính diện rõ mặt.",
                    "errorCode": ERR_NO_FACE_DETECTED,
                },
            )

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

        vector_512 = face_embedder.extract_embedding(face_crop, landmarks=landmarks)
    except HTTPException:
        # Giữ nguyên mã lỗi 400 (không thấy khuôn mặt) thay vì bị khối dưới đổi thành 500
        raise
    except Exception as e:
        import traceback
        traceback.print_exc()
        raise HTTPException(status_code=500, detail=f"Registration error: {type(e).__name__}: {str(e)}")

    return {
        "success": True,
        "code": code,
        "full_name": full_name,
        "face_count": face_count,
        "embedding_front": vector_512
    }

@app.post("/api/v1/faces/refresh-cache", dependencies=[Depends(require_service_key)])
async def refresh_faces_cache():
    """
    Làm mới cache khuôn mặt ngay lập tức trong RAM AI qua API nội bộ.
    Không xóa access_cache để tránh làm gián đoạn luồng thẩm định quyền ra vào.
    """
    from .core.shared_face_cache import get_shared_face_cache
    success = get_shared_face_cache().refresh_cache()
    logger.info(f"🔄 [FaceCache] Đã làm mới face cache tức thì qua webhook (kết quả: {success}).")
    return {"success": bool(success), "pipelines_refreshed": 1 if success else 0}


class AccessCacheInvalidateRequest(BaseModel):
    user_codes: Optional[List[str]] = None


@app.post("/api/v1/access/invalidate-cache", dependencies=[Depends(require_service_key)])
async def invalidate_access_cache_api(req: Optional[AccessCacheInvalidateRequest] = None):
    """
    Xoá access_cache và yêu cầu recheck ngay các track đang theo dõi khi đơn truy cập / quyền bị thu hồi hoặc cập nhật.
    """
    from .integration.edge_agent import invalidate_access_on_pipelines
    user_codes = req.user_codes if req is not None else None
    with active_workers_lock:
        workers = list(active_workers.values())
    res = invalidate_access_on_pipelines(user_codes, default_pipeline, workers)
    logger.info(
        f"🔄 [AccessCache] Đã xoá access_cache qua HTTP (user_codes={user_codes or 'ALL'}, "
        f"pipelines={res['pipelines_updated']}, entries_cleared={res['entries_cleared']})."
    )
    return {"success": True, **res}


class StreamStartRequest(BaseModel):
    camera_code: str
    rtsp_url: str
    roi_geometry: Optional[Dict[str, Any]] = None

@app.post("/api/v1/stream/start", dependencies=[Depends(require_service_key)])
async def start_camera_stream(req: StreamStartRequest):
    if not req.camera_code or not req.camera_code.strip():
        raise HTTPException(status_code=400, detail="Mã camera (camera_code) là bắt buộc.")
    if not req.rtsp_url or not req.rtsp_url.strip():
        raise HTTPException(status_code=400, detail="RTSP URL (rtsp_url) là bắt buộc.")

    camera_code = req.camera_code.strip()
    rtsp_url = req.rtsp_url.strip()

    def _keep_if_same_url(current_worker) -> bool:
        if current_worker.rtsp_url == rtsp_url:
            return True
        logger.info(
            f"🔄 [StreamStart] RTSP URL thay đổi cho camera [{camera_code}] "
            f"({mask_rtsp_url(current_worker.rtsp_url)} -> {mask_rtsp_url(rtsp_url)}), dừng worker cũ và tái kết nối..."
        )
        return False

    try:
        worker, started = await asyncio.to_thread(
            get_or_start_worker,
            active_workers,
            active_workers_lock,
            camera_code,
            lambda: CameraStreamWorker(
                camera_code=camera_code,
                rtsp_url=rtsp_url,
                roi_geometry=req.roi_geometry
            ),
            _keep_if_same_url,
        )
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"Không thể khởi động worker camera: {e}")

    if not started:
        if req.roi_geometry:
            polys = req.roi_geometry.get("polygons", [])
            worker.update_roi(polygons=polys)
        return {"status": "ALREADY_RUNNING", "camera_code": camera_code, "rtsp_url": rtsp_url}
    return {"status": "STARTED", "camera_code": camera_code, "rtsp_url": rtsp_url}

@app.post("/api/v1/stream/stop", dependencies=[Depends(require_service_key)])
async def stop_camera_stream(camera_code: str = Query(..., description="Mã camera cần dừng, ví dụ: CAM-001")):
    norm_code = camera_code.strip()
    with active_workers_lock:
        target_worker = active_workers.pop(norm_code, None)
        if not target_worker:
            for k in list(active_workers.keys()):
                if k.upper() == norm_code.upper():
                    target_worker = active_workers.pop(k, None)
                    break
    if not target_worker:
        return {"status": "NOT_FOUND", "camera_code": norm_code, "message": "Camera worker không tồn tại hoặc đã dừng."}
    
    target_worker.stop()
    return {"status": "STOPPED", "camera_code": norm_code}

@app.get("/api/v1/stream/status", dependencies=[Depends(require_service_key)])
async def get_stream_status(camera_code: str = Query(..., description="Mã camera cần xem trạng thái, ví dụ: CAM-001")):
    if camera_code not in active_workers:
        return {"status": "STOPPED", "camera_code": camera_code, "is_running": False}
    
    return active_workers[camera_code].get_status()

from fastapi.responses import StreamingResponse

@app.get("/api/v1/stream/live-annotated")
async def get_live_annotated_feed(
    camera_code: str = Query(..., description="Mã camera, ví dụ: CAM-002"),
    token: str = Query(..., description="Token xác thực truy cập luồng")
):
    """
    Luồng video trực tiếp đã được AI vẽ Bounding Box, Track ID, Khuôn mặt và Vùng ROI theo thời gian thực.
    Mở trực tiếp trên trình duyệt Web để xem AI đang tracking thế nào:
    http://localhost:8000/api/v1/stream/live-annotated?camera_code=CAM-002
    """
    norm_code = camera_code.strip()
    if not verify_stream_token(norm_code, token, time.time()):
        raise HTTPException(status_code=401, detail="Token luồng không hợp lệ hoặc đã hết hạn")
    with active_workers_lock:
        target_worker = active_workers.get(norm_code)
        if not target_worker:
            for k, w in active_workers.items():
                if k.lower() == norm_code.lower():
                    target_worker = w
                    break

    if not target_worker or not target_worker.is_running:
        try:
            from .pipeline.stream_worker import resolve_camera_rtsp_url
            worker_rtsp = resolve_camera_rtsp_url(norm_code)
            target_worker, started = await asyncio.to_thread(
                get_or_start_worker,
                active_workers,
                active_workers_lock,
                norm_code,
                lambda: CameraStreamWorker(
                    camera_code=norm_code,
                    rtsp_url=worker_rtsp
                ),
            )
            if started:
                logger.info(f"✅ Tự động khởi chạy CameraStreamWorker cho [{norm_code}] để phục vụ luồng live-annotated tại {mask_rtsp_url(worker_rtsp)}")
        except Exception as ex:
            logger.warning(f"Không thể tự động kích hoạt worker cho [{norm_code}]: {ex}")
            raise HTTPException(status_code=404, detail="Camera worker hiện chưa chạy. Hãy Kết nối Stream trước.")
    async def frame_generator():
        target_worker.add_client()
        try:
            while target_worker.is_running:
                with target_worker.lock:
                    frame = target_worker.latest_frame
                if frame is not None:
                    _, buffer = await asyncio.to_thread(cv2.imencode, '.jpg', frame, [cv2.IMWRITE_JPEG_QUALITY, 80])
                    yield (b'--frame\r\n'
                           b'Content-Type: image/jpeg\r\n\r\n' + buffer.tobytes() + b'\r\n')
                await asyncio.sleep(0.06)  # ~16 FPS preview
        finally:
            target_worker.remove_client()
            
    return StreamingResponse(frame_generator(), media_type="multipart/x-mixed-replace; boundary=frame")

# ============================================================================
# API GHI HÌNH SỰ CỐ AN NINH (INCIDENT RECORDING)
# ============================================================================

class IncidentRecordingStartRequest(BaseModel):
    incident_id: str
    camera_code: str
    event_type: Optional[str] = "SECURITY_INCIDENT"
    details: Optional[str] = ""

class IncidentRecordingStopRequest(BaseModel):
    incident_id: Optional[str] = None
    camera_code: Optional[str] = None
    stop_all: Optional[bool] = False

@app.post("/api/v1/incident-recording/start", dependencies=[Depends(require_service_key)])
async def start_incident_recording_api(req: IncidentRecordingStartRequest):
    """
    Bắt đầu ghi hình sự cố an ninh ngay lập tức khi phát hiện hoặc khi Guard click Test:
    Lưu vào: C:\\DATN\\AI-Based-Intelligent-Campus-Security-Surveillance-System\\evidence\\{camera_code}\\{year}\\{month}\\{day}\\Incident dd-MM-yyyy - HH-mm-ss.mp4
    """
    cam_code = req.camera_code.strip().upper()
    frame_provider = None

    # Tận dụng luồng frame thực tế nếu camera đang có worker chạy
    with active_workers_lock:
        active_cam_worker = active_workers.get(cam_code)
    if active_cam_worker and active_cam_worker.is_running:
        frame_provider = active_cam_worker.get_current_raw_frame

    recorder = incident_recording_manager.start_incident_recording(
        incident_id=req.incident_id,
        camera_code=cam_code,
        event_type=req.event_type or "SECURITY_INCIDENT",
        details=req.details or "",
        frame_provider=frame_provider,
    )

    logger.info(f"🚨 [API] Bắt đầu ghi hình sự cố [{req.incident_id}] camera [{cam_code}] -> {recorder.file_path}")
    return {
        "success": True,
        "incident_id": req.incident_id,
        "camera_code": cam_code,
        "file_path": recorder.file_path,
        "status": "RECORDING_STARTED",
    }

@app.post("/api/v1/incident-recording/stop", dependencies=[Depends(require_service_key)])
async def stop_incident_recording_api(req: IncidentRecordingStopRequest):
    """
    Kết thúc ghi hình sự cố khi Bảo vệ click 'Xác nhận đã xem' và hoàn tất lưu file MP4
    """
    if req.stop_all:
        results = incident_recording_manager.stop_all_incident_recordings()
        return {"success": True, "stopped_count": len(results), "recordings": results}

    if req.incident_id:
        res = incident_recording_manager.stop_incident_recording(req.incident_id)
        if not res and req.camera_code:
            res = incident_recording_manager.stop_incident_recording(req.camera_code)
        return {"success": True, "recording": res}

    if req.camera_code:
        res = incident_recording_manager.stop_incident_recording(req.camera_code)
        return {"success": True, "recording": res}

    results = incident_recording_manager.stop_all_incident_recordings()
    return {"success": True, "stopped_count": len(results), "recordings": results}

@app.get("/api/v1/incident-recording/active", dependencies=[Depends(require_service_key)])
async def get_active_incident_recordings_api():
    """Lấy danh sách các sự cố hiện đang được ghi hình thời gian thực"""
    active = incident_recording_manager.get_active_recordings()
    return {"success": True, "count": len(active), "data": active}

if __name__ == "__main__":
    import uvicorn
    uvicorn.run("src.main:app", host="0.0.0.0", port=8000, reload=False)

