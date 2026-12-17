import os
import logging
from typing import Callable, Optional, List, Tuple
import cv2
import numpy as np

from ..config import settings
from ..utils.hardware_accel import (
    create_onnx_session,
    ensure_cuda_dlls_loaded,
    get_or_create_shared_onnx_session,
)

ensure_cuda_dlls_loaded()

import onnxruntime as ort

from .entity import BoundingBox, FaceDetectionResult

logger = logging.getLogger(__name__)

# Mã lỗi cố định khi ảnh đăng ký không có khuôn mặt: HTTP 400 process-registration (khoá errorCode trong body) và
# RPC EXTRACT_FACE_EMBEDDING (errorCode trong reply). Backend đọc mã này trước, câu chữ chỉ là dự phòng.
ERR_NO_FACE_DETECTED = "ERR_NO_FACE_DETECTED"


def _center_inside(face: FaceDetectionResult, other: FaceDetectionResult) -> bool:
    """Tâm bbox của face nằm trong bbox của other."""
    cx = (face.bbox.x1 + face.bbox.x2) / 2.0
    cy = (face.bbox.y1 + face.bbox.y2) / 2.0
    return other.bbox.x1 <= cx <= other.bbox.x2 and other.bbox.y1 <= cy <= other.bbox.y2


def detect_registration_faces(
    detector,
    image: np.ndarray,
    registration_max_dim: Optional[int],
    count_max_dim: Optional[int],
) -> Tuple[List[FaceDetectionResult], int]:
    """
    Phát hiện mặt cho luồng đăng ký / gắn ảnh (POST /api/v1/faces/process-registration và RPC EXTRACT_FACE_EMBEDDING).
    KHÔNG dùng cho khung hình camera trực tiếp (luồng đó đi detect_best_face_in_crop).

    1) Mặt chính: phát hiện trên ảnh thu về cạnh dài registration_max_dim (như trước, tránh bẫy mặt to của SCRFD).
    2) Đếm mặt: nếu bước 1 đã thu nhỏ ảnh và count_max_dim > registration_max_dim, chạy thêm 1 lượt ở cạnh dài
       min(cạnh ảnh gốc, count_max_dim) để bắt mặt phụ nhỏ bị mất khi thu nhỏ (mặt còn dưới ~14 px sau khi thu về 640).
       Mặt của lượt này chỉ được cộng thêm khi không trùng mặt nào của bước 1 (tâm mặt này không nằm trong mặt kia và
       ngược lại). Lượt này chỉ dùng để đếm: không bao giờ biến ảnh "không có mặt" thành có mặt, không đổi mặt chính.

    Trả (mặt của bước 1 sắp theo điểm giảm dần, tổng số mặt). count_max_dim <= 0 / None -> chỉ bước 1 (hành vi cũ).
    """
    faces = detector.detect_in_image(image, max_dim=registration_max_dim)
    faces = sorted(faces, key=lambda f: f.score, reverse=True)
    if not faces or image is None or image.size == 0:
        return faces, len(faces)

    long_side = max(image.shape[:2])
    reg = int(registration_max_dim or 0)
    count_dim = int(count_max_dim or 0)
    if reg <= 0 or long_side <= reg or count_dim <= reg:
        return faces, len(faces)

    count_faces = detector.detect_in_image(image, max_dim=min(long_side, count_dim))
    extra = [
        f for f in count_faces
        if not any(_center_inside(f, p) or _center_inside(p, f) for p in faces)
    ]
    if extra:
        logger.info(
            "Đăng ký khuôn mặt: lượt đếm ở %dpx thấy thêm %d mặt nhỏ ngoài %d mặt ở %dpx",
            min(long_side, count_dim), len(extra), len(faces), reg,
        )
    return faces, len(faces) + len(extra)


