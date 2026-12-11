import time
import logging
import numpy as np
from typing import Optional

logger = logging.getLogger(__name__)


def warmup_pipeline_models(pipeline) -> bool:
    """
    Khởi động (warm-up) trước các model deep learning (YOLO, SCRFD, ArcFace)
    ngay khi khởi động AI Service bằng dummy input, loại bỏ độ trễ giật lag (frame age spike)
    cho những frame đầu tiên của camera (P1-06).
    """
    if pipeline is None:
        return False

    t_start = time.perf_counter()
    warmed_count = 0

    dummy_frame = np.zeros((640, 640, 3), dtype=np.uint8)
    dummy_face_crop = np.zeros((112, 112, 3), dtype=np.uint8)

    # 1. Warm-up YOLO26 Human Detector
    detector = getattr(pipeline, "human_detector", None) or getattr(pipeline, "detector", None)
    if detector:
        try:
            if hasattr(detector, "detect_and_track"):
                detector.detect_and_track(dummy_frame)
            elif hasattr(detector, "model") and detector.model:
                detector.model.predict(dummy_frame, verbose=False)
            warmed_count += 1
        except Exception as e:
            logger.warning(f"⚠️ [Warmup] Lỗi khi warm-up YOLO model: {e}")

    # 2. Warm-up SCRFD Face Detector
    face_detector = getattr(pipeline, "face_detector", None)
    if face_detector:
        try:
            if hasattr(face_detector, "detect_in_image"):
                face_detector.detect_in_image(dummy_frame)
                # Làm nóng đúng kích thước input cố định mà crop người dùng khi chạy thật
                fixed = int(getattr(face_detector, "fixed_input_size", 0) or 0)
                if fixed > 0:
                    face_detector.detect_in_image(np.zeros((fixed // 2, fixed // 2, 3), dtype=np.uint8))
            elif hasattr(face_detector, "detect"):
                face_detector.detect(dummy_frame)
            warmed_count += 1
        except Exception as e:
            logger.warning(f"⚠️ [Warmup] Lỗi khi warm-up FaceDetector (SCRFD): {e}")

    # 3. Warm-up ArcFace Face Embedder
    # VideoPipeline giữ embedder trong face_matcher.embedder (không có thuộc tính face_embedder riêng).
    # Lần chạy đầu của ONNX CUDA mất ~1s (khởi tạo cuDNN) -> phải warm-up để lần nhận diện đầu tiên không bị trễ.
    face_embedder = getattr(pipeline, "face_embedder", None)
    if face_embedder is None:
        face_matcher = getattr(pipeline, "face_matcher", None)
        face_embedder = getattr(face_matcher, "embedder", None) if face_matcher else None
    if face_embedder:
        try:
            if hasattr(face_embedder, "extract_embedding"):
                face_embedder.extract_embedding(dummy_face_crop)
            elif hasattr(face_embedder, "get_embedding"):
                face_embedder.get_embedding(dummy_face_crop)
            warmed_count += 1
        except Exception as e:
            logger.warning(f"⚠️ [Warmup] Lỗi khi warm-up ArcFace FaceEmbedder: {e}")

    # 4. Warm-up MiniFASNet (chống giả mạo bằng ảnh in), chỉ khi đã nạp model
    face_liveness = getattr(pipeline, "face_liveness", None)
    if face_liveness is not None and getattr(face_liveness, "model_ready", False):
        try:
            face_liveness.warmup()
            warmed_count += 1
        except Exception as e:
            logger.warning(f"⚠️ [Warmup] Lỗi khi warm-up FaceLiveness (MiniFASNet): {e}")

    elapsed_ms = (time.perf_counter() - t_start) * 1000.0
    logger.info(f"🔥 [ModelWarmup] Đã hoàn thành warm-up {warmed_count} mô hình AI ({elapsed_ms:.1f}ms).")
    return True
