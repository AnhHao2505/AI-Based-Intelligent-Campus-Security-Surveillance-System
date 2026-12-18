"""
Nghi ngờ người cố tình trà trộn / bám đuôi sau người hoặc nhóm người có quyền (TAILGATING_SUSPECTED)
theo mô hình Co-Moving Wake & Shadow Tracking (rule-based trên khung người YOLO + ByteTrack + SCRFD/ArcFace).
Chỉ chạy khi cài đặt phát hiện của camera bật tailgating_alert_enabled.

Hai dấu hiệu phát hiện (tập trung vào hành vi nhập-tách bóng của người có quyền đang di chuyển).
TRAILING (chỉ đi bám sát phía sau, không bị che) đã bỏ ngày 17/12/2026: chỉ còn SWALLOWED và PEEL_OFF.
- SWALLOWED: B đang bám sát phía sau cụm người có quyền thì lách nấp kín làm mất box trong khi cụm trước
  vẫn đang tiếp tục di chuyển trong ROI; dùng ảnh rõ nhất của B chụp ngay trước khi bị nuốt bóng.
- PEEL_OFF: B chưa khớp mặt thật tách trực tiếp ra từ hộp giới hạn / chân của cụm người có quyền đang đi
  trong ROI (sau >= 3 frame khởi động stream; nối mã sự kiện nếu có tín chỉ nhập bóng SWALLOWED trước đó).

Cơ chế chống lặp & thu hồi (TAILGATING_RESOLVED):
- Cửa sổ gom đoàn ngắn (AI_TAILGATING_GROUP_BURST_SECONDS = 5s) trước khi khoá giãn cách AI_TAILGATING_COOLDOWN_SECONDS
  để Backend gộp được nhiều người bám đuôi trong cùng đoàn vào 1 thẻ PENDING.
- Tự phát TAILGATING_RESOLVED (xoá hẳn thẻ PENDING) khi đối tượng khớp mặt muộn là AUTHORIZED
  hoặc khi đối tượng đã phát Sự cố đỏ thật qua AlertGate.
"""
import logging
import math
import uuid
from collections import deque
from dataclasses import dataclass, field
from typing import Callable, Deque, Dict, List, Optional, Sequence, Set, Tuple

import cv2
import numpy as np

from ..config import settings
from .entity import BoundingBox, Point, TrackedPerson

logger = logging.getLogger(__name__)

TRIGGER_SWALLOWED = "SWALLOWED"
TRIGGER_PEEL_OFF = "PEEL_OFF"

REASON_AUTHORIZED_LATE = "AUTHORIZED_LATE"
REASON_SUPERSEDED_BY_INCIDENT = "SUPERSEDED_BY_INCIDENT"

# Hai khung ở hai frame liền nhau được coi là cùng một người (nối ảnh lúc chưa có track_id với track sau đó)
_SAME_BOX_IOU = 0.30
# Quên track đã mất dấu sau chừng này giây để giới hạn bộ nhớ
_TRACK_MEMORY_SECONDS = 60.0
# Quên liên kết đối soát thu hồi sau 15 phút (lớn hơn SUSPICION_TTL_MINUTES mặc định 10 phút)
_PENDING_LINK_TTL_SECONDS = 900.0
# Giữ detection chưa cấp track_id tối đa trong khoảng thời gian ngắn để nối cho PEEL_OFF
_UNTRACKED_TTL_SECONDS = 0.60
_UNTRACKED_MAX_ITEMS = 6
# Số frame khởi động tối thiểu trước khi kích hoạt PEEL_OFF (tránh báo nhầm ngay frame đầu mở luồng)
_STARTUP_WARMUP_FRAMES = 2
# Thời gian sống tối thiểu và độ dài mẫu để ước lượng vector vận tốc tin cậy
_MIN_MOTION_SPAN_SECONDS = 0.15
_MIN_MOTION_SAMPLES = 2
_TARGET_MOTION_REF_SECONDS = 0.35
# Track vừa được xác thực có quyền bằng mặt của chính nó trong khoảng này thì không bị coi là người bám đuôi, kể cả
# khi danh tính vừa bị gỡ (người đứng chồng lên khiến mặt bị gán nhầm sang track khác rồi bị gỡ).
# Không miễn khi track mang danh tính mâu thuẫn trong cùng khoảng: mặt của người khác, hoặc bị từ chối bằng chính mặt
# của nó (CAM-005 18/12 #922: SO001 bị từ chối rồi nhận nhầm mặt SE194249 -> được miễn oan).
_AUTHORIZED_MEMORY_SECONDS = 10.0
# Khung của track PEEL_OFF trùng khung người dẫn (IoU) -> đó là người dẫn (ByteTrack chuyển id), không phải người tách ra
_PEEL_SAME_AS_LEAD_IOU = 0.60


def _fmt_box(bbox: Optional[BoundingBox]) -> str:
    if bbox is None:
        return "-"
    return f"({bbox.x1:.0f},{bbox.y1:.0f},{bbox.x2:.0f},{bbox.y2:.0f})"


@dataclass
class TailgatingSuspicion:
    trigger: str
    track_ids: List[int]
    suspect_track_id: int
    suspect_bbox: BoundingBox
    started_at: float
    duration_seconds: float
    snapshot: np.ndarray
    crop: Optional[np.ndarray]
    front_identity_code: Optional[str] = None
    occlusion_ratio: Optional[float] = None
    appear_point: Optional[Dict[str, float]] = None
    event_id: str = field(default_factory=lambda: str(uuid.uuid4()))


@dataclass
class TailgatingResolution:
    target_event_id: str
    reason: str
    track_id: int
    resolved_at: float
    user_code: Optional[str] = None


@dataclass
class _UntrackedHint:
    bbox: BoundingBox
    first_time: float
    last_time: float
    frame: np.ndarray
    crop: Optional[np.ndarray]


@dataclass
class _MotionSample:
    ts: float
    foot: Point
    height: float
    in_roi: bool


@dataclass
class _TrackState:
    first_time: float
    last_time: float
    bbox: BoundingBox
    prev_bbox: Optional[BoundingBox] = None
    in_roi: bool = False
    last_in_roi_time: Optional[float] = None
    frames: int = 0
    samples: Deque[_MotionSample] = field(default_factory=deque)
    # Lần gần nhất track này AUTHORIZED bằng mặt của chính nó, và mã người lúc đó
    last_authorized_time: Optional[float] = None
    authorized_code: Optional[str] = None
    # Lần gần nhất track mang danh tính mâu thuẫn (mặt người khác / bị từ chối bằng chính mặt nó)
    identity_conflict_time: Optional[float] = None
    # Đã ghi log kết luận SWALLOWED / lý do bỏ qua cho lần mất dấu này
    swallow_decision_logged: bool = False
    conflict_block_logged: bool = False
    not_co_moving_logged: bool = False

    # Bằng chứng rõ nhất chụp khi chưa bị nuốt hoàn toàn
    best_snapshot: Optional[np.ndarray] = None
    best_crop: Optional[np.ndarray] = None
    best_bbox: Optional[BoundingBox] = None
    best_score: float = -1.0
    best_captured_at: float = 0.0

    # Theo dõi trạng thái đi sát sau cụm dẫn đường để bắt SWALLOWED (chỉ đếm frame B đang đi cùng hướng người dẫn)
    near_lead_frames: int = 0
    last_lead_tid: Optional[int] = None
    last_lead_identity: Optional[str] = None
    last_lead_bbox: Optional[BoundingBox] = None
    last_lead_time: float = 0.0
    swallow_reported: bool = False
    # Người dẫn ở frame đi sát gần nhất còn đang xác thực (chưa AUTHORIZED): nhớ cặp, chờ người dẫn có kết quả
    last_lead_pending: bool = False
    # IoU nhỏ nhất với khung người dẫn qua các frame đi sát: luôn >= _PEEL_SAME_AS_LEAD_IOU -> khung nhân đôi của người dẫn
    min_lead_iou: float = 1.0
    pair_wait_since: Optional[float] = None

    # Theo dõi nhánh PEEL_OFF
    peel_since: Optional[float] = None
    peel_last_time: Optional[float] = None
    peel_frames: int = 0
    peel_lead_tid: Optional[int] = None
    peel_front_code: Optional[str] = None
    peel_first_bbox: Optional[BoundingBox] = None
    # Ảnh rõ nhất của người tách ra trong lúc chờ đủ frame (không dùng frame lúc phát: lúc đó có thể đã bị che lại)
    peel_best_snapshot: Optional[np.ndarray] = None
    peel_best_crop: Optional[np.ndarray] = None
    peel_best_bbox: Optional[BoundingBox] = None
    peel_best_score: float = -1.0


