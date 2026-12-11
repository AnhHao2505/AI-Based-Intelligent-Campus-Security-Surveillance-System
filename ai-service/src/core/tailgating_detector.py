"""
Nghi ngờ người nấp sau người có quyền (TAILGATING_SUSPECTED). Rule-based trên khung người của YOLO + ByteTrack,
không dùng thêm model nào. Chỉ chạy khi cài đặt phát hiện của camera bật tailgating_alert_enabled.

Hai dấu hiệu:
- OCCLUSION: B đứng sau A (A được cấp quyền bằng chính khuôn mặt của A), bị A che phần lớn và chưa khớp mặt.
  A1  A đang AUTHORIZED bằng mặt quét trên chính track A (không phải danh tính kế thừa).
  A2  Chân B cao hơn chân A trong ảnh và hai khung đủ khác nhau để là hai người (BoundingBox.is_front_back_pair).
  A3  Diện tích giao / diện tích khung B >= AI_TAILGATING_OCCLUSION_RATIO.
  A4  B chưa khớp mặt của chính nó, A1-A3 đúng liên tục đủ AI_TAILGATING_MIN_DURATION_SECONDS và
      AI_TAILGATING_MIN_FRAMES frame. Được hở tối đa AI_TAILGATING_GAP_TOLERANCE_SECONDS: frame hở không tính
      vào số frame, thời gian vẫn tính từ lúc bắt đầu; hở lâu hơn thì đếm lại từ đầu.
- SUDDEN_APPEARANCE: một người mới xuất hiện giữa vùng giám sát đang đông (không đi vào từ mép).
  B1  Lúc track xuất hiện, ROI đang có >= 2 track người khác đã có từ trước.
  B2  Vị trí chân đầu tiên cách mép ROI và mép khung hình >= AI_TAILGATING_EDGE_MARGIN_RATIO x chiều cao khung người.
  B3  Trong AI_TAILGATING_REAPPEAR_SECONDS trước đó không có track nào mất dấu trong bán kính
      AI_TAILGATING_REAPPEAR_RADIUS_RATIO x chiều cao khung người quanh vị trí đó (loại ByteTrack đổi ID).
  B4  Track được thấy >= AI_TAILGATING_MIN_FRAMES frame; mất dấu quá AI_TAILGATING_GAP_TOLERANCE_SECONDS thì
      đếm lại B4 / B5 từ đầu.
  B5  Sau AI_TAILGATING_MIN_DURATION_SECONDS vẫn chưa khớp mặt của chính nó.

Mỗi cặp / mỗi track chỉ báo 1 lần; hai lần báo của cùng một camera cách nhau >= AI_TAILGATING_COOLDOWN_SECONDS.
Mọi tham số đọc thẳng settings ở mỗi frame nên đổi trên màn Cấu hình hệ thống là áp ngay.
"""
import math
from dataclasses import dataclass
from typing import Callable, Dict, List, Optional, Sequence, Set, Tuple

import cv2
import numpy as np

from ..config import settings
from .entity import BoundingBox, Point, TrackedPerson

TRIGGER_OCCLUSION = "OCCLUSION"
TRIGGER_SUDDEN_APPEARANCE = "SUDDEN_APPEARANCE"

# B1: số người đã có sẵn trong ROI để một track mới xuất hiện được coi là đáng ngờ (định nghĩa của dấu hiệu)
_MIN_OTHER_PEOPLE_IN_ROI = 2
# Hai khung ở hai frame liền nhau được coi là cùng một người (nối ảnh chụp lúc chưa có track_id với track sau đó)
_SAME_BOX_IOU = 0.3
# Quên track đã mất dấu sau chừng này giây (chỉ để giới hạn bộ nhớ; ByteTrack không cấp lại ID cũ sau lâu như vậy)
_TRACK_MEMORY_SECONDS = 60.0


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
    # Toạ độ chân lúc xuất hiện, chuẩn hoá theo khung hình (0..1)
    appear_point: Optional[Dict[str, float]] = None


@dataclass
class _FirstImage:
    """Ảnh chụp lần đầu một khung người xuất hiện trong ROI."""
    bbox: BoundingBox
    first_time: float
    last_time: float
    frame: np.ndarray
    crop: Optional[np.ndarray]


