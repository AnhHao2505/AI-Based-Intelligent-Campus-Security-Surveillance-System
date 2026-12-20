import copy
import re
import time
import uuid
import logging
from dataclasses import dataclass, field
from datetime import datetime
from queue import Empty, SimpleQueue
from itertools import combinations
from zoneinfo import ZoneInfo
from typing import Dict, List, Optional, Tuple, Any, Set
from ..config import settings
from .alert_gate import AlertGate
from .entity import (
    TrackedPerson, BoundingBox, Point, SecurityAlertEvent,
    FaceDetectionResult, RoiPolygonConfig, format_utc_iso_ms
)
from ..utils.geometry import (
    is_point_in_polygon, scale_polygon_to_frame,
    segment_passes_through_polygon, interior_point_of_crossing, boundary_edge_between
)
from .access_reasons import is_identity_gone_reason

logger = logging.getLogger(__name__)
# G1: log DEBUG theo track, bật bằng AI_TRACK_DEBUG_LOG=true (xem utils/logger.py)
track_debug_logger = logging.getLogger("ai_service.track_debug")

# Hằng số KỸ THUẬT (chống rung / bù độ trễ xử lý), không phải tham số nghiệp vụ nên không đưa lên màn Cấu hình:
# - ROI_MIN_DWELL_SECONDS: phải ở trong ROI tối thiểu chừng này mới tính là đã vào (chống rung 1 frame ở mép ROI).
# - TRACK_COASTING_SECONDS: track không còn được detector trả về quá chừng này thì coi là đã khuất khỏi khung hình.
# - ACCESS_DECISION_EXTRA_WAIT_SECONDS: chờ thêm sau timeout check-entry để kết quả fallback kịp về tới engine.
# - CO_VISIBLE_MIN_FRAMES: hai track cùng xuất hiện ít nhất chừng này frame (không cần liên tiếp) mới chắc là hai người;
#   chỉ 1 frame thường là lúc đổi ID, detector vẽ hai khung cho một người trong chốc lát.
ROI_MIN_DWELL_SECONDS = 0.2
TRACK_COASTING_SECONDS = 1.5
ACCESS_DECISION_EXTRA_WAIT_SECONDS = 0.2
CO_VISIBLE_MIN_FRAMES = 2

FAST_PASS_REASON = "Mất dấu trước khi xác thực xong"


@dataclass
class RoiPass:
    pass_id: str
    person: TrackedPerson
    camera_code: str
    roi_label: str
    entered_at: float
    last_seen_at: float
    evidence_bbox: BoundingBox
    evidence_at: float
    born_in_roi: bool = False
    entry_kind: Optional[str] = None
    crossing_point: Optional[Point] = None
    interpolated: bool = False
    evidence_frame: Any = field(default=None, repr=False)
    captured_at: Optional[str] = None
    co_visible: Set[int] = field(default_factory=set)
    # Track che phủ khung người này ở frame cuối cùng còn thấy người này (ứng viên "khuất sau lưng")
    last_occluders: Set[int] = field(default_factory=set)
    distinct_tracks: Set[int] = field(default_factory=set)
    requested_at: Optional[float] = None
    access_face: Optional[FaceDetectionResult] = None
    inherited_access_pass: Optional["RoiPass"] = field(default=None, repr=False, compare=False)
    result: Optional[FaceDetectionResult] = None
    callback_received: bool = False
    allow_from_cache: bool = False
    conclusion: Optional[str] = None
    concluded_at: Optional[float] = None
    alerted: bool = False
    identity_updated: bool = False
    left_roi: bool = False
    touched_edge_only: bool = False
    occlusion_hold_logged: bool = False

    @property
    def track_id(self) -> int:
        return self.person.track_id


def parse_time_str(time_str: Optional[str]) -> Optional[Any]:
    if not time_str or not isinstance(time_str, str):
        return None
    time_str = time_str.strip()
    for fmt in ("%H:%M", "%H:%M:%S"):
        try:
            return datetime.strptime(time_str, fmt).time()
        except ValueError:
            continue
    return None

# L4: mã lý do từ chối khách (GuestEntryDenyReason, backend trả ở denyReason) -> lý do ngắn trên cảnh báo
GUEST_DENY_REASON_LABELS = {
    "VISIT_NOT_ACTIVE": "Lượt khách không còn hiệu lực",
    "OUTSIDE_WINDOW": "Ngoài giờ tiếp khách",
    "AREA_NOT_IN_VISIT": "Khu vực không thuộc lượt khách",
    "AREA_INACTIVE": "Khu vực tạm dừng hoạt động",
    "AREA_TYPE_NOT_ALLOWED": "Loại khu vực không nhận khách",
    "HOST_LOST_ACCESS": "Người tiếp đón mất quyền",
    "BIOMETRIC_DELETED": "Dữ liệu khuôn mặt đã bị xoá",
    "BIOMETRIC_NOT_READY": "Dữ liệu khuôn mặt chưa sẵn sàng",
}

_UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    re.IGNORECASE,
)


def _format_person_label(matched_name: Optional[str], matched_code: Optional[str]) -> str:
    """Hiển thị 'Tên (Mã)' cho nhân sự; với khách (code là UUID nội bộ) chỉ hiển thị Tên."""
    name = (matched_name or "").strip()
    code = (matched_code or "").strip()
    if not code or _UUID_RE.match(code) or code == name:
        return name or code
    return f"{name} ({code})" if name else code