@dataclass
class _LeadClusterMember:
    tid: int
    bbox: BoundingBox
    prev_bbox: Optional[BoundingBox]
    velocity: Tuple[float, float]
    unit_dir: Tuple[float, float]
    avg_height: float
    seed_identity_code: Optional[str]
    is_seed: bool
    in_roi: bool


@dataclass
class _SwallowCredit:
    event_id: str
    lead_tid: int
    seed_identity_code: Optional[str]
    expires_at: float


@dataclass
class _PendingSuspicionLink:
    event_id: str
    track_id: int
    burst_id: Optional[float]
    created_at: float


@dataclass
class _OsdTailgatingState:
    trigger: str
    front_track_id: Optional[int]
    expires_at: float


def _has_open_violation_alert(person: Optional[TrackedPerson]) -> bool:
    """Không phát thêm TAILGATING nếu track đã chốt cảnh báo vi phạm cụ thể hơn (không chặn UNKNOWN/chưa khớp mặt)."""
    if person is None:
        return False
    return bool(
        getattr(person, "alert_unauthorized_sent", False)
        or getattr(person, "alert_spoof_sent", False)
        or getattr(person, "liveness_flagged", False)
    )


def occlusion_ratio(front: BoundingBox, back: BoundingBox) -> float:
    """Phần diện tích khung người phía sau bị khung người phía trước phủ lên."""
    if back.area <= 0:
        return 0.0
    width = min(front.x2, back.x2) - max(front.x1, back.x1)
    height = min(front.y2, back.y2) - max(front.y1, back.y1)
    if width <= 0 or height <= 0:
        return 0.0
    return (width * height) / back.area


def has_own_face(person: Optional[TrackedPerson]) -> bool:
    """Track đã khớp danh tính bằng khuôn mặt quét trên CHÍNH nó (không dùng danh tính kế thừa)."""
    if person is None or not person.face_detected or person.face_info is None:
        return False
    return bool(person.face_info.matched_code) and not getattr(person, "is_inherited_identity", False)


def _crop(frame: np.ndarray, bbox: BoundingBox) -> Optional[np.ndarray]:
    if frame is None or frame.size == 0:
        return None
    h, w = frame.shape[:2]
    x1, y1, x2, y2 = bbox.to_int_xyxy()
    x1, x2 = max(0, x1), min(w, x2)
    y1, y2 = max(0, y1), min(h, y2)
    if x2 <= x1 or y2 <= y1:
        return None
    return frame[y1:y2, x1:x2].copy()


def _distance(a: Point, b: Point) -> float:
    return math.hypot(a.x - b.x, a.y - b.y)


def _point_to_segment_distance(p: Point, a: Point, b: Point) -> float:
    dx = b.x - a.x
    dy = b.y - a.y
    len_sq = dx * dx + dy * dy
    if len_sq <= 1e-9:
        return _distance(p, a)
    t = ((p.x - a.x) * dx + (p.y - a.y) * dy) / len_sq
    t = max(0.0, min(1.0, t))
    proj = Point(a.x + t * dx, a.y + t * dy)
    return _distance(p, proj)


def _cosine(v1: Tuple[float, float], v2: Tuple[float, float]) -> float:
    n1 = math.hypot(v1[0], v1[1])
    n2 = math.hypot(v2[0], v2[1])
    if n1 <= 1e-6 or n2 <= 1e-6:
        return 0.0
    return (v1[0] * v2[0] + v1[1] * v2[1]) / (n1 * n2)


def _frame_edge_distance(point: Point, frame_w: int, frame_h: int) -> float:
    return min(point.x, frame_w - point.x, point.y, frame_h - point.y)


def _is_person_box(bbox: BoundingBox, person: Optional[TrackedPerson] = None) -> bool:
    if getattr(bbox, "object_type", "person") != "person":
        return False
    if person is not None and getattr(person, "object_type", "person") != "person":
        return False
    return True


