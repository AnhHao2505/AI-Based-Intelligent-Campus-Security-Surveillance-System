"""
G1 (TH4): chờ xác nhận cảnh báo chuyển động lạ (SUSPICIOUS_MOVING_OBJECT).
- Chuyển động đủ SUSPICIOUS_MOTION_MIN_DURATION -> PENDING, chưa phát.
- Trong SUSPICIOUS_MOTION_CONFIRM_SECONDS YOLO thấy người trùng vùng chuyển động -> huỷ.
- Hết giờ chờ -> phát 1 cảnh báo: detected_at = lúc bắt đầu chuyển động, ảnh = frame có tổng diện tích chuyển động
  lớn nhất (không phải frame lúc phát).
- Người biến mất khỏi khung trong lúc PENDING không làm huỷ.
- Tắt công tắc chuyển động lạ của camera -> 0 cảnh báo.
"""
from unittest.mock import MagicMock, patch

import numpy as np
import pytest

from src.config import settings
from src.core.entity import BoundingBox, MotionResult, Point, format_utc_iso_ms
from src.utils.clock_sync import to_synced_epoch
from test_phase3_public_corridor_ai import _make_mocked_pipeline, _ts

ROI = [Point(50, 50), Point(600, 50), Point(600, 450), Point(50, 450)]
SMALL = BoundingBox(100, 100, 160, 160)
BIG = BoundingBox(100, 100, 300, 300)


@pytest.fixture(autouse=True)
def _settings(monkeypatch):
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_CONFIRM_SECONDS", 1.0)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        yield


def _pipeline():
    pipe = _make_mocked_pipeline("CAM-G1-MOTION", is_public=False)
    pipe.roi_polygon = ROI
    pipe.io_executor = MagicMock()
    pipe.io_executor._shutdown = False   # cho phép submit (MagicMock không thật sự gửi / lưu ảnh)
    pipe.suspicious_motion_min_duration = 0.5
    pipe.suspicious_motion_confirm_seconds = 1.0
    pipe._suspicious_motion_cooldown = 30.0
    return pipe


def _motion(boxes):
    return MotionResult(has_motion=True, has_motion_full=True, has_motion_roi=bool(boxes),
                        motion_area=int(sum(b.width * b.height for b in boxes)), motion_boxes=list(boxes))


def _run(pipe, timeline):
    """timeline: [(dt, motion_boxes, person_tracks, frame_fill)] -> (các cảnh báo chuyển động, các snapshot đã gửi)."""
    t0 = _ts(14)
    alerts = []
    for dt, boxes, persons, fill in timeline:
        pipe.motion_detector.detect = MagicMock(return_value=_motion(boxes))
        pipe.human_detector.detect_and_track = MagicMock(return_value=list(persons))
        frame = np.full((480, 640, 3), fill, dtype=np.uint8)
        _, _, out = pipe.process_frame(frame, current_time=t0 + dt)
        alerts += [a for a in out if a.event_type == "SUSPICIOUS_MOVING_OBJECT"]
    snapshots = {
        call.args[1].event_id: call.args[2]
        for call in pipe.io_executor.submit.call_args_list
        if len(call.args) >= 3 and getattr(call.args[1], "event_type", None) == "SUSPICIOUS_MOVING_OBJECT"
    }
    return t0, alerts, snapshots


def test_person_seen_within_confirm_window_cancels():
    pipe = _pipeline()
    timeline = [(0.0, [SMALL], [], 10), (0.3, [SMALL], [], 11), (0.6, [SMALL], [], 12)]
    timeline += [(0.9, [], [(5, BoundingBox(90, 90, 200, 330))], 13)]       # YOLO thấy người trùng vùng chuyển động
    timeline += [(1.2, [], [(5, BoundingBox(90, 90, 200, 330))], 14), (1.7, [], [], 15), (2.0, [], [], 16)]
    _, alerts, _ = _run(pipe, timeline)
    assert alerts == []
    assert pipe._suspicious_pending_since is None


def test_no_person_alerts_once_after_min_duration_plus_confirm_with_start_time_and_biggest_frame():
    pipe = _pipeline()
    timeline = [
        (0.0, [SMALL], [], 10),
        (0.3, [BIG], [], 200),       # frame có vùng chuyển động lớn nhất
        (0.6, [SMALL], [], 12),      # đủ 0.5s -> PENDING
        (1.0, [SMALL], [], 13),
        (1.5, [SMALL], [], 14),      # 0.9s sau PENDING: chưa phát
    ]
    _, alerts, _ = _run(pipe, timeline)
    assert alerts == []
    assert pipe._suspicious_pending_since is not None

    t0, alerts, snapshots = _run(pipe, [(1.65, [SMALL], [], 15), (1.8, [SMALL], [], 16), (2.5, [SMALL], [], 17)])
    assert len(alerts) == 1
    assert alerts[0].detected_at == format_utc_iso_ms(to_synced_epoch(t0 + 0.0))
    snap = snapshots[alerts[0].event_id]
    # Góc dưới phải không bị vẽ đè: giữ màu nền của frame lớn nhất (200), không phải frame lúc phát (15)
    assert int(snap[470, 630, 0]) == 200


