"""
Chống giả mạo khuôn mặt bằng ẢNH IN (Face Anti-Spoofing / Liveness) trên khung hình camera RGB.

Hai lớp, chạy SAU khi ArcFace đã khớp ra danh tính (giả mạo chỉ có lợi khi muốn được nhận là người có quyền):

  Lớp A - màu (không cần model): cảnh có màu nhưng vùng da trên mặt gần như xám -> ảnh in đen trắng.
          Chỉ là thống kê trung bình nên chạy được cả khi mặt nhỏ (~32 px). Cả khung hình xám (camera hồng ngoại
          ban đêm) -> bỏ qua, không kết luận.
  Lớp B - MiniFASNet (Silent-Face-Anti-Spoofing của Minivision, Apache-2.0): 2 model ONNX 80x80, vùng cắt
          2.7x và 4.0x quanh khung mặt. Bắt dấu vết ảnh in (texture, dải màu, tần số) cho cả ảnh in màu.
          Chỉ đáng tin khi mặt đủ lớn (FACE_LIVENESS_MODEL_MIN_FACE_PX).

Tiền xử lý của lớp B giữ đúng repo gốc: ảnh BGR, giá trị 0-255 KHÔNG chuẩn hoá, softmax 3 lớp, lớp 1 = mặt thật,
điểm "thật" = trung bình xác suất lớp 1 của 2 model. File ONNX tạo bằng tools/export_minifasnet_onnx.py.

Kết luận mỗi lần kiểm tra: LIVE / SPOOF / UNKNOWN (không đủ dữ kiện: mặt nhỏ, khung hình xám, thiếu model).
Lớp A không bao giờ kết luận LIVE (ảnh in màu vẫn có màu da), chỉ có thể kết luận SPOOF.
"""
import logging
import os
import threading
import time
from dataclasses import dataclass
from typing import List, Optional, Sequence, Tuple

import cv2
import numpy as np

from ..config import settings

logger = logging.getLogger(__name__)

LIVENESS_MODE_OFF = "off"
LIVENESS_MODE_SHADOW = "shadow"
LIVENESS_MODE_ENFORCE = "enforce"
_VALID_MODES = (LIVENESS_MODE_OFF, LIVENESS_MODE_SHADOW, LIVENESS_MODE_ENFORCE)

VERDICT_LIVE = "LIVE"
VERDICT_SPOOF = "SPOOF"
VERDICT_UNKNOWN = "UNKNOWN"

REASON_GRAYSCALE_PRINT = "GRAYSCALE_PRINT"
REASON_MODEL_SPOOF = "MODEL_SPOOF"
REASON_MODEL_LIVE = "MODEL_LIVE"
REASON_FACE_TOO_SMALL = "FACE_TOO_SMALL"
REASON_NO_MODEL = "NO_MODEL"

# Cạnh dài khung hình được thu về trước khi đo màu của cảnh (chỉ cần giá trị trung bình)
_SCENE_SAMPLE_MAX_DIM = 160
# Vùng da phải còn ít nhất bấy nhiêu điểm ảnh sau khi bỏ điểm quá tối / cháy sáng thì mới đo màu
_MIN_SKIN_PIXELS = 40
_SKIN_L_MIN = 30
_SKIN_L_MAX = 240

_missing_model_warned = False
_missing_model_lock = threading.Lock()


def normalize_liveness_mode(raw: Optional[str]) -> str:
    mode = str(raw or "").strip().lower()
    return mode if mode in _VALID_MODES else LIVENESS_MODE_OFF


@dataclass
class LivenessResult:
    verdict: str
    reason: str
    # Độ bão hoà màu trung bình (Lab, 8-bit) của vùng da trên mặt và của toàn cảnh; None = không đo được
    face_chroma: Optional[float] = None
    scene_chroma: Optional[float] = None
    # Xác suất "mặt thật" trung bình của 2 model MiniFASNet; None = model không chạy
    model_live_score: Optional[float] = None
    elapsed_ms: float = 0.0

    @property
    def is_spoof(self) -> bool:
        return self.verdict == VERDICT_SPOOF

    def short(self) -> str:
        parts = [self.verdict, self.reason]
        if self.face_chroma is not None:
            parts.append(f"mặt={self.face_chroma:.1f}")
        if self.scene_chroma is not None:
            parts.append(f"cảnh={self.scene_chroma:.1f}")
        if self.model_live_score is not None:
            parts.append(f"thật={self.model_live_score:.2f}")
        return " ".join(parts)


