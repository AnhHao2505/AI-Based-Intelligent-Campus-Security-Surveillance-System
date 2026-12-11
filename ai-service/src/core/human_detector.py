import logging
import os
import torch
from typing import Any, Dict, List, NamedTuple, Tuple, Optional, Union
import numpy as np
from ultralytics import YOLO
from .entity import BoundingBox
from . import ai_profile

import tempfile
import yaml
from ..config import settings
from ..utils.hardware_accel import (
    allocate_worker_device,
    resolve_yolo_model_and_device,
    supports_fp16_on_device,
)

# Cấu hình ByteTrack riêng cho giám sát (ai-service/config/), tính theo vị trí file thay vì đường dẫn tuyệt đối của một máy
_BYTETRACK_CONFIG_PATH = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    "config",
    "bytetrack_surveillance.yaml",
)


def compute_track_buffer(analysis_fps: float, memory_seconds: float = 2.0) -> int:
    """
    Quy đổi track_buffer của ByteTrack theo thời gian lưu vết (mặc định 2.0 giây).
    - 30 FPS -> 60 frames.
    - 10 FPS -> 20 frames.
    - 12 FPS -> 24 frames.
    - Cận dưới an toàn: tối thiểu 5 frames.
    """
    if analysis_fps <= 0:
        return 60
    return max(5, int(round(analysis_fps * memory_seconds)))


def get_tracker_config_path(analysis_fps: Optional[float] = None) -> str:
    """
    Trả về đường dẫn cấu hình ByteTrack.
    Nếu analysis_fps được truyền và khác 30 FPS, tự động sinh file cấu hình tạm
    với track_buffer đã được quy đổi theo thời gian lưu vết 2.0s (P0-03).
    """
    base_path = _BYTETRACK_CONFIG_PATH if os.path.exists(_BYTETRACK_CONFIG_PATH) else "bytetrack.yaml"
    if analysis_fps is None or analysis_fps <= 0 or abs(analysis_fps - 30.0) < 0.5:
        return base_path

    target_buffer = compute_track_buffer(analysis_fps, memory_seconds=2.0)
    cache_dir = os.path.join(tempfile.gettempdir(), "bytetrack_configs")
    os.makedirs(cache_dir, exist_ok=True)
    custom_cfg_path = os.path.join(cache_dir, f"bytetrack_{int(round(analysis_fps))}fps.yaml")

    cfg_data = {
        "tracker_type": "bytetrack",
        "track_high_thresh": 0.25,
        "track_low_thresh": 0.10,
        "new_track_thresh": 0.25,
        "track_buffer": target_buffer,
        "match_thresh": 0.75,
        "fuse_score": True
    }
    if os.path.exists(base_path):
        try:
            with open(base_path, "r", encoding="utf-8") as f:
                loaded = yaml.safe_load(f)
                if isinstance(loaded, dict):
                    cfg_data.update(loaded)
                    cfg_data["track_buffer"] = target_buffer
        except Exception:
            pass
    with open(custom_cfg_path, "w", encoding="utf-8") as f:
        yaml.dump(cfg_data, f)

    return custom_cfg_path


logger = logging.getLogger(__name__)

# G4 P3: chính sách cho từng lớp KHÁC person của model (person luôn đi luồng hiện tại)
CLASS_POLICY_IGNORE = "IGNORE"
CLASS_POLICY_LOG_ONLY = "LOG_ONLY"
CLASS_POLICY_ALERT = "ALERT"
CLASS_POLICIES = (CLASS_POLICY_IGNORE, CLASS_POLICY_LOG_ONLY, CLASS_POLICY_ALERT)
PERSON_CLASS_NAME = "person"


class DetectedObject(NamedTuple):
    """Vật thể không phải người (lớp có chính sách LOG_ONLY / ALERT) thấy ở frame gần nhất."""
    class_name: str
    policy: str
    track_id: int
    bbox: BoundingBox


