"""
Trạng thái theo track của VideoPipeline (việc #5): trước đây là 4 dict riêng theo track_id
(_track_identify_stats, _track_face_scan_times, _track_arcface_times, _track_liveness), mỗi dict tự dọn khi track biến mất.
Gom lại: một TrackContext / track_id, dọn một lần trong VideoPipeline._cleanup_track_state.
"""
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Tuple


def new_identify_stats(first_seen_time: float) -> Dict[str, Any]:
    """Bộ đếm độ trễ nhận diện (log IdentifyLatency khi định danh xong / track biến mất)."""
    return {
        "first_seen_time": first_seen_time,
        "first_matched_time": None,
        "access_checked_time": None,
        "matched_code": None,
        "drop_no_face": 0,
        "drop_too_small": 0,
        "drop_blurry": 0,
        "drop_low_score": 0,
        "best_unmatched_score": 0.0,
        "latency_logged": False,
    }


@dataclass
class TrackContext:
    stats: Dict[str, Any]
    # Lần quét mặt (SCRFD) gần nhất khi track chưa định danh / ngoài ROI (throttle FACE_SCAN_BACKOFF_INTERVAL)
    face_scan_time: Optional[float] = None
    # Lần chạy ArcFace gần nhất trong ROI (throttle FACE_SCAN_INITIAL_INTERVAL)
    arcface_time: Optional[float] = None
    # Trạng thái chống giả mạo: {"spoof", "live", "flagged", "last_log", "verdict", "pending_since", ...}
    liveness: Optional[Dict[str, Any]] = field(default=None)
    # Số frame liên tiếp nghi vấn che mặt (tránh nhấp nháy 1 frame khi quay đầu góc nghiêng)
    mask_streak: int = 0
    # Cache kết quả kiểm tra mặt nạ/đầu thú chồng lên vùng mặt SCRFD (throttle 1.0s)
    animal_face_check_time: Optional[float] = None
    animal_face_masked: bool = False


@dataclass
class FaceScanJob:
    """
    Việc quét mặt của một track trong một khung hình (VideoPipeline._scan_faces chạy theo pha để gộp phát hiện mặt của
    người đứng gần nhau và chạy ArcFace / chống giả mạo theo lô).
    """
    track_id: int
    bbox: Any
    ctx: TrackContext
    in_roi: bool
    roi_label: Optional[str]
    existing: Any
    is_parent_inherited: bool
    is_reverifying: bool
    # Vùng quét mặt (nửa trên của người) trên khung hình gốc: (x1, y1, x2, y2)
    crop_box: Tuple[int, int, int, int] = (0, 0, 0, 0)
    # Người khác chồng lên vùng quét: mặt điểm cao nhất có thể là của họ
    other_bboxes: List[Any] = field(default_factory=list)
    face_result: Any = None
    skip: bool = False                 # bỏ qua frame này (mặt trong vùng quét thuộc người khác)
    align_src: Any = None
    align_landmarks: Any = None
    can_run_arcface: bool = False
    match: Any = None
    best_score_raw: Any = 0.0          # last_best_score của FaceMatcher ngay sau lần khớp của job này
    match_ms_raw: Any = 0.0
    lv_result: Any = None              # kết luận chống giả mạo đã chấm theo lô (None = chấm lúc áp kết quả)
