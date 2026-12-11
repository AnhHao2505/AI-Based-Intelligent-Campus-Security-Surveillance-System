import os
import logging
import threading
import cv2
import numpy as np
from typing import Dict, List, Optional, Tuple, Union

try:
    import onnxruntime as ort
except ImportError:
    ort = None

from ..config import settings
from ..utils.hardware_accel import (
    HARDWARE_ORT_PROVIDERS,
    create_onnx_session,
    ensure_cuda_dlls_loaded as _ensure_cuda_dlls_loaded,
)

logger = logging.getLogger(__name__)

# Tọa độ 5 điểm mốc chuẩn ArcFace trong khung hình 112x112 (Right Eye, Left Eye, Nose, Right Mouth, Left Mouth)
ARCFACE_CANONICAL_5PTS = np.array([
    [38.2946, 51.6963],
    [73.5318, 51.5014],
    [56.0252, 71.7366],
    [41.5493, 92.3655],
    [70.7299, 92.2041]
], dtype=np.float32)

class FaceEmbedder:
    """
    Module trích xuất đặc trưng khuôn mặt (Face Embedding) dạng Vector 512 chiều.
    Sử dụng mô hình Deep Learning chuẩn quốc tế ArcFace ResNet-50 (w600k_r50.onnx).
    Vector được chuẩn hóa L2 (L2-norm = 1.0) phục vụ so khớp Cosine Similarity / pgvector.
    """
    def __init__(
        self,
        model_path: Optional[str] = None,
        embedding_dim: int = 512,
        device_id: Optional[int] = None,
    ):
        self.embedding_dim = embedding_dim
        self.model_path = model_path or settings.MODEL_ARCFACE_PATH
        self.device_id = device_id
        self.session: Optional[any] = None
        self.input_name: Optional[str] = None
        self.output_name: Optional[str] = None
        self._init_session()

    def _init_session(self):
        """Khởi tạo ONNX Runtime InferenceSession cho ArcFace"""
        if not ort:
            logger.warning("⚠️ [FaceEmbedder] onnxruntime chưa được cài đặt, chuyển sang chế độ heuristic fallback.")
            return

        if not os.path.exists(self.model_path):
            logger.info(f"⚠️ [FaceEmbedder] Không tìm thấy file mô hình tại '{self.model_path}', đang tự động tải...")
            self._download_model_if_needed()

        if not os.path.exists(self.model_path):
            logger.warning(f"⚠️ [FaceEmbedder] Không tìm thấy file mô hình ArcFace tại '{self.model_path}', kích hoạt fallback.")
            return

        _ensure_cuda_dlls_loaded()

        try:
            available_providers = ort.get_available_providers()
            prefer_gpu = bool(settings.AI_PREFER_GPU)
            if prefer_gpu and not any(ep in available_providers for ep in HARDWARE_ORT_PROVIDERS):
                self._warn_if_gpu_unused()

            self.session = create_onnx_session(
                model_path=self.model_path,
                prefer_gpu=prefer_gpu,
                device_id=self.device_id,
                component_name="FaceEmbedder",
            )

            self.input_name = self.session.get_inputs()[0].name
            self.output_name = self.session.get_outputs()[0].name
            active_p = self.get_active_provider()
            if any(ep in active_p for ep in HARDWARE_ORT_PROVIDERS):
                logger.info(f"⚡ [FaceEmbedder] Kích hoạt GPU Acceleration qua ONNX {active_p} (device_id={self.device_id})!")
            else:
                logger.info("💻 [FaceEmbedder] Sử dụng ONNX CPUExecutionProvider (CPU fallback).")
            logger.info(f"✅ [FaceEmbedder] Đã nạp thành công mô hình ArcFace ONNX [{self.model_path}] (Active Provider: {active_p})")
        except Exception as e:
            logger.error(f"❌ [FaceEmbedder] Lỗi khi nạp mô hình ArcFace: {e}")
            self.session = None

    @staticmethod
    def _warn_if_gpu_unused():
        """Máy có GPU CUDA (torch thấy) nhưng onnxruntime không có CUDAExecutionProvider -> ArcFace chạy CPU chậm ~7 lần."""
        try:
            import torch
            if not torch.cuda.is_available():
                return
        except Exception:
            return
        logger.warning(
            "⚠️ [FaceEmbedder] Máy có GPU CUDA nhưng onnxruntime đang dùng bản CPU -> ArcFace chạy trên CPU (~100ms/mặt thay vì ~13ms). "
            "Hãy chạy AI Service bằng .venv của ai-service hoặc cài 'onnxruntime-gpu' thay cho 'onnxruntime'."
        )

    def get_active_provider(self) -> str:
        """Trả về ONNX Execution Provider đang chạy thực tế (P2-07)"""
        if self.session and hasattr(self.session, "get_providers"):
            try:
                providers = self.session.get_providers()
                if providers:
                    return str(providers[0])
            except Exception:
                pass
        return "None"

    def _download_model_if_needed(self):
        """Tự động tải file mô hình ArcFace ONNX nếu chưa tồn tại"""
        os.makedirs(os.path.dirname(os.path.abspath(self.model_path)), exist_ok=True)
        url = "https://huggingface.co/public-data/insightface/resolve/main/models/buffalo_l/w600k_r50.onnx"
        try:
            import requests
            logger.info(f"Đang tự động tải mô hình ArcFace ONNX từ '{url}'...")
            resp = requests.get(url, stream=True, timeout=120)
            resp.raise_for_status()
            with open(self.model_path, "wb") as f:
                for chunk in resp.iter_content(chunk_size=1024 * 1024):
                    if chunk:
                        f.write(chunk)
            logger.info(f"✅ Đã tải xong mô hình ArcFace về '{self.model_path}'")
        except Exception as e:
            logger.warning(f"⚠️ Không thể tự động tải mô hình ArcFace: {e}")

    @staticmethod
    def _similarity_lstsq(src: np.ndarray, dst: np.ndarray) -> Optional[np.ndarray]:
        """
        Phép biến đổi tương tự (xoay + co giãn đều + tịnh tiến) bình phương tối thiểu trên CẢ 5 điểm (Umeyama),
        đúng như InsightFace norm_crop. Không dùng RANSAC: với mặt đeo kính / nhìn từ trên xuống, RANSAC hay loại
        bớt điểm mốc (đo thực tế: chỉ giữ 3/5 điểm) -> góc căn lệch, thay đổi theo từng khung hình.
        """
        n = src.shape[0]
        mu_s, mu_d = src.mean(axis=0), dst.mean(axis=0)
        s_c, d_c = src - mu_s, dst - mu_d
        var_s = (s_c ** 2).sum() / n
        if var_s < 1e-9:
            return None
        cov = d_c.T @ s_c / n
        U, D, Vt = np.linalg.svd(cov)
        S = np.eye(2)
        if np.linalg.det(U) * np.linalg.det(Vt) < 0:
            S[1, 1] = -1
        R = U @ S @ Vt
        scale = float((D * np.diag(S)).sum() / var_s)
        t = mu_d - scale * (R @ mu_s)
        return np.hstack([scale * R, t.reshape(2, 1)]).astype(np.float32)

    def align_face(
        self,
        face_image: np.ndarray,
        landmarks: Optional[Union[np.ndarray, List[Tuple[float, float]]]] = None
    ) -> np.ndarray:
        """
        Căn chỉnh khuôn mặt về chuẩn 112x112 bằng 5 điểm mốc (biến đổi tương tự bình phương tối thiểu).
        `landmarks` là toạ độ TRONG `face_image`. Nên truyền ẢNH GỐC (cả khung hình) + điểm mốc tuyệt đối: mẫu
        112x112 của ArcFace rộng hơn khung mặt, cắt sát khung mặt trước rồi mới căn sẽ để lại viền đen (đo thực tế
        ~14% ảnh), thứ ArcFace chưa từng thấy khi huấn luyện.
        Không có landmarks hoặc biến đổi thất bại -> fallback cv2.resize.
        """
        if face_image is None or face_image.size == 0:
            return np.zeros((112, 112, 3), dtype=np.uint8)

        if landmarks is not None and len(landmarks) == 5:
            try:
                pts = np.array(landmarks, dtype=np.float32)
                if pts.shape == (5, 2):
                    M = self._similarity_lstsq(pts, ARCFACE_CANONICAL_5PTS)
                    if M is not None:
                        scale = np.sqrt(M[0, 0]**2 + M[0, 1]**2)
                        # Đảm bảo ma trận không suy biến, phóng đại quá mức hay lật ngược (hỗ trợ ảnh lớn tới 8K)
                        if 0.005 <= scale <= 20.0:
                            return cv2.warpAffine(face_image, M, (112, 112), borderValue=0.0)
            except Exception as ex:
                logger.debug(f"[FaceEmbedder] Không thể warpAffine landmarks: {ex}")

        return cv2.resize(face_image, (112, 112))

    def extract_embedding(
        self,
        face_image: np.ndarray,
        landmarks: Optional[Union[np.ndarray, List[Tuple[float, float]]]] = None
    ) -> List[float]:
        """
        Trích xuất vector 512 chiều chuẩn hóa L2 từ ảnh khuôn mặt (Face Crop).
        """
        if face_image is None or face_image.size == 0:
            return [0.0] * self.embedding_dim

        # 1. Căn chỉnh mặt về chuẩn 112x112
        aligned = self.align_face(face_image, landmarks=landmarks)

        # 2. Xử lý qua Deep Learning ArcFace ONNX nếu session đã sẵn sàng
        if self.session is not None:
            try:
                # ArcFace (InsightFace) yêu cầu RGB, float32, chuẩn hóa (x - 127.5) / 127.5, định dạng NCHW (1, 3, 112, 112)
                if len(aligned.shape) == 2:
                    rgb = cv2.cvtColor(aligned, cv2.COLOR_GRAY2RGB)
                else:
                    rgb = cv2.cvtColor(aligned, cv2.COLOR_BGR2RGB)

                input_blob = (rgb.astype(np.float32) - 127.5) / 127.5
                input_blob = np.transpose(input_blob, (2, 0, 1))[np.newaxis, :]

                # Chạy Inference qua ONNX Runtime
                preds = self.session.run([self.output_name], {self.input_name: input_blob})[0]
                feat = preds[0].flatten()

                # Chuẩn hóa L2 norm (Unit Vector cho Cosine Similarity)
                norm = np.linalg.norm(feat)
                if norm > 1e-6:
                    feat = feat / norm
                else:
                    feat = np.zeros(self.embedding_dim, dtype=np.float32)

                return [round(float(x), 6) for x in feat[:self.embedding_dim]]
            except Exception as e:
                logger.error(f"[FaceEmbedder] Lỗi khi chạy inference ArcFace: {e}, chuyển sang fallback.")

        # 3. Fallback Heuristic DCT (Dự phòng trường hợp thiếu file model)
        return self._extract_fallback_dct(aligned)

    def extract_embeddings_batch(
        self,
        items: List[Tuple[np.ndarray, Optional[Union[np.ndarray, List[Tuple[float, float]]]]]],
    ) -> List[List[float]]:
        """
        Việc #2: trích vector cho NHIỀU khuôn mặt trong một lần chạy ArcFace (model w600k_r50 có chiều batch động).
        items: [(ảnh, landmarks)] như extract_embedding. Không có session / lỗi -> từng mặt qua extract_embedding.
        """
        if not items:
            return []
        if self.session is None or len(items) == 1 or self.__dict__.get("_batch_unsupported"):
            return [self.extract_embedding(img, landmarks=lm) for img, lm in items]
        blobs, valid = [], []
        for idx, (img, lm) in enumerate(items):
            if img is None or img.size == 0:
                continue
            aligned = self.align_face(img, landmarks=lm)
            rgb = cv2.cvtColor(aligned, cv2.COLOR_GRAY2RGB) if len(aligned.shape) == 2 else cv2.cvtColor(aligned, cv2.COLOR_BGR2RGB)
            blobs.append(np.transpose((rgb.astype(np.float32) - 127.5) / 127.5, (2, 0, 1)))
            valid.append(idx)
        out: List[List[float]] = [[0.0] * self.embedding_dim for _ in items]
        if not blobs:
            return out
        try:
            preds = self.session.run([self.output_name], {self.input_name: np.stack(blobs, axis=0)})[0]
        except Exception as e:
            # Một số execution provider (vd DirectML với w600k_r50) không chạy được batch > 1: tắt hẳn chạy theo lô cho
            # session này để không thử lại (và tốn thêm thời gian) ở mọi khung hình.
            self._batch_unsupported = True
            logger.warning(f"[FaceEmbedder] ArcFace không chạy được theo lô trên provider này, chuyển sang từng mặt: {e}")
            return [self.extract_embedding(img, landmarks=lm) for img, lm in items]
        for row, idx in enumerate(valid):
            feat = np.asarray(preds[row]).flatten()
            norm = np.linalg.norm(feat)
            feat = feat / norm if norm > 1e-6 else np.zeros(self.embedding_dim, dtype=np.float32)
            out[idx] = [round(float(x), 6) for x in feat[:self.embedding_dim]]
        return out

    def _extract_fallback_dct(self, aligned: np.ndarray) -> List[float]:
        """Thuật toán dự phòng trích xuất DCT đa phân giải khi không có model ONNX"""
        gray = cv2.cvtColor(aligned, cv2.COLOR_BGR2GRAY) if len(aligned.shape) == 3 else aligned
        h_blocks, w_blocks = 8, 8
        block_h, block_w = 112 // h_blocks, 112 // w_blocks
        
        features = []
        for i in range(h_blocks):
            for j in range(w_blocks):
                block = gray[i * block_h : (i + 1) * block_h, j * block_w : (j + 1) * block_w]
                mean_val = float(np.mean(block))
                std_val = float(np.std(block))
                gx = cv2.Sobel(block, cv2.CV_32F, 1, 0, ksize=3)
                gy = cv2.Sobel(block, cv2.CV_32F, 0, 1, ksize=3)
                mag = np.mean(np.sqrt(gx**2 + gy**2))
                features.extend([mean_val, std_val, float(mag)])

        float_gray = np.float32(gray) / 255.0
        dct = cv2.dct(float_gray)
        dct_flat = dct[:18, :18].flatten()
        features.extend([float(v) for v in dct_flat])
        
        if len(features) < self.embedding_dim:
            features.extend([0.0] * (self.embedding_dim - len(features)))
        else:
            features = features[:self.embedding_dim]

        feat_arr = np.array(features, dtype=np.float32)
        norm = np.linalg.norm(feat_arr)
        if norm > 1e-6:
            feat_arr = feat_arr / norm
        else:
            feat_arr = np.zeros(self.embedding_dim, dtype=np.float32)

        return [round(float(x), 6) for x in feat_arr]


