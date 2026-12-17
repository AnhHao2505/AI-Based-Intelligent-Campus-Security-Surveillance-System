"""
Chống giả mạo khuôn mặt bằng ẢNH IN (Face Anti-Spoofing / Liveness) trên khung hình camera RGB.

Chỉ dùng MiniFASNet (Silent-Face-Anti-Spoofing của Minivision, Apache-2.0): 2 model ONNX 80x80, vùng cắt
2.7x và 4.0x quanh khung mặt. Bắt dấu vết ảnh in (texture, dải màu, tần số). Chỉ đáng tin khi mặt đủ lớn
(FACE_LIVENESS_MODEL_MIN_FACE_PX).
Lớp đo độ màu da (ảnh in đen trắng) đã bỏ (16/12/2026): ở CAM-005 thiếu sáng, mặt thật có độ màu 3.7-5.5, dưới
ngưỡng 6.0, nên người thật bị khoá SPOOF trong khi model chấm họ là thật.

Tiền xử lý giữ đúng repo gốc: ảnh BGR, giá trị 0-255 KHÔNG chuẩn hoá, softmax 3 lớp, lớp 1 = mặt thật,
điểm "thật" = trung bình xác suất lớp 1 của 2 model. File ONNX tạo bằng tools/export_minifasnet_onnx.py.

Kết luận mỗi lần kiểm tra: LIVE / SPOOF / UNKNOWN (không đủ dữ kiện: mặt nhỏ, thiếu model).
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
LIVENESS_MODE_ENFORCE = "enforce"
_VALID_MODES = (LIVENESS_MODE_OFF, LIVENESS_MODE_ENFORCE)

VERDICT_LIVE = "LIVE"
VERDICT_SPOOF = "SPOOF"
VERDICT_UNKNOWN = "UNKNOWN"

REASON_MODEL_SPOOF = "MODEL_SPOOF"
REASON_MODEL_LIVE = "MODEL_LIVE"
REASON_FACE_TOO_SMALL = "FACE_TOO_SMALL"
REASON_NO_MODEL = "NO_MODEL"

_missing_model_warned = False
_missing_model_lock = threading.Lock()


def normalize_liveness_mode(raw: Optional[str]) -> str:
    mode = str(raw or "").strip().lower()
    return mode if mode in _VALID_MODES else LIVENESS_MODE_OFF


@dataclass
class LivenessResult:
    verdict: str
    reason: str
    # Xác suất "mặt thật" trung bình của 2 model MiniFASNet; None = model không chạy
    model_live_score: Optional[float] = None
    elapsed_ms: float = 0.0

    @property
    def is_spoof(self) -> bool:
        return self.verdict == VERDICT_SPOOF

    def short(self) -> str:
        parts = [self.verdict, self.reason]
        if self.model_live_score is not None:
            parts.append(f"thật={self.model_live_score:.2f}")
        return " ".join(parts)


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

    @property
    def model_threshold(self) -> float:
        """Đọc settings mỗi lần chấm: Backend đổi ngưỡng trên màn hình admin có hiệu lực ngay, không cần khởi động lại."""
        if self._model_threshold_override is not None:
            return self._model_threshold_override
        return float(settings.FACE_LIVENESS_MODEL_THRESHOLD)

    @model_threshold.setter
    def model_threshold(self, value: float) -> None:
        self._model_threshold_override = float(value)

    def __init__(
        self,
        model_paths: Optional[Sequence[Tuple[str, float]]] = None,
        device_id: Optional[int] = None,
        prefer_gpu: Optional[bool] = None,
        load_models: bool = True,
    ):
        self.model_min_face_px = int(settings.FACE_LIVENESS_MODEL_MIN_FACE_PX)
        self._model_threshold_override: Optional[float] = None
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
                        "⚠️ [FaceLiveness] Thiếu model MiniFASNet %s -> không kiểm tra được người thật. "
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
            logger.error(f"❌ [FaceLiveness] Lỗi nạp model MiniFASNet: {e} -> không kiểm tra được người thật")
            self._models = []

    # ------------------------------------------------------------------ MiniFASNet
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
        """Kết luận cho nhiều khuôn mặt cùng khung hình: MiniFASNet theo lô cho các mặt đủ lớn."""
        t0 = time.perf_counter()
        results: List[Optional[LivenessResult]] = [None] * len(items)
        pending: List[Tuple[int, Sequence[float]]] = []
        for idx, (bbox_xyxy, _landmarks) in enumerate(items):
            x1, y1, x2, y2 = [float(v) for v in bbox_xyxy[:4]]
            if not self._models:
                results[idx] = LivenessResult(VERDICT_UNKNOWN, REASON_NO_MODEL)
            elif min(x2 - x1, y2 - y1) < self.model_min_face_px:
                results[idx] = LivenessResult(VERDICT_UNKNOWN, REASON_FACE_TOO_SMALL)
            else:
                pending.append((idx, bbox_xyxy))
        scores = self.model_live_scores(frame, [p[1] for p in pending]) if pending else []
        for (idx, _), score in zip(pending, scores):
            if score is None:
                verdict, reason = VERDICT_UNKNOWN, REASON_NO_MODEL
            elif score < self.model_threshold:
                verdict, reason = VERDICT_SPOOF, REASON_MODEL_SPOOF
            else:
                verdict, reason = VERDICT_LIVE, REASON_MODEL_LIVE
            results[idx] = LivenessResult(verdict, reason, score, 0.0)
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
