import logging
import os
import torch
from typing import List, Tuple, Optional, Union
import numpy as np
from ultralytics import YOLO, YOLOWorld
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

ANIMAL_CLASS_NAMES = {
    14: "bird",
    15: "cat",
    16: "dog",
    17: "horse",
    18: "sheep",
    19: "cow",
    20: "elephant",
    21: "bear",
    22: "zebra",
    23: "giraffe",
    77: "teddy bear",
}

ANIMAL_CLASS_LABELS_VI = {
    14: "Chim",
    15: "Mèo",
    16: "Chó",
    17: "Ngựa",
    18: "Cừu",
    19: "Bò",
    20: "Voi",
    21: "Gấu / Đồ thú",
    22: "Ngựa vằn",
    23: "Hươu cao cổ",
    77: "Thú nhồi bông / Hoá trang",
}


class HumanDetector:
    """
    Module phát hiện & theo dõi con người và động vật sử dụng YOLO26 và thuật toán ByteTrack.
    Hỗ trợ class 0 (Person) và các class động vật COCO (tùy chọn bật/tắt qua cấu hình).
    Tự động kích hoạt GPU CUDA (card rời) nếu có sẵn để giải phóng CPU.
    """
    def __init__(
        self,
        model_path: str = "yolo26n.pt",
        conf_threshold: float = 0.35,
        device: Optional[Union[str, int]] = None,
        analysis_fps: Optional[float] = None,
        enable_animals: Optional[bool] = None,
        animal_classes: Optional[List[int]] = None,
        animal_conf_threshold: Optional[float] = None,
    ):
        self.model_path = model_path
        self.conf_threshold = conf_threshold
        self.enable_animals = (
            enable_animals if enable_animals is not None
            else bool(getattr(settings, "ANIMAL_DETECTION_ENABLED", True))
        )
        raw_animal_classes = (
            animal_classes if animal_classes is not None
            else list(getattr(settings, "YOLO_ANIMAL_CLASSES", [14, 15, 16, 17, 18, 19, 21, 77]))
        )
        self.animal_classes = [int(c) for c in raw_animal_classes if int(c) != 0]
        self.animal_conf_threshold = (
            animal_conf_threshold if animal_conf_threshold is not None
            else float(getattr(settings, "ANIMAL_DETECTION_CONFIDENCE", 0.25))
        )
        self.active_classes = [0] + (self.animal_classes if self.enable_animals else [])
        self.yolo_base_conf = (
            min(self.conf_threshold, self.animal_conf_threshold)
            if self.enable_animals and self.animal_classes
            else self.conf_threshold
        )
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

        if eff_model_path != model_path:
            try:
                self.model = self._load_yolo_model(eff_model_path)
                self.model_path = eff_model_path
            except Exception as ov_err:
                logger.warning(
                    f"⚠️ [HumanDetector] Không thể nạp model OpenVINO '{eff_model_path}': {ov_err}. Fallback về '{model_path}' trên CPU."
                )
                self.device = "cpu"
                self.model = self._load_yolo_model(model_path)
        else:
            self.model = self._load_yolo_model(model_path)
        self._register_model_info()

    def _load_yolo_model(self, path: str):
        """Nạp YOLO chuẩn hoặc YOLOWorld (open-vocabulary ['person', 'animal']) nếu tên model chứa 'world'."""
        if "world" in os.path.basename(str(path)).lower():
            model = YOLOWorld(path)
            vocab = list(getattr(settings, "YOLO_OPEN_VOCAB_CLASSES", ["person", "animal"]))
            if not self.enable_animals:
                vocab = ["person"]
            model.set_classes(vocab)
            self.active_classes = list(range(len(vocab)))
            logger.info(f"🌍 [HumanDetector] Kích hoạt YOLOWorld open-vocabulary với classes={vocab}.")
            return model
        return YOLO(path)

    def _register_model_info(self):
        """G4: ghi tên / sha256 / định dạng file model vừa nạp (băm một lần, heartbeat chỉ đọc lại)."""
        path = self.model_path
        if not os.path.exists(path):
            # Tên tương đối (vd "yolo26n.pt") do ultralytics tự tìm/tải: lấy đường dẫn thật nó đã nạp
            ckpt = getattr(self.model, "ckpt_path", None) or getattr(self.model, "pt_path", None)
            if ckpt and os.path.exists(str(ckpt)):
                path = str(ckpt)
        try:
            ai_profile.register_model(path)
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

    def _parse_yolo_boxes(self, boxes, with_track_id: bool) -> List[Tuple[int, BoundingBox]]:
        """Phân tích kết quả YOLO boxes theo từng class (person vs animal) và lọc nhiễu hình học."""
        detected: List[Tuple[int, BoundingBox]] = []
        if boxes is None or len(boxes) == 0:
            return detected

        for idx, box in enumerate(boxes):
            xyxy = box.xyxy[0].cpu().numpy()
            conf = float(box.conf[0].cpu().numpy()) if box.conf is not None else 1.0
            cls_id = int(box.cls[0].cpu().numpy()) if getattr(box, "cls", None) is not None else 0

            x1, y1, x2, y2 = float(xyxy[0]), float(xyxy[1]), float(xyxy[2]), float(xyxy[3])
            w, h = x2 - x1, y2 - y1

            if cls_id == 0:
                if conf < self.conf_threshold:
                    continue
                if h < 25 or w < 12:
                    continue
                aspect_ratio = h / max(1.0, w)
                min_ar = 0.15 if conf >= 0.60 else 0.20
                if aspect_ratio < min_ar or aspect_ratio > 7.0:
                    continue
                object_type = "person"
                class_name = "person"
            else:
                if conf < self.animal_conf_threshold:
                    continue
                # Động vật có thể nhỏ hơn người (mèo/chim) và chiều ngang lớn hơn chiều cao
                if h < 16 or w < 16:
                    continue
                object_type = "animal"
                class_name = ANIMAL_CLASS_NAMES.get(cls_id, f"animal_{cls_id}")

            if with_track_id:
                track_id = int(box.id[0].cpu().numpy()) if box.id is not None else -1
            else:
                track_id = idx + 1

            detected.append((
                track_id,
                BoundingBox(
                    x1=x1,
                    y1=y1,
                    x2=x2,
                    y2=y2,
                    confidence=conf,
                    class_id=cls_id,
                    class_name=class_name,
                    object_type=object_type,
                ),
            ))
        return detected

    def detect(self, frame: np.ndarray) -> List[Tuple[int, BoundingBox]]:
        """
        Phát hiện người/động vật trong ảnh đơn lẻ không qua tracker (stateless detection).
        Không cập nhật trạng thái ByteTrack để không làm bẩn bộ đệm tracker của luồng video.
        """
        if frame is None or frame.size == 0:
            return []

        results = self.model(
            source=frame,
            classes=self.active_classes,
            conf=self.yolo_base_conf,
            agnostic_nms=len(self.active_classes) > 1,
            device=self.device,
            **self._precision_kwargs,
            verbose=False
        )

        if not results or len(results) == 0:
            return []

        return self._parse_yolo_boxes(results[0].boxes, with_track_id=False)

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
            return []

        # Chạy YOLO26 tracking với person + animal classes (nếu bật)
        # tracker="bytetrack.yaml" được tích hợp sẵn trong Ultralytics
        results = self.model.track(
            source=frame,
            persist=persist,
            classes=self.active_classes,
            conf=self.yolo_base_conf,
            agnostic_nms=len(self.active_classes) > 1,
            tracker=self.tracker_config,
            device=self.device,
            **self._precision_kwargs,
            verbose=False
        )
        if hasattr(self.model, "predictor") and self.model.predictor is not None:
            for t in getattr(self.model.predictor, "trackers", []):
                if hasattr(t, "max_frames_lost") and t.max_frames_lost != self.track_buffer:
                    t.max_frames_lost = self.track_buffer
                    if hasattr(t, "args"):
                        t.args.track_buffer = self.track_buffer

        if not results or len(results) == 0:
            return []

        return self._parse_yolo_boxes(results[0].boxes, with_track_id=True)
