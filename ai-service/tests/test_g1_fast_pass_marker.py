"""
G1-a: dấu đỏ "Mất dấu trước khi xác thực xong" trên AI View.
- Cảnh báo mất dấu -> marker với khung bằng chứng thật và thời điểm phát.
- Hiển thị trong UNKNOWN_MARKER_SECONDS rồi tắt; IDENTITY_UPDATE AUTHORIZED của phiên đó -> xoá sớm.
- Người không vào ROI -> không có marker.
"""
from types import SimpleNamespace

import numpy as np
import pytest

from src.config import settings
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.frame_analysis_engine import FrameAnalysisEngine, TRACK_COASTING_SECONDS
from src.pipeline.video_pipeline import VideoPipeline
from src.utils.visualizer import FrameVisualizer

CAM = "CAM-G1-MARK"
ROI = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
LEFT = BoundingBox(50, 150, 100, 250)
INSIDE = BoundingBox(270, 150, 330, 250)
RIGHT = BoundingBox(450, 150, 500, 250)
ABOVE_LEFT, ABOVE_RIGHT = BoundingBox(50, 0, 100, 60), BoundingBox(450, 0, 500, 60)


@pytest.fixture(autouse=True)
def _marker_seconds(monkeypatch):
    monkeypatch.setattr(settings, "UNKNOWN_MARKER_SECONDS", 3.0)


def _engine():
    return FrameAnalysisEngine(access_grace_period=1.5, unknown_alert_cooldown=30.0,
                               unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=3.0)


def _step(engine, t, tracks):
    return engine.process_frame(detected_tracks=tracks, roi_polygon=ROI, camera_code=CAM, current_time=t)[1]


def _fast_pass(engine):
    _step(engine, 0.0, [(1, LEFT)])
    _step(engine, 0.1, [(1, INSIDE)])
    assert _step(engine, 0.4, [(1, RIGHT)]) == []
    return _step(engine, 2.0, [])


def _face(t, authorized):
    return FaceDetectionResult(bbox=BoundingBox(460, 155, 480, 175), score=0.7, matched_code="SV-009",
                               matched_name="B", is_authorized=authorized, access_checked=True,
                               matched_at=t, seen_at=t)


def test_marker_at_last_roi_bbox_and_expires():
    engine = _engine()
    alerts = _fast_pass(engine)
    markers = engine.active_fast_pass_markers(2.0)
    assert len(markers) == 1
    m = markers[0]
    assert (m["bbox"].x1, m["bbox"].y1, m["bbox"].x2, m["bbox"].y2) == (270, 150, 330, 250)
    assert m["time"] == 2.0 and m["track_id"] == 1
    assert alerts[0].roi_session_id in engine.fast_pass_markers
    assert len(engine.active_fast_pass_markers(2.0 + 2.9)) == 1
    assert engine.active_fast_pass_markers(2.0 + 3.0) == []
    assert engine.fast_pass_markers == {}


def test_marker_seconds_read_live_from_settings(monkeypatch):
    engine = _engine()
    _fast_pass(engine)
    monkeypatch.setattr(settings, "UNKNOWN_MARKER_SECONDS", 1.0)
    assert engine.active_fast_pass_markers(3.0) == []


def test_authorized_identity_update_removes_marker_early():
    engine = _engine()
    _fast_pass(engine)
    engine.associate_face(1, _face(2.1, authorized=True))
    alerts = _step(engine, 2.1, [(1, RIGHT)])
    assert [a.identity_outcome for a in alerts] == ["AUTHORIZED"]
    assert engine.active_fast_pass_markers(2.1) == []


def test_unauthorized_identity_update_keeps_marker():
    engine = _engine()
    _fast_pass(engine)
    engine.associate_face(1, _face(2.1, authorized=False))
    alerts = _step(engine, 2.1, [(1, RIGHT)])
    assert [a.identity_outcome for a in alerts] == ["UNAUTHORIZED"]
    assert len(engine.active_fast_pass_markers(2.1)) == 1


def test_vanished_marker_and_crossing_marker_uses_real_box():
    engine = _engine()
    _step(engine, 0.0, [(1, INSIDE)])
    _step(engine, 0.3, [(1, INSIDE)])
    _step(engine, 0.3 + TRACK_COASTING_SECONDS + 0.1, [])
    markers = engine.active_fast_pass_markers(2.0)
    assert len(markers) == 1 and markers[0]["bbox"].x1 == 270

    engine2 = _engine()
    _step(engine2, 0.0, [(2, LEFT)])
    _step(engine2, 0.1, [(2, RIGHT)])          # cắt ngang ROI giữa 2 frame
    assert engine2.active_fast_pass_markers(0.1) == []
    _step(engine2, 1.8, [])
    markers = engine2.active_fast_pass_markers(1.8)
    assert len(markers) == 1
    assert markers[0]["bbox"] == RIGHT


def test_no_marker_when_person_never_enters_roi():
    engine = _engine()
    _step(engine, 0.0, [(1, ABOVE_LEFT)])
    _step(engine, 0.1, [(1, ABOVE_RIGHT)])
    _step(engine, 0.2, [(1, ABOVE_LEFT)])       # đi ngang phía trên ROI, không cắt polygon
    assert engine.active_fast_pass_markers(0.2) == []


def test_visualizer_draws_red_box_and_pipeline_uses_engine_markers():
    frame = np.zeros((400, 640, 3), dtype=np.uint8)
    assert FrameVisualizer.draw_fast_pass_markers(frame.copy(), []).sum() == 0
    out = FrameVisualizer.draw_fast_pass_markers(frame.copy(), [{"bbox": INSIDE, "time": 0.0}])
    assert tuple(out[200, 270]) == (12, 88, 234)    # cạnh trái của khung: cam san hô đậm (BGR)
    assert out[200, 300].sum() == 0                  # giữa khung: không tô
    assert out[140, 350].sum() > 0                   # nhãn nằm phía trên khung (như nhãn track)
    assert out[256, 350].sum() == 0                  # không còn nhãn dưới khung

    engine = _engine()
    _fast_pass(engine)
    fake_pipeline = SimpleNamespace(analysis_engine=engine)
    drawn = VideoPipeline._draw_fast_pass_markers(fake_pipeline, frame.copy(), 2.1)
    assert tuple(drawn[200, 270]) == (12, 88, 234)
    expired = VideoPipeline._draw_fast_pass_markers(fake_pipeline, frame.copy(), 10.0)
    assert expired.sum() == 0
