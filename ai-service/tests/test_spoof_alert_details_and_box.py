"""
FACE_SPOOF: details gọn, chỉ 1 khung SPOOF cho 1 vụ.
- details chỉ có "[FACE_SPOOF] Vị trí: ...": không dòng "Lý do" (FE từng suy nhầm "Không có quyền"), không dòng
  "Cùng lúc có N người trong vùng" (người cầm ảnh + người trong ảnh bị đếm thành 2 người).
- Visualizer: người cầm ảnh và người trong ảnh cùng bị gắn cờ SPOOF, khung nhỏ nằm trong khung lớn -> vẽ 1 khung.
"""
from unittest.mock import patch

import numpy as np

from src.core.entity import BoundingBox, Point
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.core.entity import TrackedPerson
from src.utils.visualizer import FrameVisualizer

CAM = "CAM-SPOOF-1"
ROI = [Point(100, 50), Point(500, 50), Point(500, 400), Point(100, 400)]
HOLDER = BoundingBox(150, 100, 450, 380)   # người cầm ảnh (khung lớn)
PHOTO = BoundingBox(150, 110, 330, 370)    # người trong ảnh in (khung nhỏ nằm trọn trong khung lớn)


def _engine():
    return FrameAnalysisEngine(
        max_inactive_seconds=4.0, access_grace_period=1.5, unknown_alert_cooldown=30.0,
        unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=3.0,
    )


def _spoof_alerts(engine, t):
    _, alerts, _ = engine.process_frame(
        detected_tracks=[(1, HOLDER), (2, PHOTO)], roi_polygon=ROI, camera_code=CAM,
        current_time=t, area_name="Phòng Họp",
    )
    return [a for a in alerts if a.event_type == "FACE_SPOOF"]


def test_face_spoof_details_have_no_reason_and_no_people_count_line():
    engine = _engine()
    _spoof_alerts(engine, 0.0)
    for tid in (1, 2):
        engine.active_tracks[tid].liveness_flagged = True
        engine.active_tracks[tid].liveness_spoof_code = "USER_GA"
    alerts = []
    for t in (0.2, 0.4, 0.6):
        alerts += _spoof_alerts(engine, t)
    assert alerts, "phải có FACE_SPOOF"
    for a in alerts:
        assert a.details.startswith("[FACE_SPOOF] Vị trí:")
        assert "Lý do" not in a.details
        assert "Cùng lúc" not in a.details
        assert "USER_GA" not in a.details


def _spoof_person(tid, bbox, flagged=True):
    return TrackedPerson(
        track_id=tid, bbox=bbox, is_in_roi=True,
        security_display_state="SPOOF" if flagged else "UNKNOWN", liveness_flagged=flagged,
    )


def _drawn_labels(persons):
    frame = np.zeros((480, 640, 3), dtype=np.uint8)
    with patch("src.utils.visualizer.cv2.putText", wraps=None) as mock_put_text:
        FrameVisualizer.draw_tracked_persons(frame, persons)
    return [c.args[1] for c in mock_put_text.call_args_list]


def test_nested_spoof_boxes_draw_only_the_larger_one():
    holder = _spoof_person(53, HOLDER)
    photo = _spoof_person(57, PHOTO)
    for order in ([holder, photo], [photo, holder]):
        assert _drawn_labels(order) == ["#53 SPOOF"]


def test_separate_spoof_boxes_are_both_drawn():
    left = _spoof_person(1, BoundingBox(20, 100, 140, 380))
    right = _spoof_person(2, BoundingBox(400, 100, 520, 380))
    assert sorted(_drawn_labels([left, right])) == ["#1 SPOOF", "#2 SPOOF"]


def test_spoof_box_does_not_hide_overlapping_non_spoof_person():
    spoof = _spoof_person(1, HOLDER)
    other = _spoof_person(2, PHOTO, flagged=False)
    labels = _drawn_labels([spoof, other])
    assert "#1 SPOOF" in labels and "#2 UNKNOWN" in labels