@dataclass
class _TrackState:
    first_time: float
    last_time: float
    bbox: BoundingBox
    frames: int = 0
    # Mốc bắt đầu đếm B4 / B5; None = vừa mất dấu quá khoảng hở cho phép, đếm lại khi thấy lại
    counting_since: Optional[float] = None
    # Đã đủ B1-B3 và đang chờ B4-B5; image chỉ được giữ khi candidate
    image: Optional[_FirstImage] = None


@dataclass
class _PairState:
    since: float
    last_time: float
    frames: int = 0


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
    """Track đã khớp danh tính bằng khuôn mặt quét trên CHÍNH nó."""
    if person is None or not person.face_detected or person.face_info is None:
        return False
    return bool(person.face_info.matched_code) and not person.is_inherited_identity


def _crop(frame: np.ndarray, bbox: BoundingBox) -> Optional[np.ndarray]:
    h, w = frame.shape[:2]
    x1, y1, x2, y2 = bbox.to_int_xyxy()
    x1, x2 = max(0, x1), min(w, x2)
    y1, y2 = max(0, y1), min(h, y2)
    if x2 <= x1 or y2 <= y1:
        return None
    return frame[y1:y2, x1:x2].copy()


def _distance(a: Point, b: Point) -> float:
    return math.hypot(a.x - b.x, a.y - b.y)


def _edge_distance(point: Point, polygons: Sequence[Sequence[Point]], frame_w: int, frame_h: int) -> float:
    """Khoảng cách từ điểm tới mép gần nhất của khung hình và của ROI chứa nó. Âm = nằm ngoài."""
    distance = min(point.x, frame_w - point.x, point.y, frame_h - point.y)
    if not polygons:
        return distance
    inside = []
    for polygon in polygons:
        contour = np.array([[p.x, p.y] for p in polygon], dtype=np.float32)
        inside.append(cv2.pointPolygonTest(contour, (float(point.x), float(point.y)), True))
    return min(distance, max(inside))


