"""
Cài đặt phát hiện theo từng camera (V178, Backend: camera_detection_settings).

Backend gửi trong mục "detection" của payload retained campus/edge/config/cameras/{code}. Thay cho việc AI tự suy chế độ
từ loại camera / cấp khu vực (truy vấn DB trong SharedFaceCache):
- ai_enabled: công tắc tổng (V186). Tắt -> AI nghỉ ở mọi khung giờ (luồng xem / ghi hình vẫn chạy).
- day_enabled / night_enabled: AI chạy trong khung ban ngày / ban đêm (ban đêm = AI_AFTER_HOUR_START..END).
- unknown_alert_enabled / unauthorized_alert_enabled / intrusion_alert_enabled: loại cảnh báo được phát.
- suspicious_motion_enabled: cảnh báo vật thể / chuyển động lạ (SUSPICIOUS_MOVING_OBJECT): chuyển động không có người
  và lớp vật thể AI Profile đặt ALERT.
- tailgating_alert_enabled: nghi ngờ người nấp sau người có quyền (TAILGATING_SUSPECTED, V180). Mặc định tắt.
- animal_alert_enabled: cảnh báo động vật xâm nhập (ANIMAL_INTRUSION, V185). Mặc định bật.
- disguised_alert_enabled: cảnh báo người hoá trang / che mặt (DISGUISED_PERSON, V185). Mặc định bật. Tắt thì người
  che mặt rơi về luật người lạ (UNKNOWN_PERSON theo unknown_alert_enabled), người mặc đồ thú rơi về luật động vật.
- liveness_mode: off | enforce (chống giả mạo khuôn mặt bằng ảnh in). Không còn chế độ chỉ ghi log;
  dùng tools/eval_liveness.py để chỉnh ngưỡng trong .env.
- area_public: camera thuộc khu công cộng. CHỈ dùng cho phân quyền (Backend không phản hồi thì cho qua, người đã
  nhận diện trong khu công cộng ban ngày là hợp lệ), không quyết định AI có chạy / có cảnh báo hay không.

Chưa nhận được mục "detection" (MQTT chưa tới / Backend chưa chạy) -> DetectionSettings() mặc định: chạy cả ngày lẫn
đêm, bật mọi loại cảnh báo trừ tailgating (hệ an ninh: báo thừa hơn im lặng). Không còn luật riêng theo loại camera.

Tách hai việc: ai_enabled / day_enabled / night_enabled quyết định AI CÓ CHẠY (VideoPipeline._apply_schedule); các công
tắc *_alert_enabled còn lại quyết định loại cảnh báo ĐƯỢC PHÁT, chỉ đọc qua core/alert_gate.AlertGate.
"""
import logging
from dataclasses import dataclass, replace
from typing import Any, Dict, List, Optional, Tuple

from ..core.alert_gate import AlertGate
from ..core.face_liveness import normalize_liveness_mode

logger = logging.getLogger(__name__)

_BOOL_KEYS: Tuple[str, ...] = (
    "ai_enabled",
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
class DetectionSettings:
    # V186: công tắc tổng của camera
    ai_enabled: bool = True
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

    def alert_gate(self) -> AlertGate:
        """Cổng cảnh báo của camera."""
        return AlertGate(
            unknown=self.unknown_alert_enabled,
            unauthorized=self.unauthorized_alert_enabled,
            intrusion=self.intrusion_alert_enabled,
            animal=self.animal_alert_enabled,
            disguised=self.disguised_alert_enabled,
            suspicious_motion=self.suspicious_motion_enabled,
            tailgating=self.tailgating_alert_enabled,
        )

    def period_enabled(self, after_hours: bool) -> bool:
        """AI có chạy trong khung giờ này không."""
        if not self.ai_enabled:
            return False
        return self.night_enabled if after_hours else self.day_enabled

    @property
    def always_on(self) -> bool:
        """AI chạy ở mọi khung giờ (không bao giờ ngủ)."""
        return self.ai_enabled and self.day_enabled and self.night_enabled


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
    settings_obj = replace(DetectionSettings(), **values)
    if settings_obj.ai_enabled and not (settings_obj.day_enabled or settings_obj.night_enabled):
        # Backend chặn trường hợp này; phòng hờ: không để camera tắt AI vĩnh viễn vì một payload hỏng
        errors.append("detection: day_enabled và night_enabled đều false, giữ chạy ban đêm")
        settings_obj = replace(settings_obj, night_enabled=True)
    return settings_obj, errors
