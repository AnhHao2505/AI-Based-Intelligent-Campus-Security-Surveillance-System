import logging
import os
from typing import Optional
import numpy as np
from ultralytics import YOLO, YOLOWorld

logger = logging.getLogger(__name__)


class PoseOrientationChecker:
    """
    Kiểm tra hướng người (đối diện camera hay quay lưng) bằng YOLO-Pose.
    Chỉ chạy trên crop của người khi SCRFD không tìm thấy mặt ở cự ly gần,
    giúp phân biệt người quay lưng (UNKNOWN_PERSON) với người che mặt/hoá trang (DISGUISED_PERSON).
    """

    def __init__(
        self,
        model_path: str = "yolo11n-pose.pt",
        device: Optional[str] = None,
        mask_world_model_path: Optional[str] = None,
    ):
        self.model_path = model_path
        # Ultralytics không chấp nhận device="auto" hoặc "intel:*"; chỉ truyền cuda/mps/cpu hợp lệ
        dev_str = str(device).strip() if device is not None else ""
        if not dev_str or dev_str.lower() == "auto" or dev_str.lower().startswith("intel:"):
            self.device = None
        else:
            self.device = dev_str
        self.model = None
        self.mask_model = None
        if model_path and os.path.exists(model_path):
            try:
                self.model = YOLO(model_path)
                logger.info(f"🧍 [PoseOrientationChecker] Đã nạp model Pose: {model_path}")
            except Exception as e:
                logger.warning(f"⚠️ [PoseOrientationChecker] Không thể nạp '{model_path}': {e}")
        if mask_world_model_path and os.path.exists(mask_world_model_path):
            try:
                wm = YOLOWorld(mask_world_model_path)
                wm.set_classes(["mask", "ski mask", "halloween mask", "animal mask"])
                self.mask_model = wm
                logger.info(f"🎭 [PoseOrientationChecker] Đã nạp YOLOWorld nhận diện mặt nạ: {mask_world_model_path}")
            except Exception as e:
                logger.warning(f"⚠️ [PoseOrientationChecker] Không thể nạp YOLOWorld '{mask_world_model_path}': {e}")

    def check_mask_in_upper_crop(self, upper_crop: np.ndarray, conf: float = 0.45) -> bool:
        """Dùng YOLOWorld kiểm tra xem vùng đầu/thân trên có đeo mặt nạ hoặc mũ bảo hiểm che mặt không."""
        if self.mask_model is None or upper_crop is None or upper_crop.size == 0:
            return False
        try:
            kwargs = {"conf": conf, "verbose": False}
            if self.device is not None:
                kwargs["device"] = self.device
            res = self.mask_model(upper_crop, **kwargs)
            return bool(res and res[0].boxes is not None and len(res[0].boxes) > 0)
        except Exception as e:
            logger.debug(f"[PoseOrientationChecker] Lỗi kiểm tra mask YOLOWorld: {e}")
            return False

    @staticmethod
    def is_facing_from_keypoints(kps: np.ndarray, front_conf_thresh: float = 0.35) -> Optional[bool]:
        """
        Phân tích mảng keypoints COCO (17, 3) gồm (x, y, conf):
        - 0: nose, 1: left_eye, 2: right_eye
        - 3: left_ear, 4: right_ear, 5: left_shoulder, 6: right_shoulder
        Trả về True nếu hướng mặt về phía camera, False nếu quay lưng / nhìn ngang khi bò, None nếu không đủ dữ liệu.
        """
        if kps is None or len(kps) < 7:
            return None

        nose_c = float(kps[0][2])
        l_eye_c = float(kps[1][2])
        r_eye_c = float(kps[2][2])
        l_ear_c = float(kps[3][2])
        r_ear_c = float(kps[4][2])
        l_sh_x, l_sh_c = float(kps[5][0]), float(kps[5][2])
        r_sh_x, r_sh_c = float(kps[6][0]), float(kps[6][2])

        # Nếu thấy rõ cả 2 vai và vai trái nằm bên trái vai phải trên ảnh (l_sh_x < r_sh_x) -> đang quay lưng
        if l_sh_c >= 0.40 and r_sh_c >= 0.40 and l_sh_x < r_sh_x:
            return False

        # Đếm số điểm mặt phía trước rõ ràng (cần >= 2 điểm mặt hoặc mũi >= 0.50 để tránh góc nghiêng/bò chỉ lộ 1 mắt)
        visible_front = sum(1 for c in (nose_c, l_eye_c, r_eye_c) if c >= front_conf_thresh)
        if visible_front >= 2 or nose_c >= 0.50:
            return True

        # Không đủ điểm mặt phía trước nhưng thấy tai, vai hoặc thân/chân rõ -> quay lưng / cúi đầu / nhìn ngang
        max_body_c = max(float(kp[2]) for kp in kps[3:]) if len(kps) > 3 else max(l_ear_c, r_ear_c, l_sh_c, r_sh_c)
        if max_body_c >= 0.40:
            return False

        return None

    @staticmethod
    def is_face_masked(face_crop: np.ndarray) -> bool:
        """
        Kiểm tra phần nửa dưới khuôn mặt (mũi/miệng) có bị che bởi khẩu trang / mũ trùm (balaclava) không
        dựa trên sự khác biệt màu sắc LAB giữa vùng mắt (25%-45%) và vùng mũi/miệng (58%-92%).
        """
        if face_crop is None or face_crop.size == 0:
            return False
        fh, fw = face_crop.shape[:2]
        if fh < 24 or fw < 24:
            return False
        try:
            import cv2
            upper = face_crop[int(fh * 0.25):int(fh * 0.45), int(fw * 0.25):int(fw * 0.75)]
            lower = face_crop[int(fh * 0.58):int(fh * 0.92), int(fw * 0.25):int(fw * 0.75)]
            if upper.size == 0 or lower.size == 0:
                return False
            u_lab = cv2.cvtColor(upper, cv2.COLOR_BGR2LAB).mean(axis=(0, 1))
            l_lab = cv2.cvtColor(lower, cv2.COLOR_BGR2LAB).mean(axis=(0, 1))
            center = face_crop[int(fh * 0.20):int(fh * 0.85), int(fw * 0.20):int(fw * 0.80)]
            if center.size > 0:
                c_lab = cv2.cvtColor(center, cv2.COLOR_BGR2LAB).mean(axis=(0, 1))
                # Toàn bộ vùng mặt có sắc tố xanh lá (A < 121) hoặc xanh dương/lục lam (B < 116)
                # (mặt nạ cao su/vải trùm kín đồng màu) không thể là da người thật hay ảnh IR xám (128,128).
                if float(c_lab[1]) < 121.0 or float(c_lab[2]) < 116.0:
                    return True
            chroma_dist = float(np.linalg.norm(u_lab[1:] - l_lab[1:]))
            if chroma_dist >= 18.0:
                return True
            u_l = float(u_lab[0])
            l_l = float(l_lab[0])
            # Chỉ coi là che mặt theo độ sáng nếu nửa dưới thực sự tối (khẩu trang đen)
            # hoặc sáng trắng trung tính (khẩu trang y tế trắng), tránh bóng tóc mái/kính trên trán.
            if (u_l - l_l) >= 45.0 and l_l < 85.0:
                return True
            lower_chroma = float(np.linalg.norm(l_lab[1:] - 128.0))
            if (l_l - u_l) >= 45.0 and l_l >= 185.0 and lower_chroma < 12.0:
                return True
            return False
        except Exception:
            return False

    def check_crop(self, person_crop: np.ndarray) -> Optional[bool]:
        """Chạy YOLO-Pose trên ảnh crop của người và trả về True (đối diện), False (quay lưng), hoặc None."""
        if self.model is None or person_crop is None or person_crop.size == 0:
            return None
        try:
            kwargs = {"verbose": False}
            if self.device is not None:
                kwargs["device"] = self.device
            results = self.model(person_crop, **kwargs)
            if not results or results[0].keypoints is None or len(results[0].keypoints.data) == 0:
                return None
            kps = results[0].keypoints.data[0].cpu().numpy()
            return self.is_facing_from_keypoints(kps)
        except Exception as e:
            logger.debug(f"[PoseOrientationChecker] Lỗi suy luận pose: {e}")
            return None
