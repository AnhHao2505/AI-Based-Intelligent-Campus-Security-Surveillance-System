import logging
import os
import torch
from typing import Any, Dict, List, NamedTuple, Tuple, Optional, Union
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

# G4 P3: chính sách cho từng lớp KHÁC person của model (person luôn đi luồng hiện tại)
CLASS_POLICY_IGNORE = "IGNORE"
CLASS_POLICY_LOG_ONLY = "LOG_ONLY"
CLASS_POLICY_ALERT = "ALERT"
CLASS_POLICIES = (CLASS_POLICY_IGNORE, CLASS_POLICY_LOG_ONLY, CLASS_POLICY_ALERT)
PERSON_CLASS_NAME = "person"
ANIMAL_CLASS_NAMES = frozenset({
    "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "teddy bear",
    "animal",  # Lớp tổng quát của YOLOWorld
})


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
    Module phát hiện & theo dõi con người và động vật sử dụng YOLO26 và thuật toán ByteTrack.
    Chọn lớp person và các lớp theo chính sách dựa trên tên trong metadata của model.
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
        *,
        animal_conf_threshold: Optional[float] = None,
    ):
        """
        class_policies (G4 P3): {tên lớp: IGNORE | LOG_ONLY | ALERT} cho lớp khác person.
        Mặc định ALERT cho lớp động vật, IGNORE cho các lớp khác.
        register_info=False: không ghi model này vào heartbeat lúc nạp (dùng khi chuẩn bị đổi model, ghi sau khi đổi xong).
        imgsz (G4 E1): kích thước ảnh vào của model tải lên (khối model của Backend), truyền cho track / predict.
        None (model dựng sẵn): để ultralytics dùng mặc định như cũ.
        model_generation (G4 H2): thế hệ model lúc tạo detector; ghi SHA kèm thế hệ để lượt cũ xong muộn không ghi đè.
        """
        self._model_generation = model_generation
        self.model_path = model_path
        self.conf_threshold = conf_threshold
        self.animal_conf_threshold = animal_conf_threshold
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
        self.last_objects: List[DetectedObject] = []
        self._init_class_map(class_policies)
        if register_info:
            self._register_model_info()

    @property
    def animal_conf_threshold(self) -> float:
        # Detector đang chạy và detector chờ thay model đều đọc ngưỡng runtime mới nhất.
        if self._animal_conf_threshold is not None:
            return self._animal_conf_threshold
        return settings.ANIMAL_DETECTION_CONFIDENCE

    @animal_conf_threshold.setter
    def animal_conf_threshold(self, value: Optional[float]) -> None:
        self._animal_conf_threshold = value

    def _init_class_map(self, class_policies: Optional[Dict[str, str]]) -> None:
        """Tìm chỉ số lớp person và các lớp cần đưa vào YOLO (person + lớp không IGNORE)."""
        names = _names_to_dict(getattr(self.model, "names", None))
        self.class_names = {i: name.strip().lower() for i, name in names.items()}
        self.person_class_id = next((i for i, name in self.class_names.items() if name == PERSON_CLASS_NAME), None)
        if self.person_class_id is None:
            raise ValueError("Model không có lớp 'person'")
        self.set_class_policies(class_policies)

    def set_class_policies(self, class_policies: Optional[Dict[str, str]]) -> None:
        """Đổi chính sách lớp (không cần nạp lại model). person luôn được giữ, không theo chính sách."""
        policies = {name: CLASS_POLICY_ALERT for name in ANIMAL_CLASS_NAMES}
        min_conf: Dict[str, float] = {}
        for name, policy in (class_policies or {}).items():
            key = str(name).strip().lower()
            conf = None
            if isinstance(policy, dict):
                # Lớp có ngưỡng riêng (Admin chỉnh trên trang Quản lý model AI)
                conf = policy.get("min_conf")
                policy = policy.get("action")
            pol = str(policy).strip().upper()
            if key and key != PERSON_CLASS_NAME and pol in CLASS_POLICIES:
                policies[key] = pol
                try:
                    if conf is not None and 0.0 < float(conf) <= 1.0:
                        min_conf[key] = float(conf)
                except (TypeError, ValueError):
                    pass
        self.class_policies = policies
        self.class_min_conf = min_conf
        self.track_classes = [self.person_class_id] + sorted(
            i for i in self.class_names if self.policy_for_class_id(i) != CLASS_POLICY_IGNORE
        )

    def policy_for_class_id(self, class_id: int) -> str:
        return self.class_policies.get(self.class_names.get(class_id, ""), CLASS_POLICY_IGNORE)

    def class_conf_threshold(self, class_name: str) -> float:
        """Ngưỡng của một lớp khác person: ngưỡng riêng nếu có, không thì ngưỡng động vật / ngưỡng chung như cũ."""
        own = getattr(self, "class_min_conf", {}).get(class_name)
        if own is not None:
            return own
        return self.animal_conf_threshold if class_name in ANIMAL_CLASS_NAMES else self.conf_threshold

    def _base_confidence(self, classes: List[int]) -> float:
        # YOLO chỉ nhận một conf: chạy với ngưỡng nhỏ nhất của các lớp được chọn, rồi lọc lại từng lớp ở _parse_yolo_boxes
        thresholds = [self.conf_threshold] + [
            self.class_conf_threshold(self.class_names[i]) for i in classes if i != self.person_class_id
        ]
        return min(thresholds)

    def _load_yolo_model(self, path: str):
        """Nạp YOLO chuẩn hoặc YOLOWorld (open-vocabulary ['person', 'animal']) nếu tên model chứa 'world'."""
        if "world" in os.path.basename(str(path)).lower():
            model = YOLOWorld(path)
            vocab = list(settings.YOLO_OPEN_VOCAB_CLASSES)
            model.set_classes(vocab)
            logger.info(f"🌍 [HumanDetector] Kích hoạt YOLOWorld open-vocabulary với classes={vocab}.")
            return model
        return YOLO(path, task="detect") if _is_onnx_path(path) else YOLO(path)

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

    @staticmethod
    def _is_animal_head_on_person(animal_box: BoundingBox, person_box: BoundingBox) -> bool:
        """
        Phát hiện trường hợp hộp 'animal' thực chất là mặt nạ/đầu thú đội lên cổ/vai của hộp 'person'
        (cận cảnh camera chỉ thấy vai + mặt nạ) hoặc trùm ở phần đầu của người đang nằm.
        """
        pw = max(1.0, person_box.width)
        ph = max(1.0, person_box.height)
        aw = max(1.0, animal_box.width)
        ah = max(1.0, animal_box.height)

        a_cx = (animal_box.x1 + animal_box.x2) / 2.0
        if (
            (person_box.x1 + 0.08 * pw) <= a_cx <= (person_box.x2 - 0.08 * pw)
            and animal_box.y1 < person_box.y1
            and (person_box.y1 - 0.12 * ah) <= animal_box.y2 <= (person_box.y1 + 0.55 * ph)
            and aw <= pw * 1.10
            and ah <= max(ph * 1.35, 220.0)
        ):
            return True

        if pw > ph and aw <= pw * 0.65 and ah <= ph * 0.85:
            ix1 = max(animal_box.x1, person_box.x1)
            iy1 = max(animal_box.y1, person_box.y1)
            ix2 = min(animal_box.x2, person_box.x2)
            iy2 = min(animal_box.y2, person_box.y2)
            iw, ih = max(0.0, ix2 - ix1), max(0.0, iy2 - iy1)
            inter = iw * ih
            if (inter / max(1.0, animal_box.area)) >= 0.15 and (ih / ah) >= 0.50:
                return True
        return False

    def _parse_yolo_boxes(self, boxes, with_track_id: bool) -> List[Tuple[int, BoundingBox]]:
        """Lọc theo tên lớp, chính sách và ngưỡng nhận diện của từng nhóm."""
        detected: List[Tuple[int, BoundingBox]] = []
        if boxes is None or len(boxes) == 0:
            return detected

        # Lưu các vùng YOLO nghi là người trong cùng khung hình (kể cả conf trung bình >= 0.25)
        # để tránh nhận nhầm người đang cúi/nằm thành động vật ở cùng vị trí.
        person_candidates: List[Tuple[BoundingBox, float]] = []
        raw_items = []
        for idx, box in enumerate(boxes):
            if getattr(box, "cls", None) is None:
                continue
            xyxy = box.xyxy[0].cpu().numpy()
            conf = float(box.conf[0].cpu().numpy()) if box.conf is not None else 1.0
            cls_id = int(box.cls[0].cpu().numpy())
            class_name = self.class_names.get(cls_id, "")
            x1, y1, x2, y2 = float(xyxy[0]), float(xyxy[1]), float(xyxy[2]), float(xyxy[3])
            w, h = x2 - x1, y2 - y1
            if class_name == PERSON_CLASS_NAME and w >= 12 and h >= 16 and conf >= min(self.conf_threshold, 0.25):
                person_candidates.append((BoundingBox(x1=x1, y1=y1, x2=x2, y2=y2, confidence=conf), conf))
            raw_items.append((idx, box, cls_id, class_name, x1, y1, x2, y2, w, h, conf))

        emitted_persons: List[BoundingBox] = []
        animal_rows = []
        for idx, box, cls_id, class_name, x1, y1, x2, y2, w, h, conf in raw_items:
            if class_name == PERSON_CLASS_NAME:
                object_type = "person"
            elif self.policy_for_class_id(cls_id) == CLASS_POLICY_IGNORE:
                continue
            else:
                object_type = "animal" if class_name in ANIMAL_CLASS_NAMES else "object"

            if object_type == "person":
                if conf < self.conf_threshold:
                    continue
                if h < 16 or w < 12:
                    continue
                aspect_ratio = h / max(1.0, w)
                if aspect_ratio < 0.08 or aspect_ratio > 7.0:
                    continue
            elif object_type == "animal":
                if conf < self.class_conf_threshold(class_name):
                    continue
                # Động vật có thể nhỏ hơn người (mèo/chim) và chiều ngang lớn hơn chiều cao
                if h < 16 or w < 16:
                    continue
                animal_rows.append((idx, box, cls_id, class_name, x1, y1, x2, y2, conf))
                continue
            elif conf < self.class_conf_threshold(class_name):
                continue

            track_id = (int(box.id[0].cpu().numpy()) if box.id is not None else -1) if with_track_id else (idx + 1)
            bbox_obj = BoundingBox(
                x1=x1,
                y1=y1,
                x2=x2,
                y2=y2,
                confidence=conf,
                class_id=cls_id,
                class_name=class_name,
                object_type=object_type,
            )
            if object_type == "person":
                emitted_persons.append(bbox_obj)
            detected.append((track_id, bbox_obj))

        for idx, box, cls_id, class_name, x1, y1, x2, y2, conf in animal_rows:
            cand_box = BoundingBox(x1=x1, y1=y1, x2=x2, y2=y2, confidence=conf)
            masked_owner = next(
                (pb for pb in emitted_persons if self._is_animal_head_on_person(cand_box, pb)),
                None,
            )
            if masked_owner is not None:
                masked_owner.x1 = min(masked_owner.x1, cand_box.x1)
                masked_owner.y1 = min(masked_owner.y1, cand_box.y1)
                masked_owner.x2 = max(masked_owner.x2, cand_box.x2)
                masked_owner.y2 = max(masked_owner.y2, cand_box.y2)
                continue
            if any(
                cand_box.iou(p_box) >= 0.30 and (p_conf >= self.conf_threshold or conf < p_conf + 0.20)
                for p_box, p_conf in person_candidates
            ):
                continue
            track_id = (int(box.id[0].cpu().numpy()) if box.id is not None else -1) if with_track_id else (idx + 1)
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
                    object_type="animal",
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

        # Ảnh lẻ chạy luồng người và động vật ALERT của #385.
        classes = [self.person_class_id] + [
            i for i in self.track_classes
            if self.class_names[i] in ANIMAL_CLASS_NAMES and self.policy_for_class_id(i) == CLASS_POLICY_ALERT
        ]
        results = self.model(
            source=frame,
            classes=classes,
            conf=self._base_confidence(classes),
            agnostic_nms=len(classes) > 1,
            device=self.device,
            **self._precision_kwargs,
            **getattr(self, "_imgsz_kwargs", {}),
            verbose=False
        )

        if not results or len(results) == 0:
            return []

        return [
            (tid, bbox) for tid, bbox in self._parse_yolo_boxes(results[0].boxes, with_track_id=False)
            if bbox.class_id in classes
        ]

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
        Trả track của người và động vật ALERT cho luồng ROI.
        Ghi các lớp khác person có chính sách LOG_ONLY hoặc ALERT vào last_objects.
        """
        if frame is None or frame.size == 0:
            self.last_objects = []
            return []

        classes = self.track_classes
        self.last_objects = []
        results = self.model.track(
            source=frame,
            persist=persist,
            classes=classes,
            conf=self._base_confidence(classes),
            agnostic_nms=len(classes) > 1,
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

        if not results or len(results) == 0:
            return []

        tracks: List[Tuple[int, BoundingBox]] = []
        for track_id, bbox in self._parse_yolo_boxes(results[0].boxes, with_track_id=True):
            if bbox.object_type == "person":
                tracks.append((track_id, bbox))
                continue
            policy = self.policy_for_class_id(bbox.class_id)
            self.last_objects.append(DetectedObject(bbox.class_name, policy, track_id, bbox))
            if bbox.object_type == "animal" and policy == CLASS_POLICY_ALERT:
                tracks.append((track_id, bbox))
        return tracks
