"""
Cài đặt phát hiện theo từng camera (V178, Backend: camera_detection_settings).

Backend gửi trong mục "detection" của payload retained campus/edge/config/cameras/{code}. Thay cho việc AI tự suy chế độ
từ loại camera / cấp khu vực (truy vấn DB trong SharedFaceCache):
- day_enabled / night_enabled: AI chạy trong khung ban ngày / ban đêm (ban đêm = AI_AFTER_HOUR_START..END).
- unknown_alert_enabled / unauthorized_alert_enabled / intrusion_alert_enabled: loại cảnh báo được phát.
- suspicious_motion_enabled: cảnh báo chuyển động lạ (SUSPICIOUS_MOVING_OBJECT).
- tailgating_alert_enabled: nghi ngờ người nấp sau người có quyền (TAILGATING_SUSPECTED, V180). Mặc định tắt.
- animal_alert_enabled: cảnh báo động vật xâm nhập (ANIMAL_INTRUSION, V185). Mặc định bật.
- disguised_alert_enabled: cảnh báo người hoá trang / che mặt (DISGUISED_PERSON, V185). Mặc định bật. Tắt thì người
  che mặt rơi về luật người lạ (UNKNOWN_PERSON theo unknown_alert_enabled), người mặc đồ thú rơi về luật động vật.
- liveness_mode: off | enforce (chống giả mạo khuôn mặt bằng ảnh in). Không còn chế độ chỉ ghi log;
  dùng tools/eval_liveness.py để chỉnh ngưỡng trong .env.
- area_public: camera thuộc khu công cộng. CHỈ dùng cho phân quyền (Backend không phản hồi thì cho qua, người đã
  nhận diện trong khu công cộng ban ngày là hợp lệ), không quyết định AI có chạy / có cảnh báo hay không.

Chưa nhận được mục "detection" (Backend cũ, worker bật thẳng qua API) -> DetectionSettings.legacy(): giữ hành vi cũ.
"""
import logging
from dataclasses import dataclass, field, replace
from typing import Any, Dict, List, Optional, Tuple

from ..core.face_liveness import normalize_liveness_mode

logger = logging.getLogger(__name__)

_BOOL_KEYS: Tuple[str, ...] = (
    "day_enabled",
    "night_enabled",
    "unknown_alert_enabled",
    "unauthorized_alert_enabled",
    "intrusion_alert_enabled",
    "suspicious_motion_enabled",
    "tailgating_alert_enabled",
    "animal_alert_enabled",
    "disguised_alert_enabled",
)


@dataclass(frozen=True)
class AlertPolicy:
    """Loại cảnh báo được phát (FrameAnalysisEngine.alert_policy). Ban đêm, mọi vi phạm là PERSON_INTRUSION."""
    unknown: bool = True
    unauthorized: bool = True
    intrusion: bool = True
    animal: bool = True
    disguised: bool = True

    def stranger_allowed(self, after_hours: bool) -> bool:
        """Cảnh báo không danh tính: UNKNOWN_PERSON (ban ngày) / PERSON_INTRUSION (ban đêm)."""
        return self.intrusion if after_hours else self.unknown

    def violation_allowed(self, after_hours: bool) -> bool:
        """Người đã nhận diện nhưng không có quyền: UNAUTHORIZED_PERSON (ban ngày) / PERSON_INTRUSION (ban đêm)."""
        return self.intrusion if after_hours else self.unauthorized


@dataclass(frozen=True)
class DetectionSettings:
    day_enabled: bool = True
    night_enabled: bool = True
    unknown_alert_enabled: bool = True
    unauthorized_alert_enabled: bool = True
    intrusion_alert_enabled: bool = True
    suspicious_motion_enabled: bool = True
    # V180: nghi ngờ người nấp sau người có quyền. Mặc định tắt: chỉ bật ở camera mà ai đi qua cũng phải nhận diện mặt
    tailgating_alert_enabled: bool = False
    # V185: động vật xâm nhập / người hoá trang. Mặc định bật (giữ hành vi trước V185)
    animal_alert_enabled: bool = True
    disguised_alert_enabled: bool = True
    # None: dùng FACE_LIVENESS_MODE của edge (.env)
    liveness_mode: Optional[str] = None
    # None: không rõ -> FaceMatcher dùng danh sách camera công cộng đọc từ DB (cách cũ)
    area_public: Optional[bool] = None
    # False: chưa nhận từ Backend, đang dùng hành vi cũ (ngủ ban ngày theo loại camera)
    from_backend: bool = field(default=False, compare=False)

    @staticmethod
    def legacy() -> "DetectionSettings":
        return DetectionSettings()

    def alert_policy(self) -> Optional[AlertPolicy]:
        """None khi chưa có cài đặt từ Backend: engine giữ luật cũ theo khu công cộng."""
        if not self.from_backend:
            return None
        return AlertPolicy(
            self.unknown_alert_enabled,
            self.unauthorized_alert_enabled,
            self.intrusion_alert_enabled,
            self.animal_alert_enabled,
            self.disguised_alert_enabled,
        )

    def period_enabled(self, after_hours: bool) -> bool:
        return self.night_enabled if after_hours else self.day_enabled


def parse_detection_settings(raw: Any) -> Tuple[Optional[DetectionSettings], List[str]]:
    """
    Đọc mục "detection" của payload cấu hình camera. Trả (cài đặt, danh sách lỗi).
    Khoá thiếu giữ mặc định; khoá sai kiểu bị bỏ qua (báo lỗi), không làm hỏng cả bộ. raw không phải dict -> (None, lỗi).
    """
    if raw is None:
        return None, []
    if not isinstance(raw, dict):
        return None, [f"detection không hợp lệ (cần object): {raw!r}"]
    errors: List[str] = []
    values: Dict[str, Any] = {}
    for key in _BOOL_KEYS:
        if key not in raw:
            continue
        val = raw[key]
        if isinstance(val, bool):
            values[key] = val
        else:
            errors.append(f"detection.{key} không hợp lệ (cần true/false): {val!r}")
    if "area_public" in raw:
        val = raw["area_public"]
        if isinstance(val, bool):
            values["area_public"] = val
        elif val is not None:
            errors.append(f"detection.area_public không hợp lệ: {val!r}")
    if "liveness_mode" in raw and raw["liveness_mode"] is not None:
        mode = str(raw["liveness_mode"]).strip().lower()
        if mode in ("off", "enforce"):
            values["liveness_mode"] = normalize_liveness_mode(mode)
        else:
            errors.append(f"detection.liveness_mode không hợp lệ: {raw['liveness_mode']!r}")
    settings_obj = replace(DetectionSettings(), from_backend=True, **values)
    if not (settings_obj.day_enabled or settings_obj.night_enabled):
        # Backend chặn trường hợp này; phòng hờ: không để camera tắt AI vĩnh viễn vì một payload hỏng
        errors.append("detection: day_enabled và night_enabled đều false, giữ chạy ban đêm")
        settings_obj = replace(settings_obj, night_enabled=True)
    return settings_obj, errors