def _names_to_dict(names: Any) -> Dict[int, str]:
    if isinstance(names, dict):
        return {int(k): str(v) for k, v in names.items()}
    if isinstance(names, (list, tuple)):
        return {i: str(v) for i, v in enumerate(names)}
    return {}


def _is_onnx_path(path: Any) -> bool:
    return str(path or "").lower().endswith(".onnx")


class HumanDetector:
    """
    Module phát hiện & theo dõi con người sử dụng YOLO26 và thuật toán ByteTrack.
    Chỉ kích hoạt class 0 (Person) nhằm tối đa hóa hiệu năng và tốc độ xử lý Realtime.
    Tự động kích hoạt GPU CUDA (card rời) nếu có sẵn để giải phóng CPU.
    """
    def __init__(
        self,
        model_path: str = "yolo26n.pt",
        conf_threshold: float = 0.35,
        device: Optional[Union[str, int]] = None,
        analysis_fps: Optional[float] = None,
        class_policies: Optional[Dict[str, str]] = None,
        register_info: bool = True,
        imgsz: Optional[int] = None,
        model_generation: Optional[int] = None,
    ):
        """
        class_policies (G4 P3): {tên lớp: IGNORE | LOG_ONLY | ALERT} cho lớp khác person; lớp không có trong dict = IGNORE.
        register_info=False: không ghi model này vào heartbeat lúc nạp (dùng khi chuẩn bị đổi model, ghi sau khi đổi xong).
        imgsz (G4 E1): kích thước ảnh vào của model tải lên (khối model của Backend), truyền cho track / predict.
        None (model dựng sẵn): để ultralytics dùng mặc định như cũ.
        model_generation (G4 H2): thế hệ model lúc tạo detector; ghi SHA kèm thế hệ để lượt cũ xong muộn không ghi đè.
        """
        self._model_generation = model_generation
        self.model_path = model_path
        self.conf_threshold = conf_threshold
        self.analysis_fps = analysis_fps if analysis_fps is not None else settings.ANALYSIS_MAX_FPS
        self.tracker_config = get_tracker_config_path(self.analysis_fps)
        self.track_buffer = compute_track_buffer(self.analysis_fps)
        
        # Tự động phân bổ thiết bị suy luận (Multi-GPU CUDA round-robin / OpenVINO / MPS / CPU fallback)
        cfg_device = settings.AI_DEVICE
        explicit_cpu = (
            (device is not None and str(device).strip().lower() == "cpu")
            or (device is None and str(cfg_device).strip().lower() == "cpu")
        )
        resolved_dev, cuda_idx = allocate_worker_device(device)
        eff_model_path, resolved_dev = resolve_yolo_model_and_device(
            model_path, resolved_dev, explicit_cpu_requested=explicit_cpu
        )
        self.device = resolved_dev
        if _is_onnx_path(model_path) and not str(self.device).lower().startswith("cuda") and not isinstance(self.device, int):
            # ONNX qua ultralytics chạy bằng ONNX Runtime: chỉ CUDA hoặc CPU (MPS / OpenVINO không áp cho file .onnx)
            self.device = "cpu"

        if cuda_idx is not None and torch.cuda.is_available():
            try:
                gpu_name = torch.cuda.get_device_name(cuda_idx)
            except Exception:
                gpu_name = f"CUDA:{cuda_idx}"
            logger.info(
                f"🚀 [HumanDetector] Phát hiện GPU rời #{cuda_idx}: [{gpu_name}]. Kích hoạt suy luận YOLO26 trên CUDA."
            )
        elif str(self.device).lower().startswith("intel:"):
            logger.info(
                f"🚀 [HumanDetector] Kích hoạt suy luận YOLO26 qua OpenVINO [{self.device}] ({eff_model_path})."
            )
        elif str(self.device).lower() == "mps":
            logger.info("🚀 [HumanDetector] Kích hoạt suy luận YOLO26 trên Apple Silicon MPS.")
        else:
            logger.info("ℹ️ [HumanDetector] Không phát hiện CUDA GPU, sử dụng CPU.")

        self.half = bool(settings.AI_HALF) and supports_fp16_on_device(self.device)
        if self.half:
            logger.info("⚡ [HumanDetector] Kích hoạt chế độ suy luận nửa chính xác (FP16/half) cho YOLO trên GPU.")
        else:
            logger.info("ℹ️ [HumanDetector] Chế độ suy luận FP32 chuẩn cho YOLO (AI_HALF=False).")
        self._precision_kwargs = self._build_precision_kwargs(self.half)
        self.imgsz: Optional[int] = int(imgsz) if imgsz else None
        self._imgsz_kwargs: Dict[str, Any] = {"imgsz": self.imgsz} if self.imgsz else {}

        if eff_model_path != model_path:
            try:
                self.model = YOLO(eff_model_path)
                self.model_path = eff_model_path
            except Exception as ov_err:
                logger.warning(
                    f"⚠️ [HumanDetector] Không thể nạp model OpenVINO '{eff_model_path}': {ov_err}. Fallback về '{model_path}' trên CPU."
                )
                self.device = "cpu"
                self.model = YOLO(model_path)
        else:
            self.model = YOLO(model_path, task="detect") if _is_onnx_path(model_path) else YOLO(model_path)
        self.last_objects: List[DetectedObject] = []
        self._init_class_map(class_policies)
        if register_info:
            self._register_model_info()

    def _init_class_map(self, class_policies: Optional[Dict[str, str]]) -> None:
        """Tìm chỉ số lớp person và các lớp cần đưa vào YOLO (person + lớp không IGNORE)."""
        self.class_names: Dict[int, str] = _names_to_dict(getattr(self.model, "names", None))
        person_ids = [i for i, n in self.class_names.items() if n.strip().lower() == PERSON_CLASS_NAME]
        if person_ids:
            self.person_class_id = person_ids[0]
        elif not self.class_names:
            # Không đọc được names (model giả trong test): giữ hành vi cũ, lớp 0 = person
            self.person_class_id = 0
        else:
            raise ValueError("Model không có lớp 'person'")
        self.set_class_policies(class_policies)

    def set_class_policies(self, class_policies: Optional[Dict[str, str]]) -> None:
        """Đổi chính sách lớp (không cần nạp lại model). person luôn được giữ, không theo chính sách."""
        policies: Dict[str, str] = {}
        for name, policy in (class_policies or {}).items():
            key = str(name).strip().lower()
            pol = str(policy).strip().upper()
            if key and key != PERSON_CLASS_NAME and pol in CLASS_POLICIES:
                policies[key] = pol
        self.class_policies = policies
        extra = sorted(
            i for i, n in self.class_names.items()
            if i != self.person_class_id and policies.get(n.strip().lower(), CLASS_POLICY_IGNORE) != CLASS_POLICY_IGNORE
        )
        self.track_classes: List[int] = [self.person_class_id] + extra

    def policy_for_class_id(self, class_id: int) -> str:
        name = self.class_names.get(class_id, "")
        return self.class_policies.get(name.strip().lower(), CLASS_POLICY_IGNORE)

    def _register_model_info(self):
        """G4: ghi tên / sha256 / định dạng file model vừa nạp (băm một lần, heartbeat chỉ đọc lại)."""
        path = self.model_path
        if not os.path.exists(path):
            # Tên tương đối (vd "yolo26n.pt") do ultralytics tự tìm/tải: lấy đường dẫn thật nó đã nạp
            ckpt = getattr(self.model, "ckpt_path", None) or getattr(self.model, "pt_path", None)
            if ckpt and os.path.exists(str(ckpt)):
                path = str(ckpt)
        try:
            ai_profile.register_model(path, generation=getattr(self, "_model_generation", None))
        except Exception as err:
            logger.warning(f"⚠️ [HumanDetector] Không ghi nhận được thông tin model '{path}': {err}")

    @staticmethod
    def _build_precision_kwargs(half: bool) -> dict:
        """
        Ultralytics >= 8.4 thay 'half' bằng 'quantize' (16 = FP16) và in cảnh báo deprecated MỖI LẦN gọi nếu còn
        truyền 'half' -> ngập terminal vì gọi mỗi khung hình. Bản cũ chưa có 'quantize' thì vẫn dùng 'half'.
        FP32: không truyền gì (mặc định của ultralytics).
        """
        try:
            from ultralytics.cfg import DEFAULT_CFG_DICT
            supports_quantize = "quantize" in DEFAULT_CFG_DICT
        except Exception:
            supports_quantize = False
        if not half:
            return {}
        return {"quantize": 16} if supports_quantize else {"half": True}

    def detect(self, frame: np.ndarray) -> List[Tuple[int, BoundingBox]]:
        """
        Phát hiện người trong ảnh đơn lẻ không qua tracker (stateless detection).
        Không cập nhật trạng thái ByteTrack để không làm bẩn bộ đệm tracker của luồng video.
        """
        if frame is None or frame.size == 0:
            return []

        results = self.model(
            source=frame,
            classes=[self.person_class_id],
            conf=self.conf_threshold,
            device=self.device,
            **self._precision_kwargs,
            **getattr(self, "_imgsz_kwargs", {}),
            verbose=False
        )

        detected_tracks: List[Tuple[int, BoundingBox]] = []
        if not results or len(results) == 0:
            return detected_tracks

        r = results[0]
        boxes = r.boxes
        if boxes is None or len(boxes) == 0:
            return detected_tracks

        for idx, box in enumerate(boxes):
            xyxy = box.xyxy[0].cpu().numpy()
            conf = float(box.conf[0].cpu().numpy()) if box.conf is not None else 1.0
            x1, y1, x2, y2 = float(xyxy[0]), float(xyxy[1]), float(xyxy[2]), float(xyxy[3])
            w, h = x2 - x1, y2 - y1
            if h < 25 or w < 12:
                continue
            aspect_ratio = h / max(1.0, w)
            min_ar = 0.15 if conf >= 0.60 else 0.20
            if aspect_ratio < min_ar or aspect_ratio > 7.0:
                continue
            detected_tracks.append((idx + 1, BoundingBox(x1=x1, y1=y1, x2=x2, y2=y2, confidence=conf)))

        return detected_tracks

    def set_analysis_fps(self, fps: float):
        """Cập nhật FPS phân tích và đồng bộ track_buffer cho ByteTrack (P0-03)"""
        self.analysis_fps = fps
        self.tracker_config = get_tracker_config_path(fps)
        self.track_buffer = compute_track_buffer(fps)
        if hasattr(self.model, "predictor") and self.model.predictor is not None:
            for t in getattr(self.model.predictor, "trackers", []):
                if hasattr(t, "max_frames_lost"):
                    t.max_frames_lost = self.track_buffer
                if hasattr(t, "args") and hasattr(t.args, "track_buffer"):
                    t.args.track_buffer = self.track_buffer

    def reset_tracker(self):
        """Khởi tạo lại trạng thái ByteTrack tracker khi luồng video bị đứt kết nối hoặc chuyển camera"""
        try:
            if hasattr(self.model, "predictor") and self.model.predictor is not None:
                if hasattr(self.model.predictor, "trackers"):
                    self.model.predictor.trackers = []
            logger.info("🔄 [HumanDetector] ByteTrack tracker đã được reset trạng thái thành công.")
        except Exception as e:
            logger.debug(f"[HumanDetector] Không thể reset tracker: {e}")

    def detect_and_track(self, frame: np.ndarray, persist: bool = True) -> List[Tuple[int, BoundingBox]]:
        """
        Thực hiện phát hiện người và gán Track ID liên tục qua các frames.
        Trả về danh sách tuple: [(track_id, BoundingBox), ...]
        """
        if frame is None or frame.size == 0:
            self.last_objects = []
            return []

        # Chạy YOLO26 tracking với person + các lớp không IGNORE (G4 P3); model gốc không có chính sách = chỉ person
        # tracker="bytetrack.yaml" được tích hợp sẵn trong Ultralytics
        track_classes = list(self.track_classes)
        multi_class = len(track_classes) > 1
        objects: List[DetectedObject] = []
        self.last_objects = objects
        results = self.model.track(
            source=frame,
            persist=persist,
            classes=track_classes,
            conf=self.conf_threshold,
            tracker=self.tracker_config,
            device=self.device,
            **self._precision_kwargs,
            **getattr(self, "_imgsz_kwargs", {}),
            verbose=False
        )
        if hasattr(self.model, "predictor") and self.model.predictor is not None:
            for t in getattr(self.model.predictor, "trackers", []):
                if hasattr(t, "max_frames_lost") and t.max_frames_lost != self.track_buffer:
                    t.max_frames_lost = self.track_buffer
                    if hasattr(t, "args"):
                        t.args.track_buffer = self.track_buffer

        detected_tracks: List[Tuple[int, BoundingBox]] = []

        if not results or len(results) == 0:
            return detected_tracks

        r = results[0]
        boxes = r.boxes

        if boxes is None or len(boxes) == 0:
            return detected_tracks

        for box in boxes:
            # Lấy tọa độ (x1, y1, x2, y2)
            xyxy = box.xyxy[0].cpu().numpy()
            conf = float(box.conf[0].cpu().numpy()) if box.conf is not None else 1.0
            
            # Lấy track_id nếu có từ tracker, nếu chưa có (frame đầu) thì gán tạm -1
            track_id = int(box.id[0].cpu().numpy()) if box.id is not None else -1

            # Chỉ đọc lớp khi YOLO được hỏi nhiều lớp: model gốc chỉ có person, giữ y hệt hành vi cũ
            if multi_class and box.cls is not None:
                class_id = int(box.cls[0].cpu().numpy())
                if class_id != self.person_class_id:
                    policy = self.policy_for_class_id(class_id)
                    if policy != CLASS_POLICY_IGNORE:
                        objects.append(DetectedObject(
                            class_name=self.class_names.get(class_id, str(class_id)),
                            policy=policy,
                            track_id=track_id,
                            bbox=BoundingBox(x1=float(xyxy[0]), y1=float(xyxy[1]), x2=float(xyxy[2]), y2=float(xyxy[3]),
                                             confidence=conf),
                        ))
                    continue

            x1 = float(xyxy[0])
            y1 = float(xyxy[1])
            x2 = float(xyxy[2])
            y2 = float(xyxy[3])
            w = x2 - x1
            h = y2 - y1

            # Lọc nhiễu kích thước và tỷ lệ hình học phi thực tế của con người:
            # 1. Kích thước tối thiểu: Người trong camera giám sát tối thiểu 25px chiều cao và 12px chiều rộng
            if h < 25 or w < 12:
                continue

            # 2. Tỷ lệ khung hình (aspect ratio: height / width):
            # Hỗ trợ đầy đủ các tư thế con người: đứng, đi lại, ngồi xổm, cúi người nhặt đồ, bò sát sàn, trượt ngã
            aspect_ratio = h / max(1.0, w)
            # Khi YOLO nhận diện với độ tin cậy cao (>= 0.60), cho phép tỷ lệ dẹt tới 0.15 (người trườn/bò sát đất)
            min_ar = 0.15 if conf >= 0.60 else 0.20
            if aspect_ratio < min_ar or aspect_ratio > 7.0:
                continue

            bbox = BoundingBox(
                x1=x1,
                y1=y1,
                x2=x2,
                y2=y2,
                confidence=conf
            )
            detected_tracks.append((track_id, bbox))

        return detected_tracks