class FrameAnalysisEngine:
    """
    Engine phân tích an ninh.
    Kết hợp giữa Human Track ID và Face Detection:
    - Kiểm tra xâm nhập ngoài giờ hoạt động (AFTER_HOURS).
    - Hỗ trợ đa polygon ROI (Surveillance Polygon) giám sát các sự cố: UNAUTHORIZED, UNKNOWN, AFTER_HOURS.
    """
    def __init__(
        self,
        max_inactive_seconds: Optional[float] = None,
        after_hour_start: Optional[str] = None,
        after_hour_end: Optional[str] = None,
        unknown_alert_cooldown: Optional[float] = None,
        camera_unknown_min_interval: Optional[float] = None,
        access_grace_period: Optional[float] = None,
        unauthorized_alert_cooldown: Optional[float] = None
    ):
        self.max_inactive_seconds = max_inactive_seconds if max_inactive_seconds is not None else settings.DEFAULT_TRACK_MAX_INACTIVE_SECONDS
        self.after_hour_start = after_hour_start or settings.DEFAULT_AFTER_HOUR_START
        self.after_hour_end = after_hour_end or settings.DEFAULT_AFTER_HOUR_END
        self.unknown_alert_cooldown = unknown_alert_cooldown if unknown_alert_cooldown is not None else settings.DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS
        self.camera_unknown_min_interval = camera_unknown_min_interval if camera_unknown_min_interval is not None else settings.CAMERA_UNKNOWN_ALERT_MIN_INTERVAL_SECONDS
        self.access_grace_period = access_grace_period if access_grace_period is not None else settings.ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS
        self.unauthorized_alert_cooldown = unauthorized_alert_cooldown if unauthorized_alert_cooldown is not None else settings.DEFAULT_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS
        # Hold buffer: hết access_grace_period mà vẫn đang thấy mặt đủ chất lượng nhưng chưa khớp -> chờ thêm tối đa
        # identity_hold_seconds trước khi chốt UNKNOWN (cấu hình AI_IDENTITY_HOLD_SECONDS trên màn Cấu hình hệ thống).
        self.identity_hold_seconds = settings.ACCESS_RESOLUTION_HOLD_SECONDS
        self.active_tracks: Dict[int, TrackedPerson] = {}
        self.pending_faces: Dict[int, FaceDetectionResult] = {}
        self.last_unknown_alert_time: Dict[str, float] = {}  # camera_code -> timestamp
        self.track_last_unknown_alert_time: Dict[int, float] = {}  # track_id -> timestamp
        self.track_last_unauthorized_alert_time: Dict[int, float] = {}  # track_id -> timestamp
        self.user_last_unauthorized_alert_time: Dict[str, float] = {}  # matched_code -> timestamp
        self._zone_unknown_alert_anchors: Dict[Tuple[str, str], List[Dict[str, Any]]] = {}  # (camera_code, zone_label) -> anchors
        self._last_parse_warning_time: Dict[str, float] = {}  # error_key -> timestamp
        # Giá trị after_hours của frame vừa xử lý (chọn PERSON_INTRUSION); pipeline gắn vào TAILGATING_SUSPECTED
        self.last_after_hours = False
        self._missing_source_warn_times: Dict[str, float] = {}
        # G1 (TH8): track_id có mặt ở frame trước (vị trí chân frame trước chỉ dùng khi cùng track_id ở 2 frame liên tiếp)
        self._prev_frame_track_ids: Set[int] = set()
        # G1 (TH9): track_id -> các track_id từng hiển thị CÙNG LÚC với nó (hai người khác nhau, không được ghép anchor),
        # gồm cả cặp đã được is_distinct_person_over_time kết luận là hai người
        self._co_visible: Dict[int, Set[int]] = {}
        # {track_a, track_b} -> số frame hai track cùng xuất hiện (dùng khi quyết định có gộp hai track không)
        self._shared_frame_counts: Dict[frozenset, int] = {}
        # G1: thống kê theo track cho log DEBUG đo tốc độ (chỉ khi settings.AI_TRACK_DEBUG_LOG)
        self._track_debug_stats: Dict[int, Dict[str, Any]] = {}
        # G1: dấu mất dấu trên AI View theo roi_session_id.
        self.roi_passes: Dict[str, RoiPass] = {}
        self._roi_pass_by_track: Dict[int, RoiPass] = {}
        # The analysis thread owns all pass state. Workers only enqueue a result for its original pass.
        self._roi_access_results: SimpleQueue = SimpleQueue()
        self._visible_roi_boxes: Dict[int, BoundingBox] = {}
        self._absorb_logged: Set[Tuple[int, Optional[str]]] = set()
        # Giữ UNKNOWN_MARKER_SECONDS (đọc settings mỗi lần); IDENTITY_UPDATE AUTHORIZED của phiên đó -> xoá sớm.
        self.fast_pass_markers: Dict[str, Dict[str, Any]] = {}
        # Cổng cảnh báo (core/alert_gate.py): nơi DUY NHẤT quyết định loại cảnh báo được phát. Engine chỉ hỏi cổng,
        # không tự đọc công tắc / cờ khu công cộng. Pipeline gán lại khi nhận cài đặt phát hiện của camera.
        self.alert_gate: AlertGate = AlertGate()
        # Cặp (old_tid, new_tid) cùng một người vừa được gộp/chuyển tiếp trong frame gần nhất (đồng bộ sang TailgatingDetector)
        self.last_merged_tracks: List[Tuple[int, int]] = []

    def _stranger_alert_allowed(self, after_hours: bool) -> bool:
        """Có phát cảnh báo KHÔNG danh tính (UNKNOWN_PERSON ban ngày / PERSON_INTRUSION ban đêm) không."""
        return self.alert_gate.stranger_allowed(after_hours)

    def _animal_alert_allowed(self) -> bool:
        """Có phát ANIMAL_INTRUSION không."""
        return self.alert_gate.animal

    def _violation_alert_allowed(self, after_hours: bool) -> bool:
        """Có phát cảnh báo cho người ĐÃ nhận diện mà không có quyền (UNAUTHORIZED_PERSON / PERSON_INTRUSION) không."""
        return self.alert_gate.violation_allowed(after_hours)

    @staticmethod
    def _find_crossed_polygon(
        prev_bc: Point, bc: Point, polys: List[Tuple[List[Point], str]]
    ) -> Optional[Tuple[str, Point]]:
        """Bước prev_bc -> bc (cả hai ngoài ROI) đi xuyên qua polygon nào: trả (nhãn, điểm giữa phần nằm trong ROI)."""
        for poly_pts, lbl in polys:
            if segment_passes_through_polygon(prev_bc, bc, poly_pts):
                mid = interior_point_of_crossing(prev_bc, bc, poly_pts)
                if mid is not None:
                    return lbl, mid
        return None

    def crosses_roi_between_detections(self, track_id, bbox, polygons):
        prior = self.active_tracks.get(track_id)
        if prior is None or track_id not in self._prev_frame_track_ids:
            return False
        return self._find_crossed_polygon(prior.bbox.bottom_center, bbox.bottom_center,
                                          [(poly, "") for poly in polygons]) is not None

    @staticmethod
    def _exit_edge(prev_bc: Point, bc: Point, polys: List[Tuple[List[Point], str]]) -> Optional[Tuple[int, int]]:
        """Cạnh ROI mà bước prev_bc (trong ROI) -> bc (ngoài ROI) đi ra: (chỉ số polygon, chỉ số cạnh)."""
        for idx, (poly_pts, _lbl) in enumerate(polys):
            if is_point_in_polygon(prev_bc, poly_pts):
                edge = boundary_edge_between(prev_bc, bc, poly_pts)
                return (idx, edge) if edge is not None else None
        return None

    @staticmethod
    def _is_established_person_track(track: TrackedPerson) -> bool:
        """True nếu track đã được xác nhận ổn định là con người (không để lật sang animal khi cúi/nằm)."""
        if getattr(track, "object_type", "person") != "person":
            return False
        if track.face_detected:
            return True
        if getattr(track, "person_seen_frames", 0) >= 2:
            return True
        if (track.last_seen_time - track.first_seen_time) >= 0.25:
            return True
        return getattr(track, "security_display_state", "NEUTRAL") in (
            "AUTHORIZED", "UNAUTHORIZED", "UNKNOWN", "INTRUSION", "SPOOF"
        )

    def find_matching_parent_track(
        self,
        bbox: BoundingBox,
        current_time: float,
        exclude_tids: Optional[Set[int]] = None,
        user_code: Optional[str] = None,
        frame_size: Optional[Tuple[int, int]] = None,
        target_object_type: Optional[str] = None,
    ) -> Optional[Tuple[int, TrackedPerson]]:
        """
        Tìm kiếm track cha gần đây để kế thừa danh tính và vòng đời trạng thái (Sticky Security State):
        1. Khớp theo user_code nếu cả hai đã định danh cùng một người.
        2. Khớp theo độ trùng lấn không gian (IoU > 0.30 hoặc IoM > 0.50).
        3. Khớp ngữ cảnh phòng kín (Single Person Scene Continuity): Nếu chỉ có duy nhất 1 người
           vừa xuất hiện gần đây trong vòng max_inactive_seconds và không có ai khác trong frame hiện tại.
        Bước 2 và 3 bỏ qua track chồng lấn với bbox nhưng là người khác (is_distinct_person_over_time).
        """
        exclude = exclude_tids or set()
        best_tid = None
        best_score = 0.0

        active_recent = [
            (tid, p) for tid, p in self.active_tracks.items()
            if tid not in exclude and (current_time - p.last_seen_time) <= self.max_inactive_seconds
        ]

        # Ưu tiên 1: Cùng user_code
        if user_code:
            for tid, p in active_recent:
                if p.face_detected and p.face_info and getattr(p.face_info, "matched_code", None) == user_code:
                    return tid, p

        # Khớp theo không gian không được nhận người đứng phía trước làm track cha của người phía sau.
        # Track đã đi ra khỏi mép khung lúc mất dấu cũng không được làm track cha theo vị trí: người mới
        # xuất hiện ở mép đó là người đi vào, không phải người vừa đi ra (CAM-005 16/12, kế thừa nhầm ở mép khung).
        spatial_candidates = [
            (tid, p) for tid, p in active_recent
            if not getattr(p, "exited_frame_edge", False)
            and not self._is_overlapping_other_person(p, bbox, current_time)
        ]

        # Ưu tiên 2: Không gian (IoU / IoM)
        for tid, p in spatial_candidates:
            p_type = getattr(p, "object_type", "person")
            if target_object_type is not None and p_type != target_object_type:
                # Chỉ cho phép ghép chéo khi box animal mới đè đúng chỗ một track người đã xác lập
                # (người vừa cúi/nằm xuống bị nhận nhầm). Động vật thật không được kế thừa từ track người khác loại.
                if not (
                    target_object_type == "animal"
                    and self._is_established_person_track(p)
                    and getattr(bbox, "confidence", 0.0) < 0.70
                ):
                    continue
            iou_val = bbox.iou(p.bbox)
            iom_val = bbox.intersection_ratio(p.bbox)
            score = max(iou_val, iom_val)
            if (iou_val > 0.30 or iom_val > 0.50) and score > best_score:
                best_score = score
                best_tid = tid

        if best_tid is not None:
            return best_tid, self.active_tracks[best_tid]

        # Ưu tiên 3: Single Person Scene Continuity / Fast Movement Continuity (cùng loại đối tượng)
        same_type_candidates = [
            (tid, p) for tid, p in spatial_candidates
            if target_object_type is None or getattr(p, "object_type", "person") == target_object_type
        ]
        if same_type_candidates:
            c1_x, c1_y = (bbox.x1 + bbox.x2) / 2.0, (bbox.y1 + bbox.y2) / 2.0
            best_candidate = None
            min_dist = float('inf')
            for tid, p in same_type_candidates:
                c2_x, c2_y = (p.bbox.x1 + p.bbox.x2) / 2.0, (p.bbox.y1 + p.bbox.y2) / 2.0
                dist = ((c1_x - c2_x)**2 + (c1_y - c2_y)**2)**0.5
                if dist < min_dist:
                    min_dist = dist
                    best_candidate = (tid, p)

            if best_candidate is not None:
                tid, p = best_candidate
                # G3.4: Chuẩn hoá ngưỡng khoảng cách theo đường chéo khung hình (chuẩn base 1080p: đường chéo ~2202.9px)
                scale_factor = 1.0
                if frame_size and frame_size[0] > 0 and frame_size[1] > 0:
                    diag = (frame_size[0] ** 2 + frame_size[1] ** 2) ** 0.5
                    scale_factor = diag / 2202.9

                thresh_single = 1000.0 * scale_factor
                thresh_normal = 500.0 * scale_factor
                thresh_alert = 800.0 * scale_factor

                # Nếu chỉ có 1 người duy nhất gần đây: Cho phép khoảng cách nhảy vọt lên tới 1000px
                # (đặc biệt khi người lao nhanh, nhảy qua ROI vào phòng trong khung hình 1080p/2K)
                if len(active_recent) == 1 and min_dist < thresh_single:
                    return tid, p
                elif min_dist < thresh_normal:
                    return tid, p
                elif getattr(p, 'security_display_state', 'NEUTRAL') in ('VERIFYING', 'UNKNOWN', 'UNAUTHORIZED', 'INTRUSION') and min_dist < thresh_alert:
                    return tid, p

        return None

    @staticmethod
    def _left_through_frame_edge(person: TrackedPerson, frame_width: int, frame_height: int = 0) -> bool:
        """
        Track (đang mất dấu) có đi ra ngoài một trong 4 mép khung hình không: bbox cuối chạm mép (trong
        AI_TRACK_EDGE_MARGIN_RATIO x kích thước khung theo trục đó) và tâm bbox dịch về phía mép đó ít nhất
        AI_TRACK_EDGE_EXIT_MIN_MOVE_RATIO x kích thước bbox (chiều rộng với mép trái/phải, chiều cao với mép
        trên/dưới) trong AI_TRACK_EDGE_EXIT_WINDOW_SECONDS cuối.
        Người đứng yên ở mép (ByteTrack chỉ đổi id) không bị tính là đi ra.
        """
        if not settings.AI_TRACK_EDGE_EXIT_ENABLED or frame_width <= 0:
            return False
        history = getattr(person, "recent_centers", None) or []
        if len(history) < 2:
            return False
        b = person.bbox
        last_t, last_x, last_y = history[-1]
        window_start = last_t - settings.AI_TRACK_EDGE_EXIT_WINDOW_SECONDS
        _, ref_x, ref_y = next((h for h in history if h[0] >= window_start), history[-1])
        min_move = settings.AI_TRACK_EDGE_EXIT_MIN_MOVE_RATIO

        margin_x = settings.AI_TRACK_EDGE_MARGIN_RATIO * frame_width
        at_left, at_right = b.x1 <= margin_x, b.x2 >= frame_width - margin_x
        if at_left != at_right:
            moved_out = (ref_x - last_x) if at_left else (last_x - ref_x)
            if moved_out >= min_move * max(1.0, b.width):
                return True

        if frame_height > 0:
            margin_y = settings.AI_TRACK_EDGE_MARGIN_RATIO * frame_height
            at_top, at_bottom = b.y1 <= margin_y, b.y2 >= frame_height - margin_y
            if at_top != at_bottom:
                moved_out = (ref_y - last_y) if at_top else (last_y - ref_y)
                if moved_out >= min_move * max(1.0, b.height):
                    return True
        return False

    def _mark_frame_edge_exits(self, detected_tids: Set[int], frame_width: int, frame_height: int, camera_code: str) -> None:
        """
        Đánh dấu track vừa mất dấu khi đang đi ra mép khung (exited_frame_edge) và anchor cooldown người lạ
        của nó: track mới xuất hiện sau đó không kế thừa / ghép theo vị trí vào chúng. Track hiện lại thì bỏ dấu.
        """
        exited: Set[int] = set()
        returned: Set[int] = set()
        for tid, p in self.active_tracks.items():
            if tid in detected_tids:
                if p.exited_frame_edge:
                    returned.add(tid)
                continue
            if not p.exited_frame_edge and self._left_through_frame_edge(p, frame_width, frame_height):
                p.exited_frame_edge = True
                logger.debug(f"🚪 [FrameAnalysisEngine:{camera_code}] Track #{tid} mất dấu khi đang ra mép khung -> không cho kế thừa theo vị trí")
            if p.exited_frame_edge:
                exited.add(tid)
        if not exited and not returned:
            return
        for anchors in self._zone_unknown_alert_anchors.values():
            for anchor in anchors:
                if anchor["track_id"] in exited:
                    anchor["exited_frame"] = True
                elif anchor["track_id"] in returned:
                    anchor["exited_frame"] = False

    def is_distinct_person_over_time(
        self,
        old_track: TrackedPerson,
        new_bbox: BoundingBox,
        now: float,
        new_track_id: Optional[int] = None
    ) -> bool:
        """
        So hai khung ở HAI THỜI ĐIỂM (old_track thấy lần cuối ở last_seen_time, new_bbox thấy lúc now):
        True khi chắc là hai người khác nhau.
        - Hai track đã cùng xuất hiện từ CO_VISIBLE_MIN_FRAMES frame: luôn là hai người.
        - Còn lại: chỉ khi chân khung mới lùi ra phía sau (cao hơn trong ảnh) quá quãng một người đi được trong
          thời gian mất dấu. Người đi về phía camera (chân thấp xuống) vẫn được nối lại.
        So hai khung trong CÙNG một frame thì dùng BoundingBox.is_front_back_pair.
        """
        if new_track_id is not None:
            pair = frozenset((old_track.track_id, new_track_id))
            if self._shared_frame_counts.get(pair, 0) >= CO_VISIBLE_MIN_FRAMES:
                return True
        h = min(old_track.bbox.height, new_bbox.height)
        if h <= 0:
            return False
        dt = max(0.0, now - old_track.last_seen_time)
        allowed = settings.AI_TRACK_DEDUP_FOOT_TOLERANCE * h + settings.AI_TRACK_MAX_FOOT_SPEED_RATIO * h * dt
        return (old_track.bbox.y2 - new_bbox.y2) > allowed

    def _is_overlapping_other_person(self, old_track: TrackedPerson, bbox: BoundingBox, now: float) -> bool:
        """Chồng lấn đủ để bị khớp theo không gian (IoU > 0.30 hoặc IoM > 0.50) nhưng là người khác."""
        if not (bbox.iou(old_track.bbox) > 0.30 or bbox.intersection_ratio(old_track.bbox) > 0.50):
            return False
        return self.is_distinct_person_over_time(old_track, bbox, now)

    def _remember_distinct_tracks(self, tid_a: int, tid_b: int) -> None:
        """
        Đã kết luận hai track là hai người: ghi như đã đủ số frame chung (cho cặp track và anchor của chúng).
        Không ghi thì các frame sau thời gian mất dấu dài ra, quãng cho phép lớn dần và hai người bị gộp lại.
        """
        pair = frozenset((tid_a, tid_b))
        self._shared_frame_counts[pair] = max(self._shared_frame_counts.get(pair, 0), CO_VISIBLE_MIN_FRAMES)
        for tid, other in ((tid_a, tid_b), (tid_b, tid_a)):
            self._co_visible.setdefault(tid, set()).add(other)
            for anchors in self._zone_unknown_alert_anchors.values():
                for anchor in anchors:
                    if anchor["track_id"] == tid:
                        anchor.setdefault("co_visible", set()).add(other)

    def _forget_shared_frames(self, gone: Set[int]) -> None:
        """Số frame chung chỉ đếm trong thời gian sống của track: xoá mọi cặp có track đã bị xoá."""
        for pair in [pair for pair in self._shared_frame_counts if pair & gone]:
            del self._shared_frame_counts[pair]

    @staticmethod
    def parent_identity_is_safe(
        bbox: BoundingBox,
        parent: TrackedPerson,
        visible_count: int,
        user_code: Optional[str] = None
    ) -> bool:
        """
        Track cha tìm được có đủ tin cậy để chuyển DANH TÍNH KHUÔN MẶT sang track mới không.
        Khớp chỉ theo khoảng cách (Ưu tiên 3, tới 500-1000px) chỉ an toàn khi trong frame có đúng 1 người;
        có người khác đứng gần thì người mới xuất hiện rất dễ nhận nhầm danh tính của người vừa bị che khuất.
        """
        if user_code and parent.face_info and getattr(parent.face_info, "matched_code", None) == user_code:
            return True
        if bbox.iou(parent.bbox) > 0.30 or bbox.intersection_ratio(parent.bbox) > 0.50:
            return True
        return visible_count <= 1

    @staticmethod
    def _copy_identity_as_inherited(receiver: TrackedPerson, donor: TrackedPerson) -> None:
        """
        Chuyển danh tính từ track donor sang receiver dưới dạng KẾ THỪA (chưa xác thực trên chính receiver):
        receiver sẽ được quét lại mặt mỗi frame và bị gỡ / đổi danh tính nếu mặt thật không khớp.
        Sao chép face_info thành object riêng để cờ kế thừa không ghi lên track donor.
        """
        receiver.face_detected = True
        receiver.face_info = copy.copy(donor.face_info)
        receiver.expires_at = getattr(donor, "expires_at", None)
        receiver.starts_at = getattr(donor, "starts_at", None)
        receiver.is_inherited_identity = True
        receiver.inherited_mismatch_count = getattr(donor, "inherited_mismatch_count", 0)
        receiver.identity_verified_at = None
        if hasattr(receiver.face_info, "is_inherited"):
            receiver.face_info.is_inherited = True

    def _inherit_coasting_verdict_state(
        self, receiver: TrackedPerson, donor: TrackedPerson, receiver_tid: int, donor_tid: int
    ) -> None:
        """Chuyển tiếp phiên cảnh báo không danh tính và dấu vết ghi ENTRY từ track coasting sang track đang thấy."""
        if getattr(receiver, "unknown_verdict_time", None) is None and getattr(donor, "unknown_verdict_time", None) is not None:
            receiver.unknown_verdict_time = donor.unknown_verdict_time
            receiver.unknown_verdict_session_id = getattr(donor, "unknown_verdict_session_id", None)
            receiver.identity_update_sent = getattr(donor, "identity_update_sent", False)
            receiver.prior_unknown_session_ids = list(getattr(donor, "prior_unknown_session_ids", []))
            donor.unknown_verdict_time = None
            donor.unknown_verdict_session_id = None
            donor.prior_unknown_session_ids = []
        if getattr(donor, "entry_logged_as_unknown", False):
            receiver.entry_logged_as_unknown = True
            receiver.roi_entry_logged = True
            donor.entry_logged_as_unknown = False
        if donor_tid in self.track_last_unknown_alert_time and receiver_tid not in self.track_last_unknown_alert_time:
            self.track_last_unknown_alert_time[receiver_tid] = self.track_last_unknown_alert_time.pop(donor_tid)
        if donor_tid in self.track_last_unauthorized_alert_time and receiver_tid not in self.track_last_unauthorized_alert_time:
            self.track_last_unauthorized_alert_time[receiver_tid] = self.track_last_unauthorized_alert_time.pop(donor_tid)

    @staticmethod
    def _is_double_box_glitch(b1: BoundingBox, b2: BoundingBox) -> bool:
        """Hai box gần như trùng nhau là box kép detector sinh cho CÙNG một người, không phải hai người."""
        return b1.is_double_box_glitch(b2)

    def _release_identity(self, person: TrackedPerson, current_time: float, camera_code: str, reason: str) -> None:
        """
        Gỡ danh tính khỏi track (danh tính đó đang được xác nhận bằng khuôn mặt ở một người khác trong frame).
        Track trở thành người chưa xác thực: được quét mặt lại từ đầu, có lại khoảng chờ xác thực tính từ bây giờ,
        rồi bị cảnh báo theo danh tính thật (hoặc UNKNOWN) như một lượt vào ROI bình thường.
        """
        old_code = person.face_info.matched_code if person.face_info else None
        person.face_detected = False
        person.face_info = None
        person.expires_at = None
        person.starts_at = None
        person.is_inherited_identity = False
        person.inherited_mismatch_count = 0
        person.identity_verified_at = None
        person.pending_reverify_code = None
        person.pending_reverify_count = 0
        person.alert_unknown_sent = False
        person.alert_unauthorized_sent = False
        person.alert_after_hours_sent = False
        person.unknown_verdict_time = None
        person.unknown_verdict_session_id = None
        person.prior_unknown_session_ids = []
        person.identity_update_sent = False
        person.entry_logged_as_unknown = False
        person.roi_entry_logged = False
        self.track_last_unknown_alert_time.pop(person.track_id, None)
        self.track_last_unauthorized_alert_time.pop(person.track_id, None)
        if person.is_in_roi:
            person.roi_enter_time = current_time
        # Chỉ về VERIFYING khi đang đứng trong ROI. Đang ở ngoài ROI (thường là sát mép khung) thì về NEUTRAL: logic
        # xét quyền bỏ qua track ngoài ROI nên trước đây track bị kẹt VERIFYING tới khi chân chạm lại ROI (18/12).
        new_state = "VERIFYING" if person.is_in_roi else "NEUTRAL"
        logger.warning(
            f"🧭 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id}: gỡ danh tính [{old_code}] ({reason}) "
            f"-> {new_state} ({'trong' if person.is_in_roi else 'ngoài'} ROI, khung {person.bbox.to_int_xyxy()})"
        )
        self._set_security_display_state(person, new_state, camera_code, reason)

    def _enforce_unique_identities(
        self, detected_tracks: List[Tuple[int, BoundingBox]], current_time: float, camera_code: str
    ) -> None:
        """
        Một người chỉ đứng ở một chỗ: trong cùng frame không được có hai box đang thấy mang cùng một mã người.
        Xảy ra khi người A bị người B che -> ByteTrack đẩy track của A sang B (hoặc B kế thừa danh tính của A),
        rồi A hiện ra lại và được nhận diện đúng trên track mới. Track được xác nhận bằng mặt GẦN NHẤT giữ danh tính
        (cùng frame thì điểm khớp cao hơn giữ); track kia bị gỡ danh tính. Hai box chỉ là box kép của cùng một người
        thì để khối khử trùng lặp xử lý.
        """
        boxes = {tid: b for tid, b in detected_tracks if tid >= 0}
        claims: Dict[str, List[Tuple[int, float, float, bool]]] = {}
        for tid in boxes:
            pending = tid not in self.active_tracks
            if pending:
                face = self.pending_faces.get(tid)
                verified_at = getattr(face, "matched_at", None) if face else None
            else:
                p = self.active_tracks[tid]
                face = p.face_info if p.face_detected else None
                verified_at = getattr(p, "identity_verified_at", None)
            code = getattr(face, "matched_code", None) if face else None
            if not code:
                continue
            score = float(getattr(face, "score", 0.0) or 0.0)
            claims.setdefault(code, []).append((tid, verified_at, score, pending))

        for code, holders in claims.items():
            if len(holders) < 2:
                continue
            winner = max(holders, key=lambda h: (h[1] if h[1] is not None else float("-inf"), h[2]))
            if winner[1] is None:
                continue  # Không track nào tự xác nhận bằng mặt: chờ quét lại mặt phân xử
            for tid, _verified_at, _score, pending in holders:
                if tid == winner[0] or self._is_double_box_glitch(boxes[tid], boxes[winner[0]]):
                    continue
                if pending:
                    self.pending_faces.pop(tid, None)
                    continue
                self._release_identity(
                    self.active_tracks[tid], current_time, camera_code,
                    f"{code} đang được nhận diện bằng khuôn mặt ở Track #{winner[0]}"
                )

    def _within_identity_grace(self, person: TrackedPerson, current_time: float) -> bool:
        """
        Người VỪA được khớp mặt mà quyết định quyền chưa về: chờ thêm tối đa ACCESS_CHECK_TIMEOUT_SECONDS + 0.2s
        tính từ lúc khớp mặt (check-entry gọi 1 lần, hết timeout thì có kết quả fallback). Tránh cảnh báo
        UNAUTHORIZED/INTRUSION sai cho người có quyền chỉ vì được nhận ra sau khi grace 1.5s từ lúc vào ROI đã hết.
        """
        matched_at = getattr(person.face_info, "matched_at", None) if person.face_info else None
        if matched_at is None:
            return False
        wait = float(settings.ACCESS_CHECK_TIMEOUT_SECONDS) + ACCESS_DECISION_EXTRA_WAIT_SECONDS
        return (current_time - matched_at) < wait

    def _has_usable_face_since(self, person: TrackedPerson, since: float) -> bool:
        """Từ mốc `since` (lúc vào ROI) đã có khuôn mặt qua bộ lọc chất lượng gắn vào track này chưa."""
        if not (person.face_detected and person.face_info):
            return False
        seen_at = getattr(person.face_info, "seen_at", None)
        return seen_at is not None and seen_at >= since

    def _unknown_verdict_active(self, person: TrackedPerson, current_time: float) -> bool:
        """Người này đã bị chốt cảnh báo không danh tính và còn trong unknown_alert_cooldown."""
        t = getattr(person, "unknown_verdict_time", None)
        return t is not None and (current_time - t) < self.unknown_alert_cooldown

    @staticmethod
    def _adopt_access_decision(person: TrackedPerson, result: FaceDetectionResult, camera_code: str) -> None:
        """Chép quyết định quyền của lượt vào ROI sang khuôn mặt của chính track (cùng mã người)."""
        face = person.face_info
        for attr in ("is_authorized", "access_reason", "area_name", "access_source", "access_deny_reason",
                     "expires_at", "starts_at", "access_verification_status"):
            if hasattr(result, attr):
                setattr(face, attr, getattr(result, attr))
        face.access_checked = True
        person.starts_at = getattr(result, "starts_at", None)
        person.expires_at = getattr(result, "expires_at", None)
        logger.info(
            f"🔁 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id}: nhận kết quả quyền của lượt vào ROI cho "
            f"{face.matched_code}: {'HỢP LỆ' if face.is_authorized else 'TỪ CHỐI'}"
        )

    def _absorb_late_identity(self, person: TrackedPerson, matched_code: Optional[str], camera_code: str) -> None:
        """
        Một lượt vào ROI chỉ có một cảnh báo: đã chốt UNKNOWN / PERSON_INTRUSION (người lạ) mà sau đó mới nhận ra mặt
        -> KHÔNG phát cảnh báo thứ hai. Đánh dấu đã cảnh báo, cooldown tính từ lúc chốt cảnh báo đầu
        (hết cooldown thì người vẫn còn đó có thể bị cảnh báo lại như bình thường).
        """
        verdict_t = person.unknown_verdict_time
        person.alert_unauthorized_sent = True
        self.track_last_unauthorized_alert_time[person.track_id] = verdict_t
        if matched_code:
            prev = self.user_last_unauthorized_alert_time.get(matched_code)
            self.user_last_unauthorized_alert_time[matched_code] = verdict_t if prev is None else max(prev, verdict_t)
        # Hàm này chạy lại mỗi frame khi người còn đứng đó: chỉ ghi log lần đầu cho mỗi (track, mã người)
        key = (person.track_id, matched_code)
        if key not in self._absorb_logged:
            if len(self._absorb_logged) > 500:
                self._absorb_logged.clear()
            self._absorb_logged.add(key)
            logger.info(
                f"🔒 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id}: đã chốt cảnh báo người lạ trước đó, "
                f"nhận ra {matched_code} muộn -> không phát thêm cảnh báo"
            )

    @staticmethod
    def _roi_boxes_overlap(first: BoundingBox, second: BoundingBox) -> bool:
        return first.iou(second) > 0.30 or first.intersection_ratio(second) > 0.50

    @staticmethod
    def _is_backend_timeout_failure(person: TrackedPerson) -> bool:
        face = person.face_info if person.face_detected else None
        if not face:
            return False
        if getattr(face, "access_verification_status", None) == "UNVERIFIED_TIMEOUT":
            return True
        reason_low = (getattr(face, "access_reason", None) or "").lower()
        return "backend không phản hồi" in reason_low or "không thể kết nối" in reason_low

    @staticmethod
    def _build_violation_event_and_details(
        matched_name: Optional[str],
        matched_code: Optional[str],
        reason_str: Optional[str],
        deny_reason_code: Optional[str],
        is_active: bool,
        after_hours: bool,
        location_display: str,
        backend_timeout: bool,
        fallback_reason: str = "Không có quyền",
    ) -> Tuple[str, str, Optional[str], str]:
        """Build (event_type, detail_msg, verification_status, minimal_reason) uniformly for ROI & late-upgrade alerts."""
        clean_reason = re.sub(r"\[[A-Z0-9_:\s]+\]\s*", "", reason_str or "").strip()
        if is_identity_gone_reason(reason_str, deny_reason_code):
            if after_hours:
                return "PERSON_INTRUSION", f"[PERSON_INTRUSION] Vị trí: {location_display}", None, "Ngoài giờ hoạt động"
            return "UNKNOWN_PERSON", f"[UNKNOWN_PERSON] Vị trí: {location_display}", None, "Người lạ"

        person_label = _format_person_label(matched_name, matched_code)

        if backend_timeout:
            timeout_reason = "Chưa xác minh được quyền vào (Backend không phản hồi / quá thời gian)"
            ev_type = "PERSON_INTRUSION" if after_hours else "UNAUTHORIZED_PERSON"
            detail = f"[{ev_type}] Tên: {person_label}\nLý do: {timeout_reason}\nVị trí: {location_display}"
            return ev_type, detail, "UNVERIFIED_TIMEOUT", timeout_reason

        if after_hours:
            detail = f"[PERSON_INTRUSION] Tên: {person_label}\nLý do: Ngoài giờ hoạt động\nVị trí: {location_display}"
            return "PERSON_INTRUSION", detail, None, "Ngoài giờ hoạt động"

        r_low = (clean_reason or "").lower()
        if deny_reason_code:
            minimal_reason = GUEST_DENY_REASON_LABELS.get(deny_reason_code, "Không có quyền")
        elif not is_active:
            minimal_reason = "Tài khoản bị khóa"
        elif "cấp độ" in r_low or "level" in r_low:
            minimal_reason = "Cấp độ không đủ"
        elif "chưa tới" in r_low and any(k in r_low for k in ["giờ", "đơn", "khung"]):
            minimal_reason = "Chưa tới giờ duyệt"
        elif "hết hạn" in r_low and any(k in r_low for k in ["đơn", "lượt", "sử dụng"]):
            minimal_reason = "Hết hạn đơn duyệt"
        elif "phân công" in r_low:
            minimal_reason = "Chưa tới ngày trực" if ("chưa" in r_low) else "Hết hạn phân công"
        elif "khách" in r_low:
            minimal_reason = "Ngoài giờ tiếp khách"
        else:
            minimal_reason = fallback_reason
        detail = f"[UNAUTHORIZED_PERSON] Tên: {person_label}\nLý do: {minimal_reason}\nVị trí: {location_display}"
        return "UNAUTHORIZED_PERSON", detail, None, minimal_reason

    def _find_active_zone_unknown_anchor(
        self,
        camera_code: str,
        zone_label: Optional[str],
        bbox: BoundingBox,
        current_time: float,
        track_id: Optional[int] = None,
        track_first_seen: Optional[float] = None,
    ) -> Optional[Dict[str, Any]]:
        """
        Tìm anchor cảnh báo người lạ/ngoài giờ gần đây tại cùng (camera, zone, vị trí vật lý)
        khi track cũ đã bị xoá hoặc khuất, giúp giữ nguyên cooldown cho cùng một người đứng tại chỗ.
        G1 (TH9): track từng hiển thị CÙNG LÚC với track của anchor là người khác -> không ghép vào anchor đó.
        G1: anchor của lượt đã rời ROI chỉ ghép khi track mới xuất hiện trong TRACK_COASTING_SECONDS kể
        từ lúc track của anchor mất dấu (đổi ID); xuất hiện muộn hơn là người khác -> cảnh báo riêng.
        """
        key = (camera_code or "", zone_label or "DEFAULT")
        anchors = self._zone_unknown_alert_anchors.get(key)
        if not anchors:
            return None

        fresh = [a for a in anchors if (current_time - a["alert_time"]) < self.unknown_alert_cooldown]
        if fresh:
            self._zone_unknown_alert_anchors[key] = fresh
        else:
            self._zone_unknown_alert_anchors.pop(key, None)
            return None

        bc = bbox.center
        bw = max(1.0, bbox.width)
        bh = max(1.0, bbox.height)
        for anchor in reversed(fresh):
            old_tid = anchor["track_id"]
            if track_id is not None and track_id in anchor.get("co_visible", ()):
                continue
            # Anchor của chính track này: cooldown theo track (track_last_unknown_alert_time) đã lo, không ghép lại
            if old_tid == track_id:
                continue
            # Người của anchor đã đi ra khỏi mép khung: người mới ở chỗ đó là người khác -> cảnh báo riêng
            if anchor.get("exited_frame"):
                continue
            old_p = self.active_tracks.get(old_tid)
            if old_p is not None and getattr(old_p, "is_currently_visible", True):
                continue
            # Người phía sau không thể là chủ anchor đi tới: tính khoảng mất dấu tới lúc track mới XUẤT HIỆN,
            # không tới lúc chốt cảnh báo (muộn hơn nhiều giây)
            if (old_p is not None and track_first_seen is not None
                    and self.is_distinct_person_over_time(old_p, bbox, track_first_seen, track_id)):
                continue
            if anchor.get("left_roi") and track_first_seen is not None:
                lost_at = anchor.get("last_seen", anchor["alert_time"])
                if old_p is not None:
                    lost_at = max(lost_at, old_p.last_seen_time)
                if (track_first_seen - lost_at) > TRACK_COASTING_SECONDS:
                    continue
            ab = anchor["bbox"]
            ac = ab.center
            aw = max(1.0, ab.width)
            ah = max(1.0, ab.height)
            same_spot = (
                bbox.iou(ab) > 0.20
                or bbox.intersection_ratio(ab) > 0.35
                or (abs(bc.x - ac.x) <= 0.5 * max(bw, aw) and abs(bc.y - ac.y) <= 0.5 * max(bh, ah))
            )
            if same_spot:
                return anchor
        return None

    def _record_zone_unknown_anchor(
        self,
        camera_code: str,
        zone_label: Optional[str],
        bbox: BoundingBox,
        current_time: float,
        track_id: int,
        session_id: str,
        left_roi: bool = False,
        roi_pass: Optional[RoiPass] = None,
    ) -> None:
        key = (camera_code or "", zone_label or "DEFAULT")
        anchors = [
            a for a in self._zone_unknown_alert_anchors.get(key, [])
            if (current_time - a["alert_time"]) < self.unknown_alert_cooldown and a["track_id"] != track_id
        ]
        anchors.append({
            "bbox": copy.copy(bbox),
            "alert_time": current_time,
            "track_id": track_id,
            "session_id": session_id,
            # Cập nhật tiếp ở cuối mỗi frame khi track của anchor còn hiển thị (_update_co_visibility)
            "co_visible": set(roi_pass.co_visible if roi_pass else self._co_visible.get(track_id, ())),
            # Lần cuối track của anchor còn được detector trả về (cập nhật ở _update_co_visibility)
            "last_seen": roi_pass.last_seen_at if roi_pass else current_time,
            # Người của anchor đã rời ROI trước khi mất dấu: chỉ ghép track mới xuất hiện trong
            # TRACK_COASTING_SECONDS (đổi ID). Anchor người đứng / biến mất trong ROI giữ cách ghép cũ (chống bão
            # cảnh báo khi YOLO mất dấu người đứng yên, test_bugfixes_cam005).
            "left_roi": left_roi,
        })
        self._zone_unknown_alert_anchors[key] = anchors[-16:]

    def _rekey_zone_anchors(self, old_tid: int, new_tid: int, now: float) -> None:
        """
        Track cũ bị gộp sang track mới (cùng một người, đã chuyển cờ cảnh báo): anchor cảnh báo người lạ của track cũ
        đi theo track mới. Không chuyển thì anchor mồ côi (track cũ đã xoá) không còn được cập nhật lúc người ra ROI và
        nuốt cảnh báo của người đến sau suốt 30 s (CAM-005 16/12 #153 -> #155 -> #153, rồi #205).
        """
        if old_tid == new_tid:
            return
        for anchors in self._zone_unknown_alert_anchors.values():
            for anchor in anchors:
                if anchor["track_id"] == old_tid:
                    # Cùng luật ghép anchor: người đã rời ROI quá TRACK_COASTING_SECONDS thì track mới là người khác
                    if anchor.get("left_roi") and now - anchor.get("last_seen", anchor["alert_time"]) > TRACK_COASTING_SECONDS:
                        continue
                    anchor["track_id"] = new_tid
                    anchor.get("co_visible", set()).discard(new_tid)

    def _mark_anchor_left_roi(self, track_id: int, left_roi: bool) -> None:
        """Cập nhật cờ left_roi cho anchor cảnh báo người lạ của track theo lần thấy track ra / vào ROI gần nhất."""
        for anchors in self._zone_unknown_alert_anchors.values():
            for anchor in anchors:
                if anchor["track_id"] == track_id:
                    anchor["left_roi"] = left_roi

    def _apply_zone_unknown_cooldown_if_matched(
        self,
        person: TrackedPerson,
        camera_code: str,
        zone_label: Optional[str],
        after_hours: bool,
        current_time: float,
        roi_pass: Optional[RoiPass] = None,
    ) -> bool:
        anchor = self._find_active_zone_unknown_anchor(
            camera_code, zone_label, person.bbox, current_time, track_id=person.track_id,
            track_first_seen=roi_pass.entered_at if roi_pass else person.first_seen_time,
        )
        if anchor is None:
            return False
        alert_t = anchor["alert_time"]
        person.alert_unknown_sent = True
        self.track_last_unknown_alert_time[person.track_id] = alert_t
        person.unknown_verdict_time = alert_t
        person.unknown_verdict_session_id = anchor["session_id"]
        if after_hours:
            person.alert_after_hours_sent = True
            self._set_security_display_state(person, "INTRUSION", camera_code, "Đột nhập ngoài giờ")
        else:
            self._set_security_display_state(person, "UNKNOWN", camera_code, "Người lạ trong vùng ROI")
        return True

    @staticmethod
    def _can_upgrade_to_spoof(person: TrackedPerson) -> bool:
        """Nâng cấp lên FACE_SPOOF khi đã bị gắn cờ ảnh in và chưa phát FACE_SPOOF cho track này."""
        return bool(getattr(person, "liveness_flagged", False) and not getattr(person, "alert_spoof_sent", False))

    @staticmethod
    def _tailgating_upgrade_needed(person: TrackedPerson) -> bool:
        """Track đang giữ phiên TAILGATING chưa đóng và vừa xác nhận vi phạm cụ thể hơn."""
        return bool(getattr(person, "tailgating_alert_sent", False) and not getattr(person, "tailgating_superseded_sent", False))

    def _emit_identityless_alert(
        self,
        person: TrackedPerson,
        camera_code: str,
        area_name: Optional[str],
        roi_label: str,
        after_hours: bool,
        current_time: float,
        generated_alerts: List[SecurityAlertEvent],
        state_reason: str,
        reason: Optional[str] = None,
        left_roi: bool = False,
        roi_pass: Optional[RoiPass] = None,
    ) -> None:
        """
        Chốt cảnh báo KHÔNG danh tính cho người chưa xác thực: FACE_SPOOF, UNKNOWN_PERSON (trong giờ) / PERSON_INTRUSION (ngoài giờ).
        reason (nếu có) ghi vào details dạng "Lý do: ..." trước "Vị trí: ..." (Backend lấy phần sau "Lý do:" làm lý do
        nhật ký ra vào camera, FE parseIncidentNotes tách nhãn "Lý do").
        """
        spoof_upgrade = self._can_upgrade_to_spoof(person)
        last_track_ts = self.track_last_unknown_alert_time.get(person.track_id)
        cooldown_time = roi_pass.last_seen_at if reason == FAST_PASS_REASON and roi_pass else current_time
        if not spoof_upgrade and last_track_ts is not None and (cooldown_time - last_track_ts) < self.unknown_alert_cooldown:
            return
        if not person.liveness_flagged and self._apply_zone_unknown_cooldown_if_matched(
            person, camera_code, roi_label, after_hours, current_time, roi_pass
        ):
            return
        # G1 (TH9): KHÔNG áp camera_unknown_min_interval cho cảnh báo mất dấu:
        # người thứ hai chạy qua trong vài giây sau người thứ nhất vẫn phải có cảnh báo riêng. Chỉ giữ cooldown theo track.

        target_area_name = getattr(person.face_info, "area_name", None) if person.face_info else None
        raw_loc = target_area_name or area_name or (f"Khu vực camera {camera_code}" if camera_code else "Khu vực giám sát")
        if not isinstance(raw_loc, str):
            raw_loc = "Khu vực giám sát"
        location_display = re.sub(r"\s*\([^)]*(?:vùng|roi)[^)]*\)", "", raw_loc, flags=re.IGNORECASE).strip() or raw_loc

        reason_part = f"Lý do: {reason}\n" if reason else ""
        is_spoof = bool(getattr(person, "liveness_flagged", False))
        if is_spoof:
            self._set_security_display_state(person, "SPOOF", camera_code, "Giả mạo ảnh in")
            evt_type = "FACE_SPOOF"
            # FACE_SPOOF không mang dòng "Lý do" (loại sự cố đã tự nói lên lý do; FE từng suy ra nhầm "Không có quyền")
            det_msg = f"[FACE_SPOOF] Vị trí: {location_display}"
        elif after_hours:
            self._set_security_display_state(person, "INTRUSION", camera_code, "Đột nhập ngoài giờ")
            evt_type = "PERSON_INTRUSION"
            det_msg = f"[{evt_type}] {reason_part}Vị trí: {location_display}"
        else:
            self._set_security_display_state(person, "UNKNOWN", camera_code, state_reason)
            evt_type = "UNKNOWN_PERSON"
            det_msg = f"[{evt_type}] {reason_part}Vị trí: {location_display}"

        prior_session_id = None
        if getattr(person, "tailgating_alert_sent", False) and not getattr(person, "tailgating_superseded_sent", False):
            prior_session_id = getattr(person, "tailgating_session_id", None)
        elif getattr(person, "alert_unknown_sent", False) and getattr(person, "unknown_verdict_session_id", None):
            if is_spoof:
                prior_session_id = person.unknown_verdict_session_id

        session_id = self._start_unknown_verdict(person, current_time, roi_pass.pass_id if roi_pass else None, prior_session_id)
        if reason == FAST_PASS_REASON:
            marker_bbox = roi_pass.evidence_bbox if roi_pass else (person.last_roi_bbox or person.bbox)
            self.fast_pass_markers[session_id] = {
                "bbox": copy.copy(marker_bbox),
                "time": current_time,
                "track_id": person.track_id,
            }
            if roi_pass:
                self._debug_roi_pass(roi_pass, "TẠO DẤU")
        if is_spoof:
            person.alert_spoof_sent = True
        if prior_session_id and prior_session_id == getattr(person, "tailgating_session_id", None):
            person.tailgating_superseded_sent = True
        generated_alerts.append(SecurityAlertEvent(
            camera_code=camera_code,
            event_type=evt_type,
            track_id=person.track_id,
            confidence=person.bbox.confidence,
            details=det_msg,
            location={"label": roi_label},
            roi_session_id=session_id,
            supersedes_session_id=prior_session_id,
            evidence_frame=roi_pass.evidence_frame if roi_pass else None,
            evidence_bbox=copy.copy(roi_pass.evidence_bbox) if roi_pass and roi_pass.evidence_bbox else None,
            frame_captured_at=roi_pass.captured_at if roi_pass else None,
        ))
        logger.debug(
            f"🚨 [FrameAnalysisEngine:{camera_code}] VI PHẠM AN NINH: [{evt_type}] "
            f"Track #{person.track_id} ({evt_type}), Vị trí: {location_display}"
        )
        person.alert_unknown_sent = True
        self.last_unknown_alert_time[camera_code] = current_time
        if after_hours:
            person.alert_after_hours_sent = True
        self.track_last_unknown_alert_time[person.track_id] = cooldown_time
        self._record_zone_unknown_anchor(
            camera_code, roi_label, person.bbox, current_time, person.track_id, session_id,
            left_roi=left_roi, roi_pass=roi_pass
        )

    def active_fast_pass_markers(self, current_time: Optional[float] = None) -> List[Dict[str, Any]]:
        """Return unexpired markers whose box is clear of currently detected tracks."""
        if not self.fast_pass_markers:
            return []
        now = time.time() if current_time is None else current_time
        ttl = float(settings.UNKNOWN_MARKER_SECONDS or 0.0)
        for sid in [sid for sid, m in self.fast_pass_markers.items() if (now - m["time"]) >= ttl]:
            del self.fast_pass_markers[sid]
        shown = []
        for pass_id, marker in self.fast_pass_markers.items():
            overlap = next((tid for tid, box in self._visible_roi_boxes.items()
                            if self._roi_boxes_overlap(marker["bbox"], box)), None)
            if overlap is None:
                shown.append(marker)
            elif self._track_debug_enabled():
                track_debug_logger.debug("ẨN DẤU pass_id=%s chồng track_id=%s", pass_id, overlap)
        return shown

    def _debug_roi_pass(self, roi_pass: RoiPass, event: str, detail: str = "") -> None:
        if self._track_debug_enabled():
            track_debug_logger.debug("%s pass_id=%s track_id=%s %s", event, roi_pass.pass_id,
                                     roi_pass.track_id, detail)

    def _open_roi_pass(self, person, camera_code, roi_label, now, frame, captured_at, *, born_in_roi=False):
        roi_pass = RoiPass(str(uuid.uuid4()), person, camera_code, roi_label, now, now,
                           copy.copy(person.bbox), now, born_in_roi=born_in_roi,
                           evidence_frame=frame, captured_at=captured_at)
        self.roi_passes[roi_pass.pass_id] = roi_pass
        self._roi_pass_by_track[person.track_id] = roi_pass
        roi_pass.co_visible.update(set(self._visible_roi_boxes) - {person.track_id})
        return roi_pass

    def _qualify_roi_pass(self, roi_pass: RoiPass, kind: str) -> None:
        if roi_pass.entry_kind is None:
            roi_pass.entry_kind = kind
            self._debug_roi_pass(roi_pass, "LƯỢT VÀO", kind)

    def _conclude_roi_pass(self, roi_pass: RoiPass, outcome: str, now: float) -> None:
        roi_pass.conclusion = outcome
        roi_pass.concluded_at = now
        roi_pass.evidence_frame = None
        self._debug_roi_pass(roi_pass, "CHỐT LƯỢT", f"{outcome} sau {now - roi_pass.entered_at:.3f}s")

    def _transfer_roi_pass(self, old_tid: int, person: TrackedPerson, now: float) -> None:
        roi_pass = self._roi_pass_by_track.pop(old_tid, None)
        if not roi_pass:
            return
        # A queued access check still belongs to the original person. A new ID must verify itself.
        if roi_pass.requested_at is not None and not roi_pass.conclusion:
            self._debug_roi_pass(roi_pass, "THAY TRACK", f"{old_tid} → {person.track_id}, giữ yêu cầu cũ")
            return
        if (roi_pass.conclusion == "C5" and roi_pass.left_roi
                and now - roi_pass.last_seen_at > TRACK_COASTING_SECONDS
                and person.unknown_verdict_session_id == roi_pass.pass_id):
            # A departed person's cooldown only follows an ID switch within the coasting window.
            person.unknown_verdict_time = None
            person.unknown_verdict_session_id = None
            person.prior_unknown_session_ids = []
            person.alert_unknown_sent = False
            person.alert_after_hours_sent = False
            person.identity_update_sent = False
            self.track_last_unknown_alert_time.pop(person.track_id, None)
            return
        if roi_pass.conclusion or person.track_id in self._roi_pass_by_track:
            if not roi_pass.conclusion:
                self._conclude_roi_pass(roi_pass, "GỘP TRACK", now)
            return
        self._inherit_tailgating_flags(roi_pass.person, person)
        roi_pass.person = person
        roi_pass.last_seen_at = now
        self._roi_pass_by_track[person.track_id] = roi_pass
        self._rekey_zone_anchors(old_tid, person.track_id, now)
        self._debug_roi_pass(roi_pass, "THAY TRACK", f"{old_tid} → {person.track_id}")

    def drop_inherited_roi_history(self, person: TrackedPerson, camera_code: str) -> bool:
        """
        Danh tính kế thừa vừa bị gỡ (khuôn mặt rõ là người khác): lịch sử "đã vào ROI" kế thừa cùng danh tính đó cũng
        không phải của người này. Track đang ở ngoài ROI và CHƯA tự vào ROI -> quên lịch sử đó, chỉ xét khi người này
        tự bước vào ROI (18/12 CAM-005 #51 đứng ngoài ROI vẫn bị báo người lạ vì kế thừa lượt vào ROI của #37).
        """
        if person.is_in_roi:
            return False
        roi_pass = self._roi_pass_by_track.get(person.track_id)
        if roi_pass is not None and (
            roi_pass.conclusion or roi_pass.entry_kind or roi_pass.born_in_roi or roi_pass.requested_at is not None
        ):
            return False
        if roi_pass is not None:
            self._roi_pass_by_track.pop(person.track_id, None)
            self.roi_passes.pop(roi_pass.pass_id, None)
        person.has_entered_roi = False
        person.roi_first_entered_time = None
        self._set_security_display_state(person, "NEUTRAL", camera_code, "Gỡ danh tính kế thừa, đang ở ngoài ROI")
        logger.info(
            f"🧹 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id}: gỡ danh tính kế thừa khi đang ngoài ROI "
            f"-> bỏ lịch sử vào ROI kế thừa, chỉ xét khi tự vào ROI"
        )
        return True

    @staticmethod
    def _inherit_tailgating_flags(old: Optional[TrackedPerson], new: TrackedPerson) -> None:
        """Track mới thay track đã bị báo trà trộn: mang cờ trà trộn sang NGAY trong frame này. Pipeline chỉ đồng bộ
        cờ sau khi engine chạy xong, nên trước đây track mới bị chốt người lạ thêm một lần
        (18/12 CAM-005 #66 TAILGATING -> #68 kế thừa, cùng frame phát UNKNOWN_PERSON)."""
        if old is None or old is new or not getattr(old, "tailgating_alert_sent", False):
            return
        if getattr(new, "tailgating_alert_sent", False):
            return
        new.tailgating_alert_sent = True
        new.tailgating_session_id = getattr(old, "tailgating_session_id", None)
        new.tailgating_superseded_sent = getattr(old, "tailgating_superseded_sent", False)

    def reset_roi_passes(self) -> None:
        self.roi_passes.clear()
        self._roi_pass_by_track.clear()
        self._visible_roi_boxes.clear()
        self._prev_frame_track_ids.clear()
        self.last_merged_tracks.clear()

    def queue_roi_access_result(self, pass_id: str, face: FaceDetectionResult) -> None:
        self._roi_access_results.put((pass_id, face))

    def _drain_roi_access_results(self) -> None:
        while True:
            try:
                pass_id, face = self._roi_access_results.get_nowait()
            except Empty:
                return
            roi_pass = self.roi_passes.get(pass_id)
            if roi_pass and not roi_pass.callback_received:
                roi_pass.callback_received = True
                roi_pass.result = face

    def _start_crossing_access_check(self, roi_pass, person, now, roi_access_events):
        """Queue an ENTRY for the original pass and keep an independent copy of the matched face."""
        face = person.face_info
        roi_pass.requested_at = now
        roi_pass.access_face = copy.copy(face)
        roi_access_events.append({
            "user_code": face.matched_code,
            "roi_label": roi_pass.roi_label,
            "direction": "ENTRY",
            "duration": 0.0,
            "track_id": person.track_id,
            "force_recheck": True,
            "pass_id": roi_pass.pass_id,
            "access_face": copy.copy(face),
        })
        person.roi_entry_logged = True
        person.entry_logged_as_unknown = False

    @staticmethod
    def _has_inherited_access_check(roi_pass: RoiPass, person: TrackedPerson) -> bool:
        """Keep an in-flight check or a reported violation with the track that requested it."""
        previous = roi_pass.inherited_access_pass
        face = person.face_info
        return bool(
            previous is not None and previous.access_face is not None
            and person.is_inherited_identity and person.face_detected and face and face.is_inherited
            and face.matched_code == previous.access_face.matched_code
            and (previous.conclusion is None or (previous.alerted and previous.conclusion in ("C2", "C3")))
        )

    def _process_visible_roi_pass(self, roi_pass, person, after_hours, area_name, now,
                                  roi_access_events, alerts, access_fallback):
        face = person.face_info
        if self._has_inherited_access_check(roi_pass, person):
            return False
        if person.is_inherited_identity and person.security_display_state == "AUTHORIZED" and face and face.matched_code:
            # Keep the parent merge's decision under the existing access rules until face re-verification.
            return False
        match = face and face.matched_code and not (person.is_inherited_identity or face.is_inherited)
        if roi_pass.access_face and match and face.matched_code != roi_pass.access_face.matched_code:
            if not person.is_in_roi:
                # A re-verification outside the ROI does not log ENTRY for the new identity.
                return False
            # Retain A's request and evidence while B starts its own verification.
            roi_pass.person = copy.copy(person)
            roi_pass.person.face_info = roi_pass.access_face
            roi_pass.person.unknown_verdict_session_id = None
            roi_pass.person.prior_unknown_session_ids = []
            roi_pass.person.unknown_verdict_time = None
            roi_pass = self._open_roi_pass(person, roi_pass.camera_code, roi_pass.roi_label, now,
                                          roi_pass.evidence_frame, roi_pass.captured_at)
            self._qualify_roi_pass(roi_pass, "DWELL")
        if match:
            if roi_pass.requested_at is None and (person.is_in_roi or roi_pass.left_roi or roi_pass.entry_kind):
                self._start_crossing_access_check(roi_pass, person, now, roi_access_events)
            if roi_pass.requested_at is not None and (not roi_pass.conclusion or roi_pass.alerted):
                if roi_pass.result is None and face.access_checked and not roi_pass.allow_from_cache and (
                    not roi_pass.conclusion or roi_pass.conclusion in ("C4", "C5") and not roi_pass.identity_updated
                ):
                    # A decision already held by the live track (fresh cache or the single-frame path).
                    roi_pass.result = copy.copy(face)
                handled = self._resolve_roi_pass_access(roi_pass, after_hours, area_name, now, alerts, access_fallback)
                if handled or not roi_pass.conclusion:
                    if not roi_pass.conclusion and not roi_pass.allow_from_cache:
                        self._set_security_display_state(person, "VERIFYING", roi_pass.camera_code, "Đang xác thực")
                    return True
                if roi_pass.conclusion in ("C4", "C5") and roi_pass.alerted and not face.access_checked:
                    return True
            return False
        if roi_pass.conclusion or self._unknown_verdict_active(person, now):
            if (
                roi_pass.conclusion == "C4" and roi_pass.alerted and person.is_in_roi
                and not (face and face.matched_code) and not self._unknown_verdict_active(person, now)
            ):
                # Stranger still standing after unknown_alert_cooldown: the existing reminder logic decides.
                return False
            # Bị khoá ảnh in mà chưa bắn FACE_SPOOF -> mở đường nâng cấp lên FACE_SPOOF, dù cảnh báo người lạ đang còn hiệu
            # lực là của chính lượt này (C4) hay kế thừa từ track trước khi ByteTrack đổi id (CAM-005 #1495 -> #1518).
            # Trước đây chỉ mở khi chính lượt này đã C4 + alerted nên FACE_SPOOF của track kế thừa bị nuốt.
            if (
                person.is_in_roi
                and not (face and face.matched_code)
                and self._can_upgrade_to_spoof(person)
            ):
                return False
            return True
        if roi_pass.requested_at is not None:
            return True
        if not person.is_in_roi and (
            roi_pass.touched_edge_only or not (roi_pass.left_roi or roi_pass.entry_kind)
        ):
            return True
        spoof = person.liveness_flagged
        elapsed = now - roi_pass.entered_at
        if not spoof and (
            elapsed < self.access_grace_period
            or (elapsed < self.access_grace_period + self.identity_hold_seconds
                and self._has_usable_face_since(person, roi_pass.entered_at))
            or (person.liveness_pending_since is not None
                and elapsed < self.access_grace_period + float(settings.FACE_LIVENESS_PENDING_MAX_SECONDS or 0.0))
            # Vừa đổi từ động vật sang người (YOLO dao động giữa con vật và tay/chân người cạnh nó): chờ thêm
            or (getattr(person, "animal_to_person_at", None) is not None
                and now - person.animal_to_person_at < float(settings.AI_ANIMAL_TO_PERSON_UNKNOWN_HOLD_SECONDS))
        ):
            self._set_security_display_state(person, "VERIFYING", roi_pass.camera_code, "Đang xác thực")
            return not person.is_in_roi or bool(face and face.matched_code)
        if getattr(person, "tailgating_alert_sent", False) and not spoof:
            self._conclude_roi_pass(roi_pass, "C4 (tailgating)", now)
            return True
        allowed = spoof or self._stranger_alert_allowed(after_hours)
        last = self.last_unknown_alert_time.get(roi_pass.camera_code)
        if person.is_in_roi and not person.roi_entry_logged and not getattr(person, "tailgating_alert_sent", False):
            roi_access_events.append({
                "user_code": "UNKNOWN", "roi_label": roi_pass.roi_label, "direction": "ENTRY", "duration": 0.0,
            })
            person.roi_entry_logged = True
            person.entry_logged_as_unknown = True
        if allowed and not spoof and last is not None and now - last < self.camera_unknown_min_interval:
            return True
        if allowed:
            count = len(alerts)
            self._emit_identityless_alert(person, roi_pass.camera_code, area_name, roi_pass.roi_label,
                                          after_hours, now, alerts, "Người lạ trong vùng ROI", roi_pass=roi_pass)
            roi_pass.alerted = len(alerts) != count
        else:
            self._set_security_display_state(person, "NEUTRAL", roi_pass.camera_code, "Cảnh báo đã tắt")
        self._conclude_roi_pass(roi_pass, "C4" if allowed else "C4 (cổng tắt)", now)
        return True

    def _resolve_roi_pass_access(self, roi_pass, after_hours, area_name, now, alerts, access_fallback):
        if roi_pass.requested_at is None:
            return False
        result = roi_pass.result
        if result is None:
            waited = now - roi_pass.requested_at >= (
                settings.ACCESS_CHECK_TIMEOUT_SECONDS + ACCESS_DECISION_EXTRA_WAIT_SECONDS
            )
            # A pass already alerted as a stranger (C4/C5) and later recognised still fails closed when the check
            # gets no answer: same as main, the incident is updated with the identity as UNVERIFIED_TIMEOUT.
            late_unanswered = (
                roi_pass.conclusion in ("C4", "C5") and roi_pass.alerted and not roi_pass.identity_updated
            )
            if not waited or (roi_pass.conclusion and not late_unanswered):
                return False
            result = copy.copy(roi_pass.access_face)
            if access_fallback is not None:
                result = access_fallback(roi_pass.camera_code, result, now)
            else:
                result.is_authorized = False
                result.access_checked = True
                result.access_verification_status = "UNVERIFIED_TIMEOUT"
        person = roi_pass.person
        current = self._roi_pass_by_track.get(person.track_id) is roi_pass and (
            self.active_tracks.get(person.track_id) is person
        )
        safe_face = (current and person.face_info and not person.is_inherited_identity
                     and not person.face_info.is_inherited
                     and person.face_info.matched_code == roi_pass.access_face.matched_code)
        if roi_pass.conclusion and (not roi_pass.alerted or roi_pass.identity_updated):
            # Lượt đã chốt mà không có cảnh báo của chính lượt để cập nhật (VD: C4 bị cooldown vùng chặn, cảnh báo người
            # lạ thuộc track trước): kết quả hỏi quyền vẫn là quyết định cho chính người này. Trước đây bị bỏ, track giữ
            # access_checked=False, hết thời gian chờ thì bị coi là KHÔNG CÓ QUYỀN dù Backend trả HỢP LỆ
            # (CAM-005 18/12 11:34:19 #288 SE194249: HỢP LỆ -> 1.7s sau IDENTITY_UPDATE UNAUTHORIZED).
            if safe_face and result is not None and result.access_checked and not person.face_info.access_checked:
                self._adopt_access_decision(person, result, roi_pass.camera_code)
            roi_pass.result = None
            return False
        target = person if safe_face else copy.copy(person)
        target.face_info = result
        target.face_detected = True
        target.starts_at = result.starts_at
        target.expires_at = result.expires_at
        authorized = self._check_is_night_authorized(target, after_hours, roi_pass.camera_code, now)
        loc = {"label": roi_pass.roi_label}
        if roi_pass.conclusion:
            if authorized:
                self._adopt_pass_session(target, roi_pass.pass_id)
                target.identity_update_sent = False
                self._emit_authorized_identity_update(target, roi_pass.camera_code, alerts, loc)
                roi_pass.identity_updated = True
                if safe_face:
                    person.alert_unknown_sent = False
                    person.alert_unauthorized_sent = False
                    self._set_security_display_state(person, "AUTHORIZED", roi_pass.camera_code, "Có thẩm quyền hợp lệ")
                roi_pass.result = None
                return True
            if roi_pass.conclusion in ("C4", "C5") and self._violation_alert_allowed(after_hours):
                _, details, _, _ = self._roi_violation_details(target, roi_pass, area_name, after_hours)
                self._adopt_pass_session(target, roi_pass.pass_id)
                target.identity_update_sent = False
                self._emit_identity_update(target, "UNAUTHORIZED", roi_pass.camera_code, alerts, details, loc)
                roi_pass.identity_updated = True
                if safe_face:
                    self._absorb_late_identity(person, result.matched_code, roi_pass.camera_code)
                    self._set_security_display_state(person, "INTRUSION" if after_hours else "UNAUTHORIZED",
                                                     roi_pass.camera_code, details)
                roi_pass.result = None
                return True
            roi_pass.result = None
            return False

        if authorized:
            if safe_face:
                person.alert_unknown_sent = False
                person.alert_unauthorized_sent = False
                self._set_security_display_state(person, "AUTHORIZED", roi_pass.camera_code, "Có thẩm quyền hợp lệ")
            if roi_pass.result is not None and not roi_pass.callback_received and access_fallback is not None:
                # Warm cache may paint the track while the one ENTRY request records the actual decision.
                roi_pass.allow_from_cache = True
                roi_pass.result = None
                return True
            roi_pass.allow_from_cache = False
            self.fast_pass_markers.pop(roi_pass.pass_id, None)
            if self._unknown_verdict_active(target, now):
                self._emit_authorized_identity_update(target, roi_pass.camera_code, alerts, loc)
            self._conclude_roi_pass(roi_pass, "C1", now)
            roi_pass.result = None
            return True

        roi_pass.allow_from_cache = False
        event_type, details, status, _ = self._roi_violation_details(target, roi_pass, area_name, after_hours)
        conclusion = "C3" if status == "UNVERIFIED_TIMEOUT" else "C2"
        allowed = self._violation_alert_allowed(after_hours) and self.alert_gate.allows(event_type, after_hours)
        code = result.matched_code
        last_track = self.track_last_unauthorized_alert_time.get(person.track_id)
        last_user = self.user_last_unauthorized_alert_time.get(code)
        cooldown_at = roi_pass.last_seen_at if conclusion == "C3" else now
        tailgating_upgrade = self._tailgating_upgrade_needed(target) or self._tailgating_upgrade_needed(person)
        if allowed:
            if self._unknown_verdict_active(target, now):
                self._absorb_late_identity(target, code, roi_pass.camera_code)
                self._emit_identity_update(target, "UNAUTHORIZED", roi_pass.camera_code, alerts, details, loc)
            elif tailgating_upgrade or all(
                last is None or cooldown_at - last >= self.unauthorized_alert_cooldown
                for last in (last_track, last_user)
            ):
                alerts.append(SecurityAlertEvent(
                    camera_code=roi_pass.camera_code, event_type=event_type, track_id=person.track_id,
                    confidence=roi_pass.evidence_bbox.confidence, details=details, location=loc,
                    verification_status=status, roi_session_id=roi_pass.pass_id,
                    evidence_frame=roi_pass.evidence_frame,
                    evidence_bbox=copy.copy(roi_pass.evidence_bbox) if roi_pass.evidence_bbox else None,
                    frame_captured_at=roi_pass.captured_at,
                ))
                roi_pass.alerted = True
                if tailgating_upgrade and safe_face:
                    person.tailgating_superseded_sent = True
                if safe_face:
                    self.track_last_unauthorized_alert_time[person.track_id] = cooldown_at
                self.user_last_unauthorized_alert_time[code] = cooldown_at
            if safe_face:
                person.alert_unauthorized_sent = True
                self._set_security_display_state(person, "INTRUSION" if after_hours else "UNAUTHORIZED",
                                                 roi_pass.camera_code, details)
        elif safe_face:
            self._set_security_display_state(person, "NEUTRAL", roi_pass.camera_code, "Cảnh báo đã tắt")
        self._conclude_roi_pass(roi_pass, conclusion if allowed else f"{conclusion} (cổng tắt)", now)
        roi_pass.result = None
        return True

    def _roi_violation_details(self, person, roi_pass, area_name, after_hours):
        face = person.face_info
        fallback = "Không có quyền vào khu vực"
        if face.access_reason:
            fallback = f"{fallback} ({face.access_reason})"
        return self._build_violation_event_and_details(
            face.matched_name, face.matched_code, face.access_reason, face.access_deny_reason,
            face.is_active, after_hours, face.area_name or area_name or roi_pass.roi_label,
            backend_timeout=(not face.is_authorized and self._is_backend_timeout_failure(person)
                             and "dùng tạm cache" not in (face.access_reason or "").lower()),
            fallback_reason=fallback,
        )

    def _sweep_roi_passes(self, camera_code, area_name, now, alerts, access_fallback, *,
                          replacement_candidates=(), yolo_observed=True):
        after_hours = self.is_after_hours(now)
        for roi_pass in list(self.roi_passes.values()):
            person = roi_pass.person
            tid = person.track_id
            owns_track = self._roi_pass_by_track.get(tid) is roi_pass
            live = owns_track and self.active_tracks.get(tid) is person
            visible = self.active_tracks.get(tid) is person and tid in self._visible_roi_boxes
            if visible and yolo_observed:
                roi_pass.last_seen_at = now
                roi_pass.co_visible.update(set(self._visible_roi_boxes) - {tid})
                roi_pass.last_occluders = self._covering_tracks(person.bbox, tid)
                roi_pass.distinct_tracks.update(
                    other for other, box in self._visible_roi_boxes.items()
                    if other != tid and (
                        not self._roi_boxes_overlap(person.bbox, box)
                        or person.bbox.is_front_back_pair(box, settings.AI_TRACK_DEDUP_FOOT_TOLERANCE)
                    )
                )

            if yolo_observed and tid in replacement_candidates and not roi_pass.conclusion:
                candidates = [other for other, box in self._visible_roi_boxes.items()
                              if other != tid and self._roi_boxes_overlap(person.bbox, box)
                              and other not in roi_pass.distinct_tracks
                              and not self.is_distinct_person_over_time(person, box, now, other)]
                if len(candidates) == 1 and candidates[0] in self.active_tracks:
                    self.last_merged_tracks.append((tid, candidates[0]))
                    self._transfer_roi_pass(tid, self.active_tracks[candidates[0]], now)
            if roi_pass.requested_at is not None:
                self._resolve_roi_pass_access(roi_pass, after_hours, area_name, now, alerts, access_fallback)

            if yolo_observed and not visible and not roi_pass.conclusion and roi_pass.requested_at is None:
                inactive_sec = now - roi_pass.last_seen_at
                if inactive_sec > TRACK_COASTING_SECONDS:
                    if self._has_inherited_access_check(roi_pass, person):
                        self._conclude_roi_pass(roi_pass, "GỘP TRACK", now)
                        continue
                    face = person.face_info
                    if (
                        person.is_inherited_identity and person.security_display_state == "AUTHORIZED"
                        and face is not None and face is person.inherited_authorized_face
                        and face.is_inherited and face.access_checked and face.is_authorized
                    ):
                        self._conclude_roi_pass(roi_pass, "C1 (kế thừa)", now)
                        continue
                    overlapped = any(self._roi_boxes_overlap(person.bbox, box)
                                     and other not in roi_pass.distinct_tracks
                                     and not self.is_distinct_person_over_time(person, box, now)
                                     for other, box in self._visible_roi_boxes.items() if other != tid)
                    if roi_pass.entry_kind is None and roi_pass.born_in_roi and not roi_pass.left_roi:
                        self._qualify_roi_pass(roi_pass, "OBSERVED_INSIDE")
                    occluder = None if overlapped else self._occluding_visible_track(
                        person.bbox, tid, roi_pass.last_occluders)
                    occluded_hold = (
                        occluder is not None and roi_pass.entry_kind and not person.liveness_flagged
                        and inactive_sec < float(settings.AI_OCCLUDED_VANISH_HOLD_SECONDS)
                    )
                    if occluded_hold:
                        # Khuất sau lưng người khác (18/12 CAM-005: người sau nhô ra khỏi người trước một chút rồi lùi
                        # lại -> bị bắn "Mất dấu trước khi xác thực" dù vẫn đứng đó). Chờ hiện lại / trà trộn kết luận.
                        if not roi_pass.occlusion_hold_logged:
                            roi_pass.occlusion_hold_logged = True
                            logger.info(
                                f"🫣 [FrameAnalysisEngine:{camera_code}] Track #{tid} chưa xác thực khuất sau Track "
                                f"#{occluder} (khung cuối {person.bbox.to_int_xyxy()}) -> chờ tối đa "
                                f"{float(settings.AI_OCCLUDED_VANISH_HOLD_SECONDS):.1f}s trước khi chốt mất dấu"
                            )
                        continue
                    if roi_pass.entry_kind and not overlapped:
                        if getattr(person, "tailgating_alert_sent", False) and not person.liveness_flagged:
                            self._conclude_roi_pass(roi_pass, "C5 (tailgating)", now)
                            continue
                        allowed = person.liveness_flagged or self._stranger_alert_allowed(after_hours)
                        count = len(alerts)
                        if allowed:
                            if person.is_in_roi:
                                logger.info(
                                    f"🫥 [FrameAnalysisEngine:{camera_code}] Track #{tid} biến mất trong ROI khi chưa xác thực "
                                    f"({inactive_sec:.1f}s không thấy) -> chốt cảnh báo người lạ"
                                )
                            self._emit_identityless_alert(person, camera_code, area_name, roi_pass.roi_label,
                                                          after_hours, now, alerts, FAST_PASS_REASON,
                                                          reason=FAST_PASS_REASON, left_roi=roi_pass.left_roi,
                                                          roi_pass=roi_pass)
                        roi_pass.alerted = len(alerts) != count
                        self._conclude_roi_pass(roi_pass, "C5" if allowed else "C5 (cổng tắt)", now)
                    else:
                        self._conclude_roi_pass(roi_pass, "GỘP TRACK" if overlapped else "CHẠM MÉP", now)

            retain = max(self.max_inactive_seconds, self.unknown_alert_cooldown if roi_pass.alerted else 0.0,
                         self.access_grace_period + self.identity_hold_seconds + settings.ACCESS_CHECK_TIMEOUT_SECONDS
                         + ACCESS_DECISION_EXTRA_WAIT_SECONDS + TRACK_COASTING_SECONDS)
            if not live and roi_pass.concluded_at is not None and now - roi_pass.concluded_at >= retain:
                del self.roi_passes[roi_pass.pass_id]
                if owns_track:
                    del self._roi_pass_by_track[tid]

    def _covering_tracks(self, bbox: BoundingBox, tid: int) -> Set[int]:
        min_cover = float(settings.AI_OCCLUDED_VANISH_MIN_COVER)
        return {
            other for other, box in self._visible_roi_boxes.items()
            if other != tid and self._cover_ratio(bbox, box) >= min_cover
        }

    @staticmethod
    def _cover_ratio(bbox: BoundingBox, box: BoundingBox) -> float:
        if bbox.area <= 0:
            return 0.0
        iw = min(bbox.x2, box.x2) - max(bbox.x1, box.x1)
        ih = min(bbox.y2, box.y2) - max(bbox.y1, box.y1)
        if iw <= 0 or ih <= 0:
            return 0.0
        return (iw * ih) / bbox.area

    def _occluding_visible_track(self, bbox: BoundingBox, tid: int, last_occluders: Set[int]) -> Optional[int]:
        """
        Track đang thấy che phủ khung cuối của track vừa mất dấu nhiều nhất (>= AI_OCCLUDED_VANISH_MIN_COVER), và đã
        che người này ngay ở frame cuối còn thấy họ. Người khác đi tới đúng chỗ đó SAU khi họ đã đi không tính.
        """
        if bbox.area <= 0:
            return None
        min_cover = float(settings.AI_OCCLUDED_VANISH_MIN_COVER)
        best_tid, best_cover = None, 0.0
        for other, box in self._visible_roi_boxes.items():
            if other == tid or other not in last_occluders:
                continue
            iw = min(bbox.x2, box.x2) - max(bbox.x1, box.x1)
            ih = min(bbox.y2, box.y2) - max(bbox.y1, box.y1)
            if iw <= 0 or ih <= 0:
                continue
            cover = (iw * ih) / bbox.area
            if cover >= min_cover and cover > best_cover:
                best_tid, best_cover = other, cover
        return best_tid

    def requires_roi_observation(self, now: float) -> bool:
        """Let a real frame confirm whether a pass has lost its track when coasting expires."""
        return any(
            not roi_pass.conclusion and roi_pass.requested_at is None
            and (roi_pass.entry_kind or roi_pass.born_in_roi)
            and now - roi_pass.last_seen_at > TRACK_COASTING_SECONDS
            for roi_pass in self._roi_pass_by_track.values()
        )

    def advance_roi_access(self, camera_code, area_name, now, access_fallback):
        """Drain access results even when a real frame bypasses YOLO. Missing inference is not a lost track."""
        self._drain_roi_access_results()
        alerts = []
        self._sweep_roi_passes(camera_code, area_name, now, alerts, access_fallback, yolo_observed=False)
        return alerts

    @staticmethod
    def _track_debug_enabled() -> bool:
        return bool(settings.AI_TRACK_DEBUG_LOG)

    def _track_debug_frame(
        self, camera_code: str, person: TrackedPerson, bc: Point, prev_bc: Optional[Point], current_time: float
    ) -> None:
        """Đếm frame được detect và bước chân lớn nhất (px giữa 2 frame liên tiếp, px/s) của track."""
        stats = self._track_debug_stats.get(person.track_id)
        if stats is None:
            stats = {
                "first_t": current_time, "first_pos": (bc.x, bc.y), "frames": 0, "last_t": current_time,
                "max_step_px": 0.0, "max_speed_px_s": 0.0, "roi_enter_t": None, "roi_exit_t": None,
            }
            self._track_debug_stats[person.track_id] = stats
            track_debug_logger.debug(
                f"[TrackDebug:{camera_code}] #{person.track_id} frame đầu có track_id t={current_time:.3f} "
                f"chân=({bc.x:.0f},{bc.y:.0f})"
            )
        if prev_bc is not None:
            step = ((bc.x - prev_bc.x) ** 2 + (bc.y - prev_bc.y) ** 2) ** 0.5
            dt = current_time - stats["last_t"]
            stats["max_step_px"] = max(stats["max_step_px"], step)
            if dt > 0:
                stats["max_speed_px_s"] = max(stats["max_speed_px_s"], step / dt)
        stats["frames"] += 1
        stats["last_t"] = current_time

    def _track_debug_event(self, camera_code: str, person: TrackedPerson, event: str, current_time: float, bc: Point) -> None:
        stats = self._track_debug_stats.get(person.track_id, {})
        if event == "VÀO ROI":
            stats["roi_enter_t"] = current_time
        elif event in ("RA ROI", "CẮT NGANG ROI"):
            stats["roi_exit_t"] = current_time
        in_roi_s = ""
        if event == "RA ROI" and person.roi_enter_time is not None:
            in_roi_s = f", trong ROI {current_time - person.roi_enter_time:.3f}s"
        track_debug_logger.debug(
            f"[TrackDebug:{camera_code}] #{person.track_id} {event} t={current_time:.3f} frame thứ "
            f"{stats.get('frames', 0)} chân=({bc.x:.0f},{bc.y:.0f}){in_roi_s}"
        )

    def _track_debug_summary(self, camera_code: str, tid: int) -> None:
        stats = self._track_debug_stats.pop(tid, None)
        if stats is None or not self._track_debug_enabled():
            return
        track_debug_logger.debug(
            f"[TrackDebug:{camera_code}] #{tid} kết thúc: {stats['frames']} frame detect, có track_id từ "
            f"t={stats['first_t']:.3f} tới t={stats['last_t']:.3f}, vào ROI t={stats['roi_enter_t']}, "
            f"ra ROI t={stats['roi_exit_t']}, bước lớn nhất {stats['max_step_px']:.0f}px, "
            f"tốc độ lớn nhất {stats['max_speed_px_s']:.0f}px/s"
        )

    def _update_co_visibility(self, visible_tids: Set[int], current_time: Optional[float] = None) -> None:
        """G1 (TH9): ghi nhận các track hiển thị cùng frame (cho track và cho anchor của track đó, kèm lần cuối thấy)."""
        for a, b in combinations(visible_tids, 2):
            pair = frozenset((a, b))
            self._shared_frame_counts[pair] = self._shared_frame_counts.get(pair, 0) + 1
        if len(visible_tids) >= 2:
            for tid in visible_tids:
                self._co_visible.setdefault(tid, set()).update(visible_tids - {tid})
        for anchors in self._zone_unknown_alert_anchors.values():
            for anchor in anchors:
                if anchor["track_id"] in visible_tids:
                    anchor.setdefault("co_visible", set()).update(visible_tids - {anchor["track_id"]})
                    if current_time is not None:
                        anchor["last_seen"] = current_time
                    owner = self.active_tracks.get(anchor["track_id"])
                    if owner is not None:
                        # Lần cuối thấy người của anchor ở ngoài ROI -> coi như đã rời ROI (kể cả track nhận anchor khi gộp)
                        anchor["left_roi"] = not owner.is_in_roi

    @staticmethod
    def _start_unknown_verdict(
        person: TrackedPerson, current_time: float, session_id: Optional[str] = None,
        superseded_session_id: Optional[str] = None,
    ) -> str:
        """
        Ghi nhận vừa chốt cảnh báo không danh tính; trả mã phiên gửi kèm cảnh báo.
        Phiên cũ của cùng người không bị mất khi cảnh báo lặp ghi đè: giữ lại để nhận ra muộn thì đóng cả hai
        (trừ phiên bị chính cảnh báo này thay thế tại chỗ, Backend đã tự đóng).
        """
        new_session = session_id or str(uuid.uuid4())
        previous = getattr(person, "unknown_verdict_session_id", None)
        if previous and previous != new_session and previous != superseded_session_id \
                and previous not in person.prior_unknown_session_ids:
            person.prior_unknown_session_ids.append(previous)
        if superseded_session_id in person.prior_unknown_session_ids:
            person.prior_unknown_session_ids.remove(superseded_session_id)
        if new_session in person.prior_unknown_session_ids:
            person.prior_unknown_session_ids.remove(new_session)
        person.unknown_verdict_time = current_time
        person.unknown_verdict_session_id = new_session
        person.identity_update_sent = False
        return person.unknown_verdict_session_id

    @staticmethod
    def _adopt_pass_session(person: TrackedPerson, pass_id: str) -> None:
        """Phiên của lượt ROI thành phiên chính; phiên đang giữ khác (cảnh báo lặp ghi đè) vẫn được đóng cùng."""
        current = getattr(person, "unknown_verdict_session_id", None)
        if current and current != pass_id and current not in person.prior_unknown_session_ids:
            person.prior_unknown_session_ids.append(current)
        person.unknown_verdict_session_id = pass_id

    def _emit_identity_update(
        self,
        person: TrackedPerson,
        outcome: str,
        camera_code: str,
        generated_alerts: List[SecurityAlertEvent],
        details: str,
        location: Optional[Dict[str, Any]],
    ) -> None:
        """
        Đã chốt cảnh báo không danh tính cho người này, nay mới nhận ra mặt -> gửi IDENTITY_UPDATE (1 lần) để Backend
        cập nhật sự cố cũ (UNAUTHORIZED: thêm tên, lý do) hoặc tự đóng (AUTHORIZED). Không phải cảnh báo mới.
        """
        session_id = getattr(person, "unknown_verdict_session_id", None)
        if not session_id or getattr(person, "identity_update_sent", False):
            return
        face = person.face_info
        user_code = getattr(face, "matched_code", None) if face else None
        if not user_code:
            return
        user_name = getattr(face, "matched_name", None) or user_code
        generated_alerts.append(SecurityAlertEvent(
            camera_code=camera_code,
            event_type="IDENTITY_UPDATE",
            track_id=person.track_id,
            confidence=person.bbox.confidence,
            details=details,
            location=location,
            roi_session_id=session_id,
            identity_outcome=outcome,
            user_code=user_code,
            user_name=user_name,
        ))
        # Các phiên cũ bị cảnh báo lặp ghi đè (cùng một người) cũng được đóng / cập nhật
        for old_sid in [x for x in person.prior_unknown_session_ids if x != session_id]:
            generated_alerts.append(SecurityAlertEvent(
                camera_code=camera_code, event_type="IDENTITY_UPDATE", track_id=person.track_id,
                confidence=person.bbox.confidence, details=details, location=location, roi_session_id=old_sid,
                identity_outcome=outcome, user_code=user_code, user_name=user_name,
            ))
            if outcome == "AUTHORIZED":
                self.fast_pass_markers.pop(old_sid, None)
        person.prior_unknown_session_ids = []
        person.identity_update_sent = True
        if outcome == "AUTHORIZED":
            # G1-a: người có quyền -> bỏ dấu đỏ của phiên mất dấu ngay
            self.fast_pass_markers.pop(session_id, None)
        logger.info(
            f"🪪 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id}: nhận ra {user_name} ({user_code}) sau cảnh báo "
            f"người lạ -> gửi IDENTITY_UPDATE [{outcome}] cho phiên {session_id}"
        )

    def _emit_authorized_identity_update(
        self, person: TrackedPerson, camera_code: str, generated_alerts: List[SecurityAlertEvent], location: Optional[Dict[str, Any]]
    ) -> None:
        face = person.face_info
        code = getattr(face, "matched_code", None) if face else None
        name = (getattr(face, "matched_name", None) if face else None) or code
        self._emit_identity_update(
            person, "AUTHORIZED", camera_code, generated_alerts,
            f"[IDENTITY_UPDATE] Tên: {name} ({code})\nKết quả: Có quyền ra vào", location
        )

    def _check_access_window_timers(
        self,
        person: TrackedPerson,
        current_time: float,
        roi_label: str,
        roi_access_events: List[Dict[str, Any]],
    ) -> None:
        """
        Tới mốc starts_at (bắt đầu hiệu lực) hoặc expires_at (hết hiệu lực) backend trả về: KHÔNG tự đổi quyền,
        chỉ gửi lượt ENTRY hỏi lại backend (backend ghi nhật ký ra vào). Màu, cảnh báo, IDENTITY_UPDATE do kết quả
        backend quyết định (VideoPipeline đặt cờ window_recheck_result_ready khi có kết quả).
        Lý do: đơn có thể bị huỷ sát giờ, hoặc người còn nguồn quyền khác phủ tiếp, AI không biết được.
        """
        face = person.face_info
        if not (person.face_detected and face and getattr(face, "matched_code", None)):
            return
        starts_at = person.starts_at or getattr(face, "starts_at", None)
        expires_at = person.expires_at or getattr(face, "expires_at", None)
        starts_due = starts_at is not None and current_time >= starts_at
        expires_due = expires_at is not None and current_time >= expires_at
        if not (starts_due or expires_due):
            return
        if starts_due:
            person.starts_at = None
            face.starts_at = None
        if expires_due:
            person.expires_at = None
            face.expires_at = None
        logger.info(
            f"⏱️ [FrameAnalysisEngine] Track #{person.track_id} ({face.matched_code}) chạm mốc "
            f"{'bắt đầu' if starts_due else 'hết'} hiệu lực quyền -> hỏi lại Backend"
        )
        roi_access_events.append({
            "user_code": face.matched_code,
            "roi_label": roi_label,
            "direction": "ENTRY",
            "duration": 0.0,
            "track_id": person.track_id,
            "force_recheck": True,
        })

    def _consume_window_recheck_result(
        self,
        person: TrackedPerson,
        after_hours: bool,
        camera_code: str,
        current_time: float,
    ) -> bool:
        """
        Xử lý kết quả backend của lượt hỏi lại do chạm mốc thời gian. Trả True khi kết quả khác trạng thái đang hiển thị
        (xanh -> không còn quyền, hoặc đỏ/vàng -> có quyền), để nơi gọi xét lại trạng thái và cảnh báo.
        Khi mất quyền: xoá cooldown cảnh báo vi phạm để cảnh báo hết hạn được phát ngay.
        """
        if not getattr(person, "window_recheck_result_ready", False):
            return False
        person.window_recheck_result_ready = False
        face = person.face_info
        if not (person.face_detected and face and getattr(face, "matched_code", None)
                and getattr(face, "access_checked", False)):
            return False
        authorized_now = self._check_is_night_authorized(person, after_hours, camera_code, current_time)
        showing_authorized = getattr(person, "security_display_state", "NEUTRAL") == "AUTHORIZED"
        if authorized_now == showing_authorized:
            return False
        if not authorized_now:
            person.alert_unauthorized_sent = False
            self.track_last_unauthorized_alert_time.pop(person.track_id, None)
            self.user_last_unauthorized_alert_time.pop(face.matched_code, None)
        return True

    def _check_is_night_authorized(
        self,
        person: TrackedPerson,
        after_hours: bool,
        camera_code: str,
        current_time: float,
    ) -> bool:
        """
        Luật ban đêm (BR-294, Lucas chốt P4-a): chỉ xét miễn trừ khi Backend ĐÃ CHO PHÉP (is_authorized=True).
        - Backend từ chối -> luôn vi phạm (ban đêm PERSON_INTRUSION), kể cả role GUARD hay source nằm trong danh sách miễn.
        - Backend cho phép + ngoài giờ: GUARD được miễn không cần source; người khác phải có source thuộc
          NIGHT_ALLOWED_ACCESS_SOURCES (ACCESS_LEVEL, OPEN_EVENT hay thiếu source đều bị PERSON_INTRUSION).
        """
        if not person.face_info or not person.face_info.is_authorized:
            return False
        if not after_hours:
            return True

        role = getattr(person.face_info, "role", "NORMAL_USER")
        if role == "GUARD":
            return True

        access_source = getattr(person.face_info, "access_source", None)
        if access_source:
            access_source = str(access_source).strip().upper()

        if not access_source:
            matched_code = getattr(person.face_info, "matched_code", None)
            matched_name = getattr(person.face_info, "matched_name", matched_code)
            warn_key = f"{camera_code}:{matched_code}"
            last_warn = self._missing_source_warn_times.get(warn_key, 0.0)
            if (current_time - last_warn) >= 60.0:
                self._missing_source_warn_times[warn_key] = current_time
                logger.warning(
                    f"[CAM: {camera_code}] Người dùng {matched_name} ({matched_code}) "
                    f"được Backend cho phép nhưng thiếu trường access_source ngoài giờ. "
                    f"Xử lý như ACCESS_LEVEL (từ chối ngoài giờ, phát cảnh báo PERSON_INTRUSION)."
                )
            return False

        allowed_night_sources = settings.NIGHT_ALLOWED_ACCESS_SOURCES
        return access_source in allowed_night_sources

    def _set_security_display_state(
        self,
        person: TrackedPerson,
        new_state: str,
        camera_code: str,
        reason: Optional[str] = None
    ):
        old_state = getattr(person, "security_display_state", "NEUTRAL")
        if old_state != new_state:
            person.security_display_state = new_state
            name_part = f" ({person.face_info.matched_name})" if (person.face_detected and person.face_info and person.face_info.matched_name) else (
                f" ({person.face_info.matched_code})" if (person.face_detected and person.face_info and person.face_info.matched_code) else ""
            )
            reason_part = f" [{reason}]" if reason else ""
            logger.info(
                f"🔄 [{camera_code}] Track #{person.track_id}{name_part} đổi trạng thái: {old_state} ➔ {new_state}{reason_part}"
            )
        else:
            person.security_display_state = new_state

    def is_after_hours(self, current_time: Optional[float] = None) -> bool:
        """Kiểm tra thời điểm hiện tại có nằm trong khung giờ ngoài giờ (after_hour_start -> after_hour_end) hay không."""
        if current_time is None:
            current_time = time.time()

        try:
            tz = ZoneInfo(settings.TIMEZONE)
            now = datetime.fromtimestamp(current_time, tz).time()
        except Exception:
            from datetime import timezone, timedelta
            now = datetime.fromtimestamp(current_time, timezone(timedelta(hours=7))).time()

        start = parse_time_str(self.after_hour_start)
        end = parse_time_str(self.after_hour_end)
        after_hours = False

        if start is None or end is None or start == end:
            # Không cho phép start == end (tránh vô hiệu hoá bảo vệ ngoài giờ). Fallback về DEFAULT_AFTER_HOUR_START / END
            fb_start = parse_time_str(settings.DEFAULT_AFTER_HOUR_START)
            fb_end = parse_time_str(settings.DEFAULT_AFTER_HOUR_END)

            error_key = f"{self.after_hour_start}:{self.after_hour_end}"
            last_warn = self._last_parse_warning_time.get(error_key, 0.0)
            should_warn = (current_time - last_warn) >= 60.0

            if fb_start is not None and fb_end is not None and fb_start != fb_end:
                start = fb_start
                end = fb_end
                if should_warn:
                    logger.warning(
                        f"⚠️ [FrameAnalysisEngine] Cấu hình giờ giới nghiêm không hợp lệ (start='{self.after_hour_start}', end='{self.after_hour_end}'). "
                        f"Không cho phép 2 giờ trùng nhau. Fallback về cấu hình mặc định: start='{settings.DEFAULT_AFTER_HOUR_START}', end='{settings.DEFAULT_AFTER_HOUR_END}'."
                    )
                    self._last_parse_warning_time[error_key] = current_time
            else:
                if should_warn:
                    logger.warning(
                        f"⚠️ [FrameAnalysisEngine] Cấu hình giờ giới nghiêm không hợp lệ và cấu hình mặc định cũng không khả dụng "
                        f"(start='{self.after_hour_start}', end='{self.after_hour_end}'). Kích hoạt chế độ an ninh Fail-Safe: after_hours = True."
                    )
                    self._last_parse_warning_time[error_key] = current_time
                after_hours = True

        if not after_hours and start is not None and end is not None:
            if start < end:
                after_hours = (start <= now < end)
            else:
                after_hours = (now >= start or now < end)

        return after_hours

    def process_frame(
        self,
        detected_tracks: List[Tuple[int, BoundingBox]],
        roi_polygon: Optional[List[Point]] = None,
        camera_code: str = "",
        current_time: Optional[float] = None,
        roi_polygons: Optional[List[Any]] = None,
        frame_size: Optional[Tuple[int, int]] = None,
        is_public_area: bool = False,
        area_name: Optional[str] = None,
        evidence_frame: Any = None,
        captured_at: Optional[str] = None,
        access_fallback: Any = None,
        track_roi_passes: bool = True,
    ) -> Tuple[List[TrackedPerson], List[SecurityAlertEvent], List[Dict[str, Any]]]:
        # is_public_area: chỉ còn giữ cho tương thích chữ ký (V186). Khu công cộng KHÔNG miễn cảnh báo; quyền vào do
        # Backend xét (check-entry), loại cảnh báo do cổng cảnh báo quyết định.
        if current_time is None:
            current_time = time.time()

        after_hours = self.is_after_hours(current_time)
        self.last_after_hours = after_hours

        generated_alerts: List[SecurityAlertEvent] = []
        roi_access_events: List[Dict[str, Any]] = []
        self.last_merged_tracks = []
        current_frame_track_ids = set()
        self._visible_roi_boxes = {tid: box for tid, box in detected_tracks if tid >= 0}
        self._drain_roi_access_results()

        # G2.4: alert_rules là tính năng thừa/dead-code (Backend và Frontend không hỗ trợ),
        # ROI surveillance chỉ cần lưu toạ độ đỉnh và tên nhãn.
        active_pixel_polys: List[Tuple[List[Point], str]] = []

        fw = frame_size[0] if frame_size else 0
        fh = frame_size[1] if frame_size else 0

        # Chuẩn bị danh sách Polygon giám sát
        if roi_polygons:
            for poly in roi_polygons:
                if isinstance(poly, RoiPolygonConfig):
                    pts = poly.to_pixel_points(fw, fh) if (fw > 0 and fh > 0) else poly.vertices
                    lbl = poly.label or ""
                elif isinstance(poly, dict):
                    raw_pts = poly.get("vertices", [])
                    pts = scale_polygon_to_frame(raw_pts, fw, fh) if (fw > 0 and fh > 0) else [Point(p["x"], p["y"]) for p in raw_pts if "x" in p and "y" in p]
                    lbl = poly.get("label", "")
                elif isinstance(poly, (list, tuple)):
                    pts = scale_polygon_to_frame(poly, fw, fh) if (fw > 0 and fh > 0) else poly
                    lbl = ""
                else:
                    continue

                if len(pts) >= 3:
                    active_pixel_polys.append((pts, lbl))

        elif roi_polygon and len(roi_polygon) >= 3:
            pts = scale_polygon_to_frame(roi_polygon, fw, fh) if (fw > 0 and fh > 0) else roi_polygon
            active_pixel_polys.append((pts, "Vùng ROI"))

        # Một mã người chỉ được mang bởi một box đang thấy (gỡ danh tính bị dính sang người che khuất)
        self._enforce_unique_identities(detected_tracks, current_time, camera_code)

        # Khử trùng lặp bounding box kép (double-box glitch) do detector sinh ra trong cùng frame
        filtered_detected_tracks: List[Tuple[int, BoundingBox]] = []
        if len(detected_tracks) <= 1:
            filtered_detected_tracks = detected_tracks
        else:
            def _track_prio(item: Tuple[int, BoundingBox]):
                tid, b = item
                p = self.active_tracks.get(tid)
                has_face = bool(p and p.face_detected and p.face_info and p.face_info.matched_code)
                return (1 if has_face else 0, b.confidence)

            sorted_tracks = sorted(detected_tracks, key=_track_prio, reverse=True)
            kept_tracks = []
            for tid, bbox in sorted_tracks:
                if tid < 0:
                    continue
                is_duplicate = any(self._is_double_box_glitch(bbox, kb) for _, kb in kept_tracks)
                if not is_duplicate:
                    kept_tracks.append((tid, bbox))
                else:
                    if tid in self.active_tracks:
                        self.active_tracks[tid].is_currently_visible = False
            filtered_detected_tracks = kept_tracks

        self._mark_frame_edge_exits({tid for tid, _ in detected_tracks if tid >= 0}, fw, fh, camera_code)

        for track_id, bbox in filtered_detected_tracks:
            if track_id < 0:
                continue

            current_frame_track_ids.add(track_id)
            # G1 (TH8): vị trí chân ở frame trước, chỉ khi CÙNG track_id có mặt ở frame liền trước
            prev_bc: Optional[Point] = None

            had_track = track_id in self.active_tracks
            if track_id not in self.active_tracks:
                person = TrackedPerson(
                    track_id=track_id,
                    bbox=bbox,
                    class_id=getattr(bbox, "class_id", 0),
                    class_name=getattr(bbox, "class_name", "person"),
                    object_type=getattr(bbox, "object_type", "person"),
                    first_seen_time=current_time,
                    last_seen_time=current_time
                )
                person.is_currently_visible = True
                if track_id in self.pending_faces:
                    person.face_detected = True
                    person.face_info = self.pending_faces.pop(track_id)
                    person.expires_at = getattr(person.face_info, "expires_at", None)
                    person.starts_at = getattr(person.face_info, "starts_at", None)
                    if getattr(person.face_info, "matched_code", None):
                        person.identity_verified_at = getattr(person.face_info, "matched_at", None) or current_time

                # Kế thừa danh tính và trạng thái cảnh báo nếu track mới đè lên vị trí track cũ (ByteTrack switch ID)
                detected_tids = {tid for tid, _ in detected_tracks}
                for old_tid, old_track in self.active_tracks.items():
                    if old_tid not in detected_tids and self._is_overlapping_other_person(old_track, bbox, current_time):
                        self._remember_distinct_tracks(old_tid, track_id)
                parent_match = self.find_matching_parent_track(
                    bbox=bbox,
                    current_time=current_time,
                    exclude_tids=detected_tids,
                    user_code=person.face_info.matched_code if (person.face_detected and person.face_info and getattr(person.face_info, "matched_code", None)) else None,
                    frame_size=frame_size,
                    target_object_type=getattr(bbox, "object_type", "person"),
                )
                best_match_tid = parent_match[0] if parent_match else None

                if best_match_tid is not None:
                    old_p = self.active_tracks[best_match_tid]
                    if (
                        getattr(old_p, "object_type", "person") == "person"
                        and getattr(person, "object_type", "person") == "animal"
                    ):
                        # Người cũ vừa cúi/nằm xuống bị YOLO gắn track mới dạng animal đè đúng vị trí -> giữ nguyên là người
                        person.object_type = "person"
                        person.class_id = getattr(old_p, "class_id", 0)
                        person.class_name = "person"
                        person.person_seen_frames = getattr(old_p, "person_seen_frames", 1)
                        person.animal_seen_frames = 0
                    both_identified = (
                        person.face_detected and person.face_info and person.face_info.matched_code and
                        old_p.face_detected and old_p.face_info and old_p.face_info.matched_code
                    )
                    different_persons = bool(both_identified and (person.face_info.matched_code != old_p.face_info.matched_code))
                    identity_safe = self.parent_identity_is_safe(
                        bbox, old_p,
                        visible_count=sum(1 for tid, _ in detected_tracks if tid >= 0),
                        user_code=person.face_info.matched_code if (person.face_detected and person.face_info) else None
                    )

                    if not different_persons:
                        # Kế thừa nhận diện khuôn mặt (chỉ khi track cha đủ tin cậy về mặt không gian)
                        if identity_safe and old_p.face_detected and old_p.face_info and not person.face_detected:
                            self._copy_identity_as_inherited(person, old_p)
                        if identity_safe:
                            # Kế thừa thông tin ROI và lịch sử cảnh báo (tránh spam sự cố lặp lại khi cùng một người)
                            person.is_in_roi = old_p.is_in_roi
                            person.was_in_roi = getattr(old_p, 'was_in_roi', False) or getattr(old_p, 'is_in_roi', False)
                            person.roi_enter_time = old_p.roi_enter_time
                            person.entered_roi_label = old_p.entered_roi_label
                            person.roi_entry_logged = old_p.roi_entry_logged
                            person.roi_entry_edge = getattr(old_p, "roi_entry_edge", None)
                            person.last_roi_bbox = getattr(old_p, "last_roi_bbox", None)
                            person.alert_unauthorized_sent = old_p.alert_unauthorized_sent
                            person.alert_unknown_sent = old_p.alert_unknown_sent
                            person.alert_after_hours_sent = old_p.alert_after_hours_sent
                            person.unknown_verdict_time = getattr(old_p, "unknown_verdict_time", None)
                            person.unknown_verdict_session_id = getattr(old_p, "unknown_verdict_session_id", None)
                            person.prior_unknown_session_ids = list(getattr(old_p, "prior_unknown_session_ids", []))
                            person.identity_update_sent = getattr(old_p, "identity_update_sent", False)
                            person.entry_logged_as_unknown = getattr(old_p, "entry_logged_as_unknown", False)
                            person.first_seen_time = old_p.first_seen_time
                            person.has_entered_roi = getattr(old_p, "has_entered_roi", False)
                            person.roi_first_entered_time = getattr(old_p, "roi_first_entered_time", None)
                            old_state = getattr(old_p, "security_display_state", "NEUTRAL")
                            # Không kế thừa danh tính thì cũng không kế thừa trạng thái "có quyền" của người kia
                            if old_state != "AUTHORIZED" or (person.face_detected and person.face_info and person.face_info.is_authorized):
                                person.security_display_state = old_state
                            if best_match_tid in self.track_last_unknown_alert_time:
                                self.track_last_unknown_alert_time[track_id] = self.track_last_unknown_alert_time.pop(best_match_tid)
                            if best_match_tid in self.track_last_unauthorized_alert_time:
                                self.track_last_unauthorized_alert_time[track_id] = self.track_last_unauthorized_alert_time.pop(best_match_tid)
                        else:
                            # G3.1: Khi không an toàn về danh tính (identity_safe = False), track mới là đối tượng riêng biệt:
                            # Bắt buộc reset toàn bộ cờ cảnh báo và cooldown để không làm tắt cảnh báo của đối tượng mới
                            person.alert_unknown_sent = False
                            person.alert_unauthorized_sent = False
                            person.alert_after_hours_sent = False
                            person.unknown_verdict_time = None
                            person.unknown_verdict_session_id = None
                            person.prior_unknown_session_ids = []
                            person.identity_update_sent = False
                            person.entry_logged_as_unknown = False
                            person.roi_entry_logged = False
                            self.track_last_unknown_alert_time.pop(track_id, None)
                            self.track_last_unauthorized_alert_time.pop(track_id, None)
                            self.track_last_unknown_alert_time.pop(best_match_tid, None)
                            self.track_last_unauthorized_alert_time.pop(best_match_tid, None)

                        # Ẩn và xoá track cũ bị thay thế
                        old_p.is_currently_visible = False
                        del self.active_tracks[best_match_tid]
                        self._forget_shared_frames({best_match_tid})
                        if identity_safe:
                            self.last_merged_tracks.append((best_match_tid, track_id))
                            self._rekey_zone_anchors(best_match_tid, track_id, current_time)
                            self._inherit_tailgating_flags(old_p, person)

                self.active_tracks[track_id] = person
            else:
                person = self.active_tracks[track_id]
                if track_id in self._prev_frame_track_ids:
                    prev_bc = person.bbox.bottom_center
                person.update_position(bbox, current_time)
                incoming_type = getattr(bbox, "object_type", getattr(person, "object_type", "person"))
                if incoming_type == "person":
                    person.person_seen_frames = getattr(person, "person_seen_frames", 0) + 1
                    person.animal_seen_frames = 0
                    kept_animal_label = None
                    if getattr(person, "object_type", "person") == "animal":
                        # Đang là động vật: 1-2 frame YOLO bắt nhầm tay/chân cạnh con vật (VD: tay cầm điện thoại chiếu
                        # video chó) không đủ để lật sang người -> cần đủ N frame "person" liên tiếp
                        person.person_frames_while_animal = getattr(person, "person_frames_while_animal", 0) + 1
                        if person.person_frames_while_animal < int(settings.AI_ANIMAL_TO_PERSON_MIN_FRAMES):
                            kept_animal_label = (getattr(person, "class_id", 0), getattr(person, "class_name", "animal"))
                        else:
                            person.person_frames_while_animal = 0
                            person.animal_to_person_at = current_time
                    person.class_id = getattr(bbox, "class_id", getattr(person, "class_id", 0))
                    person.class_name = getattr(bbox, "class_name", getattr(person, "class_name", "person"))
                    person.object_type = "person"
                    if kept_animal_label is not None:
                        person.class_id, person.class_name = kept_animal_label
                        person.object_type = "animal"
                elif incoming_type == "animal":
                    person.person_frames_while_animal = 0
                    if self._is_established_person_track(person):
                        # Track đã xác nhận là người: khi người cúi/nằm xuống tuyệt đối không lật thành animal
                        person.animal_seen_frames = 0
                    else:
                        person.animal_seen_frames = getattr(person, "animal_seen_frames", 0) + 1
                        if getattr(person, "object_type", "person") == "animal" or person.animal_seen_frames >= 3:
                            if getattr(person, "object_type", "person") != "animal":
                                person.roi_enter_time = current_time if person.is_in_roi else None
                            person.class_id = getattr(bbox, "class_id", getattr(person, "class_id", 0))
                            person.class_name = getattr(bbox, "class_name", getattr(person, "class_name", "animal"))
                            person.object_type = "animal"
                else:
                    person.class_id = getattr(bbox, "class_id", getattr(person, "class_id", 0))
                    person.class_name = getattr(bbox, "class_name", getattr(person, "class_name", "person"))
                    person.object_type = incoming_type
                person.is_currently_visible = True
                if track_id in self.pending_faces:
                    person.face_detected = True
                    person.face_info = self.pending_faces.pop(track_id)
                    person.expires_at = getattr(person.face_info, "expires_at", None)
                    person.starts_at = getattr(person.face_info, "starts_at", None)
                    if getattr(person.face_info, "matched_code", None):
                        person.identity_verified_at = getattr(person.face_info, "matched_at", None) or current_time

            # Observe the existing parent merge after it has run. It remains the authority for track identity.
            inherited_access_pass = None
            if prev_bc is None and not had_track and best_match_tid is not None and best_match_tid not in self.active_tracks:
                if identity_safe:
                    previous_pass = self._roi_pass_by_track.get(best_match_tid)
                    if person.is_inherited_identity and previous_pass is not None:
                        inherited_access_pass = previous_pass.inherited_access_pass or previous_pass
                    self._transfer_roi_pass(best_match_tid, person, current_time)
                    parent_face = old_p.face_info
                    if (
                        person.is_inherited_identity
                        and person.security_display_state == "AUTHORIZED"
                        and old_p.security_display_state == "AUTHORIZED"
                        and parent_face is not None and parent_face.matched_code
                        and parent_face.access_checked and parent_face.is_authorized
                    ):
                        person.inherited_authorized_face = person.face_info

            # Kiểm tra nằm trong Surveillance Polygons
            in_roi = False
            matched_label = ""
            in_poly_idx: Optional[int] = None
            bc = person.bbox.bottom_center

            if active_pixel_polys:
                for poly_idx, (poly_pts, lbl) in enumerate(active_pixel_polys):
                    if is_point_in_polygon(bc, poly_pts):
                        in_roi = True
                        if in_poly_idx is None:
                            in_poly_idx = poly_idx
                        if not matched_label:
                            matched_label = lbl
            else:
                in_roi = True

            active_roi_label = "Vùng giám sát" if active_pixel_polys else "Toàn khung hình"
            track_debug_on = self._track_debug_enabled()
            if track_debug_on:
                self._track_debug_frame(camera_code, person, bc, prev_bc, current_time)

            roi_pass = self._roi_pass_by_track.get(track_id)
            if roi_pass and (roi_pass.person is not person or roi_pass.camera_code != camera_code):
                roi_pass = None
            is_person = track_roi_passes and person.object_type != "animal"
            if roi_pass:
                roi_pass.last_seen_at = current_time

            # Theo dõi chuyển trạng thái ra vào vùng ROI
            if in_roi:
                person.has_entered_roi = True
                if person.roi_first_entered_time is None:
                    person.roi_first_entered_time = current_time

            if in_roi and not person.was_in_roi:
                person.roi_enter_time = current_time
                person.entered_roi_label = matched_label or active_roi_label
                person.roi_entry_logged = False
                # G1 (TH8): ghi cạnh lúc vào (chỉ khi biết vị trí frame liền trước của cùng track)
                person.roi_entry_edge = None
                if roi_pass:
                    roi_pass.touched_edge_only = False
                if is_person and (
                    roi_pass is None or roi_pass.conclusion
                ):
                    roi_pass = self._open_roi_pass(person, camera_code, person.entered_roi_label, current_time,
                                                   evidence_frame, captured_at, born_in_roi=not had_track)
                if prev_bc is not None and in_poly_idx is not None:
                    entry_edge = boundary_edge_between(bc, prev_bc, active_pixel_polys[in_poly_idx][0])
                    if entry_edge is not None:
                        person.roi_entry_edge = (in_poly_idx, entry_edge)
                # Nếu đã hết cooldown thì cho phép cảnh báo lại khi tái xâm nhập
                last_unauth_t = self.track_last_unauthorized_alert_time.get(person.track_id, 0.0)
                if (current_time - last_unauth_t) >= self.unauthorized_alert_cooldown:
                    person.alert_unauthorized_sent = False
                self._mark_anchor_left_roi(person.track_id, False)
                logger.debug(
                    f"📍 [FrameAnalysisEngine:{camera_code}] Track #{person.track_id} BƯỚC VÀO VÙNG ROI: '{person.entered_roi_label}'"
                )
                if track_debug_on:
                    self._track_debug_event(camera_code, person, "VÀO ROI", current_time, bc)
            elif not in_roi and person.was_in_roi:
                roi_enter_t = person.roi_enter_time if person.roi_enter_time is not None else current_time
                duration = max(0.0, current_time - roi_enter_t)
                exit_label = person.entered_roi_label or active_roi_label
                person.roi_exit_time = current_time
                # Anchor cảnh báo người lạ của track này: người đã ra khỏi ROI -> chỉ ghép track mới xuất hiện trong
                # TRACK_COASTING_SECONDS (đổi ID). Trước đây anchor ghi ở nhánh cảnh báo trong ROI luôn left_roi=False nên
                # người vào lại sau vài giây bị nuốt cảnh báo suốt 30 s (CAM-005 16/12 #678 -> #683).
                self._mark_anchor_left_roi(person.track_id, True)
                if track_debug_on:
                    self._track_debug_event(camera_code, person, "RA ROI", current_time, bc)
                # G1 (TH8): vào ở một cạnh, ra ở cạnh khác (cùng track ở 2 frame liên tiếp lúc vào và lúc ra) -> đi xuyên qua
                exit_edge = self._exit_edge(prev_bc, bc, active_pixel_polys) if (prev_bc is not None and active_pixel_polys) else None
                entry_edge = getattr(person, "roi_entry_edge", None)
                passed_through = entry_edge is not None and exit_edge is not None and entry_edge != exit_edge
                if roi_pass:
                    roi_pass.left_roi = True
                    roi_pass.touched_edge_only = (
                        roi_pass.entry_kind is None and not roi_pass.born_in_roi
                        and entry_edge is not None and entry_edge == exit_edge
                        and duration < ROI_MIN_DWELL_SECONDS
                    )
                    if passed_through or duration >= ROI_MIN_DWELL_SECONDS:
                        self._qualify_roi_pass(roi_pass, "PASS_THROUGH" if passed_through else "DWELL")

                person.roi_enter_time = None
                person.entered_roi_label = None
                person.roi_entry_edge = None
                person.roi_entry_logged = False
                person.entry_logged_as_unknown = False
                # Chống flapping mép ROI: Không reset cờ alert_unauthorized_sent ngay khi vừa rời ROI
                # Cờ này được duy trì và chỉ reset khi hết cooldown thời gian hoặc track bị hủy.
                if getattr(person, "security_display_state", "NEUTRAL") not in ("UNKNOWN", "INTRUSION", "UNAUTHORIZED", "SPOOF"):
                    person.alert_unknown_sent = False
            elif not in_roi and prev_bc is not None and active_pixel_polys:
                # G1 (TH8): frame trước và frame này chân đều NGOÀI ROI nhưng bước đi cắt ngang polygon -> người đã VÀO và
                # RỜI ROI giữa hai lần YOLO thấy liên tiếp cùng ID. Chỉ công nhận lượt ở đây.
                crossed = self._find_crossed_polygon(prev_bc, bc, active_pixel_polys)
                if crossed is not None and is_person:
                    crossed_label, crossed_point = crossed
                    if track_debug_on:
                        self._track_debug_event(camera_code, person, "CẮT NGANG ROI", current_time, bc)
                    person.has_entered_roi = True
                    if person.roi_first_entered_time is None:
                        person.roi_first_entered_time = current_time
                    person.roi_exit_time = current_time
                    if roi_pass is None or roi_pass.conclusion or (not roi_pass.interpolated and roi_pass.requested_at is None):
                        roi_pass = self._open_roi_pass(person, camera_code, crossed_label or active_roi_label,
                                                       current_time, evidence_frame, captured_at)
                        roi_pass.crossing_point = crossed_point
                        roi_pass.interpolated = True
                        roi_pass.left_roi = True
                        self._qualify_roi_pass(roi_pass, "CROSSING")
                        person.entered_roi_label = roi_pass.roi_label
                        if person.security_display_state == "NEUTRAL":
                            self._set_security_display_state(person, "VERIFYING", camera_code, "Đang xác thực")

            person.is_in_roi = in_roi
            person.was_in_roi = in_roi
            if in_roi:
                person.last_roi_bbox = copy.copy(person.bbox)
            if is_person and roi_pass is None and (in_roi or (not had_track and person.has_entered_roi)):
                roi_pass = self._open_roi_pass(person, camera_code, person.entered_roi_label or matched_label or active_roi_label,
                                               current_time, evidence_frame, captured_at, born_in_roi=in_roi)
                roi_pass.left_roi = not in_roi

            if (
                roi_pass and is_person and in_roi and roi_pass.conclusion in ("C1", "C1 (kế thừa)")
                and person.security_display_state != "AUTHORIZED"
                and not (person.face_detected and person.face_info and person.face_info.matched_code)
            ):
                # The identity behind this ALLOW was revoked (occlusion swap / inherited identity not matching):
                # the ALLOW no longer covers this person, so start a new pass from the moment the wait restarted.
                roi_pass = self._open_roi_pass(
                    person, camera_code, roi_pass.roi_label,
                    person.roi_enter_time if person.roi_enter_time is not None else current_time,
                    evidence_frame, captured_at,
                )
                self._qualify_roi_pass(roi_pass, "DWELL")

            if roi_pass and is_person and in_roi and not roi_pass.conclusion:
                if not roi_pass.interpolated:
                    roi_pass.evidence_bbox = copy.copy(person.bbox)
                    roi_pass.evidence_frame = evidence_frame
                    roi_pass.evidence_at = current_time
                    roi_pass.captured_at = captured_at
                if person.roi_enter_time is not None and current_time - person.roi_enter_time >= ROI_MIN_DWELL_SECONDS:
                    self._qualify_roi_pass(roi_pass, "DWELL")
            if roi_pass and is_person:
                if inherited_access_pass is not None and inherited_access_pass.requested_at is not None:
                    roi_pass.inherited_access_pass = inherited_access_pass
                if self._process_visible_roi_pass(roi_pass, person, after_hours, area_name, current_time,
                                                  roi_access_events, generated_alerts, access_fallback):
                    continue

            if person.is_in_roi:
                if not person.roi_entry_logged and getattr(person, "object_type", "person") != "animal":
                    entry_code = person.face_info.matched_code if (person.face_detected and person.face_info and person.face_info.matched_code) else None
                    roi_start = person.roi_enter_time if person.roi_enter_time is not None else (person.roi_first_entered_time if getattr(person, "roi_first_entered_time", None) is not None else current_time)
                    if entry_code and not roi_pass:
                        roi_access_events.append({
                            "user_code": entry_code,
                            "roi_label": person.entered_roi_label or matched_label or active_roi_label,
                            "direction": "ENTRY",
                            "duration": 0.0
                        })
                        person.roi_entry_logged = True
                    elif not entry_code and not getattr(person, "tailgating_alert_sent", False) and (current_time - roi_start) >= self.access_grace_period and not (
                        # Đang giữ (hold) chờ khớp mặt: chưa ghi ENTRY "UNKNOWN", khớp được thì ghi đúng mã người
                        (current_time - roi_start) < self.access_grace_period + self.identity_hold_seconds
                        and self._has_usable_face_since(person, roi_start)
                    ):
                        roi_access_events.append({
                            "user_code": "UNKNOWN",
                            "roi_label": person.entered_roi_label or matched_label or active_roi_label,
                            "direction": "ENTRY",
                            "duration": 0.0
                        })
                        person.roi_entry_logged = True
                        person.entry_logged_as_unknown = True
                elif not roi_pass and person.entry_logged_as_unknown and person.face_detected and person.face_info and person.face_info.matched_code:
                    # Đã ghi ENTRY "UNKNOWN" rồi mới nhận ra mặt: ghi bổ sung ENTRY mang mã người thật (EXIT sau này cũng
                    # ghi mã người thật). Bản ghi UNKNOWN cũ giữ nguyên trong nhật ký ra vào.
                    roi_access_events.append({
                        "user_code": person.face_info.matched_code,
                        "roi_label": person.entered_roi_label or matched_label or active_roi_label,
                        "direction": "ENTRY",
                        "duration": 0.0
                    })
                    person.entry_logged_as_unknown = False

                loc_info = {"label": matched_label} if matched_label else None
                target_area_name = getattr(person.face_info, "area_name", None) if person.face_info else None
                raw_loc = target_area_name or area_name or (f"Khu vực camera {camera_code}" if camera_code else "Khu vực giám sát")
                if not isinstance(raw_loc, str):
                    raw_loc = "Khu vực giám sát"
                location_display = re.sub(r"\s*\([^)]*(?:vùng|roi)[^)]*\)", "", raw_loc, flags=re.IGNORECASE).strip() or raw_loc

                # 0. TRƯỜNG HỢP ĐỘNG VẬT XÂM NHẬP ROI (Không chạy nhận diện khuôn mặt)
                if getattr(person, "object_type", "person") == "animal":
                    roi_start = person.roi_enter_time if person.roi_enter_time is not None else (person.roi_first_entered_time if getattr(person, "roi_first_entered_time", None) is not None else current_time)
                    elapsed_in_roi = current_time - roi_start
                    self._set_security_display_state(person, "ANIMAL", camera_code, "Phát hiện động vật")
                    last_track_ts = self.track_last_unknown_alert_time.get(person.track_id)
                    track_cooldown_ok = (last_track_ts is None) or (not getattr(person, "alert_animal_sent", False)) or ((current_time - last_track_ts) >= self.unknown_alert_cooldown)
                    # V185: camera tắt loại cảnh báo động vật -> vẫn vẽ trạng thái, không phát
                    if self._animal_alert_allowed() and track_cooldown_ok and elapsed_in_roi >= ROI_MIN_DWELL_SECONDS:
                        last_camera_ts = self.last_unknown_alert_time.get(camera_code)
                        camera_interval_ok = (last_camera_ts is None) or ((current_time - last_camera_ts) >= self.camera_unknown_min_interval)
                        if camera_interval_ok:
                            ev_type = "ANIMAL_INTRUSION"
                            ev_details = f"[ANIMAL_INTRUSION] Phát hiện động vật xâm nhập khu vực\nVị trí: {location_display}"
                            alert = SecurityAlertEvent(
                                camera_code=camera_code,
                                event_type=ev_type,
                                track_id=person.track_id,
                                confidence=person.bbox.confidence,
                                details=ev_details,
                                location=loc_info
                            )
                            generated_alerts.append(alert)
                            person.alert_animal_sent = True
                            self.track_last_unknown_alert_time[person.track_id] = current_time
                            self.last_unknown_alert_time[camera_code] = current_time
                    continue

                # 1. TRƯỜNG HỢP CÓ TRONG DATABASE (Đã xác định được danh tính)
                if person.face_detected and person.face_info and person.face_info.matched_code:
                    matched_code = person.face_info.matched_code
                    matched_name = person.face_info.matched_name
                    is_active = getattr(person.face_info, "is_active", True)
                    is_authorized = person.face_info.is_authorized
                    reason_str = getattr(person.face_info, "access_reason", None) or "Không có quyền ra vào khu vực này."

                    role = getattr(person.face_info, "role", "NORMAL_USER")
                    access_source = getattr(person.face_info, "access_source", None)
                    if access_source:
                        access_source = str(access_source).strip().upper()

                    deny_reason_code = getattr(person.face_info, "access_deny_reason", None)

                    # Mốc starts_at / expires_at: chỉ hỏi lại backend; kết quả về thì các nhánh bên dưới tự xét màu và
                    # cảnh báo theo face_info.is_authorized (mất quyền -> cooldown đã được xoá để cảnh báo phát ngay).
                    self._check_access_window_timers(
                        person, current_time, person.entered_roi_label or matched_label or active_roi_label, roi_access_events
                    )
                    self._consume_window_recheck_result(person, after_hours, camera_code, current_time)

                    # Luật ban đêm (BR-294, Lucas chốt P4-a): chỉ xét miễn trừ khi Backend ĐÃ CHO PHÉP (is_authorized=True).
                    is_night_authorized = self._check_is_night_authorized(person, after_hours, camera_code, current_time)

                    if is_night_authorized:
                        # Người có thẩm quyền hợp lệ: Không sinh sự cố vi phạm (AUTHORIZED_PERSON chỉ ghi lịch sử ra vào)
                        self._set_security_display_state(person, "AUTHORIZED", camera_code, "Có thẩm quyền hợp lệ")
                        # Đã lỡ chốt cảnh báo người lạ trước khi nhận ra mặt -> báo Backend tự đóng sự cố đó
                        self._emit_authorized_identity_update(person, camera_code, generated_alerts, loc_info)
                    elif not getattr(person.face_info, "access_checked", False) and (
                        (current_time - (person.roi_enter_time if person.roi_enter_time is not None else current_time)) < self.access_grace_period
                        or self._within_identity_grace(person, current_time)
                    ):
                        # BUG-02: Grace period cho người đã xác định danh tính nhưng access_checked == False
                        # để cho Backend phản hồi kiểm tra quyền truy cập, tránh bắn cảnh báo vi phạm giả.
                        self._set_security_display_state(person, "VERIFYING", camera_code, "Đang xác thực trong ROI")
                    elif not self._violation_alert_allowed(after_hours):
                        # V178: camera tắt loại cảnh báo này -> không chốt vi phạm, không cảnh báo, không ghi video sự cố
                        self._set_security_display_state(person, "NEUTRAL", camera_code, "Cảnh báo vi phạm đã tắt cho camera")
                    else:
                        if after_hours:
                            self._set_security_display_state(person, "INTRUSION", camera_code, "Đột nhập ngoài giờ")
                        else:
                            self._set_security_display_state(person, "UNAUTHORIZED", camera_code, "Từ chối truy cập / Không có quyền")

                        # Vi phạm: Phân loại chuẩn theo 5 nhóm (PERSON_INTRUSION, UNAUTHORIZED_PERSON)
                        last_unauth_track_ts = self.track_last_unauthorized_alert_time.get(person.track_id)
                        last_unauth_user_ts = self.user_last_unauthorized_alert_time.get(matched_code) if matched_code else None

                        track_unauth_cooldown_ok = (last_unauth_track_ts is None) or ((current_time - last_unauth_track_ts) >= self.unauthorized_alert_cooldown)
                        user_unauth_cooldown_ok = (last_unauth_user_ts is None) or ((current_time - last_unauth_user_ts) >= self.unauthorized_alert_cooldown)

                        should_alert_unauth = (not person.alert_unauthorized_sent) if (last_unauth_track_ts is None and last_unauth_user_ts is None) else (track_unauth_cooldown_ok and user_unauth_cooldown_ok)
                        # Đã chốt cảnh báo người lạ cho người này -> luôn gửi IDENTITY_UPDATE để nâng cấp sự cố cũ (kể cả đang trong cooldown user)
                        absorb_now = self._unknown_verdict_active(person, current_time)
                        tailgating_upgrade = self._tailgating_upgrade_needed(person)
                        if should_alert_unauth or absorb_now or tailgating_upgrade:
                            event_type, detail_msg, ver_status, _ = self._build_violation_event_and_details(
                                matched_name=matched_name,
                                matched_code=matched_code,
                                reason_str=reason_str,
                                deny_reason_code=deny_reason_code,
                                is_active=is_active,
                                after_hours=after_hours,
                                location_display=location_display,
                                backend_timeout=self._is_backend_timeout_failure(person),
                                fallback_reason="Không có quyền",
                            )

                            if absorb_now:
                                self._absorb_late_identity(person, matched_code, camera_code)
                                self._emit_identity_update(person, "UNAUTHORIZED", camera_code, generated_alerts, detail_msg, loc_info)
                        if (should_alert_unauth or tailgating_upgrade) and not absorb_now:
                            alert = SecurityAlertEvent(
                                camera_code=camera_code,
                                event_type=event_type,
                                track_id=person.track_id,
                                confidence=person.bbox.confidence,
                                details=detail_msg,
                                location=loc_info,
                                verification_status=ver_status,
                            )
                            generated_alerts.append(alert)
                            logger.debug(
                                f"🚨 [FrameAnalysisEngine:{camera_code}] VI PHẠM AN NINH: [{event_type}] "
                                f"Người: {matched_name} ({matched_code}), Vị trí: {location_display}"
                            )
                            person.alert_unauthorized_sent = True
                            if tailgating_upgrade:
                                person.tailgating_superseded_sent = True
                            self.track_last_unauthorized_alert_time[person.track_id] = current_time
                            if matched_code:
                                self.user_last_unauthorized_alert_time[matched_code] = current_time
                            if after_hours:
                                person.alert_after_hours_sent = True

                # 2. TẤT CẢ CÁC TRƯỜNG HỢP CÒN LẠI (Người lạ ngoài hệ thống HOẶC Chưa rõ mặt / Che mặt)
                # Phân loại là PERSON_INTRUSION (nếu ngoài giờ) hoặc UNKNOWN_PERSON (nếu bình thường)
                else:
                    last_track_ts = self.track_last_unknown_alert_time.get(person.track_id)
                    track_cooldown_ok = (last_track_ts is None) or (not getattr(person, "alert_unknown_sent", False)) or ((current_time - last_track_ts) >= self.unknown_alert_cooldown)
                    is_spoof = bool(getattr(person, "liveness_flagged", False))
                    spoof_upgrade = self._can_upgrade_to_spoof(person)
                    suppressed_by_tailgating = bool(getattr(person, "tailgating_alert_sent", False) and not is_spoof)

                    if not suppressed_by_tailgating and (track_cooldown_ok or spoof_upgrade):
                        # Có phát hay không do cổng cảnh báo quyết định (công tắc người lạ ban ngày / đột nhập ban đêm của
                        # camera). Khu công cộng không còn được miễn (V186).
                        should_alert_stranger = is_spoof or self._stranger_alert_allowed(after_hours)
                        if should_alert_stranger:
                            roi_start = person.roi_enter_time if person.roi_enter_time is not None else (person.roi_first_entered_time if getattr(person, "roi_first_entered_time", None) is not None else current_time)
                            elapsed_in_roi = current_time - roi_start
                            is_identity_resolved = person.face_detected and person.face_info and bool(getattr(person.face_info, "matched_code", None))
                            is_access_checked = person.face_detected and person.face_info and getattr(person.face_info, "access_checked", False)

                            # Nếu đã bị đánh dấu giả mạo ảnh in (liveness_flagged), chốt ngay sự cố FACE_SPOOF
                            # không chờ thêm grace/hold.
                            if not is_spoof and not is_identity_resolved and elapsed_in_roi < self.access_grace_period:
                                if not is_access_checked:
                                    self._set_security_display_state(person, "VERIFYING", camera_code, "Đang xác thực trong ROI")
                                    continue

                            # Hold buffer: hết grace mà ĐANG thấy mặt đủ chất lượng (chưa khớp) -> chờ thêm tối đa
                            # identity_hold_seconds để mặt rõ hơn, tránh chốt UNKNOWN rồi 1s sau lại cảnh báo theo danh tính.
                            # Không thấy mặt nào dùng được (quay lưng, che mặt) -> chốt UNKNOWN ngay khi hết grace.
                            if (
                                not is_spoof
                                and not is_identity_resolved
                                and not is_access_checked
                                and elapsed_in_roi < self.access_grace_period + self.identity_hold_seconds
                                and self._has_usable_face_since(person, roi_start)
                            ):
                                self._set_security_display_state(person, "VERIFYING", camera_code, "Đang chờ khớp khuôn mặt")
                                continue

                            # Chờ xác minh người thật (liveness): mặt khớp danh tính nhưng quá nhỏ để biết là người thật
                            # hay ảnh in -> giữ ĐANG KIỂM TRA để người đó tiến lại gần; hết giờ -> chốt UNKNOWN như dưới.
                            pending_max = float(settings.FACE_LIVENESS_PENDING_MAX_SECONDS or 0.0)
                            if (
                                not is_spoof
                                and not is_identity_resolved
                                and getattr(person, "liveness_pending_since", None) is not None
                                and elapsed_in_roi < self.access_grace_period + pending_max
                            ):
                                self._set_security_display_state(person, "VERIFYING", camera_code, "Chờ xác minh người thật (mặt quá nhỏ)")
                                continue

                            # Track vừa đổi từ động vật sang người: chờ thêm trước khi chốt người lạ, tránh thẻ UNKNOWN
                            # nối ngay sau thẻ ĐỘNG VẬT khi YOLO dao động giữa con vật và tay/chân người cạnh nó
                            animal_flip_at = getattr(person, "animal_to_person_at", None)
                            if (
                                not is_spoof
                                and animal_flip_at is not None
                                and current_time - animal_flip_at < float(settings.AI_ANIMAL_TO_PERSON_UNKNOWN_HOLD_SECONDS)
                            ):
                                self._set_security_display_state(person, "VERIFYING", camera_code, "Vừa đổi từ động vật sang người")
                                continue

                            zone_key_label = person.entered_roi_label or matched_label or "Vùng giám sát"
                            if not is_spoof and self._apply_zone_unknown_cooldown_if_matched(person, camera_code, zone_key_label, after_hours, current_time):
                                continue

                            last_camera_ts = self.last_unknown_alert_time.get(camera_code)
                            camera_interval_ok = is_spoof or (last_camera_ts is None) or ((current_time - last_camera_ts) >= self.camera_unknown_min_interval)
                            if camera_interval_ok:
                                is_identity_resolved = person.face_detected and person.face_info and bool(getattr(person.face_info, "matched_code", None))
                                if is_spoof:
                                    self._set_security_display_state(person, "SPOOF", camera_code, "Giả mạo ảnh in")
                                    event_type = "FACE_SPOOF"
                                    detail_msg = f"[FACE_SPOOF] Vị trí: {location_display}"
                                elif after_hours:
                                    self._set_security_display_state(person, "INTRUSION", camera_code, "Đột nhập ngoài giờ")
                                    event_type = "PERSON_INTRUSION"
                                    detail_msg = f"[PERSON_INTRUSION] Vị trí: {location_display}"
                                else:
                                    event_type = "UNKNOWN_PERSON"
                                    detail_msg = f"[UNKNOWN_PERSON] Vị trí: {location_display}"

                                prior_session_id = None
                                if getattr(person, "tailgating_alert_sent", False) and not getattr(person, "tailgating_superseded_sent", False):
                                    prior_session_id = getattr(person, "tailgating_session_id", None)
                                elif getattr(person, "alert_unknown_sent", False) and getattr(person, "unknown_verdict_session_id", None):
                                    if is_spoof:
                                        prior_session_id = person.unknown_verdict_session_id

                                alert = SecurityAlertEvent(
                                    camera_code=camera_code,
                                    event_type=event_type,
                                    track_id=person.track_id,
                                    confidence=person.bbox.confidence,
                                    details=detail_msg,
                                    location=loc_info,
                                    supersedes_session_id=prior_session_id,
                                )
                                generated_alerts.append(alert)
                                logger.debug(
                                    f"🚨 [FrameAnalysisEngine:{camera_code}] VI PHẠM AN NINH: [{event_type}] "
                                    f"Track #{person.track_id} ({event_type}), Vị trí: {location_display}"
                                )
                                person.alert_unknown_sent = True
                                if is_spoof:
                                    person.alert_spoof_sent = True
                                if prior_session_id and prior_session_id == getattr(person, "tailgating_session_id", None):
                                    person.tailgating_superseded_sent = True
                                alert.roi_session_id = self._start_unknown_verdict(person, current_time, None, prior_session_id)
                                self.last_unknown_alert_time[camera_code] = current_time
                                self.track_last_unknown_alert_time[person.track_id] = current_time
                                self._record_zone_unknown_anchor(
                                    camera_code, zone_key_label, person.bbox, current_time, person.track_id, alert.roi_session_id
                                )
                                if is_spoof:
                                    pass
                                elif after_hours:
                                    person.alert_after_hours_sent = True
                                else:
                                    self._set_security_display_state(person, "UNKNOWN", camera_code, "Người lạ trong vùng ROI")

            if not person.is_in_roi:
                if not getattr(person, "has_entered_roi", False):
                    self._set_security_display_state(person, "NEUTRAL", camera_code)
                else:
                    # Đã từng vào ROI và nay bước ra ngoài vào phòng (Sticky Security State):
                    # Mốc starts_at / expires_at khi người đang ở trong phòng sau khi qua ROI: chỉ hỏi lại backend.
                    # Kết quả backend khác trạng thái đang hiển thị -> đưa về VERIFYING để khối Late Identity Upgrade
                    # bên dưới xét lại ngay trong frame này (có quyền -> AUTHORIZED; mất quyền -> UNAUTHORIZED/INTRUSION + cảnh báo
                    # với lý do backend trả).
                    self._check_access_window_timers(
                        person, current_time, person.entered_roi_label or active_roi_label, roi_access_events
                    )
                    if self._consume_window_recheck_result(person, after_hours, camera_code, current_time):
                        self._set_security_display_state(person, "VERIFYING", camera_code, "Kết quả xét lại quyền theo mốc thời gian")

                    # 1. Late Identity Upgrade: CHỈ nâng cấp nếu trước đó là UNKNOWN, VERIFYING, hoặc INTRUSION (người lạ ngoài giờ),
                    # VÀ danh tính mới được xác thực CÓ QUYỀN (is_night_authorized == True và access_checked == True)
                    if getattr(person, "security_display_state", "NEUTRAL") in ("UNKNOWN", "VERIFYING", "INTRUSION"):
                        if person.face_detected and person.face_info and getattr(person.face_info, "matched_code", None):
                            if getattr(person.face_info, "access_checked", False):
                                is_night_authorized = self._check_is_night_authorized(person, after_hours, camera_code, current_time)
                                if is_night_authorized:
                                    self._set_security_display_state(person, "AUTHORIZED", camera_code, "Có thẩm quyền hợp lệ")
                                    person.alert_unauthorized_sent = False
                                    person.alert_unknown_sent = False
                                    self._emit_authorized_identity_update(
                                        person, camera_code, generated_alerts, {"label": person.entered_roi_label or active_roi_label}
                                    )
                                else:
                                    matched_code = person.face_info.matched_code
                                    matched_name = getattr(person.face_info, "matched_name", matched_code)
                                    reason_str = getattr(person.face_info, "access_reason", None) or "Không có quyền ra vào khu vực này."
                                    clean_reason = re.sub(r"\[[A-Z0-9_:\s]+\]\s*", "", reason_str or "").strip()
                                    target_area_name = getattr(person.face_info, "area_name", None)
                                    raw_loc = target_area_name or area_name or (f"Khu vực camera {camera_code}" if camera_code else "Khu vực giám sát")
                                    location_display = re.sub(r"\s*\([^)]*(?:vùng|roi)[^)]*\)", "", raw_loc, flags=re.IGNORECASE).strip() or raw_loc

                                    if after_hours:
                                        self._set_security_display_state(person, "INTRUSION", camera_code, "Đột nhập ngoài giờ")
                                    else:
                                        self._set_security_display_state(person, "UNAUTHORIZED", camera_code, "Từ chối truy cập / Không có quyền")

                                    event_type, detail_msg, ver_status, minimal_reason = self._build_violation_event_and_details(
                                        matched_name=matched_name,
                                        matched_code=matched_code,
                                        reason_str=reason_str,
                                        deny_reason_code=getattr(person.face_info, "access_deny_reason", None),
                                        is_active=getattr(person.face_info, "is_active", True),
                                        after_hours=after_hours,
                                        location_display=location_display,
                                        backend_timeout=self._is_backend_timeout_failure(person),
                                        fallback_reason=clean_reason or "Không có quyền",
                                    )

                                    last_unauth_track_ts = self.track_last_unauthorized_alert_time.get(person.track_id)
                                    last_unauth_user_ts = self.user_last_unauthorized_alert_time.get(matched_code) if matched_code else None
                                    track_unauth_cooldown_ok = (last_unauth_track_ts is None) or ((current_time - last_unauth_track_ts) >= self.unauthorized_alert_cooldown)
                                    user_unauth_cooldown_ok = (last_unauth_user_ts is None) or ((current_time - last_unauth_user_ts) >= self.unauthorized_alert_cooldown)
                                    should_alert_unauth = (not person.alert_unauthorized_sent) if (last_unauth_track_ts is None and last_unauth_user_ts is None) else (track_unauth_cooldown_ok and user_unauth_cooldown_ok)

                                    late_absorb = self._unknown_verdict_active(person, current_time)
                                    tailgating_upgrade = self._tailgating_upgrade_needed(person)
                                    if should_alert_unauth or late_absorb or tailgating_upgrade:
                                        if late_absorb:
                                            # Đã chốt cảnh báo người lạ -> không phát cảnh báo thứ hai, gửi IDENTITY_UPDATE (kể cả đang trong cooldown user)
                                            self._absorb_late_identity(person, matched_code, camera_code)
                                            self._emit_identity_update(
                                                person, "UNAUTHORIZED", camera_code, generated_alerts, detail_msg,
                                                {"label": person.entered_roi_label or active_roi_label}
                                            )
                                        else:
                                            alert = SecurityAlertEvent(
                                                camera_code=camera_code,
                                                event_type=event_type,
                                                track_id=person.track_id,
                                                confidence=person.bbox.confidence,
                                                details=detail_msg,
                                                location={"label": person.entered_roi_label or active_roi_label},
                                                verification_status=ver_status,
                                            )
                                            generated_alerts.append(alert)
                                            logger.debug(
                                                f"🚨 [FrameAnalysisEngine:{camera_code}] VI PHẠM AN NINH (Cập nhật danh tính): [{event_type}] "
                                                f"Người: {matched_name} ({matched_code}), Lý do: {minimal_reason}, Vị trí: {location_display}"
                                            )
                                            if tailgating_upgrade:
                                                person.tailgating_superseded_sent = True
                                        person.alert_unauthorized_sent = True
                                        self.track_last_unauthorized_alert_time[person.track_id] = current_time
                                        if matched_code:
                                            self.user_last_unauthorized_alert_time[matched_code] = current_time
                                        if after_hours:
                                            person.alert_after_hours_sent = True
                    # 2. Nếu đã là UNAUTHORIZED hoặc INTRUSION: Chốt khóa giữ nguyên trạng thái ĐỎ (Sticky State),
                    # tuyệt đối KHÔNG bao giờ tự động chuyển thành AUTHORIZED!

        inactive_ids = []
        for tid, p in self.active_tracks.items():
            if tid not in current_frame_track_ids:
                inactive_sec = current_time - p.last_seen_time
                if inactive_sec > TRACK_COASTING_SECONDS:
                    p.is_currently_visible = False
                if inactive_sec > self.max_inactive_seconds:
                    inactive_ids.append(tid)
                    logger.debug(f"👋 [FrameAnalysisEngine:{camera_code}] Track #{tid} rời khỏi tầm nhìn camera")

        self._update_co_visibility(current_frame_track_ids, current_time)
        for tid in inactive_ids:
            del self.active_tracks[tid]
            self._co_visible.pop(tid, None)
            self._track_debug_summary(camera_code, tid)
            if tid in self.pending_faces:
                del self.pending_faces[tid]
            self.track_last_unknown_alert_time.pop(tid, None)
            self.track_last_unauthorized_alert_time.pop(tid, None)
        if inactive_ids:
            gone = set(inactive_ids)
            for seen_with in self._co_visible.values():
                seen_with.difference_update(gone)
            self._forget_shared_frames(gone)

        # Khử trùng lặp giữa các Track đang hoạt động (Active Track-Level Deduplication / NMS)
        visible_tids = [tid for tid, p in self.active_tracks.items() if getattr(p, "is_currently_visible", True)]
        suppressed_tids = set()
        for i in range(len(visible_tids)):
            tid_a = visible_tids[i]
            if tid_a in suppressed_tids:
                continue
            pa = self.active_tracks[tid_a]
            for j in range(i + 1, len(visible_tids)):
                tid_b = visible_tids[j]
                if tid_b in suppressed_tids:
                    continue
                pb = self.active_tracks[tid_b]

                iou_ab = pa.bbox.iou(pb.bbox)
                iom_ab = pa.bbox.intersection_ratio(pb.bbox)
                if iou_ab > 0.35 or iom_ab > 0.55:
                    a_in_curr = tid_a in current_frame_track_ids
                    b_in_curr = tid_b in current_frame_track_ids
                    a_has_face = pa.face_detected and pa.face_info and pa.face_info.matched_code
                    b_has_face = pb.face_detected and pb.face_info and pb.face_info.matched_code

                    # Chỉ xét khi sắp ẩn / gộp. Hai người thì không ẩn, không chuyển danh tính hay cờ cảnh báo.
                    two_people = False
                    if a_in_curr and b_in_curr:
                        # Cùng frame: so vị trí chân
                        two_people = iou_ab >= 0.85 and pa.bbox.is_front_back_pair(
                            pb.bbox, settings.AI_TRACK_DEDUP_FOOT_TOLERANCE
                        )
                    elif a_in_curr or b_in_curr:
                        # Một track đang coasting: hai khung ở hai thời điểm
                        old_p, new_p = (pb, pa) if a_in_curr else (pa, pb)
                        old_tid, new_tid = (tid_b, tid_a) if a_in_curr else (tid_a, tid_b)
                        # Track coasting đã đi ra mép khung: track đang thấy ở chỗ đó là người đi vào -> không gộp
                        two_people = (
                            getattr(old_p, "exited_frame_edge", False)
                            or self.is_distinct_person_over_time(old_p, new_p.bbox, current_time, new_tid)
                        )
                        if two_people:
                            self._remember_distinct_tracks(old_tid, new_tid)
                    if two_people:
                        if self._track_debug_enabled():
                            track_debug_logger.debug(
                                f"[TrackDebug:{camera_code}] #{tid_a} và #{tid_b} là hai người "
                                f"(IoU={iou_ab:.2f}, chân y={pa.bbox.y2:.0f}/{pb.bbox.y2:.0f}) -> không gộp"
                            )
                        continue

                    # Nếu cả hai track đều đang xuất hiện trong frame hiện tại:
                    if a_in_curr and b_in_curr:
                        # Hai người đứng sát nhau: Không sao chép face_info, không ẩn trừ phi trùng lặp gần như tuyệt đối (IoU > 0.85)
                        if iou_ab < 0.85:
                            continue
                        if a_has_face and not b_has_face:
                            pb.is_currently_visible = False
                            suppressed_tids.add(tid_b)
                        elif b_has_face and not a_has_face:
                            pa.is_currently_visible = False
                            suppressed_tids.add(tid_a)
                            break
                        elif pa.bbox.confidence >= pb.bbox.confidence:
                            pb.is_currently_visible = False
                            suppressed_tids.add(tid_b)
                        else:
                            pa.is_currently_visible = False
                            suppressed_tids.add(tid_a)
                            break
                        continue

                    # Nếu một track là coasting (không có trong frame hiện tại) và track kia đang có mặt:
                    if b_in_curr and not a_in_curr:
                        if a_has_face and not b_has_face:
                            # Track đang thấy có thể là NGƯỜI KHÁC đứng trước người vừa bị che (pa) -> chỉ kế thừa,
                            # để pb còn được quét lại mặt và gỡ danh tính nếu không khớp.
                            self._copy_identity_as_inherited(pb, pa)
                        pb.has_entered_roi = pb.has_entered_roi or getattr(pa, "has_entered_roi", False)
                        pb.roi_first_entered_time = pb.roi_first_entered_time if pb.roi_first_entered_time is not None else getattr(pa, "roi_first_entered_time", None)
                        if getattr(pa, "security_display_state", "NEUTRAL") != "NEUTRAL":
                            if pa.security_display_state == "AUTHORIZED":
                                # G3.3: Tuyệt đối không cho track mới mượn cờ xanh AUTHORIZED qua Coasting NMS
                                # trừ khi chính track mới đã được đối soát khuôn mặt độc lập và có quyền hợp lệ.
                                if pb.face_detected and pb.face_info and pb.face_info.is_authorized and not getattr(pb, "is_inherited_identity", False):
                                    pb.security_display_state = "AUTHORIZED"
                                elif pb.security_display_state != "AUTHORIZED":
                                    if pb.is_in_roi or getattr(pa, "is_in_roi", False):
                                        pb.security_display_state = "VERIFYING"
                            else:
                                pb.security_display_state = pa.security_display_state
                        pb.alert_unauthorized_sent = pb.alert_unauthorized_sent or getattr(pa, "alert_unauthorized_sent", False)
                        pb.alert_unknown_sent = pb.alert_unknown_sent or getattr(pa, "alert_unknown_sent", False)
                        pb.alert_after_hours_sent = pb.alert_after_hours_sent or getattr(pa, "alert_after_hours_sent", False)
                        self._inherit_coasting_verdict_state(pb, pa, tid_b, tid_a)
                        self._rekey_zone_anchors(tid_a, tid_b, current_time)
                        pa.is_currently_visible = False
                        suppressed_tids.add(tid_a)
                        break
                    elif a_in_curr and not b_in_curr:
                        if b_has_face and not a_has_face:
                            self._copy_identity_as_inherited(pa, pb)
                        pa.has_entered_roi = pa.has_entered_roi or getattr(pb, "has_entered_roi", False)
                        pa.roi_first_entered_time = pa.roi_first_entered_time if pa.roi_first_entered_time is not None else getattr(pb, "roi_first_entered_time", None)
                        if getattr(pb, "security_display_state", "NEUTRAL") != "NEUTRAL":
                            if pb.security_display_state == "AUTHORIZED":
                                # G3.3: Tuyệt đối không cho track mới mượn cờ xanh AUTHORIZED qua Coasting NMS
                                # trừ khi chính track mới đã được đối soát khuôn mặt độc lập và có quyền hợp lệ.
                                if pa.face_detected and pa.face_info and pa.face_info.is_authorized and not getattr(pa, "is_inherited_identity", False):
                                    pa.security_display_state = "AUTHORIZED"
                                elif pa.security_display_state != "AUTHORIZED":
                                    if pa.is_in_roi or getattr(pb, "is_in_roi", False):
                                        pa.security_display_state = "VERIFYING"
                            else:
                                pa.security_display_state = pb.security_display_state
                        pa.alert_unauthorized_sent = pa.alert_unauthorized_sent or getattr(pb, "alert_unauthorized_sent", False)
                        pa.alert_unknown_sent = pa.alert_unknown_sent or getattr(pb, "alert_unknown_sent", False)
                        pa.alert_after_hours_sent = pa.alert_after_hours_sent or getattr(pb, "alert_after_hours_sent", False)
                        self._inherit_coasting_verdict_state(pa, pb, tid_a, tid_b)
                        self._rekey_zone_anchors(tid_b, tid_a, current_time)
                        pb.is_currently_visible = False
                        suppressed_tids.add(tid_b)

        self._sweep_roi_passes(camera_code, area_name, current_time, generated_alerts, access_fallback,
                               replacement_candidates=suppressed_tids)

        self._prev_frame_track_ids = set(current_frame_track_ids)
        return list(self.active_tracks.values()), generated_alerts, roi_access_events

    def associate_face(self, track_id: int, face_result: FaceDetectionResult):
        if face_result is None:
            return
        if track_id in self.active_tracks:
            curr_p = self.active_tracks[track_id]
            # Nếu track đã có danh tính rõ ràng (matched_code) mà face_result mới không có matched_code (mặt mờ hoặc trượt),
            # tuyệt đối không ghi đè xóa mất danh tính đã nhận diện của họ!
            if curr_p.face_detected and curr_p.face_info and curr_p.face_info.matched_code and not getattr(face_result, "matched_code", None):
                return
            self.active_tracks[track_id].face_detected = True
            self.active_tracks[track_id].face_info = face_result
            self.active_tracks[track_id].expires_at = getattr(face_result, "expires_at", None)
            self.active_tracks[track_id].starts_at = getattr(face_result, "starts_at", None)
            # Mặt khớp mã người quét trên chính track này: danh tính đã được xác nhận tại thời điểm khớp
            curr_p.identity_verified_at = (
                (getattr(face_result, "matched_at", None) or time.time())
                if getattr(face_result, "matched_code", None) else None
            )
        else:
            self.pending_faces[track_id] = face_result