_shared_embedder: Optional[FaceEmbedder] = None
_shared_embedders_by_device: Dict[int, FaceEmbedder] = {}
_shared_embedder_lock = threading.Lock()


def _supports_multi_device_ort() -> bool:
    """Chỉ tách riêng phiên ArcFace theo device_id > 0 khi ONNX Runtime thực sự có provider hỗ trợ device_id (CUDA / DirectML)."""
    if not ort or not bool(settings.AI_PREFER_GPU):
        return False
    try:
        avail = set(ort.get_available_providers() or [])
        return "CUDAExecutionProvider" in avail or "DmlExecutionProvider" in avail
    except Exception:
        return False


def get_shared_face_embedder(device_id: Optional[int] = None) -> FaceEmbedder:
    """
    Pool phiên ArcFace ONNX dùng chung theo từng `device_id` (mặc định GPU/CPU 0).
    - Máy 1 GPU / CPU: toàn bộ camera + API đăng ký dùng chung đúng 1 bản model 174MB.
    - Máy nhiều GPU (có CUDA/DirectML EP): mỗi GPU có đúng 1 phiên ArcFace riêng, chia tải song song.
    - Nếu onnxruntime chỉ có CPU EP dù máy có nhiều GPU PyTorch: tự gộp về pool 0 để không nhân đôi 174MB RAM trên CPU.
    """
    global _shared_embedder
    raw_id = int(device_id) if device_id is not None else 0
    norm_id = raw_id if (raw_id > 0 and _supports_multi_device_ort()) else 0

    if norm_id == 0 and _shared_embedder is not None:
        return _shared_embedder
    if norm_id != 0 and norm_id in _shared_embedders_by_device:
        return _shared_embedders_by_device[norm_id]

    with _shared_embedder_lock:
        if norm_id == 0:
            if _shared_embedder is None:
                _shared_embedder = FaceEmbedder(embedding_dim=512, device_id=None)
            return _shared_embedder
        if norm_id not in _shared_embedders_by_device:
            _shared_embedders_by_device[norm_id] = FaceEmbedder(
                embedding_dim=512,
                device_id=norm_id,
            )
        return _shared_embedders_by_device[norm_id]