def _mean_chroma(bgr: np.ndarray, mask_by_luminance: bool) -> Tuple[Optional[float], int]:
    """Độ bão hoà màu trung bình sqrt(a*^2 + b*^2) trong Lab 8-bit (a, b lệch 128). Trả (giá trị, số điểm ảnh)."""
    if bgr is None or bgr.size == 0 or bgr.ndim != 3 or bgr.shape[2] != 3:
        return None, 0
    lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB)
    a = lab[:, :, 1].astype(np.float32) - 128.0
    b = lab[:, :, 2].astype(np.float32) - 128.0
    chroma = np.sqrt(a * a + b * b)
    if mask_by_luminance:
        l_ch = lab[:, :, 0]
        mask = (l_ch >= _SKIN_L_MIN) & (l_ch <= _SKIN_L_MAX)
        count = int(mask.sum())
        if count == 0:
            return None, 0
        return float(chroma[mask].mean()), count
    return float(chroma.mean()), int(chroma.size)


def scene_chroma(frame: np.ndarray) -> Optional[float]:
    """Độ bão hoà màu trung bình của toàn khung hình (thu nhỏ trước cho nhanh)."""
    if frame is None or frame.size == 0 or frame.ndim != 3:
        return None
    h, w = frame.shape[:2]
    scale = _SCENE_SAMPLE_MAX_DIM / float(max(h, w))
    small = cv2.resize(frame, (max(1, int(w * scale)), max(1, int(h * scale))), interpolation=cv2.INTER_AREA) if scale < 1.0 else frame
    value, _ = _mean_chroma(small, mask_by_luminance=False)
    return value


def skin_region(frame: np.ndarray, bbox_xyxy: Sequence[float],
                landmarks: Optional[Sequence[Sequence[float]]]) -> Optional[np.ndarray]:
    """
    Vùng da giữa mặt (má + mũi), tránh tóc, lông mày và nền:
    - Có 5 điểm mốc: ngang từ mắt trái tới mắt phải, dọc từ ngang mắt (lùi xuống 1/4 khoảng mắt-miệng) tới ngang miệng.
    - Không có: 50% giữa khung mặt theo chiều ngang, từ 35% tới 80% chiều cao.
    """
    if frame is None or frame.size == 0:
        return None
    fh, fw = frame.shape[:2]
    x1, y1, x2, y2 = [float(v) for v in bbox_xyxy[:4]]
    if landmarks is not None and len(landmarks) >= 5:
        pts = np.asarray(landmarks[:5], dtype=np.float32)
        eyes, mouth = pts[0:2], pts[3:5]
        eye_y = float(eyes[:, 1].mean())
        mouth_y = float(mouth[:, 1].mean())
        rx1, rx2 = float(eyes[:, 0].min()), float(eyes[:, 0].max())
        ry1 = eye_y + 0.25 * (mouth_y - eye_y)
        ry2 = mouth_y
    else:
        bw, bh = x2 - x1, y2 - y1
        rx1, rx2 = x1 + 0.25 * bw, x2 - 0.25 * bw
        ry1, ry2 = y1 + 0.35 * bh, y1 + 0.80 * bh
    ix1, iy1 = max(0, int(round(rx1))), max(0, int(round(ry1)))
    ix2, iy2 = min(fw, int(round(rx2))), min(fh, int(round(ry2)))
    if ix2 - ix1 < 3 or iy2 - iy1 < 3:
        return None
    return frame[iy1:iy2, ix1:ix2]