class TailgatingDetector:
    """Trạng thái theo một camera. Không thread-safe: chỉ gọi từ luồng xử lý frame của pipeline đó."""

    def __init__(self) -> None:
        self.reset()

    def reset(self) -> None:
        self._tracks: Dict[int, _TrackState] = {}
        self._pairs: Dict[Tuple[int, int], _PairState] = {}
        self._reported_pairs: Set[Tuple[int, int]] = set()
        self._reported_tracks: Set[int] = set()
        self._untracked: List[_FirstImage] = []
        self._last_report_time: Optional[float] = None

    @property
    def buffered_image_count(self) -> int:
        return len(self._untracked) + sum(1 for s in self._tracks.values() if s.image is not None)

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
        detected_tracks: khung người YOLO thấy ở frame này (track_id < 0 = ByteTrack chưa cấp ID).
        persons: FrameAnalysisEngine.active_tracks sau khi engine đã xử lý frame này.
        roi_polygons: polygon ROI theo pixel; rỗng = cả khung hình là vùng giám sát.
        """
        current = {tid: bbox for tid, bbox in detected_tracks if tid >= 0}
        self._forget_old(current_time)
        self._remember_untracked(frame, detected_tracks, current, in_roi, current_time)
        self._update_tracks(frame, current, in_roi, roi_polygons, current_time)

        suspicions: List[TailgatingSuspicion] = []
        suspicions.extend(self._check_occlusion(frame, current, persons, in_roi, current_time))
        suspicions.extend(self._check_sudden_appearance(frame, current, persons, current_time, bool(suspicions)))
        self._limit_buffer(current_time)
        return suspicions

    # ------------------------------------------------------------------
    # Bộ đệm ảnh và trạng thái track
    # ------------------------------------------------------------------
    def _forget_old(self, now: float) -> None:
        for tid in [t for t, s in self._tracks.items() if now - s.last_time > _TRACK_MEMORY_SECONDS]:
            del self._tracks[tid]
            self._reported_tracks.discard(tid)
            self._reported_pairs = {pair for pair in self._reported_pairs if tid not in pair}
        reappear = float(settings.AI_TAILGATING_REAPPEAR_SECONDS)
        self._untracked = [img for img in self._untracked if now - img.last_time <= reappear]

    def _remember_untracked(self, frame, detected_tracks, current, in_roi, now: float) -> None:
        """Người YOLO thấy nhưng chưa có track_id: giữ ảnh lần đầu, track sinh ra ngay sau đó sẽ nhận ảnh này."""
        for tid, bbox in detected_tracks:
            if tid >= 0 or not in_roi(bbox):
                continue
            seen = next((img for img in self._untracked if img.bbox.iou(bbox) >= _SAME_BOX_IOU), None)
            if seen is not None:
                seen.last_time = now
                continue
            if any(bbox.iou(other) >= _SAME_BOX_IOU for other in current.values()):
                continue
            self._untracked.append(_FirstImage(bbox, now, now, frame.copy(), _crop(frame, bbox)))

    def _claim_untracked(self, bbox: BoundingBox) -> Optional[_FirstImage]:
        for index, img in enumerate(self._untracked):
            if img.bbox.iou(bbox) >= _SAME_BOX_IOU:
                return self._untracked.pop(index)
        return None

    def _update_tracks(self, frame, current, in_roi, roi_polygons, now: float) -> None:
        born = [(tid, bbox) for tid, bbox in current.items() if tid not in self._tracks]
        # Xét mọi track mới trước khi thêm chúng vào self._tracks: "người đã có từ trước" không gồm track cùng frame
        states: Dict[int, _TrackState] = {}
        for tid, bbox in born:
            image = self._claim_untracked(bbox)
            first_bbox = image.bbox if image else bbox
            first_time = image.first_time if image else now
            state = _TrackState(first_time=first_time, last_time=now, bbox=bbox, counting_since=first_time)
            if self._is_sudden_appearance(tid, first_bbox, first_time, frame, current, in_roi, roi_polygons):
                state.image = image or _FirstImage(first_bbox, now, now, frame.copy(), _crop(frame, first_bbox))
            states[tid] = state
        self._tracks.update(states)
        gap = float(settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS)
        for tid, state in self._tracks.items():
            if tid not in current and now - state.last_time > gap:  # B4: hở quá lâu
                state.frames = 0
                state.counting_since = None
        for tid, bbox in current.items():
            state = self._tracks[tid]
            if state.counting_since is None:
                state.counting_since = now
            state.frames += 1
            state.last_time = now
            state.bbox = bbox

    def _is_sudden_appearance(self, tid, first_bbox, first_time, frame, current, in_roi, roi_polygons) -> bool:
        """B1, B2, B3 tại thời điểm track xuất hiện."""
        others = [(t, b) for t, b in current.items() if t != tid and t in self._tracks]
        # Hai khung gần trùng khít là detector vẽ đôi một người, không phải người mới
        if any(first_bbox.is_double_box_glitch(b) for _, b in others):
            return False
        if sum(1 for _, b in others if in_roi(b)) < _MIN_OTHER_PEOPLE_IN_ROI:  # B1
            return False
        if not in_roi(first_bbox):
            return False
        height = first_bbox.height
        foot = first_bbox.bottom_center
        frame_h, frame_w = frame.shape[:2]
        margin = float(settings.AI_TAILGATING_EDGE_MARGIN_RATIO) * height
        if _edge_distance(foot, roi_polygons, frame_w, frame_h) < margin:  # B2
            return False
        reappear = float(settings.AI_TAILGATING_REAPPEAR_SECONDS)
        radius = float(settings.AI_TAILGATING_REAPPEAR_RADIUS_RATIO) * height
        for other_tid, state in self._tracks.items():  # B3
            if other_tid in current:
                continue
            if first_time - state.last_time <= reappear and _distance(state.bbox.bottom_center, foot) <= radius:
                return False
        return True

    def _limit_buffer(self, now: float) -> None:
        """Giới hạn bộ nhớ: bỏ ảnh quá hạn, rồi bỏ ảnh cũ nhất khi vượt số ảnh tối đa."""
        ttl = float(settings.AI_TAILGATING_BUFFER_TTL_SECONDS)
        self._untracked = [img for img in self._untracked if now - img.first_time <= ttl]
        for state in self._tracks.values():
            if state.image is not None and now - state.image.first_time > ttl:
                state.image = None
        excess = self.buffered_image_count - int(settings.AI_TAILGATING_BUFFER_MAX_IMAGES)
        if excess <= 0:
            return
        held = [(img.first_time, img) for img in self._untracked]
        held += [(s.image.first_time, s.image) for s in self._tracks.values() if s.image is not None]
        held.sort(key=lambda item: item[0])
        dropped = {id(img) for _, img in held[:excess]}
        self._untracked = [img for img in self._untracked if id(img) not in dropped]
        for state in self._tracks.values():
            if state.image is not None and id(state.image) in dropped:
                state.image = None

    # ------------------------------------------------------------------
    # Hai dấu hiệu
    # ------------------------------------------------------------------
    def _in_cooldown(self, now: float) -> bool:
        if self._last_report_time is None:
            return False
        return now - self._last_report_time < float(settings.AI_TAILGATING_COOLDOWN_SECONDS)

    def _check_occlusion(self, frame, current, persons, in_roi, now: float) -> List[TailgatingSuspicion]:
        in_zone = [(tid, bbox) for tid, bbox in current.items() if in_roi(bbox)]
        fronts = [
            (tid, bbox) for tid, bbox in in_zone
            if has_own_face(persons.get(tid)) and persons[tid].security_display_state == "AUTHORIZED"  # A1
        ]
        tolerance = float(settings.AI_TRACK_DEDUP_FOOT_TOLERANCE)
        min_ratio = float(settings.AI_TAILGATING_OCCLUSION_RATIO)
        min_duration = float(settings.AI_TAILGATING_MIN_DURATION_SECONDS)
        min_frames = float(settings.AI_TAILGATING_MIN_FRAMES)

        pairs: Dict[Tuple[int, int], _PairState] = {}
        found: List[TailgatingSuspicion] = []
        for front_tid, front in fronts:
            for back_tid, back in in_zone:
                if back_tid == front_tid or has_own_face(persons.get(back_tid)):  # A4: B chưa khớp mặt của nó
                    continue
                if not (back.y2 < front.y2 and front.is_front_back_pair(back, tolerance)):  # A2
                    continue
                ratio = occlusion_ratio(front, back)
                if ratio < min_ratio:  # A3
                    continue
                key = (front_tid, back_tid)
                state = self._pairs.get(key) or _PairState(since=now, last_time=now)
                state.frames += 1
                state.last_time = now
                pairs[key] = state
                duration = now - state.since
                if state.frames < min_frames or duration < min_duration:  # A4: đủ lâu, đủ frame
                    continue
                if key in self._reported_pairs or back_tid in self._reported_tracks or self._in_cooldown(now):
                    continue
                self._reported_pairs.add(key)
                self._reported_tracks.add(back_tid)
                self._last_report_time = now
                found.append(TailgatingSuspicion(
                    trigger=TRIGGER_OCCLUSION,
                    track_ids=[front_tid, back_tid],
                    suspect_track_id=back_tid,
                    suspect_bbox=back,
                    started_at=state.since,
                    duration_seconds=duration,
                    snapshot=frame.copy(),
                    crop=_crop(frame, back),
                    front_identity_code=persons[front_tid].face_info.matched_code,
                    occlusion_ratio=ratio,
                ))
        # A4 cho phép hở: cặp không đủ điều kiện ở frame này được giữ nguyên (không cộng frame) nếu mới hở
        # trong khoảng cho phép; quá khoảng đó thì bỏ, lần sau đếm lại từ đầu
        gap = float(settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS)
        for key, state in self._pairs.items():
            if key not in pairs and now - state.last_time <= gap:
                pairs[key] = state
        self._pairs = pairs
        return found

    def _check_sudden_appearance(self, frame, current, persons, now: float, already_found: bool) -> List[TailgatingSuspicion]:
        min_duration = float(settings.AI_TAILGATING_MIN_DURATION_SECONDS)
        min_frames = float(settings.AI_TAILGATING_MIN_FRAMES)
        found: List[TailgatingSuspicion] = []
        for tid in current:
            state = self._tracks[tid]
            if state.image is None:
                continue
            if has_own_face(persons.get(tid)):  # B5: đã khớp mặt -> thôi theo dõi
                state.image = None
                continue
            duration = now - state.counting_since
            if state.frames < min_frames or duration < min_duration:  # B4, B5
                continue
            if tid in self._reported_tracks:
                state.image = None
                continue
            if already_found or found or self._in_cooldown(now):
                continue
            image = state.image
            state.image = None
            self._reported_tracks.add(tid)
            self._last_report_time = now
            frame_h, frame_w = image.frame.shape[:2]
            foot = image.bbox.bottom_center
            found.append(TailgatingSuspicion(
                trigger=TRIGGER_SUDDEN_APPEARANCE,
                track_ids=[tid],
                suspect_track_id=tid,
                suspect_bbox=image.bbox,
                started_at=state.first_time,
                duration_seconds=duration,
                snapshot=image.frame,
                crop=image.crop,
                appear_point={"x": round(foot.x / frame_w, 4), "y": round(foot.y / frame_h, 4)},
            ))
        return found
