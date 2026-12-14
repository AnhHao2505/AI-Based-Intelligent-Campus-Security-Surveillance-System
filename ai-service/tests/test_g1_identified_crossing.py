"""
G1: người ĐÃ nhận ra mặt cắt ngang ROI giữa 2 frame = một lần vào ROI.
- Gửi check-entry (ENTRY kèm track_id + force_recheck để pipeline áp kết quả vào đúng track).
- Có quyền -> AUTHORIZED, không cảnh báo. Không quyền -> cảnh báo như bình thường (ngoài giờ: PERSON_INTRUSION).
- Check-entry không về kịp -> fail-closed UNVERIFIED_TIMEOUT.
"""
from types import SimpleNamespace
from unittest.mock import MagicMock

from src.config import settings
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.frame_analysis_engine import ACCESS_DECISION_EXTRA_WAIT_SECONDS, FrameAnalysisEngine
from src.pipeline.video_pipeline import VideoPipeline

CAM = "CAM-G1-IDX"
ROI = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
LEFT = BoundingBox(50, 150, 100, 250)
RIGHT = BoundingBox(450, 150, 500, 250)


def _engine(**kw):
    return FrameAnalysisEngine(access_grace_period=1.5, unknown_alert_cooldown=30.0,
                               unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=3.0, **kw)


def _face(checked, authorized=False):
    return FaceDetectionResult(
        bbox=BoundingBox(60, 155, 80, 175), score=0.7, matched_code="SV-001", matched_name="Nguyễn A",
        is_authorized=authorized, access_checked=checked, matched_at=0.0, seen_at=0.0,
        access_reason="Cấp độ không đủ" if (checked and not authorized) else None,
    )


def _step(engine, t, tracks):
    _, alerts, events = engine.process_frame(detected_tracks=tracks, roi_polygon=ROI, camera_code=CAM,
                                             current_time=t, area_name="Kho")
    return alerts, events


def _cross(engine, face):
    _step(engine, 0.0, [(1, LEFT)])
    engine.associate_face(1, face)
    return _step(engine, 0.1, [(1, RIGHT)])


def _entry_events(events):
    return [e for e in events if e["direction"] == "ENTRY"]


def test_crossing_sends_entry_check_with_track_id():
    engine = _engine()
    alerts, events = _cross(engine, _face(checked=False))
    assert alerts == []
    entry, = _entry_events(events)
    pass_id = entry.pop("pass_id")
    assert entry.pop("access_face").matched_code == "SV-001"
    assert pass_id in engine.roi_passes
    assert [entry] == [{
        "user_code": "SV-001", "roi_label": "Vùng ROI", "direction": "ENTRY", "duration": 0.0,
        "track_id": 1, "force_recheck": True,
    }]
    p = engine.active_tracks[1]
    assert p.has_entered_roi and p.security_display_state == "VERIFYING"


def test_crossing_authorized_cached_decision_is_authorized_without_alert():
    engine = _engine()
    alerts, events = _cross(engine, _face(checked=True, authorized=True))
    assert alerts == []
    assert len(_entry_events(events)) == 1
    assert engine.active_tracks[1].security_display_state == "AUTHORIZED"


def test_crossing_unauthorized_result_alerts_as_usual():
    engine = _engine()
    _cross(engine, _face(checked=False))
    p = engine.active_tracks[1]
    p.face_info.access_checked = True          # kết quả check-entry về (pipeline áp vào track)
    p.face_info.is_authorized = False
    p.face_info.access_reason = "Cấp độ không đủ"
    p.window_recheck_result_ready = True
    alerts, _ = _step(engine, 0.5, [(1, RIGHT)])
    assert [a.event_type for a in alerts] == ["UNAUTHORIZED_PERSON"]
    assert "Lý do: Cấp độ không đủ" in alerts[0].details
    assert p.security_display_state == "UNAUTHORIZED"
    assert _step(engine, 0.6, [(1, RIGHT)])[0] == []


def test_crossing_authorized_result_no_alert():
    engine = _engine()
    _cross(engine, _face(checked=False))
    p = engine.active_tracks[1]
    p.face_info.access_checked = True
    p.face_info.is_authorized = True
    p.window_recheck_result_ready = True
    alerts, _ = _step(engine, 0.5, [(1, RIGHT)])
    assert alerts == []
    assert p.security_display_state == "AUTHORIZED"


def test_crossing_unauthorized_after_hours_is_intrusion():
    engine = _engine(after_hour_start="00:00", after_hour_end="23:59")
    alerts, _ = _cross(engine, _face(checked=True, authorized=False))
    assert [a.event_type for a in alerts] == ["PERSON_INTRUSION"]


def test_crossing_check_timeout_fails_closed():
    engine = _engine()
    _cross(engine, _face(checked=False))
    wait = float(settings.ACCESS_CHECK_TIMEOUT_SECONDS) + ACCESS_DECISION_EXTRA_WAIT_SECONDS
    assert _step(engine, 0.1 + wait - 0.05, [(1, RIGHT)])[0] == []
    alerts, _ = _step(engine, 0.1 + wait + 0.05, [(1, RIGHT)])
    assert [a.event_type for a in alerts] == ["UNAUTHORIZED_PERSON"]
    assert alerts[0].verification_status == "UNVERIFIED_TIMEOUT"


def test_pipeline_applies_entry_check_result_to_crossing_track():
    """ENTRY force_recheck của engine -> _async_record_roi_access gọi check-entry và áp kết quả vào đúng track."""
    engine = _engine()
    _cross(engine, _face(checked=False))
    matcher = MagicMock()
    matcher.check_camera_access.return_value = (False, "Cấp độ không đủ", "Kho", "NONE", None)
    fake = SimpleNamespace(face_matcher=matcher, camera_code=CAM, analysis_engine=engine,
                           _record_access_checked=MagicMock())
    fake._apply_access_decision = VideoPipeline._apply_access_decision.__get__(fake)
    VideoPipeline._async_record_roi_access(fake, "SV-001", "Vùng ROI", "ENTRY", 0.0, 1, True)
    kwargs = matcher.check_camera_access.call_args.kwargs
    assert kwargs["event_direction"] == "ENTRY" and kwargs["skip_cache"] is True
    p = engine.active_tracks[1]
    assert p.face_info.access_checked is True and p.face_info.is_authorized is False
    assert p.window_recheck_result_ready is True
    alerts, _ = _step(engine, 0.5, [(1, RIGHT)])
    assert [a.event_type for a in alerts] == ["UNAUTHORIZED_PERSON"]