def silent_face_crop_box(src_w: int, src_h: int, bbox_xywh: Sequence[float], scale: float) -> Tuple[int, int, int, int]:
    """
    Vùng cắt quanh khung mặt theo đúng CropImage._get_new_box của Silent-Face-Anti-Spoofing:
    phóng khung theo scale (bị giới hạn bởi kích thước ảnh), dịch vào trong ảnh nếu tràn. Trả (x1, y1, x2, y2) bao gồm cả x2, y2.
    """
    x, y, box_w, box_h = [float(v) for v in bbox_xywh]
    box_w = max(box_w, 1.0)
    box_h = max(box_h, 1.0)
    scale = min((src_h - 1) / box_h, min((src_w - 1) / box_w, scale))
    new_w, new_h = box_w * scale, box_h * scale
    cx, cy = box_w / 2 + x, box_h / 2 + y
    lx, ly = cx - new_w / 2, cy - new_h / 2
    rx, ry = cx + new_w / 2, cy + new_h / 2
    if lx < 0:
        rx -= lx
        lx = 0
    if ly < 0:
        ry -= ly
        ly = 0
    if rx > src_w - 1:
        lx -= rx - src_w + 1
        rx = src_w - 1
    if ry > src_h - 1:
        ly -= ry - src_h + 1
        ry = src_h - 1
    return int(lx), int(ly), int(rx), int(ry)


def _softmax(logits: np.ndarray) -> np.ndarray:
    z = logits - np.max(logits, axis=-1, keepdims=True)
    e = np.exp(z)
    return e / np.sum(e, axis=-1, keepdims=True)