class FaceDetector:
    """
    Module phát hiện khuôn mặt sử dụng mô hình InsightFace SCRFD-2.5G.
    Hỗ trợ nhận diện khuôn mặt cả trên toàn khung hình và crop từ BBox của người.
    """
    def __init__(
        self,
        model_path: Optional[str] = None,
        score_threshold: Optional[float] = None,
        nms_threshold: Optional[float] = None,
        upscale_threshold: Optional[int] = None,
        max_dim: Optional[int] = None,
        use_cuda: Optional[bool] = None,
        fixed_input_size: Optional[int] = None,
        registration_max_dim: Optional[int] = None,
        device_id: Optional[int] = None,
        share_session: bool = True
    ):
        # Mặc định sử dụng SCRFD-2.5G
        default_model = settings.MODEL_FACE_DETECTOR_PATH
        self.model_path = model_path or default_model
        self.score_threshold = score_threshold if score_threshold is not None else settings.DEFAULT_FACE_CONFIDENCE
        self.nms_threshold = nms_threshold if nms_threshold is not None else settings.DEFAULT_FACE_NMS_THRESHOLD
        self.upscale_threshold = upscale_threshold if upscale_threshold is not None else settings.FACE_CROP_UPSCALE_THRESHOLD
        self.max_dim = max_dim if max_dim is not None else int(settings.FACE_CROP_MAX_DIM)
        raw_reg_max = registration_max_dim if registration_max_dim is not None else settings.FACE_REGISTRATION_MAX_DIM
        self.registration_max_dim = int(raw_reg_max) if raw_reg_max is not None else 640
        self.use_cuda = bool(settings.AI_PREFER_GPU) if use_cuda is None else bool(use_cuda)
        self.device_id = device_id
        self.share_session = bool(share_session)
        # ONNX Runtime CUDA lập lại kế hoạch tính toán mỗi khi kích thước input đổi (~50ms/lần thay vì ~10ms).
        # Crop người mỗi frame một cỡ -> đệm mọi ảnh vừa khung về đúng 1 kích thước vuông cố định.
        # Ảnh lớn hơn khung (vd ảnh đăng ký toàn khung hình) giữ đường cũ, không thu nhỏ để khỏi mất mặt nhỏ. 0 = tắt.
        raw_fixed = fixed_input_size if fixed_input_size is not None else int(settings.FACE_DETECT_FIXED_INPUT)
        self.fixed_input_size = int(np.ceil(raw_fixed / 32.0) * 32) if raw_fixed and raw_fixed > 0 else 0

        self.backend = "scrfd"
        self.session = None   # Dành cho SCRFD ONNX Runtime
        
        # Cấu hình SCRFD Feature Pyramid Strides & Anchor Centers Cache
        self._feat_stride_fpn = [8, 16, 32]
        self._fmc = 3
        self._num_anchors = 2
        self.center_cache = {}
        
        self._init_detector()

    def _download_scrfd_if_needed(self):
        """Tự động tải mô hình SCRFD-2.5G ONNX nếu chưa có sẵn"""
        if os.path.exists(self.model_path):
            return
        os.makedirs(os.path.dirname(os.path.abspath(self.model_path)), exist_ok=True)
        url = "https://huggingface.co/OwlMaster/AllFilesRope/resolve/main/scrfd_2.5g_bnkps.onnx"
        try:
            import requests
            logger.info(f"Đang tự động tải mô hình SCRFD-2.5G ONNX từ '{url}'...")
            resp = requests.get(url, stream=True, timeout=120)
            resp.raise_for_status()
            with open(self.model_path, "wb") as f:
                for chunk in resp.iter_content(chunk_size=1024 * 1024):
                    if chunk:
                        f.write(chunk)
            logger.info(f"✅ Đã tải xong mô hình SCRFD về '{self.model_path}'")
        except Exception as e:
            logger.warning(f"⚠️ Không thể tự động tải mô hình SCRFD: {e}")

    def _init_detector(self):
        # Khởi tạo mô hình SCRFD-2.5G qua ONNX Runtime (dùng chung session theo model + thiết bị)
        self.backend = "scrfd"
        if not os.path.exists(self.model_path):
            self._download_scrfd_if_needed()
            
        if not os.path.exists(self.model_path):
            raise FileNotFoundError(f"Không tìm thấy mô hình SCRFD tại: {self.model_path}")

        if self.share_session:
            self.session = get_or_create_shared_onnx_session(
                model_path=self.model_path,
                prefer_gpu=self.use_cuda,
                device_id=self.device_id,
                component_name="FaceDetector",
            )
        else:
            self.session = create_onnx_session(
                model_path=self.model_path,
                prefer_gpu=self.use_cuda,
                device_id=self.device_id,
                component_name="FaceDetector",
            )
        self.input_name = self.session.get_inputs()[0].name
        self.output_names = [o.name for o in self.session.get_outputs()]
        active_p = self.get_active_provider()
        logger.info(
            f"✅ [FaceDetector] Đã sẵn sàng mô hình SCRFD ONNX [{self.model_path}] "
            f"(Active Provider: {active_p}, shared={self.share_session})"
        )

    def get_active_provider(self) -> str:
        """Trả về ONNX Execution Provider đang chạy thực tế của SCRFD."""
        if self.session and hasattr(self.session, "get_providers"):
            try:
                providers = self.session.get_providers()
                if providers:
                    return str(providers[0])
            except Exception:
                pass
        return "None"

    def _get_anchor_centers(self, height: int, width: int, stride: int) -> np.ndarray:
        key = (height, width, stride)
        if key in self.center_cache:
            return self.center_cache[key]
            
        anchor_centers = np.stack(np.mgrid[:height, :width][::-1], axis=-1).astype(np.float32)
        anchor_centers = (anchor_centers * stride).reshape((-1, 2))
        if self._num_anchors > 1:
            anchor_centers = np.stack([anchor_centers] * self._num_anchors, axis=1).reshape((-1, 2))
            
        if len(self.center_cache) < 100:
            self.center_cache[key] = anchor_centers
        return anchor_centers

    @staticmethod
    def _nms_keep(bboxes: np.ndarray, scores: np.ndarray, score_threshold: float, nms_threshold: float) -> np.ndarray:
        """NMS cho bbox dạng [x1, y1, x2, y2]. cv2.dnn.NMSBoxes đòi [x, y, w, h] nên phải đổi trước,
        nếu không IoU bị tính sai và hai mặt đứng sát nhau bị gộp thành một."""
        xywh = np.column_stack([
            bboxes[:, 0], bboxes[:, 1], bboxes[:, 2] - bboxes[:, 0], bboxes[:, 3] - bboxes[:, 1]
        ])
        keep = cv2.dnn.NMSBoxes(xywh.tolist(), scores.tolist(), score_threshold, nms_threshold)
        return np.asarray(keep, dtype=int).flatten()

    def _detect_scrfd(self, image: np.ndarray, offset_xy: Tuple[int, int] = (0, 0)) -> List[FaceDetectionResult]:
        h, w = image.shape[:2]
        fixed = self.fixed_input_size
        if fixed and w <= fixed and h <= fixed:
            pad_w = pad_h = fixed
        else:
            pad_w = int(np.ceil(w / 32.0) * 32)
            pad_h = int(np.ceil(h / 32.0) * 32)

        if pad_w == w and pad_h == h:
            padded_img = image
        else:
            padded_img = np.zeros((pad_h, pad_w, 3), dtype=np.uint8)
            padded_img[:h, :w, :] = image

        blob = cv2.dnn.blobFromImage(
            padded_img,
            1.0 / 128.0,
            (pad_w, pad_h),
            (127.5, 127.5, 127.5),
            swapRB=True
        )
        net_outs = self.session.run(self.output_names, {self.input_name: blob})

        scores_list = []
        bboxes_list = []
        kpss_list = []

        for idx, stride in enumerate(self._feat_stride_fpn):
            score = net_outs[idx]
            bbox = net_outs[idx + self._fmc] * stride
            kps = net_outs[idx + self._fmc * 2] * stride

            sh = pad_h // stride
            sw = pad_w // stride
            anchor_centers = self._get_anchor_centers(sh, sw, stride)

            pos_inds = np.where(score >= self.score_threshold)[0]
            if len(pos_inds) > 0:
                # Decode bbox: [x1, y1, x2, y2]
                x1 = anchor_centers[:, 0] - bbox[:, 0]
                y1 = anchor_centers[:, 1] - bbox[:, 1]
                x2 = anchor_centers[:, 0] + bbox[:, 2]
                y2 = anchor_centers[:, 1] + bbox[:, 3]
                decoded_boxes = np.stack([x1, y1, x2, y2], axis=-1)

                # Decode keypoints: 5 points (x, y)
                preds = []
                for k in range(0, kps.shape[1], 2):
                    preds.append(anchor_centers[:, k % 2] + kps[:, k])
                    preds.append(anchor_centers[:, (k % 2) + 1] + kps[:, k + 1])
                decoded_kps = np.stack(preds, axis=-1)

                scores_list.append(score[pos_inds])
                bboxes_list.append(decoded_boxes[pos_inds])
                kpss_list.append(decoded_kps[pos_inds])

        if len(scores_list) == 0:
            return []

        scores = np.vstack(scores_list).ravel()
        bboxes = np.vstack(bboxes_list)
        kpss = np.vstack(kpss_list).reshape((-1, 5, 2))

        keep = self._nms_keep(bboxes, scores, self.score_threshold, self.nms_threshold)
        if len(keep) == 0:
            return []

        off_x, off_y = offset_xy
        results = []

        for k in keep:
            box = bboxes[k]
            score_val = float(scores[k])
            
            # Giới hạn bounding box trong kích thước ảnh gốc trước padding
            x1 = float(np.clip(box[0], 0, w)) + off_x
            y1 = float(np.clip(box[1], 0, h)) + off_y
            x2 = float(np.clip(box[2], 0, w)) + off_x
            y2 = float(np.clip(box[3], 0, h)) + off_y

            raw_landmarks = kpss[k]
            landmarks = [
                (float(np.clip(pt[0], 0, w)) + off_x, float(np.clip(pt[1], 0, h)) + off_y)
                for pt in raw_landmarks
            ]

            results.append(
                FaceDetectionResult(
                    bbox=BoundingBox(x1=x1, y1=y1, x2=x2, y2=y2, confidence=score_val),
                    score=score_val,
                    landmarks=landmarks
                )
            )

        return results

    def detect_in_image(
        self,
        image: np.ndarray,
        offset_xy: Tuple[int, int] = (0, 0),
        max_dim: Optional[int] = None
    ) -> List[FaceDetectionResult]:
        """
        Phát hiện các khuôn mặt trong ảnh/vùng crop.
        offset_xy: Tọa độ gốc (x_offset, y_offset) nếu truyền vào ảnh con đã crop để ánh xạ về frame gốc.
        max_dim: Nếu được chỉ định (> 0) và ảnh có cạnh dài > max_dim, tự động thu nhỏ ảnh về cạnh dài max_dim
                 (giữ nguyên tỉ lệ khung hình) trước khi phát hiện khuôn mặt, sau đó quy đổi ngược toạ độ
                 BoundingBox và 5 điểm mốc (landmarks) về hệ toạ độ ảnh gốc.
        """
        if image is None or image.size == 0:
            return []

        h, w = image.shape[:2]
        if w < 10 or h < 10:
            return []

        # Tự động thu nhỏ ảnh nếu max_dim được chỉ định và cạnh dài vượt ngưỡng
        if max_dim is not None and max_dim > 0 and max(h, w) > max_dim:
            scale = float(max_dim) / float(max(h, w))
            new_w = max(10, int(round(w * scale)))
            new_h = max(10, int(round(h * scale)))
            scale_x = float(new_w) / float(w)
            scale_y = float(new_h) / float(h)
            resized_img = cv2.resize(image, (new_w, new_h), interpolation=cv2.INTER_AREA)

            detected_faces = self.detect_in_image(resized_img, offset_xy=(0, 0), max_dim=None)
            if not detected_faces:
                return []

            off_x, off_y = offset_xy
            scaled_faces = []
            for face in detected_faces:
                orig_bbox = BoundingBox(
                    x1=min(max(0.0, face.bbox.x1 / scale_x), float(w)) + off_x,
                    y1=min(max(0.0, face.bbox.y1 / scale_y), float(h)) + off_y,
                    x2=min(max(0.0, face.bbox.x2 / scale_x), float(w)) + off_x,
                    y2=min(max(0.0, face.bbox.y2 / scale_y), float(h)) + off_y,
                    confidence=face.score,
                )
                orig_landmarks = None
                if face.landmarks:
                    orig_landmarks = []
                    for lx, ly in face.landmarks:
                        orig_landmarks.append((
                            min(max(0.0, lx / scale_x), float(w)) + off_x,
                            min(max(0.0, ly / scale_y), float(h)) + off_y,
                        ))
                scaled_faces.append(
                    FaceDetectionResult(
                        bbox=orig_bbox,
                        score=face.score,
                        landmarks=orig_landmarks
                    )
                )
            return scaled_faces

        if self.session is None:
            return []

        return self._detect_scrfd(image, offset_xy=offset_xy)

    @staticmethod
    def _map_face_to_frame(
        face: FaceDetectionResult, scale_x: float, scale_y: float, offset_xy: Tuple[int, int]
    ) -> FaceDetectionResult:
        """Quy đổi bbox + landmarks của mặt phát hiện trên crop đã đổi cỡ về toạ độ khung hình gốc."""
        off_x, off_y = offset_xy
        landmarks = [((lx / scale_x) + off_x, (ly / scale_y) + off_y) for lx, ly in (face.landmarks or [])]
        return FaceDetectionResult(
            bbox=BoundingBox(
                x1=(face.bbox.x1 / scale_x) + off_x,
                y1=(face.bbox.y1 / scale_y) + off_y,
                x2=(face.bbox.x2 / scale_x) + off_x,
                y2=(face.bbox.y2 / scale_y) + off_y,
                confidence=face.score
            ),
            score=face.score,
            landmarks=landmarks
        )

    def crop_scale(self, w: int, h: int) -> float:
        """
        Hệ số đổi cỡ vùng crop trước khi đưa vào SCRFD:
        - Crop nhỏ (cạnh ngắn < upscale_threshold): phóng to để bắt được mặt ở xa.
        - Crop lớn (cạnh dài > max_dim): thu nhỏ để tối ưu tốc độ.
        Không phóng to quá max_dim ở cạnh dài: crop thấp-rộng (người ngồi / ở xa) phóng cạnh ngắn lên 160 sẽ thành
        ~500px, vượt khung cố định của SCRFD -> rơi về input đổi cỡ, làm chậm cả các lần gọi khác (~50ms thay vì ~10ms).
        """
        scale = 1.0
        if min(h, w) < self.upscale_threshold:
            scale = float(self.upscale_threshold) / float(min(h, w))
        elif self.max_dim > 0 and max(h, w) > self.max_dim:
            scale = float(self.max_dim) / float(max(h, w))
        if self.max_dim > 0 and max(h, w) * scale > self.max_dim:
            scale = float(self.max_dim) / float(max(h, w))
        return scale

    def detect_faces_in_region(
        self,
        frame: np.ndarray,
        box_xyxy: Tuple[int, int, int, int],
        scale: float,
    ) -> List[FaceDetectionResult]:
        """
        Việc #1: phát hiện MỌI khuôn mặt trong một vùng của khung hình (vùng gộp của nhiều người đứng gần nhau), đổi cỡ
        theo `scale` (do pipeline chọn = hệ số của crop cần phóng to nhất, để không mất độ phân giải). Toạ độ trả về là
        toạ độ khung hình gốc.
        """
        x1, y1, x2, y2 = [int(v) for v in box_xyxy]
        region = frame[max(0, y1):y2, max(0, x1):x2]
        if region is None or region.size == 0:
            return []
        h, w = region.shape[:2]
        if w < 10 or h < 10:
            return []
        offset = (max(0, x1), max(0, y1))
        if abs(scale - 1.0) < 1e-6:
            return self.detect_in_image(region, offset_xy=offset)
        new_w = max(10, int(round(w * scale)))
        new_h = max(10, int(round(h * scale)))
        interp = cv2.INTER_LINEAR if scale > 1.0 else cv2.INTER_AREA
        resized = cv2.resize(region, (new_w, new_h), interpolation=interp)
        faces = self.detect_in_image(resized, offset_xy=(0, 0))
        sx, sy = float(new_w) / float(w), float(new_h) / float(h)
        return [self._map_face_to_frame(f, sx, sy, offset) for f in faces]

    def detect_best_face_in_crop(
        self,
        crop: np.ndarray,
        offset_xy: Tuple[int, int],
        face_filter: Optional[Callable[[FaceDetectionResult], bool]] = None
    ) -> Optional[FaceDetectionResult]:
        """
        Tìm khuôn mặt có độ tin cậy cao nhất trong vùng crop của người.
        - Crop nhỏ (cạnh ngắn < upscale_threshold): phóng to để bắt được mặt ở xa.
        - Crop lớn (cạnh dài > max_dim): thu nhỏ trước khi phát hiện mặt để tối ưu tốc độ.
        Tọa độ bbox + landmarks luôn quy đổi về khung hình gốc; ArcFace vẫn trích xuất mặt từ frame gốc.
        - face_filter (tuỳ chọn): chỉ xét các mặt (toạ độ khung hình gốc) mà hàm trả True. Dùng khi vùng quét của người
          này chứa cả mặt người khác đứng chồng lên (mặt người khác rõ hơn sẽ bị chọn nhầm nếu chỉ lấy điểm cao nhất).
        """
        if crop is None or crop.size == 0:
            return None

        h, w = crop.shape[:2]
        if w < 10 or h < 10:
            return None

        scale = self.crop_scale(w, h)

        if scale == 1.0:
            faces = self.detect_in_image(crop, offset_xy=offset_xy)
            if face_filter is not None and faces:
                faces = [f for f in faces if face_filter(f)]
            if not faces:
                return None
            faces.sort(key=lambda f: f.score, reverse=True)
            return faces[0]

        new_w = max(10, int(round(w * scale)))
        new_h = max(10, int(round(h * scale)))
        scale_x = float(new_w) / float(w)
        scale_y = float(new_h) / float(h)
        interp = cv2.INTER_LINEAR if scale > 1.0 else cv2.INTER_AREA
        resized_crop = cv2.resize(crop, (new_w, new_h), interpolation=interp)

        faces = self.detect_in_image(resized_crop, offset_xy=(0, 0))
        if not faces:
            return None
        faces.sort(key=lambda f: f.score, reverse=True)
        for face in faces:
            mapped = self._map_face_to_frame(face, scale_x, scale_y, offset_xy)
            if face_filter is None or face_filter(mapped):
                return mapped
        return None