class TailgatingDetector:
    """Trạng thái theo một camera. Không thread-safe: chỉ gọi từ luồng xử lý frame của pipeline đó."""

    def __init__(self, camera_code: str = "") -> None:
        self.camera_code = camera_code or ""
        self.reset()

    def _log(self, message: str) -> None:
        logger.info(f"🕵️ [Tailgating:{self.camera_code}] {message}")

    def reset(self) -> None:
        self._tracks: Dict[int, _TrackState] = {}
        self._reported_tracks: Set[int] = set()
        self._untracked: List[_UntrackedHint] = []
        self._swallow_credits: List[_SwallowCredit] = []
        self._pending_links: Dict[int, _PendingSuspicionLink] = {}
        self._osd_states: Dict[int, _OsdTailgatingState] = {}
        self._burst_started_at: Optional[float] = None
        self._burst_event_ids: Set[str] = set()
        self._frame_count: int = 0

    @property
    def buffered_image_count(self) -> int:
        return len(self._untracked) + sum(1 for s in self._tracks.values() if s.best_snapshot is not None)

    def remap_track_id(self, old_tid: int, new_tid: int) -> None:
        """Chuyển tiếp liên kết nghi ngờ và cờ báo khi Engine/ByteTrack đổi ID của cùng một người."""
        if old_tid == new_tid or old_tid < 0 or new_tid < 0:
            return
        if old_tid in self._reported_tracks:
            self._reported_tracks.add(new_tid)
        if old_tid in self._pending_links and new_tid not in self._pending_links:
            link = self._pending_links.pop(old_tid)
            link.track_id = new_tid
            self._pending_links[new_tid] = link
        if old_tid in self._osd_states and new_tid not in self._osd_states:
            self._osd_states[new_tid] = self._osd_states.pop(old_tid)
        for osd in self._osd_states.values():
            if osd.front_track_id == old_tid:
                osd.front_track_id = new_tid
        for credit in self._swallow_credits:
            if credit.lead_tid == old_tid:
                credit.lead_tid = new_tid
        for state in self._tracks.values():
            if state.last_lead_tid == old_tid:
                state.last_lead_tid = new_tid
            if state.peel_lead_tid == old_tid:
                state.peel_lead_tid = new_tid

    def update(
        self,
        frame: np.ndarray,
        detected_tracks: Sequence[Tuple[int, BoundingBox]],
        persons: Dict[int, TrackedPerson],
        in_roi: Callable[[BoundingBox], bool],
        roi_polygons: Sequence[Sequence[Point]],
        current_time: float,
    ) -> List[TailgatingSuspicion]:
        """
        detected_tracks: phát hiện YOLO ở frame này (track_id < 0 = ByteTrack chưa cấp ID).
        persons: FrameAnalysisEngine.active_tracks sau khi engine đã xử lý frame này.
        roi_polygons: polygon ROI theo pixel; rỗng = cả khung hình là vùng giám sát.
        """
        self._frame_count += 1
        person_detections = [
            (tid, bbox) for tid, bbox in detected_tracks
            if _is_person_box(bbox, persons.get(tid) if tid >= 0 else None)
        ]
        current = {tid: bbox for tid, bbox in person_detections if tid >= 0}
        roi_flags = {tid: bool(in_roi(bbox)) for tid, bbox in current.items()}

        self._forget_old(current_time)
        self._remember_untracked(frame, person_detections, current, in_roi, current_time)
        newly_born = self._update_tracks(current, roi_flags, current_time)
        for tid in current:
            self._update_authorization_memory(tid, self._tracks[tid], persons.get(tid), current_time)

        cluster = self._build_lead_cluster(current, persons, roi_flags, current_time)
        self._record_evidence_and_near_lead(frame, current, persons, roi_flags, cluster, current_time)

        suspicions: List[TailgatingSuspicion] = []
        suspicions.extend(self._check_swallowed(frame, current, persons, cluster, current_time))
        suspicions.extend(self._check_peel_off(frame, newly_born, current, persons, roi_flags, cluster, current_time))
        self._link_reappeared_faces(current, persons, roi_flags, current_time)

        self._limit_buffer()
        return suspicions

    def reconcile_resolutions(
        self,
        persons: Dict[int, TrackedPerson],
        superseded_track_ids: Set[int],
        current_time: float,
    ) -> List[TailgatingResolution]:
        """
        Phát danh sách thu hồi TAILGATING_RESOLVED cho các thẻ nghi ngờ đã mở khi:
        - SUPERSEDED_BY_INCIDENT: đối tượng đã bắn Sự cố đỏ thật qua AlertGate trong frame này.
        - AUTHORIZED_LATE: đối tượng xác minh mặt muộn là AUTHORIZED.
        """
        self._prune_pending_links(current_time)
        resolutions: List[TailgatingResolution] = []
        for tid in list(self._pending_links.keys()):
            link = self._pending_links[tid]
            person = persons.get(tid)
            if tid in superseded_track_ids:
                self._pending_links.pop(tid, None)
                user_code = person.face_info.matched_code if (person and person.face_info) else None
                resolutions.append(TailgatingResolution(
                    target_event_id=link.event_id,
                    reason=REASON_SUPERSEDED_BY_INCIDENT,
                    track_id=tid,
                    resolved_at=current_time,
                    user_code=user_code,
                ))
                self._on_link_resolved(link)
                continue

            if self._is_authorized_own_face(person):
                self._pending_links.pop(tid, None)
                user_code = person.face_info.matched_code if (person and person.face_info) else None
                resolutions.append(TailgatingResolution(
                    target_event_id=link.event_id,
                    reason=REASON_AUTHORIZED_LATE,
                    track_id=tid,
                    resolved_at=current_time,
                    user_code=user_code,
                ))
                self._on_link_resolved(link)
        return resolutions

    # ------------------------------------------------------------------
    # Bộ nhớ trạng thái & quỹ đạo chuyển động
    # ------------------------------------------------------------------
    def active_osd_states(self, current_time: float) -> Dict[int, Tuple[str, Optional[int]]]:
        """Trả {track_id: (trigger, front_track_id)} đang giữ nhãn TAILGATE trên AI Stream."""
        self._osd_states = {
            tid: st for tid, st in self._osd_states.items() if st.expires_at > current_time
        }
        return {tid: (st.trigger, st.front_track_id) for tid, st in self._osd_states.items()}

    def pending_pair_tracks(self) -> Set[int]:
        """Track đã mất dấu sau lưng người dẫn còn đang xác thực: đang chờ người dẫn có kết quả để kết luận trà trộn."""
        return {tid for tid, st in self._tracks.items() if st.pair_wait_since is not None and not st.swallow_reported}

    def active_alert_sessions(self) -> Dict[int, str]:
        """Trả {track_id: event_id} của các phiên TAILGATING đã bắn và chưa đóng/nâng cấp (gồm track con PEEL_OFF)."""
        return {tid: link.event_id for tid, link in self._pending_links.items()}

    def _on_link_resolved(self, link: _PendingSuspicionLink) -> None:
        self._osd_states.pop(link.track_id, None)
        self._burst_event_ids.discard(link.event_id)
        if self._burst_started_at is not None and not self._burst_event_ids:
            # Toàn bộ sự cố trong đợt vừa rồi đã giải toả -> mở khoá cooldown ngay để không mù camera 30s
            self._burst_started_at = None

    def _forget_old(self, now: float) -> None:
        expired = [t for t, s in self._tracks.items() if now - s.last_time > _TRACK_MEMORY_SECONDS]
        for tid in expired:
            del self._tracks[tid]
            self._reported_tracks.discard(tid)
            self._osd_states.pop(tid, None)
        self._untracked = [u for u in self._untracked if now - u.last_time <= _UNTRACKED_TTL_SECONDS]
        self._swallow_credits = [c for c in self._swallow_credits if c.expires_at > now]
        self._prune_pending_links(now)

    def _prune_pending_links(self, now: float) -> None:
        stale = [tid for tid, link in self._pending_links.items() if now - link.created_at > _PENDING_LINK_TTL_SECONDS]
        for tid in stale:
            link = self._pending_links.pop(tid)
            self._burst_event_ids.discard(link.event_id)

    def _remember_untracked(self, frame, detections, current, in_roi, now: float) -> None:
        for tid, bbox in detections:
            if tid >= 0 or not in_roi(bbox):
                continue
            seen = next((u for u in self._untracked if u.bbox.iou(bbox) >= _SAME_BOX_IOU), None)
            if seen is not None:
                seen.last_time = now
                continue
            if any(bbox.is_double_box_glitch(other) for other in current.values()):
                continue
            self._untracked.append(_UntrackedHint(bbox, now, now, frame.copy(), _crop(frame, bbox)))
        if len(self._untracked) > _UNTRACKED_MAX_ITEMS:
            self._untracked = self._untracked[-_UNTRACKED_MAX_ITEMS:]

    def _claim_untracked(self, bbox: BoundingBox) -> Optional[_UntrackedHint]:
        for index, hint in enumerate(self._untracked):
            if hint.bbox.iou(bbox) >= _SAME_BOX_IOU:
                return self._untracked.pop(index)
        return None

    def _update_tracks(
        self,
        current: Dict[int, BoundingBox],
        roi_flags: Dict[int, bool],
        now: float,
    ) -> Dict[int, Tuple[BoundingBox, float]]:
        newly_born: Dict[int, Tuple[BoundingBox, float]] = {}
        motion_win = float(settings.AI_TAILGATING_MOTION_WINDOW_SECONDS)

        for tid, bbox in current.items():
            in_zone = roi_flags[tid]
            if tid not in self._tracks:
                hint = self._claim_untracked(bbox)
                first_bbox = hint.bbox if hint else bbox
                first_time = hint.first_time if hint else now
                state = _TrackState(
                    first_time=first_time,
                    last_time=now,
                    bbox=bbox,
                    prev_bbox=None,
                    in_roi=in_zone,
                    last_in_roi_time=now if in_zone else None,
                    frames=1,
                )
                if hint is not None:
                    state.samples.append(_MotionSample(first_time, first_bbox.bottom_center, max(1.0, first_bbox.height), True))
                    state.best_snapshot = hint.frame
                    state.best_crop = hint.crop
                    state.best_bbox = first_bbox
                    state.best_score = max(1.0, first_bbox.area * 0.5)
                    state.best_captured_at = first_time
                state.samples.append(_MotionSample(now, bbox.bottom_center, max(1.0, bbox.height), in_zone))
                self._tracks[tid] = state
                newly_born[tid] = (first_bbox, first_time)
            else:
                state = self._tracks[tid]
                state.prev_bbox = state.bbox
                state.bbox = bbox
                state.last_time = now
                state.in_roi = in_zone
                if in_zone:
                    state.last_in_roi_time = now
                state.frames += 1
                state.samples.append(_MotionSample(now, bbox.bottom_center, max(1.0, bbox.height), in_zone))
                while len(state.samples) > 1 and now - state.samples[0].ts > motion_win:
                    state.samples.popleft()
        return newly_born

    def _limit_buffer(self) -> None:
        max_images = max(1, int(settings.AI_TAILGATING_BUFFER_MAX_IMAGES))
        while len(self._untracked) > max_images:
            self._untracked.pop(0)
        budget = max(0, max_images - len(self._untracked))
        held = [
            (s.best_captured_at, s)
            for s in self._tracks.values()
            if s.best_snapshot is not None
        ]
        if len(held) <= budget:
            return
        held.sort(key=lambda item: item[0])
        for _, state in held[: len(held) - budget]:
            state.best_snapshot = None
            state.best_crop = None
            state.best_bbox = None
            state.best_score = -1.0

    # ------------------------------------------------------------------
    # Vector chuyển động & Cụm dẫn đường có quyền
    # ------------------------------------------------------------------
    def _motion_info(
        self,
        tid: int,
        now: float,
    ) -> Tuple[bool, Tuple[float, float], Tuple[float, float], float]:
        """Trả (is_moving, velocity_vec, unit_dir, avg_height)."""
        state = self._tracks.get(tid)
        if state is None or not state.samples:
            return False, (0.0, 0.0), (0.0, 0.0), 1.0
        samples = state.samples
        avg_h = sum(s.height for s in samples) / len(samples)
        if avg_h <= 1.0:
            avg_h = max(1.0, state.bbox.height)

        latest = samples[-1]
        ref = samples[0]
        span = latest.ts - ref.ts
        if len(samples) < _MIN_MOTION_SAMPLES or span < _MIN_MOTION_SPAN_SECONDS:
            return False, (0.0, 0.0), (0.0, 0.0), avg_h

        vx = latest.foot.x - ref.foot.x
        vy = latest.foot.y - ref.foot.y
        norm = math.hypot(vx, vy)
        min_move = float(settings.AI_TAILGATING_MIN_MOVE_RATIO) * avg_h
        if norm < min_move or norm <= 1e-6:
            return False, (vx, vy), (0.0, 0.0), avg_h
        return True, (vx, vy), (vx / norm, vy / norm), avg_h

    def _recently_authorized(self, tid: int, now: float) -> bool:
        state = self._tracks.get(tid)
        return bool(
            state is not None and state.last_authorized_time is not None
            and now - state.last_authorized_time <= _AUTHORIZED_MEMORY_SECONDS
        )

    def _is_co_moving(self, tid: int, lead_tid: int, cluster: Dict[int, _LeadClusterMember], now: float) -> bool:
        """
        B đang đi theo người dẫn: B phải đang di chuyển, và nếu người dẫn đã có vector vận tốc (thuộc cụm dẫn đường)
        thì hai người đi cùng hướng. Người đứng yên bị người có quyền đi ngang che mất không phải người bám đuôi.
        Track chưa đủ lịch sử (dưới nửa AI_TAILGATING_MOTION_WINDOW_SECONDS) chưa kết luận được là đứng yên: vẫn tính.
        Hướng đi chỉ loại khi rõ ràng ngược chiều (cos < 0): ở 1-3 FPS vector vận tốc nhiễu, ngưỡng
        AI_TAILGATING_MIN_COSINE làm người đi chậm / đi chéo phía sau bị loại oan (18/12).
        """
        moving, vel, _udir, _h = self._motion_info(tid, now)
        if not moving:
            state = self._tracks.get(tid)
            history = (state.samples[-1].ts - state.samples[0].ts) if state is not None and state.samples else 0.0
            return history < 0.5 * float(settings.AI_TAILGATING_MOTION_WINDOW_SECONDS)
        lead = cluster.get(lead_tid)
        if lead is None:
            return True
        return _cosine(lead.velocity, vel) >= 0.0

    def _update_authorization_memory(
        self, tid: int, state: _TrackState, person: Optional[TrackedPerson], now: float
    ) -> None:
        """
        Ghi nhận track được xác thực có quyền bằng mặt của chính nó (để miễn trà trộn _AUTHORIZED_MEMORY_SECONDS),
        trừ khi trong cùng khoảng đó track mang danh tính mâu thuẫn: mặt của người khác, hoặc bị từ chối bằng chính mặt.
        Track chỉ mất danh tính (không còn mặt) thì giữ nguyên việc miễn.
        """
        if not has_own_face(person):
            return
        face = person.face_info
        code = face.matched_code
        if self._is_authorized_own_face(person):
            other_code = state.authorized_code is not None and state.authorized_code != code
            recent_conflict = (
                state.identity_conflict_time is not None
                and now - state.identity_conflict_time <= _AUTHORIZED_MEMORY_SECONDS
            )
            if other_code:
                # Hai người CÙNG có quyền bị đổi danh tính cho nhau khi đi lướt qua nhau: track vẫn là người có quyền
                # (18/12 CAM-005 13:38 #291 SO001 -> SE194249 từng bị bỏ miễn)
                self._log(f"Track #{tid}: đổi danh tính giữa hai người có quyền ({state.authorized_code} -> {code}) -> vẫn miễn")
            if recent_conflict:
                if not state.conflict_block_logged:
                    state.conflict_block_logged = True
                    self._log(
                        f"Track #{tid}: KHÔNG miễn trà trộn cho {code} (track vừa bị từ chối / mang mặt người khác "
                        f"{now - state.identity_conflict_time:.1f}s trước)"
                    )
                return
            state.conflict_block_logged = False
            if state.last_authorized_time is None:
                self._log(f"Track #{tid}: có quyền bằng mặt {code} -> miễn trà trộn {_AUTHORIZED_MEMORY_SECONDS:.0f}s")
            state.last_authorized_time = now
            state.authorized_code = code
            return
        denied = bool(face.access_checked and not face.is_authorized) or person.security_display_state == "UNAUTHORIZED"
        if denied:
            if state.last_authorized_time is not None:
                self._log(
                    f"Track #{tid}: bỏ miễn trà trộn ({state.authorized_code} -> {code}"
                    f"{', bị từ chối' if denied else ''})"
                )
            state.last_authorized_time = None
            state.authorized_code = None
            state.identity_conflict_time = now

    @staticmethod
    def _is_authorized_own_face(person: Optional[TrackedPerson]) -> bool:
        if not has_own_face(person):
            return False
        if person.security_display_state == "AUTHORIZED":
            return True
        face = person.face_info
        return bool(face and face.access_checked and face.is_authorized)

    @staticmethod
    def _is_authorized_lead(person: Optional[TrackedPerson]) -> bool:
        """
        Người dẫn đường: AUTHORIZED bằng mặt của chính track HOẶC danh tính kế thừa (track mới nối lại người vừa
        mất dấu). Ở camera điểm khớp thấp, người có quyền hay mất dấu rồi nối lại; bắt buộc mặt riêng khiến cụm
        dẫn đường thường rỗng và không bắt được ai đi sau.
        """
        if person is None or not person.face_detected or person.face_info is None:
            return False
        if not person.face_info.matched_code:
            return False
        if person.security_display_state == "AUTHORIZED":
            return True
        face = person.face_info
        return bool(face.access_checked and face.is_authorized)

    def _is_pending_lead(self, person: Optional[TrackedPerson]) -> bool:
        """Người có thể là người dẫn nhưng chưa có kết quả xác thực (đang VERIFYING, chưa có cảnh báo nào)."""
        if person is None or getattr(person, "object_type", "person") != "person":
            return False
        if self._is_authorized_lead(person) or _has_open_violation_alert(person):
            return False
        if getattr(person, "tailgating_alert_sent", False) or has_own_face(person):
            return False
        # UNKNOWN: thời gian chờ ngắn (cấu hình admin) đã chốt người lạ nhưng vẫn có thể khớp mặt muộn rồi có quyền
        # (18/12 13:54 #37 Minh VERIFYING -> UNKNOWN -> AUTHORIZED sau 4s)
        return person.security_display_state in ("VERIFYING", "UNKNOWN")

    def _build_lead_cluster(
        self,
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        roi_flags: Dict[int, bool],
        now: float,
    ) -> Dict[int, _LeadClusterMember]:
        """
        Tìm hạt giống AUTHORIZED đang di chuyển trong ROI (hoặc mới ra khỏi ROI <= LEAD_EXIT_GRACE_SECONDS)
        rồi bắc cầu BFS sang các track đi sát cùng hướng.
        """
        exit_grace = float(settings.AI_TAILGATING_LEAD_EXIT_GRACE_SECONDS)
        min_cos = float(settings.AI_TAILGATING_MIN_COSINE)
        link_radius_ratio = float(settings.AI_TAILGATING_CLUSTER_LINK_RADIUS_RATIO)
        occ_ratio_thresh = float(settings.AI_TAILGATING_OCCLUSION_RATIO)

        motion_cache: Dict[int, Tuple[bool, Tuple[float, float], Tuple[float, float], float]] = {
            tid: self._motion_info(tid, now) for tid in current
        }

        cluster: Dict[int, _LeadClusterMember] = {}
        queue: Deque[int] = deque()

        for tid, bbox in current.items():
            moving, vel, udir, avg_h = motion_cache[tid]
            if not moving:
                continue
            person = persons.get(tid)
            if not self._is_authorized_lead(person):
                continue
            state = self._tracks[tid]
            in_zone = roi_flags[tid]
            recently_in_roi = state.last_in_roi_time is not None and (now - state.last_in_roi_time) <= exit_grace
            if not (in_zone or recently_in_roi):
                continue
            cluster[tid] = _LeadClusterMember(
                tid=tid,
                bbox=bbox,
                prev_bbox=state.prev_bbox,
                velocity=vel,
                unit_dir=udir,
                avg_height=avg_h,
                seed_identity_code=person.face_info.matched_code if person and person.face_info else None,
                is_seed=True,
                in_roi=in_zone,
            )
            queue.append(tid)

        while queue:
            lead_tid = queue.popleft()
            lead = cluster[lead_tid]
            for cand_tid, cand_bbox in current.items():
                if cand_tid in cluster:
                    continue
                if lead.bbox.is_double_box_glitch(cand_bbox):
                    continue
                moving, vel, udir, avg_h = motion_cache[cand_tid]
                if not moving:
                    continue
                if _cosine(lead.velocity, vel) < min_cos:
                    continue
                mean_h = 0.5 * (lead.avg_height + avg_h)
                foot_dist = _distance(lead.bbox.bottom_center, cand_bbox.bottom_center)
                occ = max(occlusion_ratio(lead.bbox, cand_bbox), occlusion_ratio(cand_bbox, lead.bbox))
                if foot_dist > link_radius_ratio * mean_h and occ < occ_ratio_thresh:
                    continue
                cand_state = self._tracks[cand_tid]
                in_zone = roi_flags[cand_tid]
                recently_in_roi = cand_state.last_in_roi_time is not None and (now - cand_state.last_in_roi_time) <= exit_grace
                if not (in_zone or recently_in_roi):
                    continue
                cluster[cand_tid] = _LeadClusterMember(
                    tid=cand_tid,
                    bbox=cand_bbox,
                    prev_bbox=cand_state.prev_bbox,
                    velocity=vel,
                    unit_dir=udir,
                    avg_height=avg_h,
                    seed_identity_code=lead.seed_identity_code,
                    is_seed=False,
                    in_roi=in_zone,
                )
                queue.append(cand_tid)

        return cluster

    def _record_evidence_and_near_lead(
        self,
        frame: np.ndarray,
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        roi_flags: Dict[int, bool],
        cluster: Dict[int, _LeadClusterMember],
        now: float,
    ) -> None:
        # Cho phép ghi nhận đi sát sau cụm dẫn đường HOẶC người đã AUTHORIZED (lúc cụm mới bắt đầu đi chưa đủ mẫu vận tốc);
        # ở thời điểm mất dấu, _check_swallowed vẫn bắt buộc người dẫn đầu phải đang nằm trong cluster (đang di chuyển).
        candidates: Dict[int, Tuple[BoundingBox, Optional[str], bool]] = {
            ltid: (lead.bbox, lead.seed_identity_code, False) for ltid, lead in cluster.items()
        }
        for tid, bbox in current.items():
            if tid not in candidates and self._is_authorized_lead(persons.get(tid)) and roi_flags.get(tid, False):
                p = persons[tid]
                candidates[tid] = (bbox, p.face_info.matched_code if p.face_info else None, False)
        for tid, bbox in current.items():
            # Người dẫn chưa kịp xác thực nhưng đang đi trong ROI: vẫn ghi nhận ai đi sát sau (ghi nhớ cặp)
            if (
                tid not in candidates and roi_flags.get(tid, False) and self._is_pending_lead(persons.get(tid))
                and self._motion_info(tid, now)[0]
            ):
                candidates[tid] = (bbox, None, True)
        if not candidates:
            return
        trailing_radius = float(settings.AI_TAILGATING_TRAILING_RADIUS_RATIO)
        near_occ = float(settings.AI_TAILGATING_NEAR_LEAD_OCCLUSION_RATIO)
        for tid, bbox in current.items():
            if not roi_flags[tid] or has_own_face(persons.get(tid)):
                continue
            state = self._tracks[tid]
            best_tid: Optional[int] = None
            best_bbox: Optional[BoundingBox] = None
            best_identity: Optional[str] = None
            best_dist = float("inf")
            best_occ = 0.0
            best_pending = False
            for lead_tid, (lead_bbox, lead_identity, lead_pending) in candidates.items():
                if lead_tid == tid or lead_bbox.is_double_box_glitch(bbox):
                    continue
                mean_h = 0.5 * (lead_bbox.height + bbox.height)
                dist = _distance(lead_bbox.bottom_center, bbox.bottom_center)
                occ = occlusion_ratio(lead_bbox, bbox)
                if dist <= trailing_radius * mean_h or occ >= near_occ:
                    if dist < best_dist:
                        best_dist = dist
                        best_tid = lead_tid
                        best_bbox = lead_bbox
                        best_identity = lead_identity
                        best_occ = occ
                        best_pending = lead_pending
            if best_tid is not None and best_bbox is not None and not self._is_co_moving(tid, best_tid, cluster, now):
                if not state.not_co_moving_logged:
                    state.not_co_moving_logged = True
                    self._log(
                        f"Track #{tid} {_fmt_box(bbox)} sát người dẫn #{best_tid} nhưng không cùng hướng / đứng yên "
                        f"-> không đếm"
                    )
            if best_tid is not None and best_bbox is not None and self._is_co_moving(tid, best_tid, cluster, now):
                state.near_lead_frames += 1
                if state.near_lead_frames in (1, int(settings.AI_TAILGATING_SWALLOW_MIN_NEAR_FRAMES)):
                    self._log(
                        f"Track #{tid} {_fmt_box(bbox)} đi sát người dẫn #{best_tid} "
                        f"({best_identity or ('đang xác thực' if best_pending else '?')}) "
                        f"frame={state.near_lead_frames} che={best_occ:.2f} khoảng_cách={best_dist:.0f}px"
                    )
                state.last_lead_tid = best_tid
                state.last_lead_identity = best_identity
                state.last_lead_pending = best_pending
                state.min_lead_iou = min(state.min_lead_iou, bbox.iou(best_bbox))
                state.last_lead_bbox = best_bbox
                state.last_lead_time = now
                clarity_score = bbox.area * max(0.1, 1.0 - 0.5 * best_occ)
                if clarity_score >= state.best_score or state.best_snapshot is None:
                    state.best_score = clarity_score
                    state.best_snapshot = frame.copy()
                    state.best_crop = _crop(frame, bbox)
                    state.best_bbox = bbox
                    state.best_captured_at = now

    # ------------------------------------------------------------------
    # Cửa sổ gom đoàn & Cooldown camera
    # ------------------------------------------------------------------
    def _can_emit(self, now: float) -> bool:
        if self._burst_started_at is None:
            return True
        elapsed = now - self._burst_started_at
        burst_win = float(settings.AI_TAILGATING_GROUP_BURST_SECONDS)
        cooldown = float(settings.AI_TAILGATING_COOLDOWN_SECONDS)
        if elapsed <= burst_win:
            return True
        return elapsed >= cooldown

    def _register_emission(self, suspicion: TailgatingSuspicion, now: float) -> None:
        cooldown = float(settings.AI_TAILGATING_COOLDOWN_SECONDS)
        if self._burst_started_at is None or (now - self._burst_started_at) >= cooldown:
            self._burst_started_at = now
            self._burst_event_ids = {suspicion.event_id}
        else:
            self._burst_event_ids.add(suspicion.event_id)
        self._reported_tracks.add(suspicion.suspect_track_id)
        self._pending_links[suspicion.suspect_track_id] = _PendingSuspicionLink(
            event_id=suspicion.event_id,
            track_id=suspicion.suspect_track_id,
            burst_id=self._burst_started_at,
            created_at=now,
        )
        hold = max(1.0, float(getattr(settings, "AI_TAILGATING_OSD_HOLD_SECONDS", 5.0) or 5.0))
        front_tid = suspicion.track_ids[0] if len(suspicion.track_ids) >= 2 else None
        self._osd_states[suspicion.suspect_track_id] = _OsdTailgatingState(
            trigger=suspicion.trigger,
            front_track_id=front_tid,
            expires_at=now + hold,
        )

    # ------------------------------------------------------------------
    # Hai mẫu phát hiện: SWALLOWED, PEEL_OFF
    # ------------------------------------------------------------------
    def _check_swallowed(
        self,
        frame: np.ndarray,
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        cluster: Dict[int, _LeadClusterMember],
        now: float,
    ) -> List[TailgatingSuspicion]:
        gap = float(settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS)
        swallow_win = float(settings.AI_TAILGATING_SWALLOW_WINDOW_SECONDS)
        credit_ttl = float(settings.AI_TAILGATING_SWALLOW_CREDIT_SECONDS)
        min_near = int(settings.AI_TAILGATING_SWALLOW_MIN_NEAR_FRAMES)
        path_radius = float(settings.AI_TAILGATING_SWALLOW_PATH_RADIUS_RATIO)
        swallow_overlap = float(settings.AI_TAILGATING_SWALLOW_OVERLAP_RATIO)
        pair_wait = float(settings.AI_TAILGATING_PAIR_WAIT_SECONDS)
        frame_h, frame_w = frame.shape[:2]
        found: List[TailgatingSuspicion] = []

        for tid, state in list(self._tracks.items()):
            if tid in current:
                state.swallow_decision_logged = False
                state.pair_wait_since = None
                continue
            if tid in self._reported_tracks or state.swallow_reported or state.near_lead_frames <= 0:
                continue
            missing_sec = now - state.last_time
            window = max(swallow_win, pair_wait) if state.pair_wait_since is not None else swallow_win
            if missing_sec > window and state.pair_wait_since is not None:
                state.pair_wait_since = None
                self._log(
                    f"Track #{tid}: hết {pair_wait:.0f}s chờ người dẫn #{state.last_lead_tid} xác thực -> không trà trộn"
                )
            if missing_sec <= gap or missing_sec > window:
                continue

            def skip(reason: str) -> None:
                # Ghi một lần cho mỗi lần mất dấu: track từng đi sát người dẫn nhưng không thành SWALLOWED
                if not state.swallow_decision_logged:
                    state.swallow_decision_logged = True
                    self._log(
                        f"Track #{tid} mất dấu {missing_sec:.1f}s tại {_fmt_box(state.bbox)} (sát #{state.last_lead_tid} "
                        f"{state.near_lead_frames} frame) -> không SWALLOWED: {reason}"
                    )

            if not state.in_roi:
                skip("lúc mất dấu không ở trong ROI")
                continue
            if state.last_lead_tid is None or state.last_lead_bbox is None:
                skip(f"chưa đủ {min_near} frame đi sát")
                continue
            if state.min_lead_iou >= _PEEL_SAME_AS_LEAD_IOU:
                # YOLO tách người dẫn thành 2 khung (VD: khung nửa người trên) rồi bỏ khung thừa: không phải người khác
                # (18/12 CAM-005 13:38 #306 trùng khung #305 SO001, IoU 0.73 -> từng bị báo SWALLOWED)
                skip(f"khung luôn trùng khung người dẫn (IoU >= {_PEEL_SAME_AS_LEAD_IOU:.2f}) -> khung nhân đôi")
                continue
            lead, lead_pending = self._lead_for_vanished(state, current, persons, cluster)
            hidden_cover = self._hidden_behind_lead_cover(state, lead)
            hidden_min = float(settings.AI_OCCLUDED_VANISH_MIN_COVER)
            if state.near_lead_frames < min_near and hidden_cover < hidden_min:
                skip(f"chưa đủ {min_near} frame đi sát (khung cuối bị người dẫn che {hidden_cover:.2f} < {hidden_min:.2f})")
                continue
            if has_own_face(persons.get(tid)) or _has_open_violation_alert(persons.get(tid)):
                skip("đã khớp mặt chính nó / đã có cảnh báo vi phạm")
                continue
            if self._recently_authorized(tid, now):
                skip(f"vừa có quyền bằng mặt {state.authorized_code} (miễn {_AUTHORIZED_MEMORY_SECONDS:.0f}s)")
                continue
            if lead is None or not lead.in_roi:
                if state.pair_wait_since is not None:
                    state.pair_wait_since = None
                    self._log(f"Track #{tid}: người dẫn #{state.last_lead_tid} không có quyền / rời ROI -> thôi chờ")
                skip(f"người dẫn #{state.last_lead_tid} không còn di chuyển trong ROI")
                continue
            last_foot = state.bbox.bottom_center
            if _frame_edge_distance(last_foot, frame_w, frame_h) < 0.05 * max(1.0, state.bbox.height):
                skip("mất ở mép khung (đi ra ngoài)")
                continue

            mean_h = 0.5 * (state.bbox.height + lead.bbox.height)
            seg_dist = _point_to_segment_distance(last_foot, state.last_lead_bbox.bottom_center, lead.bbox.bottom_center)
            overlaps_lead = (
                state.bbox.intersection_ratio(lead.bbox) >= swallow_overlap
                or state.bbox.intersection_ratio(state.last_lead_bbox) >= swallow_overlap
            )
            if seg_dist > path_radius * mean_h and not overlaps_lead:
                skip(f"chỗ mất dấu xa đường đi của người dẫn ({seg_dist:.0f}px > {path_radius * mean_h:.0f}px)")
                continue
            if lead_pending:
                # Nhớ cặp: người dẫn chưa có kết quả xác thực -> chờ tối đa AI_TAILGATING_PAIR_WAIT_SECONDS
                if missing_sec > pair_wait:
                    continue
                if state.pair_wait_since is None:
                    state.pair_wait_since = now
                    self._log(
                        f"Track #{tid} mất dấu {missing_sec:.1f}s cạnh người dẫn #{lead.tid} đang xác thực "
                        f"(che={hidden_cover:.2f}) -> nhớ cặp, chờ tối đa {pair_wait:.0f}s"
                    )
                continue
            if state.pair_wait_since is not None:
                self._log(f"Track #{tid}: người dẫn #{lead.tid} vừa có quyền ({lead.seed_identity_code}) -> xét trà trộn")
            if not self._can_emit(now):
                skip("đang trong thời gian giãn cách cảnh báo")
                continue

            if state.near_lead_frames < min_near:
                # Chạy nhanh ở 2-3 FPS chỉ kịp thấy sát người dẫn 1 frame rồi núp kín sau người đó (18/12 CAM-005):
                # trước đây ra UNKNOWN "Mất dấu trước khi xác thực xong", nay tính là trà trộn.
                self._log(
                    f"Track #{tid} chỉ sát người dẫn #{lead.tid} {state.near_lead_frames} frame nhưng khung cuối bị che "
                    f"{hidden_cover:.2f} >= {hidden_min:.2f} -> coi là núp sau người dẫn"
                )

            # Track vừa tách ra cạnh người dẫn (đang theo dõi PEEL_OFF) rồi mất dấu mà khung cuối không bị người dẫn che:
            # người đó đã đi tiếp ra khỏi tầm nhìn (VD: qua cửa), không phải nấp sau lưng -> ghi là PEEL_OFF
            # (18/12 CAM-005 #416 bị ghi "nấp kín sau lưng" dù đang bước ra khỏi người dẫn).
            peeled_away = (
                state.peel_since is not None and state.peel_lead_tid == lead.tid and hidden_cover < hidden_min
            )
            if peeled_away and state.peel_best_snapshot is not None:
                snap = state.peel_best_snapshot.copy()
                ev_bbox = state.peel_best_bbox or state.bbox
                crop = state.peel_best_crop.copy() if state.peel_best_crop is not None else _crop(snap, ev_bbox)
            else:
                snap = state.best_snapshot.copy() if state.best_snapshot is not None else frame.copy()
                ev_bbox = state.best_bbox or state.bbox
                crop = state.best_crop.copy() if state.best_crop is not None else _crop(snap, ev_bbox)
            occ = max(occlusion_ratio(lead.bbox, ev_bbox), occlusion_ratio(state.last_lead_bbox, state.bbox))
            suspicion = TailgatingSuspicion(
                trigger=TRIGGER_PEEL_OFF if peeled_away else TRIGGER_SWALLOWED,
                track_ids=[lead.tid, tid],
                suspect_track_id=tid,
                suspect_bbox=ev_bbox,
                started_at=state.first_time,
                duration_seconds=max(0.0, now - state.first_time),
                snapshot=snap,
                crop=crop,
                front_identity_code=lead.seed_identity_code or state.last_lead_identity,
                occlusion_ratio=occ,
            )
            state.swallow_reported = True
            state.pair_wait_since = None
            self._log(
                f"PHÁT {suspicion.trigger}: Track #{tid} "
                f"{'tách khỏi rồi rời tầm nhìn cạnh' if peeled_away else 'nấp sau'} #{lead.tid} "
                f"({suspicion.front_identity_code or '?'}), "
                f"khung bằng chứng {_fmt_box(ev_bbox)} chụp lúc -{now - state.best_captured_at:.1f}s, che={occ:.2f}"
            )
            self._register_emission(suspicion, now)
            self._swallow_credits.append(_SwallowCredit(
                event_id=suspicion.event_id,
                lead_tid=lead.tid,
                seed_identity_code=suspicion.front_identity_code,
                expires_at=now + credit_ttl,
            ))
            found.append(suspicion)
        return found

    def _lead_for_vanished(
        self,
        state: _TrackState,
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        cluster: Dict[int, _LeadClusterMember],
    ) -> Tuple[Optional[_LeadClusterMember], bool]:
        """
        Người dẫn để xét track vừa mất dấu: (người dẫn, còn đang xác thực?).
        - Thuộc cụm dẫn đường (có quyền, đang di chuyển trong ROI): như trước.
        - Lúc đi sát người dẫn còn đang xác thực (ghi nhớ cặp): người dẫn vẫn thấy trong ROI và nay đã có quyền ->
          dùng người dẫn đó (không bắt buộc đang đi); còn đang xác thực -> báo đang chờ; khác -> không có người dẫn.
        """
        lead_tid = state.last_lead_tid
        lead = cluster.get(lead_tid)
        if lead is not None or not state.last_lead_pending:
            return lead, False
        bbox = current.get(lead_tid)
        lead_state = self._tracks.get(lead_tid)
        person = persons.get(lead_tid)
        if bbox is None or lead_state is None or not lead_state.in_roi:
            return None, False
        authorized = self._is_authorized_lead(person)
        if not authorized and not self._is_pending_lead(person):
            return None, False
        member = _LeadClusterMember(
            tid=lead_tid,
            bbox=bbox,
            prev_bbox=lead_state.prev_bbox,
            velocity=(0.0, 0.0),
            unit_dir=(0.0, 0.0),
            avg_height=max(1.0, bbox.height),
            seed_identity_code=person.face_info.matched_code if authorized and person.face_info else None,
            is_seed=True,
            in_roi=True,
        )
        return member, not authorized

    @staticmethod
    def _hidden_behind_lead_cover(state: _TrackState, lead: Optional[_LeadClusterMember]) -> float:
        """Phần khung cuối của track bị người dẫn che: theo vị trí hiện tại của người dẫn, và theo vị trí người dẫn
        ở đúng frame cuối track còn thấy (nếu frame đó track đang đi sát người dẫn)."""
        cover = occlusion_ratio(lead.bbox, state.bbox) if lead is not None else 0.0
        if state.last_lead_bbox is not None and state.last_lead_time == state.last_time:
            cover = max(cover, occlusion_ratio(state.last_lead_bbox, state.bbox))
        return cover

    def _matches_independent_reappear(self, first_bbox: BoundingBox, first_time: float, current: Dict[int, BoundingBox]) -> bool:
        """
        Track mới là người cũ vừa mất dấu tại chỗ rồi hiện lại (ByteTrack cấp ID mới sau khi bị che), không phải người
        tách ra từ sau người có quyền: track cũ mất dấu gần đó trong AI_TAILGATING_REAPPEAR_SECONDS và trước đó KHÔNG
        đi theo người dẫn (near_lead_frames chỉ đếm frame đi cùng hướng), hoặc vừa được xác thực có quyền bằng mặt.
        """
        reappear = float(settings.AI_TAILGATING_REAPPEAR_SECONDS)
        radius = float(settings.AI_TAILGATING_REAPPEAR_RADIUS_RATIO) * max(1.0, first_bbox.height)
        foot = first_bbox.bottom_center
        for other_tid, state in self._tracks.items():
            if other_tid in current:
                continue
            if state.swallow_reported:
                continue
            recently_authorized = (
                state.last_authorized_time is not None
                and first_time - state.last_authorized_time <= _AUTHORIZED_MEMORY_SECONDS
            )
            if state.near_lead_frames >= 2 and not recently_authorized:
                continue
            if 0.0 <= first_time - state.last_time <= reappear and _distance(state.bbox.bottom_center, foot) <= radius:
                return True
        return False

    def _link_reappeared_faces(
        self,
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        roi_flags: Dict[int, bool],
        now: float,
    ) -> None:
        """
        Người vừa bị báo SWALLOWED hiện lại với id mới và khớp mặt ngay (PEEL_OFF bỏ qua track đã có mặt): nối track mới
        vào thẻ trà trộn đó để UNAUTH/SPOOF thay thế thẻ, hoặc có quyền thì đóng thẻ
        (18/12 CAM-005 13:35: #260 TAILGATING, hiện lại #264 SO001 -> UNAUTH mới, thẻ trà trộn vẫn mở).
        Xét track mới sinh trong AI_TAILGATING_REAPPEAR_SECONDS, không chỉ đúng frame sinh: người hiện lại có thể sinh
        ngoài ROI rồi mới bước vào (18/12 14:05:29 #11 SO001 sinh "out", thẻ SWALLOWED của #10 vẫn mở).
        """
        if not self._swallow_credits:
            return
        peel_radius_ratio = float(settings.AI_TAILGATING_PEEL_OFF_RADIUS_RATIO)
        peel_overlap = float(settings.AI_TAILGATING_PEEL_OFF_OVERLAP_RATIO)
        reappear = float(settings.AI_TAILGATING_REAPPEAR_SECONDS)
        for tid, first_bbox in current.items():
            track_state = self._tracks.get(tid)
            if track_state is None or now - track_state.first_time > reappear:
                continue
            if tid in self._reported_tracks or tid in self._pending_links or not roi_flags.get(tid, False):
                continue
            if not has_own_face(persons.get(tid)):
                continue
            for idx, credit in enumerate(self._swallow_credits):
                if credit.expires_at < now:
                    continue
                lead_bbox = current.get(credit.lead_tid)
                if lead_bbox is None or credit.lead_tid == tid:
                    continue
                mean_h = 0.5 * (first_bbox.height + lead_bbox.height)
                near = (
                    _distance(first_bbox.bottom_center, lead_bbox.bottom_center) <= peel_radius_ratio * mean_h
                    or first_bbox.intersection_ratio(lead_bbox) >= peel_overlap
                )
                if not near or first_bbox.iou(lead_bbox) >= _PEEL_SAME_AS_LEAD_IOU:
                    continue
                self._swallow_credits.pop(idx)
                self._reported_tracks.add(tid)
                self._pending_links[tid] = _PendingSuspicionLink(
                    event_id=credit.event_id, track_id=tid, burst_id=self._burst_started_at, created_at=now,
                )
                code = persons[tid].face_info.matched_code
                self._log(
                    f"Track #{tid} ({code}) hiện lại cạnh người dẫn #{credit.lead_tid} sau SWALLOWED -> nối vào thẻ "
                    f"trà trộn đó (vi phạm cụ thể sẽ thay thẻ, có quyền thì đóng thẻ)"
                )
                break

    def _consume_swallow_credit(self, cluster: Dict[int, _LeadClusterMember], lead_tid: int, now: float) -> Optional[_SwallowCredit]:
        lead = cluster.get(lead_tid)
        for idx, credit in enumerate(self._swallow_credits):
            if credit.expires_at < now:
                continue
            if credit.lead_tid == lead_tid or (
                lead is not None and credit.seed_identity_code is not None
                and credit.seed_identity_code == lead.seed_identity_code
            ):
                return self._swallow_credits.pop(idx)
        return None

    def _check_peel_off(
        self,
        frame: np.ndarray,
        newly_born: Dict[int, Tuple[BoundingBox, float]],
        current: Dict[int, BoundingBox],
        persons: Dict[int, TrackedPerson],
        roi_flags: Dict[int, bool],
        cluster: Dict[int, _LeadClusterMember],
        now: float,
    ) -> List[TailgatingSuspicion]:
        peel_radius_ratio = float(settings.AI_TAILGATING_PEEL_OFF_RADIUS_RATIO)
        min_duration = float(settings.AI_TAILGATING_MIN_DURATION_SECONDS)
        min_frames = float(settings.AI_TAILGATING_MIN_FRAMES)
        gap = float(settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS)
        peel_overlap = float(settings.AI_TAILGATING_PEEL_OFF_OVERLAP_RATIO)

        if self._frame_count > _STARTUP_WARMUP_FRAMES and cluster:
            for tid, (first_bbox, first_time) in newly_born.items():
                if tid in self._reported_tracks or not roi_flags.get(tid, False):
                    continue
                if has_own_face(persons.get(tid)) or _has_open_violation_alert(persons.get(tid)):
                    continue
                if self._recently_authorized(tid, now):
                    continue
                if any(
                    first_bbox.is_double_box_glitch(other_bbox)
                    for other_tid, other_bbox in current.items()
                    if other_tid != tid
                ):
                    continue
                if self._matches_independent_reappear(first_bbox, first_time, current):
                    continue

                matched_lead: Optional[_LeadClusterMember] = None
                best_dist = float("inf")
                for lead_tid, lead in cluster.items():
                    if lead_tid == tid or lead_tid in newly_born:
                        continue
                    mean_h = 0.5 * (first_bbox.height + lead.bbox.height)
                    dist = _distance(first_bbox.bottom_center, lead.bbox.bottom_center)
                    overlaps = (
                        first_bbox.intersection_ratio(lead.bbox) >= peel_overlap
                        or (lead.prev_bbox is not None and first_bbox.intersection_ratio(lead.prev_bbox) >= peel_overlap)
                    )
                    if (overlaps or dist <= peel_radius_ratio * mean_h) and dist < best_dist:
                        best_dist = dist
                        matched_lead = lead

                if matched_lead is None:
                    continue

                credit = self._consume_swallow_credit(cluster, matched_lead.tid, now)
                if credit is not None:
                    # Nối track mới tách ra vào đúng sự kiện SWALLOWED trước đó để thu hồi đồng bộ khi lộ mặt
                    self._reported_tracks.add(tid)
                    self._pending_links[tid] = _PendingSuspicionLink(
                        event_id=credit.event_id,
                        track_id=tid,
                        burst_id=self._burst_started_at,
                        created_at=now,
                    )
                    hold = max(1.0, float(getattr(settings, "AI_TAILGATING_OSD_HOLD_SECONDS", 5.0) or 5.0))
                    self._osd_states[tid] = _OsdTailgatingState(
                        trigger=TRIGGER_PEEL_OFF,
                        front_track_id=matched_lead.tid,
                        expires_at=now + hold,
                    )
                    continue

                birth_overlap = max(
                    first_bbox.intersection_ratio(matched_lead.bbox),
                    first_bbox.intersection_ratio(matched_lead.prev_bbox) if matched_lead.prev_bbox is not None else 0.0,
                )
                min_birth_overlap = float(getattr(settings, "AI_TAILGATING_PEEL_OFF_MIN_BIRTH_OVERLAP", 0.05))
                if birth_overlap < min_birth_overlap:
                    # Sinh ra hẳn bên cạnh, không chồng lên người dẫn: đứng song song chứ không tách từ sau lưng
                    # (18/12 CAM-005 13:34:57 #257 cách #255 374px, che 0.00 -> từng bị báo PEEL_OFF)
                    self._log(
                        f"Track #{tid} {_fmt_box(first_bbox)} mới xuất hiện cạnh người dẫn #{matched_lead.tid} nhưng không "
                        f"chồng lên khung người dẫn ({birth_overlap:.2f} < {min_birth_overlap:.2f}) -> không theo dõi PEEL_OFF"
                    )
                    continue
                if first_bbox.iou(matched_lead.bbox) >= _PEEL_SAME_AS_LEAD_IOU:
                    self._log(
                        f"Track #{tid} {_fmt_box(first_bbox)} mới xuất hiện trùng khung người dẫn #{matched_lead.tid} "
                        f"{_fmt_box(matched_lead.bbox)} -> không theo dõi PEEL_OFF"
                    )
                    continue
                state = self._tracks[tid]
                state.peel_since = first_time
                state.peel_last_time = now
                state.peel_frames = 1
                state.peel_lead_tid = matched_lead.tid
                state.peel_front_code = matched_lead.seed_identity_code
                state.peel_first_bbox = first_bbox
                self._remember_peel_evidence(state, frame, current.get(tid, first_bbox), matched_lead.bbox, now)
                if state.best_snapshot is None:
                    state.best_snapshot = frame.copy()
                    state.best_crop = _crop(frame, first_bbox)
                    state.best_bbox = first_bbox
                    state.best_captured_at = now
                    state.best_score = max(1.0, first_bbox.area * 0.5)
                self._log(
                    f"Track #{tid} {_fmt_box(first_bbox)} tách ra cạnh người dẫn #{matched_lead.tid} "
                    f"({matched_lead.seed_identity_code or '?'}) {_fmt_box(matched_lead.bbox)} -> theo dõi PEEL_OFF"
                )

        found: List[TailgatingSuspicion] = []
        for tid, bbox in current.items():
            state = self._tracks[tid]
            if state.peel_since is None:
                continue
            if tid in self._reported_tracks or has_own_face(persons.get(tid)) or self._recently_authorized(tid, now):
                self._log(f"Track #{tid}: huỷ theo dõi PEEL_OFF (đã báo / đã khớp mặt / vừa có quyền)")
                self._clear_peel(state)
                continue
            if not roi_flags.get(tid, False):
                continue
            # ByteTrack có thể chuyển id người tách ra sang khung người dẫn (người dẫn cúi xuống làm lộ người sau một
            # chút rồi che lại): khung trùng người dẫn thì đó là người dẫn, không phát TAILGATING lên khung đó.
            # Người dẫn biến mất đúng lúc người tách ra còn lại một mình: thường là id người sau đã nhảy sang khung người dẫn.
            lead_tid = state.peel_lead_tid
            lead_now = current.get(lead_tid) if lead_tid is not None else None
            if lead_now is None:
                lead_state = self._tracks.get(lead_tid) if lead_tid is not None else None
                lead_gone = lead_state is None or now - lead_state.last_time > gap
                took_lead_box = lead_state is not None and bbox.iou(lead_state.bbox) >= 0.40
                if lead_gone or took_lead_box:
                    self._log(
                        f"Track #{tid} {_fmt_box(bbox)}: huỷ PEEL_OFF, người dẫn #{lead_tid} không còn trong khung "
                        f"(khung cuối {_fmt_box(lead_state.bbox if lead_state else None)}"
                        f"{'; khung người sau nằm đúng chỗ người dẫn: nghi ByteTrack chuyển id' if took_lead_box else ''})"
                    )
                    self._clear_peel(state)
                    continue
            if lead_now is not None and bbox.iou(lead_now) >= _PEEL_SAME_AS_LEAD_IOU:
                self._log(
                    f"Track #{tid} {_fmt_box(bbox)}: huỷ PEEL_OFF, khung trùng người dẫn #{lead_tid} {_fmt_box(lead_now)}"
                )
                self._clear_peel(state)
                continue
            self._remember_peel_evidence(state, frame, bbox, lead_now, now)
            if tid not in newly_born:
                if state.peel_last_time is not None and now - state.peel_last_time > gap:
                    state.peel_since = now
                    state.peel_frames = 1
                else:
                    state.peel_frames += 1
                state.peel_last_time = now
            duration = now - state.peel_since
            if state.peel_frames < min_frames or duration < min_duration:
                continue
            if not self._can_emit(now):
                continue
            # Dùng ảnh lúc người tách ra lộ rõ nhất, không phải frame lúc phát (có thể đã bị che lại)
            if state.peel_best_snapshot is not None and state.peel_best_bbox is not None:
                snap = state.peel_best_snapshot.copy()
                ev_bbox = state.peel_best_bbox
                crop = state.peel_best_crop.copy() if state.peel_best_crop is not None else _crop(snap, ev_bbox)
            else:
                snap = frame.copy()
                ev_bbox = bbox
                crop = _crop(snap, bbox)
            track_ids = [lead_tid, tid] if lead_tid is not None else [tid]
            occ = occlusion_ratio(cluster[lead_tid].bbox, bbox) if (lead_tid is not None and lead_tid in cluster) else None
            suspicion = TailgatingSuspicion(
                trigger=TRIGGER_PEEL_OFF,
                track_ids=track_ids,
                suspect_track_id=tid,
                suspect_bbox=ev_bbox,
                started_at=state.peel_since,
                duration_seconds=duration,
                snapshot=snap,
                crop=crop,
                front_identity_code=state.peel_front_code,
                occlusion_ratio=occ,
            )
            self._log(
                f"PHÁT PEEL_OFF: Track #{tid} tách khỏi #{lead_tid} ({state.peel_front_code or '?'}) sau {duration:.1f}s / "
                f"{state.peel_frames} frame, khung hiện tại {_fmt_box(bbox)}, khung bằng chứng {_fmt_box(ev_bbox)}"
            )
            self._clear_peel(state)
            self._register_emission(suspicion, now)
            found.append(suspicion)

        for tid, state in self._tracks.items():
            if tid not in current and state.peel_since is not None and state.peel_last_time is not None:
                if now - state.peel_last_time > gap:
                    self._log(f"Track #{tid}: huỷ PEEL_OFF, mất dấu {now - state.peel_last_time:.1f}s trước khi đủ frame")
                    self._clear_peel(state)
        return found

    @staticmethod
    def _clear_peel(state: _TrackState) -> None:
        state.peel_since = None
        state.peel_frames = 0
        state.peel_best_snapshot = None
        state.peel_best_crop = None
        state.peel_best_bbox = None
        state.peel_best_score = -1.0

    @staticmethod
    def _remember_peel_evidence(
        state: _TrackState, frame: np.ndarray, bbox: BoundingBox, lead_bbox: Optional[BoundingBox], now: float
    ) -> None:
        """Giữ ảnh người tách ra lúc ít bị người dẫn che nhất (diện tích lộ ra lớn nhất)."""
        occ = occlusion_ratio(lead_bbox, bbox) if lead_bbox is not None else 0.0
        score = bbox.area * max(0.05, 1.0 - occ)
        if score > state.peel_best_score or state.peel_best_snapshot is None:
            state.peel_best_score = score
            state.peel_best_snapshot = frame.copy()
            state.peel_best_crop = _crop(frame, bbox)
            state.peel_best_bbox = bbox