class FaceLivenessChecker:
    """Kiểm tra mặt thật / ảnh in cho 1 khuôn mặt đã phát hiện trên khung hình gốc."""

    def __init__(
        self,
        model_paths: Optional[Sequence[Tuple[str, float]]] = None,
        device_id: Optional[int] = None,
        prefer_gpu: Optional[bool] = None,
        load_models: bool = True,
    ):
        self.color_min_face_px = int(settings.FACE_LIVENESS_COLOR_MIN_FACE_PX)
        self.scene_min_chroma = float(settings.FACE_LIVENESS_SCENE_MIN_CHROMA)
        self.face_max_chroma = float(settings.FACE_LIVENESS_GRAY_FACE_MAX_CHROMA)
        self.model_min_face_px = int(settings.FACE_LIVENESS_MODEL_MIN_FACE_PX)
        self.model_threshold = float(settings.FACE_LIVENESS_MODEL_THRESHOLD)
        self.device_id = device_id
        self.prefer_gpu = bool(settings.AI_PREFER_GPU) if prefer_gpu is None else bool(prefer_gpu)
        if model_paths is None:
            model_paths = [
                (settings.MODEL_LIVENESS_V2_PATH, 2.7),
                (settings.MODEL_LIVENESS_V1SE_PATH, 4.0),
            ]
        self.model_paths: List[Tuple[str, float]] = [(str(p), float(s)) for p, s in model_paths]
        # (session, input_name, scale)
        self._models: List[Tuple[object, str, float]] = []
        if load_models:
            self._load_models()

    @property
    def model_ready(self) -> bool:
        return bool(self._models)

    def _load_models(self) -> None:
        global _missing_model_warned
        missing = [p for p, _ in self.model_paths if not os.path.exists(p)]
        if missing:
            with _missing_model_lock:
                if not _missing_model_warned:
                    _missing_model_warned = True
                    logger.warning(
                        "⚠️ [FaceLiveness] Thiếu model MiniFASNet %s -> chỉ chạy lớp kiểm tra màu (ảnh in đen trắng). "
                        "Tạo model: python tools/export_minifasnet_onnx.py (trong thư mục ai-service)",
                        ", ".join(missing),
                    )
            return
        try:
            from ..utils.hardware_accel import get_or_create_shared_onnx_session
            models = []
            for path, scale in self.model_paths:
                sess = get_or_create_shared_onnx_session(
                    model_path=path,
                    prefer_gpu=self.prefer_gpu,
                    device_id=self.device_id,
                    component_name="FaceLiveness",
                )
                models.append((sess, sess.get_inputs()[0].name, scale))
            self._models = models
            provider = "None"
            try:
                provider = str(models[0][0].get_providers()[0])
            except Exception:
                pass
            logger.info(f"✅ [FaceLiveness] Đã nạp {len(models)} model MiniFASNet (Active Provider: {provider})")
        except Exception as e:
            logger.error(f"❌ [FaceLiveness] Lỗi nạp model MiniFASNet: {e} -> chỉ chạy lớp kiểm tra màu")
            self._models = []

    # ------------------------------------------------------------------ lớp A
    def check_color(self, frame: np.ndarray, bbox_xyxy: Sequence[float],
                    landmarks: Optional[Sequence[Sequence[float]]] = None,
                    scene_value: Optional[float] = None) -> Tuple[Optional[bool], Optional[float], Optional[float]]:
        """
        Trả (là_ảnh_in_xám, độ màu mặt, độ màu cảnh). là_ảnh_in_xám = None khi không kết luận được
        (mặt nhỏ, khung hình xám / hồng ngoại, vùng da quá tối hoặc cháy sáng).
        """
        x1, y1, x2, y2 = [float(v) for v in bbox_xyxy[:4]]
        scene_value = scene_chroma(frame) if scene_value is None else scene_value
        if min(x2 - x1, y2 - y1) < self.color_min_face_px:
            return None, None, scene_value
        region = skin_region(frame, bbox_xyxy, landmarks)
        face_value, count = _mean_chroma(region, mask_by_luminance=True) if region is not None else (None, 0)
        if face_value is None or count < _MIN_SKIN_PIXELS:
            return None, face_value, scene_value
        if scene_value is None or scene_value < self.scene_min_chroma:
            # Cả cảnh gần như không có màu (hồng ngoại ban đêm / camera đen trắng): không phân biệt được bằng màu
            return None, face_value, scene_value
        return face_value < self.face_max_chroma, face_value, scene_value

    # ------------------------------------------------------------------ lớp B
    def model_live_score(self, frame: np.ndarray, bbox_xyxy: Sequence[float]) -> Optional[float]:
        """Xác suất mặt thật trung bình của các model MiniFASNet; None nếu không có model hoặc lỗi."""
        if not self._models or frame is None or frame.size == 0:
            return None
        src_h, src_w = frame.shape[:2]
        x1, y1, x2, y2 = [float(v) for v in bbox_xyxy[:4]]
        xywh = (x1, y1, x2 - x1 + 1, y2 - y1 + 1)
        total = 0.0
        try:
            for sess, input_name, scale in self._models:
                lx, ly, rx, ry = silent_face_crop_box(src_w, src_h, xywh, scale)
                patch = frame[ly:ry + 1, lx:rx + 1]
                if patch.size == 0:
                    return None
                patch = cv2.resize(patch, (80, 80))
                blob = patch.astype(np.float32).transpose(2, 0, 1)[None]
                logits = np.asarray(sess.run(None, {input_name: blob})[0], dtype=np.float32).reshape(1, -1)
                probs = _softmax(logits)[0]
                total += float(probs[1]) if probs.shape[0] > 1 else 0.0
        except Exception as e:
            logger.debug(f"[FaceLiveness] Lỗi chạy MiniFASNet: {e}")
            return None
        return total / len(self._models)

    def model_live_scores(self, frame: np.ndarray, boxes: Sequence[Sequence[float]]) -> List[Optional[float]]:
        """
        Việc #2: điểm mặt thật cho NHIỀU khuôn mặt. Model có chiều batch động (export bằng
        tools/export_minifasnet_onnx.py bản mới) -> một lần chạy mỗi model cho cả lô; model batch = 1 (bản export cũ)
        -> chạy từng mặt như model_live_score.
        """
        if not boxes:
            return []
        if len(boxes) == 1 or not self._models or not all(self._session_batches(sess) for sess, _, _ in self._models):
            return [self.model_live_score(frame, b) for b in boxes]
        if frame is None or frame.size == 0:
            return [None] * len(boxes)
        src_h, src_w = frame.shape[:2]
        totals = np.zeros(len(boxes), dtype=np.float64)
        try:
            for sess, input_name, scale in self._models:
                patches = []
                for b in boxes:
                    x1, y1, x2, y2 = [float(v) for v in b[:4]]
                    lx, ly, rx, ry = silent_face_crop_box(src_w, src_h, (x1, y1, x2 - x1 + 1, y2 - y1 + 1), scale)
                    patch = frame[ly:ry + 1, lx:rx + 1]
                    if patch.size == 0:
                        return [self.model_live_score(frame, bb) for bb in boxes]
                    patches.append(cv2.resize(patch, (80, 80)).astype(np.float32).transpose(2, 0, 1))
                logits = np.asarray(sess.run(None, {input_name: np.stack(patches, axis=0)})[0], dtype=np.float32)
                probs = _softmax(logits.reshape(len(boxes), -1))
                totals += probs[:, 1] if probs.shape[1] > 1 else 0.0
        except Exception as e:
            logger.debug(f"[FaceLiveness] MiniFASNet theo lô lỗi ({e}), chạy từng mặt")
            return [self.model_live_score(frame, b) for b in boxes]
        return [float(t / len(self._models)) for t in totals]

    @staticmethod
    def _session_batches(sess) -> bool:
        """Session ONNX nhận batch > 1 (chiều 0 của input không cố định = 1)."""
        try:
            dim0 = sess.get_inputs()[0].shape[0]
        except Exception:
            return False
        return not (isinstance(dim0, int) and dim0 == 1)

    # ------------------------------------------------------------------ tổng hợp
    def check(self, frame: np.ndarray, bbox_xyxy: Sequence[float],
              landmarks: Optional[Sequence[Sequence[float]]] = None) -> LivenessResult:
        return self.check_many(frame, [(bbox_xyxy, landmarks)])[0]

    def check_many(self, frame: np.ndarray,
                   items: Sequence[Tuple[Sequence[float], Optional[Sequence[Sequence[float]]]]]) -> List[LivenessResult]:
        """Kết luận cho nhiều khuôn mặt cùng khung hình: lớp màu từng mặt, MiniFASNet theo lô cho các mặt đủ lớn."""
        t0 = time.perf_counter()
        results: List[Optional[LivenessResult]] = [None] * len(items)
        pending: List[Tuple[int, Sequence[float], Optional[float], Optional[float]]] = []
        for idx, (bbox_xyxy, landmarks) in enumerate(items):
            is_gray, face_c, scene_c = self.check_color(frame, bbox_xyxy, landmarks)
            if is_gray:
                results[idx] = LivenessResult(VERDICT_SPOOF, REASON_GRAYSCALE_PRINT, face_c, scene_c, None, 0.0)
                continue
            x1, y1, x2, y2 = [float(v) for v in bbox_xyxy[:4]]
            if not self._models:
                results[idx] = LivenessResult(VERDICT_UNKNOWN, REASON_NO_MODEL, face_c, scene_c, None, 0.0)
            elif min(x2 - x1, y2 - y1) < self.model_min_face_px:
                results[idx] = LivenessResult(VERDICT_UNKNOWN, REASON_FACE_TOO_SMALL, face_c, scene_c, None, 0.0)
            else:
                pending.append((idx, bbox_xyxy, face_c, scene_c))
        scores = self.model_live_scores(frame, [p[1] for p in pending]) if pending else []
        for (idx, _, face_c, scene_c), score in zip(pending, scores):
            if score is None:
                verdict, reason = VERDICT_UNKNOWN, REASON_NO_MODEL
            elif score < self.model_threshold:
                verdict, reason = VERDICT_SPOOF, REASON_MODEL_SPOOF
            else:
                verdict, reason = VERDICT_LIVE, REASON_MODEL_LIVE
            results[idx] = LivenessResult(verdict, reason, face_c, scene_c, score, 0.0)
        per_face_ms = (time.perf_counter() - t0) * 1000.0 / max(1, len(items))
        for r in results:
            r.elapsed_ms = per_face_ms
        return results  # type: ignore[return-value]

    def warmup(self) -> None:
        if not self._models:
            return
        dummy = np.zeros((240, 240, 3), dtype=np.uint8)
        self.model_live_score(dummy, (80, 80, 160, 160))


def create_face_liveness_checker(device_id: Optional[int] = None) -> Optional[FaceLivenessChecker]:
    """Tạo checker theo FACE_LIVENESS_MODE; mode off -> None (không nạp model)."""
    if normalize_liveness_mode(settings.FACE_LIVENESS_MODE) == LIVENESS_MODE_OFF:
        return None
    try:
        return FaceLivenessChecker(device_id=device_id)
    except Exception as e:
        logger.error(f"❌ [FaceLiveness] Không khởi tạo được: {e}")
        return None