def test_person_disappearing_during_pending_does_not_cancel():
    pipe = _pipeline()
    far_person = (8, BoundingBox(560, 20, 630, 120))   # xa vùng chuyển động, ngoài ROI
    timeline = [(0.0, [SMALL], [], 10), (0.3, [SMALL], [], 10), (0.6, [SMALL], [], 10)]
    timeline += [(0.8, [SMALL], [far_person], 10), (1.0, [SMALL], [], 10), (1.7, [SMALL], [], 10)]
    _, alerts, _ = _run(pipe, timeline)
    assert len(alerts) == 1


def test_disabled_gives_no_alert():
    """Công tắc "vật thể / chuyển động lạ" của camera tắt -> 0 cảnh báo."""
    from src.pipeline.detection_settings import DetectionSettings
    pipe = _pipeline()
    pipe.apply_detection_settings(DetectionSettings(suspicious_motion_enabled=False))
    timeline = [(dt / 10.0, [SMALL], [], 10) for dt in range(0, 30, 3)]
    _, alerts, _ = _run(pipe, timeline)
    assert alerts == []


def _run_captured(pipe, steps):
    """steps: [(dt, boxes)]; mỗi frame truyền frame_captured_at = current_time - 0.05 (giả lập độ trễ đọc frame)."""
    t0 = _ts(14)
    alerts = []
    for dt, boxes in steps:
        pipe.motion_detector.detect = MagicMock(return_value=_motion(boxes))
        pipe.human_detector.detect_and_track = MagicMock(return_value=[])
        frame = np.full((480, 640, 3), 10, dtype=np.uint8)
        _, _, out = pipe.process_frame(frame, current_time=t0 + dt, frame_captured_at=t0 + dt - 0.05)
        alerts += [a for a in out if a.event_type == "SUSPICIOUS_MOVING_OBJECT"]
    return t0, alerts


def test_detected_at_is_motion_start_and_frame_captured_at_is_emit_frame():
    pipe = _pipeline()
    steps = [(0.0, [SMALL]), (0.3, [SMALL]), (0.6, [SMALL]), (0.9, [SMALL]), (1.2, [SMALL]), (1.5, [SMALL]),
             (1.7, [SMALL])]   # đủ 0.5s ở 0.6 -> PENDING, hết chờ 1s ở 1.7
    t0, alerts = _run_captured(pipe, steps)
    assert len(alerts) == 1
    assert alerts[0].detected_at == format_utc_iso_ms(to_synced_epoch(t0))
    assert alerts[0].frame_captured_at == format_utc_iso_ms(to_synced_epoch(t0 + 1.7 - 0.05))


def test_confirm_zero_alerts_immediately_with_start_time():
    pipe = _pipeline()
    pipe.suspicious_motion_confirm_seconds = 0.0
    t0, alerts = _run_captured(pipe, [(0.0, [SMALL]), (0.3, [SMALL])])
    assert alerts == []
    t0, alerts = _run_captured(pipe, [(0.6, [SMALL])])
    assert len(alerts) == 1
    assert alerts[0].detected_at == format_utc_iso_ms(to_synced_epoch(t0))


UNTRACKED = BoundingBox(250, 150, 330, 350)   # chân (290, 350) trong ROI


def test_untracked_person_two_frames_gives_one_motion_alert():
    # Người chạy qua chỉ có 2 frame YOLO thấy nhưng chưa có track_id (-1); MOG2 không có box chuyển động nào khác
    pipe = _pipeline()
    timeline = [(0.0, [], [(-1, UNTRACKED)], 10), (0.55, [], [(-1, UNTRACKED)], 11)]
    timeline += [(1.0, [], [], 12), (1.3, [], [], 13), (1.6, [], [], 14), (2.0, [], [], 15)]
    _, alerts, _ = _run(pipe, timeline)
    assert len(alerts) == 1
    assert pipe.analysis_engine.active_tracks == {}


def test_untracked_evidence_cancelled_by_valid_track_in_region():
    pipe = _pipeline()
    timeline = [(0.0, [], [(-1, UNTRACKED)], 10), (0.55, [], [(-1, UNTRACKED)], 11)]
    timeline += [(0.9, [], [(4, UNTRACKED)], 12)]          # ByteTrack cấp track_id cho đúng người đó -> huỷ
    timeline += [(1.6, [], [], 13), (2.0, [], [], 14)]
    _, alerts, _ = _run(pipe, timeline)
    assert alerts == []


def test_untracked_detection_alone_does_not_cancel_pending():
    pipe = _pipeline()
    timeline = [(0.0, [SMALL], [], 10), (0.3, [SMALL], [], 10), (0.6, [SMALL], [], 10)]
    timeline += [(0.9, [], [(-1, BoundingBox(90, 90, 200, 330))], 10), (1.7, [], [], 10)]
    _, alerts, _ = _run(pipe, timeline)
    assert len(alerts) == 1
