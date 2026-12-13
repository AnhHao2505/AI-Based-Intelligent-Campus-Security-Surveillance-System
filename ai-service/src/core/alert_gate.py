"""
Cổng cảnh báo: nơi DUY NHẤT quyết định một loại cảnh báo có được phát hay không.

Ba khái niệm tách riêng:
- Hoạt động (AI có chạy không): khung ban ngày / ban đêm của camera -> VideoPipeline._apply_schedule.
- Khả năng (AI nhận ra được gì): model, ngưỡng, lớp vật thể -> AI Profile.
- Cảnh báo (được phát loại nào): các công tắc loại cảnh báo của camera -> AlertGate (module này).

Engine và pipeline chỉ hỏi cổng này, không tự đọc công tắc hay cờ khu công cộng. Cờ khu công cộng (area_public) chỉ dùng
cho phân quyền (FaceMatcher cho qua khi Backend không phản hồi), trừ chế độ dự phòng [AlertGate.legacy] khi edge chưa
nhận cài đặt phát hiện từ Backend.

Bảng loại cảnh báo -> công tắc:
  UNKNOWN_PERSON            unknown (ban ngày)
  UNAUTHORIZED_PERSON       unauthorized (ban ngày)
  PERSON_INTRUSION          intrusion (ban đêm: người lạ lẫn người không có quyền đều là loại này)
  DISGUISED_PERSON          disguised; tắt -> chuyển thành người lạ (UNKNOWN_PERSON / PERSON_INTRUSION) nếu loại đó bật
  ANIMAL_INTRUSION          animal
  SUSPICIOUS_MOVING_OBJECT  suspicious_motion (chuyển động lạ và lớp vật thể AI Profile đặt ALERT)
  TAILGATING_SUSPECTED      tailgating
  Loại khác (FACE_SPOOF theo liveness_mode, IDENTITY_UPDATE, AUTHORIZED_PERSON...) không qua công tắc.
"""
from dataclasses import dataclass
from typing import Optional

UNKNOWN_PERSON = "UNKNOWN_PERSON"
UNAUTHORIZED_PERSON = "UNAUTHORIZED_PERSON"
PERSON_INTRUSION = "PERSON_INTRUSION"
DISGUISED_PERSON = "DISGUISED_PERSON"
ANIMAL_INTRUSION = "ANIMAL_INTRUSION"
SUSPICIOUS_MOVING_OBJECT = "SUSPICIOUS_MOVING_OBJECT"
SUSPICIOUS_MOTION = "SUSPICIOUS_MOTION"
TAILGATING_SUSPECTED = "TAILGATING_SUSPECTED"


@dataclass(frozen=True)
class AlertGate:
    unknown: bool = True
    unauthorized: bool = True
    intrusion: bool = True
    animal: bool = True
    disguised: bool = True
    suspicious_motion: bool = True
    tailgating: bool = False
    # True: edge chưa nhận cài đặt phát hiện từ Backend -> luật cũ "khu công cộng ban ngày không cảnh báo người"
    legacy: bool = False

    @staticmethod
    def for_legacy(suspicious_motion: bool) -> "AlertGate":
        return AlertGate(suspicious_motion=suspicious_motion, legacy=True)

    # ------------------------------------------------------------------
    # Câu hỏi engine dùng TRƯỚC khi chốt trạng thái (tránh vẽ đỏ / ghi hình / mở phiên cho cảnh báo sẽ bị bỏ)
    # ------------------------------------------------------------------
    def public_daytime_exempt(self, is_public_area: bool, after_hours: bool) -> bool:
        """Luật cũ: khu công cộng ban ngày ai cũng được vào. Chỉ áp ở chế độ dự phòng."""
        return self.legacy and is_public_area and not after_hours

    def stranger_allowed(self, is_public_area: bool, after_hours: bool) -> bool:
        """Người chưa xác thực: UNKNOWN_PERSON (ban ngày) / PERSON_INTRUSION (ban đêm)."""
        if self.public_daytime_exempt(is_public_area, after_hours):
            return False
        return self.intrusion if after_hours else self.unknown

    def violation_allowed(self, after_hours: bool) -> bool:
        """Người đã nhận diện nhưng không có quyền: UNAUTHORIZED_PERSON (ban ngày) / PERSON_INTRUSION (ban đêm)."""
        return self.intrusion if after_hours else self.unauthorized

    # ------------------------------------------------------------------
    # Lưới cuối: mọi cảnh báo đều qua đây trước khi ghi hình / gửi Backend
    # ------------------------------------------------------------------
    def resolve(self, event_type: str, after_hours: bool, is_public_area: bool = False) -> Optional[str]:
        """Loại cảnh báo được phát cho event_type (có thể đổi loại), None = bỏ."""
        if event_type == UNKNOWN_PERSON:
            return event_type if self.stranger_allowed(is_public_area, False) else None
        if event_type == UNAUTHORIZED_PERSON:
            return event_type if self.unauthorized else None
        if event_type == PERSON_INTRUSION:
            return event_type if self.intrusion else None
        if event_type == DISGUISED_PERSON:
            if self.disguised:
                return event_type
            if self.stranger_allowed(is_public_area, after_hours):
                return PERSON_INTRUSION if after_hours else UNKNOWN_PERSON
            return None
        if event_type == ANIMAL_INTRUSION:
            return event_type if self.animal else None
        if event_type in (SUSPICIOUS_MOVING_OBJECT, SUSPICIOUS_MOTION):
            return event_type if self.suspicious_motion else None
        if event_type == TAILGATING_SUSPECTED:
            return event_type if self.tailgating else None
        return event_type

    def allows(self, event_type: str, after_hours: bool, is_public_area: bool = False) -> bool:
        return self.resolve(event_type, after_hours, is_public_area) == event_type
